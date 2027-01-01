package io.jenkins.plugins.aiprovider;

import static io.jenkins.plugins.aiprovider.FakeModelServer.reply;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.domains.Domain;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.limits.AiUsage;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
public class AiHttpRetryTest {

    public static final String OLLAMA_CHAT =
            "{\"model\":\"qwen2.5:1.5b\",\"message\":{\"role\":\"assistant\",\"content\":\"OK\"},\"prompt_eval_count\":12,\"eval_count\":2}";
    public static final String ANTHROPIC_CHAT =
            "{\"model\":\"claude-opus-5-6\",\"content\":[{\"type\":\"text\",\"text\":\"OK\"}],\"usage\":{\"input_tokens\":10,\"output_tokens\":3}}";
    public static final String OVERLOADED =
            "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}";

    private final List<Duration> sleeps = new CopyOnWriteArrayList<>();

    @BeforeEach
    void noRealSleeps() {
        AiHttp.retry = new AiHttp.RetryPolicy(
                3, Duration.ofSeconds(60), Duration.ofSeconds(1), sleeps::add, Clock.systemUTC(), () -> 0.0);
    }

    @AfterEach
    void restore() {
        AiHttp.retry = AiHttp.RetryPolicy.DEFAULT;
    }

    public static void addAnthropicKey(JenkinsRule j) throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(
                                CredentialsScope.GLOBAL, "anthropic-key", "", Secret.fromString("sk-ant-test")));
    }

    @Test
    void waitsAsLongAsRetryAfterSaysThenSucceeds(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/api/chat",
                        reply(429, "{\"error\":\"slow down\"}", "retry-after", "2"),
                        reply(200, OLLAMA_CHAT))) {
            ChatResponse r = new OllamaProvider("local", s.url(), "qwen2.5:1.5b")
                    .chat(ChatRequest.builder("hi").build());
            assertEquals("OK", r.text());
            assertEquals(2, s.count("/api/chat"));
            assertEquals(List.of(Duration.ofSeconds(2)), sleeps);
        }
    }

    @Test
    void overloadedUntilAttemptsRunOutGivesAClearMessage(JenkinsRule j) throws Exception {
        addAnthropicKey(j);
        try (FakeModelServer s = new FakeModelServer().respond("/v1/messages", 529, OVERLOADED)) {
            AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
            p.setBaseUrl(s.url());
            AiLimitException e = assertThrows(
                    AiLimitException.class,
                    () -> p.chat(ChatRequest.builder("hi").build()));
            assertEquals(AiLimitException.Reason.RATE_LIMITED, e.getReason());
            assertEquals(529, e.getStatus());
            assertEquals("Anthropic is overloaded; try again in 2 s. Anthropic said: Overloaded", e.getMessage());
            assertEquals(3, s.count("/v1/messages"));
            // Exponential backoff with no jitter: half of 1 s, then half of 2 s.
            assertEquals(List.of(Duration.ofMillis(500), Duration.ofSeconds(1)), sleeps);
            assertEquals(
                    AiUsageRecord.Outcome.RATE_LIMITED,
                    AiUsage.get().records().get(0).outcome());
        }
    }

    @Test
    void retryAfterBeyondTheTimeoutFailsAtOnce(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", reply(429, "{}", "retry-after", "600"), reply(200, OLLAMA_CHAT))) {
            OllamaProvider p = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            p.setTimeoutSeconds(120);
            AiLimitException e = assertThrows(
                    AiLimitException.class,
                    () -> p.chat(ChatRequest.builder("hi").build()));
            assertEquals("Ollama is rate limiting requests; try again in 600 s.", e.getMessage());
            assertEquals(Duration.ofSeconds(600), e.getRetryAfter());
            assertEquals(1, s.count("/api/chat"));
            assertEquals(List.of(), sleeps);
        }
    }

    @Test
    void unavailableIsRetried(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/chat/completions",
                        reply(503, "server busy"),
                        reply(200, "{\"model\":\"m\",\"choices\":[{\"message\":{\"content\":\"OK\"}}]}"))) {
            assertEquals(
                    "OK",
                    new OpenAiCompatibleProvider("lm", s.url(), "m")
                            .chat(ChatRequest.builder("hi").build())
                            .text());
            assertEquals(List.of(Duration.ofMillis(500)), sleeps);
        }
    }

    @Test
    void serverErrorsAndUnreachableServersAreUnavailableButRejectionsAreNot(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 500, "{\"error\":\"boom\"}")
                .respond("/v1/chat/completions", 400, "{\"error\":{\"message\":\"bad request\"}}")) {
            assertThrows(
                    AiProviderUnavailableException.class,
                    () -> new OllamaProvider("a", s.url(), "m")
                            .chat(ChatRequest.builder("hi").build()));
            AiProviderException rejected = assertThrows(
                    AiProviderException.class,
                    () -> new OpenAiCompatibleProvider("b", s.url(), "m")
                            .chat(ChatRequest.builder("hi").build()));
            assertEquals(AiProviderException.class, rejected.getClass());
            assertEquals(400, rejected.getStatus());
        }
        int closedPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        assertThrows(
                AiProviderUnavailableException.class,
                () -> new OllamaProvider("c", "http://127.0.0.1:" + closedPort, "m")
                        .chat(ChatRequest.builder("hi").build()));
        assertEquals(List.of(), sleeps);
    }

    @Test
    void retryAfterAsSecondsOrHttpDate() {
        Instant now = Instant.parse("2026-12-31T12:00:00Z");
        assertEquals(Duration.ofSeconds(7), AiHttp.parseRetryAfter("7", now));
        assertEquals(Duration.ofMillis(1500), AiHttp.parseRetryAfter("1.5", now));
        assertEquals(Duration.ofSeconds(30), AiHttp.parseRetryAfter("Thu, 31 Dec 2026 12:00:30 GMT", now));
        assertEquals(Duration.ZERO, AiHttp.parseRetryAfter("Thu, 31 Dec 2026 11:00:00 GMT", now));
        assertNull(AiHttp.parseRetryAfter("soon", now));
    }

    @Test
    void serverMessageFromErrorReplies() {
        assertEquals("Overloaded", AiHttp.serverMessage(OVERLOADED));
        assertEquals("server busy", AiHttp.serverMessage("{\"error\":\"server busy\"}"));
        assertNull(AiHttp.serverMessage("<html>busy</html>"));
        assertThat(AiHttp.serverMessage("{\"error\":{\"message\":\"" + "x".repeat(400) + "\"}}"), containsString("…"));
    }
}
