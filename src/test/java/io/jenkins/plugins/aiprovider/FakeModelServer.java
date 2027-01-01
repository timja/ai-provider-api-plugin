package io.jenkins.plugins.aiprovider;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An HTTP server that answers fixed JSON per path and records what it received. A path can answer a sequence
 * of replies, with headers, and requests can be held until a latch opens.
 */
public final class FakeModelServer implements AutoCloseable {

    public record Request(String method, String path, Map<String, List<String>> headers, String body) {}

    /** A reply: status, JSON body and extra headers. */
    public record Reply(int status, String json, Map<String, String> headers) {}

    /**
     * @param headers alternating header names and values
     */
    public static Reply reply(int status, String json, String... headers) {
        Map<String, String> h = new LinkedHashMap<>();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            h.put(headers[i], headers[i + 1]);
        }
        return new Reply(status, json, h);
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    /** Replies by path; the last one repeats. */
    private final Map<String, Deque<Reply>> replies = new ConcurrentHashMap<>();

    public final List<Request> requests = new CopyOnWriteArrayList<>();

    private volatile String holdPath;
    private volatile CountDownLatch hold;
    private final AtomicInteger inFlight = new AtomicInteger();
    /** The most requests to the held path answered at the same time. */
    public final AtomicInteger maxInFlight = new AtomicInteger();

    public FakeModelServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            boolean held = exchange.getRequestURI().getPath().equals(holdPath);
            if (held) {
                maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            }
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.add(new Request(
                        exchange.getRequestMethod(),
                        exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders(),
                        body));
                CountDownLatch h = hold;
                if (held && h != null) {
                    try {
                        h.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                Reply r = next(exchange.getRequestURI().getPath());
                byte[] bytes = r.json().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                r.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
                exchange.sendResponseHeaders(r.status(), bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } finally {
                if (held) {
                    inFlight.decrementAndGet();
                }
            }
        });
        server.start();
    }

    private Reply next(String path) {
        Deque<Reply> q = replies.get(path);
        if (q == null) {
            return reply(404, "{\"error\":\"no route\"}");
        }
        synchronized (q) {
            return q.size() > 1 ? q.removeFirst() : q.getFirst();
        }
    }

    public FakeModelServer respond(String path, int status, String json) {
        return respond(path, reply(status, json));
    }

    /** Answers {@code path} with each reply in turn, repeating the last. */
    public FakeModelServer respond(String path, Reply... sequence) {
        replies.put(path, new ArrayDeque<>(List.of(sequence)));
        return this;
    }

    /** Requests to {@code path} wait for {@code latch} before they are answered. */
    public FakeModelServer hold(String path, CountDownLatch latch) {
        this.holdPath = path;
        this.hold = latch;
        return this;
    }

    public long count(String path) {
        return requests.stream().filter(r -> r.path().equals(path)).count();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public Request last(String path) {
        return requests.stream()
                .filter(r -> r.path().equals(path))
                .reduce((a, b) -> b)
                .orElseThrow();
    }

    @Override
    public void close() {
        CountDownLatch h = hold;
        if (h != null) {
            h.countDown();
        }
        server.stop(0);
        executor.shutdownNow();
    }
}
