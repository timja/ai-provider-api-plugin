package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.ProxyConfiguration;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicy;
import io.jenkins.plugins.aiprovider.policy.Endpoints;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * JSON over HTTP for providers, through the Jenkins proxy configuration. Providers of other plugins use it too, so
 * that their requests get the same retries, error messages and data sharing checks as the built-in ones.
 *
 * <p>Every request is checked against the data sharing settings on the AI page first: nothing is sent to a host
 * they do not allow.</p>
 *
 * <p>Error messages give the status and, from a JSON error reply, the server's error message; the rest of a reply
 * is only logged, at FINE. Requests to link-local and unspecified addresses, such as cloud metadata services, are
 * refused.</p>
 *
 * <p>When the server answers 429 (rate limited), 529 (overloaded) or 503 (unavailable), the request is retried
 * after the server's {@code retry-after}, or with exponential backoff and jitter if it gives none, as
 * {@link #retry} allows. If the server still refuses, an {@link AiLimitException} says when to try again.</p>
 */
public final class AiHttp {

    private static final Logger LOGGER = Logger.getLogger(AiHttp.class.getName());

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    static final Set<Integer> RETRYABLE = Set.of(429, 503, 529);

    /** A longer {@code retry-after}, in seconds, is read as this. */
    private static final double MAX_RETRY_AFTER = 86_400;

    /**
     * A parsed reply with its headers.
     *
     * @param json the body
     * @param headers the response headers, such as rate limit headers
     */
    public record Response(
            @NonNull JSONObject json, @NonNull HttpHeaders headers) {}

    @Restricted(NoExternalUse.class)
    public interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    /**
     * How retries are made.
     *
     * @param maxAttempts the most requests sent, the first included
     * @param maxTotalWait the most time spent waiting between attempts; the request timeout also caps it
     * @param baseDelay the wait after the first refusal when the server gives no {@code retry-after}; it doubles
     *     after each refusal
     */
    @Restricted(NoExternalUse.class)
    public record RetryPolicy(
            int maxAttempts,
            Duration maxTotalWait,
            Duration baseDelay,
            Sleeper sleeper,
            Clock clock,
            DoubleSupplier random) {

        @Restricted(NoExternalUse.class)
        public static final RetryPolicy DEFAULT = new RetryPolicy(
                3,
                Duration.ofSeconds(60),
                Duration.ofSeconds(1),
                d -> Thread.sleep(d.toMillis()),
                Clock.systemUTC(),
                () -> ThreadLocalRandom.current().nextDouble());

        /** Exponential backoff with equal jitter: half the delay, plus a random part of the other half. */
        Duration backoff(int attempt) {
            long half = (baseDelay.toMillis() << Math.min(attempt - 1, 20)) / 2;
            return Duration.ofMillis(half + (long) (random.getAsDouble() * half));
        }

        /** The server's wait, plus up to 10% (at most one second) so that waiting clients do not all return at once. */
        Duration jittered(Duration retryAfter) {
            long extra = Math.min(1000, retryAfter.toMillis() / 10);
            return retryAfter.plusMillis((long) (random.getAsDouble() * extra));
        }
    }

    /** Replaced in tests. */
    @Restricted(NoExternalUse.class)
    public static volatile RetryPolicy retry = RetryPolicy.DEFAULT;

    private AiHttp() {}

    /** GETs JSON, as {@link #exchange} does. */
    @NonNull
    public static JSONObject get(@NonNull URI uri, @NonNull Map<String, String> headers, @NonNull Duration timeout)
            throws IOException, InterruptedException {
        return exchange(null, uri, headers, (JSONObject) null, timeout).json();
    }

    /** POSTs JSON and returns the JSON reply, as {@link #exchange} does. */
    @NonNull
    public static JSONObject post(
            @NonNull URI uri, @NonNull Map<String, String> headers, @NonNull JSONObject body, @NonNull Duration timeout)
            throws IOException, InterruptedException {
        return exchange(null, uri, headers, body, timeout).json();
    }

    /**
     * POSTs an {@code application/x-www-form-urlencoded} body, such as an OAuth token request, and returns the JSON
     * reply, as {@link #exchange} does.
     *
     * @param form the fields, URL-encoded here
     */
    @NonNull
    public static JSONObject postForm(
            @NonNull URI uri,
            @NonNull Map<String, String> headers,
            @NonNull Map<String, String> form,
            @NonNull Duration timeout)
            throws IOException, InterruptedException {
        StringBuilder body = new StringBuilder();
        form.forEach((k, v) -> {
            if (v != null) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(v, StandardCharsets.UTF_8));
            }
        });
        return exchange(null, uri, headers, "application/x-www-form-urlencoded", body.toString(), timeout)
                .json();
    }

    /**
     * Sends a request with a JSON body, or a GET, retrying while the server is rate limiting or overloaded.
     *
     * @param service the name used in messages, such as {@code Anthropic}; the host name if {@code null}
     * @param body the JSON to POST, or {@code null} for a GET
     * @throws AiLimitException if the server still refused after the retries allowed
     * @throws AiPolicyException if the data sharing settings do not allow connecting to the host; nothing is sent
     * @throws AiProviderUnavailableException if the server could not be reached, did not answer in time, or answered
     *     with a server error
     * @throws AiProviderException if the server answered with a client error or did not return JSON
     */
    @NonNull
    public static Response exchange(
            @CheckForNull String service,
            @NonNull URI uri,
            @NonNull Map<String, String> headers,
            @CheckForNull JSONObject body,
            @NonNull Duration timeout)
            throws IOException, InterruptedException {
        return exchange(service, uri, headers, body == null ? null : "application/json", jsonText(body), timeout);
    }

    /**
     * The exact text {@link #exchange(String, URI, Map, JSONObject, Duration)} sends for a JSON body, for providers
     * that sign the body, such as with AWS Signature Version 4.
     */
    @CheckForNull
    public static String jsonText(@CheckForNull JSONObject body) {
        return body == null ? null : body.toString();
    }

    /**
     * Sends a request with a body of any type, or a GET, retrying while the server is rate limiting or overloaded.
     * The reply must be JSON.
     *
     * @param contentType the body's content type, or {@code null} for a GET
     * @param body the text to POST, sent as UTF-8, or {@code null} for a GET
     * @see #exchange(String, URI, Map, JSONObject, Duration)
     */
    @NonNull
    public static Response exchange(
            @CheckForNull String service,
            @NonNull URI uri,
            @NonNull Map<String, String> headers,
            @CheckForNull String contentType,
            @CheckForNull String body,
            @NonNull Duration timeout)
            throws IOException, InterruptedException {
        Endpoints.checkNotRefused(uri);
        if (Jenkins.getInstanceOrNull() != null) {
            AiDataPolicy.get().checkUri(uri);
        }
        RetryPolicy policy = retry;
        String label = service != null ? service : uri.getHost();
        HttpClient client = ProxyConfiguration.newHttpClientBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        Instant start = policy.clock().instant();
        Duration waited = Duration.ZERO;
        for (int attempt = 1; ; attempt++) {
            Duration remaining =
                    timeout.minus(Duration.between(start, policy.clock().instant()));
            if (remaining.compareTo(Duration.ofSeconds(1)) < 0) {
                remaining = Duration.ofSeconds(1);
            }
            HttpResponse<String> response = send(client, request(uri, headers, contentType, body, remaining), timeout);
            int status = response.statusCode();
            String text = response.body();
            if (RETRYABLE.contains(status)) {
                Instant now = policy.clock().instant();
                Duration hint = retryAfter(response.headers(), now);
                Duration delay = hint != null ? policy.jittered(hint) : policy.backoff(attempt);
                Duration elapsed = Duration.between(start, now);
                boolean again = attempt < policy.maxAttempts()
                        && waited.plus(delay).compareTo(policy.maxTotalWait()) <= 0
                        && elapsed.plus(delay).compareTo(timeout) < 0;
                if (LOGGER.isLoggable(Level.FINE)) {
                    LOGGER.fine(uri + " returned HTTP " + status + " on attempt " + attempt + "; "
                            + (again ? "retrying in " + delay : "giving up") + ": " + abbreviate(text));
                }
                if (!again) {
                    throw limited(label, status, hint != null ? hint : delay, text);
                }
                policy.sleeper().sleep(delay);
                waited = waited.plus(delay);
                continue;
            }
            if (status >= 400) {
                String summary = Messages.AiHttp_Status(uri.getHost(), (status + " " + reasonPhrase(status)).strip());
                String said = serverMessage(text);
                String message = said == null ? summary : summary + " " + Messages.AiHttp_ServerSaid(label, said);
                logBody(uri, status, text);
                AiProviderException e = status >= 500
                        ? new AiProviderUnavailableException(message, status, null)
                        : new AiProviderException(message, status, null);
                throw e.withSummary(summary);
            }
            try {
                return new Response(JSONObject.fromObject(text), response.headers());
            } catch (JSONException e) {
                logBody(uri, status, text);
                throw new AiProviderException(
                        Messages.AiHttp_NotJson(uri.getHost(), String.valueOf(status)), status, e);
            }
        }
    }

    /** The reply is only logged, at FINE: it can hold anything the server has, and only messages are shown. */
    private static void logBody(URI uri, int status, String text) {
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(uri + " returned HTTP " + status + ": " + abbreviate(text));
        }
    }

    /** The standard reason phrase of an HTTP status, such as {@code Unauthorized}, or empty if it has none here. */
    @NonNull
    static String reasonPhrase(int status) {
        return switch (status) {
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 408 -> "Request Timeout";
            case 409 -> "Conflict";
            case 413 -> "Content Too Large";
            case 415 -> "Unsupported Media Type";
            case 422 -> "Unprocessable Content";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 502 -> "Bad Gateway";
            case 504 -> "Gateway Timeout";
            default -> "";
        };
    }

    private static HttpRequest request(
            URI uri,
            Map<String, String> headers,
            @CheckForNull String contentType,
            @CheckForNull String body,
            Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(timeout);
        if (body == null) {
            b.GET();
        } else {
            b.header("Content-Type", contentType != null ? contentType : "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        headers.forEach(b::header);
        return b.build();
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest request, Duration timeout)
            throws IOException, InterruptedException {
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            throw new AiProviderUnavailableException(
                    "No response from " + request.uri().getHost() + " within " + timeout.toSeconds()
                            + " seconds. Local models on a CPU can need several minutes; raise the timeout.",
                    -1,
                    e);
        } catch (ConnectException e) {
            throw new AiProviderUnavailableException("Could not connect to " + request.uri() + ".", -1, e);
        } catch (IOException e) {
            throw new AiProviderUnavailableException(
                    "The connection to " + request.uri().getHost() + " failed: " + e.getMessage(), -1, e);
        }
    }

    private static AiLimitException limited(String service, int status, Duration retryAfter, String body) {
        long seconds = Math.max(1, (retryAfter.toMillis() + 999) / 1000);
        String message = switch (status) {
            case 429 -> Messages.AiHttp_RateLimited(service, seconds);
            case 529 -> Messages.AiHttp_Overloaded(service, seconds);
            default -> Messages.AiHttp_Unavailable(service, seconds);
        };
        String summary = message;
        String said = serverMessage(body);
        if (said != null) {
            message += " " + Messages.AiHttp_ServerSaid(service, said);
        }
        AiLimitException e = new AiLimitException(message, AiLimitException.Reason.RATE_LIMITED, status, retryAfter);
        e.withSummary(summary);
        return e;
    }

    /** The {@code error.message} (Anthropic, OpenAI) or {@code error} (Ollama) of an error reply. */
    @CheckForNull
    public static String serverMessage(@CheckForNull String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JSONObject json = JSONObject.fromObject(body);
            Object error = json.opt("error");
            if (error instanceof JSONObject e && e.optString("message", null) != null) {
                return abbreviate(e.getString("message"));
            }
            if (error instanceof String s && !s.isBlank()) {
                return abbreviate(s);
            }
        } catch (JSONException e) {
            // Not JSON, such as a proxy's HTML page.
        }
        return null;
    }

    /**
     * The wait a {@code retry-after} header asks for: a number of seconds, or an HTTP date.
     *
     * @return the wait, or {@code null} if the header is missing or unreadable
     */
    @CheckForNull
    static Duration retryAfter(HttpHeaders headers, Instant now) {
        return headers.firstValue("retry-after")
                .map(v -> parseRetryAfter(v, now))
                .orElse(null);
    }

    @CheckForNull
    static Duration parseRetryAfter(String value, Instant now) {
        String v = value.strip();
        try {
            double seconds = Double.parseDouble(v);
            return seconds < 0 ? Duration.ZERO : Duration.ofMillis((long) (Math.min(seconds, MAX_RETRY_AFTER) * 1000));
        } catch (NumberFormatException e) {
            // An HTTP date.
        }
        try {
            Instant at =
                    ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return at.isAfter(now) ? Duration.between(now, at) : Duration.ZERO;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** The text, stripped and cut to 300 characters, for error messages. */
    @NonNull
    public static String abbreviate(@CheckForNull String s) {
        if (s == null) {
            return "";
        }
        s = s.strip();
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
