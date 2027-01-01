package io.jenkins.plugins.aiprovider.limits;

import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.ANTHROPIC_CHAT;
import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OLLAMA_CHAT;
import static io.jenkins.plugins.aiprovider.FakeModelServer.reply;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.SecurityRealm;
import io.jenkins.plugins.aiprovider.AiHttpRetryTest;
import io.jenkins.plugins.aiprovider.AiLimitException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiUsageListener;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.MutableClock;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@WithJenkins
class AiLimitsTest {

    private static OllamaProvider local(FakeModelServer s) {
        return new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
    }

    private static void configure(AiProvider... providers) {
        AiProviderConfiguration.get().setProviders(List.of(providers));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting");
            Thread.sleep(20);
        }
    }

    @Test
    void localProvidersSendOneRequestAtATimeAndHostedOnesFour(JenkinsRule j) {
        assertEquals(1, new OllamaProvider("a", "http://127.0.0.1:11434", "m").getEffectiveMaxConcurrentRequests());
        assertEquals(
                4,
                new OpenAiCompatibleProvider("b", "https://api.example.com/v1", "m")
                        .getEffectiveMaxConcurrentRequests());
        OllamaProvider p = new OllamaProvider("a", null, "m");
        p.setMaxConcurrentRequests(3);
        assertEquals(3, p.getEffectiveMaxConcurrentRequests());
        p.setMaxConcurrentRequests(0);
        assertNull(p.getMaxConcurrentRequests());
    }

    @Test
    void requestsBeyondTheConcurrencyLimitWaitTheirTurn(JenkinsRule j) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try (FakeModelServer s =
                new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT).hold("/api/chat", release)) {
            OllamaProvider p = local(s);
            p.setMaxConcurrentRequests(2);
            configure(p);
            List<Future<ChatResponse>> calls = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                calls.add(pool.submit(() -> p.chat(ChatRequest.builder("hi").build())));
            }
            AiLimits limits = AiLimits.get();
            await(() ->
                    s.count("/api/chat") == 2 && limits.existingGate("local").waiting() == 1);
            assertEquals(2, limits.existingGate("local").active());
            assertThat(
                    j.createWebClient()
                            .goTo(AiUsageDialogTest.DIALOG)
                            .getWebResponse()
                            .getContentAsString(),
                    containsString("2 running, 1 waiting, up to 2 at a time"));

            release.countDown();
            for (Future<ChatResponse> c : calls) {
                assertEquals("OK", c.get(20, TimeUnit.SECONDS).text());
            }
            assertEquals(3, s.count("/api/chat"));
            assertEquals(2, s.maxInFlight.get());
            assertThat(AiUsage.get().records().get(2).waited(), greaterThan(Duration.ZERO));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aRequestThatWaitsTooLongForASlotFailsAsBusy(JenkinsRule j) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (FakeModelServer s =
                new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT).hold("/api/chat", release)) {
            OllamaProvider p = local(s);
            configure(p);
            AiLimits.get().maxQueueWait = Duration.ofMillis(300);
            Future<ChatResponse> first =
                    pool.submit(() -> p.chat(ChatRequest.builder("first").build()));
            await(() -> s.count("/api/chat") == 1);

            AiLimitException e = assertThrows(
                    AiLimitException.class,
                    () -> p.chat(ChatRequest.builder("second").build()));
            assertEquals(AiLimitException.Reason.BUSY, e.getReason());
            assertEquals(
                    "The provider ‘local’ stayed busy for 1 s: it answers one request at a time. Try again later.",
                    e.getMessage());
            assertEquals(1, s.count("/api/chat"));
            assertEquals(1, AiLimits.get().requestsInWindow("local"), "a request that was not sent uses no quota");
            assertEquals(
                    AiUsageRecord.Outcome.BUSY, AiUsage.get().records().get(0).outcome());

            release.countDown();
            assertEquals("OK", first.get(20, TimeUnit.SECONDS).text());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void requestQuotaRefusesUntilTheHourMovesOn(JenkinsRule j) throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-31T10:00:00Z"), ZoneId.of("UTC"));
        AiLimits.get().clock = clock;
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider p = local(s);
            p.setRequestsPerHour(2);
            configure(p);
            p.chat(ChatRequest.builder("1").build());
            clock.advance(Duration.ofMinutes(20));
            p.chat(ChatRequest.builder("2").build());

            AiLimitException e = assertThrows(
                    AiLimitException.class,
                    () -> p.chat(
                            ChatRequest.builder("3").purpose("explain-error").build()));
            assertEquals(AiLimitException.Reason.QUOTA, e.getReason());
            assertEquals(Duration.ofMinutes(40), e.getRetryAfter());
            assertThat(
                    e.getMessage(), containsString("The provider ‘local’ has used its quota of 2 requests per hour."));
            assertThat(e.getMessage(), containsString("It can be used again in 40 min"));
            assertEquals(2, s.count("/api/chat"));
            AiUsageRecord refused = AiUsage.get().records().get(2);
            assertEquals(AiUsageRecord.Outcome.QUOTA, refused.outcome());
            assertEquals("explain-error", refused.purpose());

            clock.advance(Duration.ofMinutes(41));
            assertEquals("OK", p.chat(ChatRequest.builder("4").build()).text());
        }
    }

    @Test
    void tokenQuotaCountsReportedTokens(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider p = local(s);
            p.setTokensPerHour(10);
            configure(p);
            p.chat(ChatRequest.builder("1").build());
            assertEquals(14, AiLimits.get().tokensInWindow("local"));
            AiLimitException e = assertThrows(
                    AiLimitException.class,
                    () -> p.chat(ChatRequest.builder("2").build()));
            assertThat(e.getMessage(), containsString("quota of 10 tokens per hour"));
            assertThat(e.getRetryAfter(), lessThanOrEqualTo(Duration.ofHours(1)));
            assertEquals(1, s.count("/api/chat"));
        }
    }

    @Test
    void everyCallIsRecordedWithWhoMadeIt(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider p = local(s);
            configure(p);
            try (ACLContext ignored = ACL.as2(new UsernamePasswordAuthenticationToken(
                    "alice", "", Set.of(SecurityRealm.AUTHENTICATED_AUTHORITY2)))) {
                p.chat(ChatRequest.builder("why")
                        .purpose("explain-error")
                        .runId("folder/job#12")
                        .build());
            }
            p.chat(ChatRequest.builder("why").userId("bob").build());

            List<AiUsageRecord> seen =
                    j.jenkins.getExtensionList(AiUsageListener.class).get(Recorder.class).records;
            assertEquals(2, seen.size());
            AiUsageRecord r = seen.get(0);
            assertEquals("local", r.provider());
            assertEquals("qwen2.5:1.5b", r.model());
            assertEquals(AiUsageRecord.Outcome.OK, r.outcome());
            assertEquals(12, r.inputTokens());
            assertEquals(2, r.outputTokens());
            assertEquals("explain-error", r.purpose());
            assertEquals("alice", r.userId());
            assertEquals("folder/job#12", r.runId());
            assertEquals("bob", seen.get(1).userId());
            assertNull(seen.get(1).purpose());
            assertEquals(seen, AiUsage.get().records());
        }
    }

    @Test
    void failedCallsAreRecordedAsErrors(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 500, "{\"error\":\"boom\"}")) {
            OllamaProvider p = local(s);
            assertThrows(
                    AiProviderException.class,
                    () -> p.chat(ChatRequest.builder("hi").build()));
            assertEquals(
                    AiUsageRecord.Outcome.ERROR, AiUsage.get().records().get(0).outcome());
            // The slot is free again.
            assertEquals(0, AiLimits.get().existingGate("local").active());
        }
    }

    @Test
    void usageSectionForAdministratorsAndReadOnlyUsers(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        Jenkins.SYSTEM_READ.setEnabled(true);
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 200, OLLAMA_CHAT)
                .respond(
                        "/v1/messages",
                        reply(
                                200,
                                ANTHROPIC_CHAT,
                                "anthropic-ratelimit-requests-limit",
                                "50",
                                "anthropic-ratelimit-requests-remaining",
                                "49",
                                "anthropic-ratelimit-tokens-limit",
                                "40000",
                                "anthropic-ratelimit-tokens-remaining",
                                "39987"))) {
            OllamaProvider local = local(s);
            local.setRequestsPerHour(5);
            AnthropicProvider claude = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
            claude.setBaseUrl(s.url());
            configure(local, claude);
            local.chat(ChatRequest.builder("a")
                    .purpose("explain-error")
                    .runId("job#1")
                    .build());
            claude.chat(ChatRequest.builder("b").purpose("mcp-server").build());

            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                    .grant(Jenkins.ADMINISTER)
                    .everywhere()
                    .to("admin")
                    .grant(Jenkins.READ, Jenkins.SYSTEM_READ)
                    .everywhere()
                    .to("reader"));

            for (String user : List.of("admin", "reader")) {
                JenkinsRule.WebClient wc = j.createWebClient().login(user);
                // Core's form script fails for read-only users on the System page too: it looks for a Save button.
                wc.getOptions().setThrowExceptionOnScriptError(user.equals("admin"));
                String page = wc.goTo(AiUsageDialogTest.DIALOG).getWebResponse().getContentAsString();
                assertThat(user, page, containsString("Latest requests"));
                assertThat(user, page, containsString("explain-error"));
                assertThat(user, page, containsString("mcp-server"));
                assertThat(user, page, containsString("job#1"));
                assertThat(user, page, containsString("1 of 5 requests"));
                assertThat(user, page, containsString("Server: 49 of 50 requests left · 39,987 of 40,000 tokens left"));
                assertThat(user, page, containsString("13 tokens"));
                assertThat(user, page, containsString("1 request<br"));
                assertThat(user, page, containsString("Answered"));
                assertThat(user, page, not(containsString("sk-ant-test")));
            }
        } finally {
            Jenkins.SYSTEM_READ.setEnabled(false);
        }
    }

    @TestExtension("everyCallIsRecordedWithWhoMadeIt")
    public static class Recorder extends AiUsageListener {
        final List<AiUsageRecord> records = new CopyOnWriteArrayList<>();

        @Override
        public void onUsage(AiUsageRecord record) {
            records.add(record);
        }
    }
}
