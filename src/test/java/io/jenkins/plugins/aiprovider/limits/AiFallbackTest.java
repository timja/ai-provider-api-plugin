package io.jenkins.plugins.aiprovider.limits;

import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.ANTHROPIC_CHAT;
import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OLLAMA_CHAT;
import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OVERLOADED;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiHttpRetryTest;
import io.jenkins.plugins.aiprovider.AiLimitException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiProviderUnavailableException;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
public class AiFallbackTest {

    private static final String HOSTED = "/v1/messages";

    @BeforeEach
    void noRealSleeps() {
        AiHttp.retry = new AiHttp.RetryPolicy(
                3, Duration.ofSeconds(60), Duration.ofSeconds(1), d -> {}, Clock.systemUTC(), () -> 0.0);
    }

    @AfterEach
    void restore() {
        AiHttp.retry = AiHttp.RetryPolicy.DEFAULT;
    }

    private static OllamaProvider local(FakeModelServer s) {
        return new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
    }

    private static AnthropicProvider claude(FakeModelServer s) {
        AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
        p.setBaseUrl(s.url());
        return p;
    }

    /** A hosted provider served by the fake server: Anthropic counts as hosted wherever its API URL points. */
    private static AnthropicProvider hosted(String name, FakeModelServer s) {
        AnthropicProvider p = new AnthropicProvider(name, "claude-opus-5-6", "anthropic-key");
        p.setBaseUrl(s.url());
        return p;
    }

    /** The providers, ordered with {@code def} first, then {@code fallbacks}, then the others. */
    public static void chain(String def, List<String> fallbacks, AiProvider... providers) {
        List<String> first = new ArrayList<>();
        if (def != null) {
            first.add(def);
        }
        first.addAll(fallbacks);
        AiProviderConfiguration.get().setProviders(AiProviderConfiguration.ordered(List.of(providers), first));
    }

    private static ChatRequest request() {
        return ChatRequest.builder("why did it fail").purpose("explain-error").build();
    }

    @Test
    void aProviderThatIsOffIsSkippedAndTheNextOneAnswers(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer s = new FakeModelServer()
                .respond("/v1/messages", 200, ANTHROPIC_CHAT)
                .respond("/api/chat", 200, OLLAMA_CHAT)) {
            AnthropicProvider claude = claude(s);
            claude.setEnabled(false);
            chain("claude", List.of("local"), claude, local(s));

            ChatResponse r = AiProviders.chat(null, request());
            assertEquals("OK", r.text());
            assertEquals("local", r.provider());
            assertEquals("Ollama · qwen2.5:1.5b", r.label());
            assertFalse(r.fellBack());
            assertEquals("Ollama · qwen2.5:1.5b", r.answeredBy());
            assertEquals(0, s.count("/v1/messages"));

            AiLimitException e = assertThrows(AiLimitException.class, () -> claude.chat(request()));
            assertEquals(AiLimitException.Reason.DISABLED, e.getReason());
            assertEquals("The provider ‘claude’ is turned off on the AI page.", e.getMessage());
            assertEquals(0, s.count("/v1/messages"));

            List<AiUsageRecord> records = AiUsage.get().records();
            assertEquals(AiUsageRecord.Outcome.OK, records.get(0).outcome());
            assertEquals("local", records.get(0).provider());
            assertEquals("explain-error", records.get(0).purpose());
            assertEquals(AiUsageRecord.Outcome.OFF, records.get(1).outcome());
            assertEquals("claude", records.get(1).provider());

            // A plugin that picked the provider that is off is told so
            AiLimitException off = assertThrows(AiLimitException.class, () -> AiProviders.chat("claude", request()));
            assertEquals(AiLimitException.Reason.DISABLED, off.getReason());
        }
    }

    @Test
    void theFirstProviderAnsweringSaysSoWithoutAFallback(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            chain(null, List.of(), local(s));
            ChatResponse r = AiProviders.chat(null, request());
            assertEquals("local", r.provider());
            assertFalse(r.fellBack());
            assertEquals("Ollama · qwen2.5:1.5b", r.answeredBy());
            assertEquals("local", local(s).chat(request()).provider());
        }
    }

    @Test
    void fallsBackWhenRateLimitedUnavailableOrOverQuota(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer limited = new FakeModelServer().respond(HOSTED, 429, "{}");
                FakeModelServer broken = new FakeModelServer().respond(HOSTED, 500, "{\"error\":\"boom\"}");
                FakeModelServer quota = new FakeModelServer().respond(HOSTED, 200, ANTHROPIC_CHAT);
                FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            AnthropicProvider q = hosted("quota", quota);
            q.setRequestsPerHour(1);
            chain(
                    "limited",
                    List.of("broken", "quota", "local"),
                    hosted("limited", limited),
                    hosted("broken", broken),
                    q,
                    local(s));
            q.chat(request()); // uses its quota

            ChatResponse r = AiProviders.chat(null, request());
            assertEquals("local", r.provider());
            assertEquals(
                    List.of("limited", "broken", "quota"),
                    r.fallbacks().stream().map(ChatResponse.Fallback::provider).toList());
            assertThat(r.fallbacks().get(0).reason(), containsString("Anthropic is rate limiting requests"));
            assertThat(r.fallbacks().get(1).reason(), containsString("boom"));
            assertEquals("hourly quota reached", r.fallbacks().get(2).reason());
            assertEquals(3, limited.count(HOSTED), "retried before falling back");
            assertEquals(1, quota.count(HOSTED));
            assertEquals(
                    List.of(
                            AiUsageRecord.Outcome.OK,
                            AiUsageRecord.Outcome.RATE_LIMITED,
                            AiUsageRecord.Outcome.ERROR,
                            AiUsageRecord.Outcome.QUOTA,
                            AiUsageRecord.Outcome.OK),
                    AiUsage.get().records().stream().map(AiUsageRecord::outcome).toList());
        }
    }

    @Test
    void fallsBackWhenEverySlotIsBusy(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (FakeModelServer slow = new FakeModelServer()
                        .respond(HOSTED, 200, ANTHROPIC_CHAT)
                        .hold(HOSTED, release);
                FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            AnthropicProvider busy = hosted("busy", slow);
            busy.setMaxConcurrentRequests(1);
            chain("busy", List.of("local"), busy, local(s));
            AiLimits.get().maxQueueWait = Duration.ofMillis(200);
            Future<ChatResponse> first = pool.submit(() -> busy.chat(request()));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (slow.count(HOSTED) == 0) {
                assertTrue(System.nanoTime() < deadline);
                Thread.sleep(20);
            }

            ChatResponse r = AiProviders.chat(null, request());
            assertEquals("local", r.provider());
            assertEquals("Ollama · qwen2.5:1.5b (busy: busy)", r.answeredBy());

            release.countDown();
            assertEquals("busy", first.get(20, TimeUnit.SECONDS).provider());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aRejectedRequestDoesNotFallBack(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        for (int status : new int[] {400, 401}) {
            try (FakeModelServer bad =
                            new FakeModelServer().respond(HOSTED, status, "{\"error\":{\"message\":\"no good\"}}");
                    FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
                chain("bad", List.of("local"), hosted("bad", bad), local(s));
                AiProviderException e =
                        assertThrows(AiProviderException.class, () -> AiProviders.chat(null, request()));
                assertFalse(e instanceof AiLimitException || e instanceof AiProviderUnavailableException);
                assertEquals(status, e.getStatus());
                assertEquals(0, s.count("/api/chat"), "HTTP " + status);
            }
        }
    }

    @Test
    void whenNoProviderCanAnswerTheErrorNamesEachReason(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer s =
                new FakeModelServer().respond("/v1/messages", 529, OVERLOADED).respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider local = local(s);
            local.setEnabled(false);
            chain("claude", List.of("again", "local"), claude(s), hosted("again", s), local);

            AiLimitException e = assertThrows(AiLimitException.class, () -> AiProviders.chat(null, request()));
            assertEquals(
                    "No AI provider could answer. claude: Anthropic is overloaded; try again in 2 s."
                            + " Anthropic said: Overloaded; again: Anthropic is overloaded; try again in 2 s."
                            + " Anthropic said: Overloaded",
                    e.getMessage());
            assertEquals(AiLimitException.Reason.RATE_LIMITED, e.getReason());
            assertEquals(Duration.ofSeconds(2), e.getRetryAfter());
            assertThat(e.getSuppressed(), arrayWithSize(2));
            assertThat(e.getSuppressed()[1], instanceOf(AiLimitException.class));
            assertEquals(0, s.count("/api/chat"));
        }
        try (FakeModelServer broken = new FakeModelServer().respond(HOSTED, 502, "{\"error\":\"down\"}");
                FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider local = local(s);
            local.setEnabled(false);
            chain("broken", List.of("again", "local"), hosted("broken", broken), hosted("again", broken), local);
            AiProviderUnavailableException e =
                    assertThrows(AiProviderUnavailableException.class, () -> AiProviders.chat(null, request()));
            assertThat(e.getMessage(), startsWith("No AI provider could answer. broken: "));
            assertThat(e.getMessage(), containsString("; again: "));
        }
    }

    @Test
    void theOrderOfTheProvidersIsTheChainAndAChosenProviderFallsBackOnlyWhenTurnedOn(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer down = new FakeModelServer().respond(HOSTED, 500, "{}");
                FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            AnthropicProvider off = hosted("off", down);
            off.setEnabled(false);
            AiProviderConfiguration c = AiProviderConfiguration.get();
            c.setProviders(List.of(off, hosted("first", down), hosted("second", down), local(s)));

            ChatResponse r = AiProviders.chat(null, request());
            assertEquals("local", r.provider());
            assertEquals(
                    List.of("first", "second"),
                    r.fallbacks().stream().map(ChatResponse.Fallback::provider).toList());
            assertEquals("Tried in order: first → second → local", "Tried in order: " + c.getEffectiveChain());
            assertEquals("first", AiProviders.require(null).getName());

            // Off by default: a provider a plugin picked is tried alone
            assertThrows(AiProviderUnavailableException.class, () -> AiProviders.chat("second", request()));
            assertEquals(1, s.count("/api/chat"));

            c.setFallbackForChosenProviders(true);
            r = AiProviders.chat("second", request());
            assertEquals("local", r.provider());
            assertEquals(
                    List.of("second", "first"),
                    r.fallbacks().stream().map(ChatResponse.Fallback::provider).toList(),
                    "the chosen provider first, then the others in order, each once");
            assertEquals("local", AiProviders.chat("local", request()).provider());

            AiProviderException e =
                    assertThrows(AiProviderException.class, () -> AiProviders.chat("missing", request()));
            assertThat(e.getMessage(), containsString("There is no AI provider named ‘missing’"));
        }
    }

    @Test
    void fallingBackFromLocalToHostedIsLoggedOnce(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer down = new FakeModelServer().respond("/api/chat", 500, "{}");
                FakeModelServer up = new FakeModelServer().respond(HOSTED, 200, ANTHROPIC_CHAT);
                LogRecorder logs =
                        new LogRecorder().record(AiProviders.class, Level.INFO).capture(10)) {
            OllamaProvider onPrem = new OllamaProvider("on-prem", down.url(), "qwen2.5:1.5b");
            chain("on-prem", List.of("cloud"), onPrem, hosted("cloud", up));
            assertEquals("cloud", AiProviders.chat(null, request()).provider());
            assertEquals("cloud", AiProviders.chat(null, request()).provider());
            List<String> messages = logs.getMessages();
            assertThat(messages, hasSize(1));
            assertThat(messages.get(0), containsString("‘on-prem’ on your own infrastructure could not answer"));
            assertThat(messages.get(0), containsString("hosted provider ‘cloud’"));
        }
    }

    @Test
    void theOrderWarnsAboutLocalBeforeHosted(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer s = new FakeModelServer()) {
            AnthropicProvider gpt = hosted("gpt", s);
            gpt.setEnabled(false);
            AiProviderConfiguration c = AiProviderConfiguration.get();
            c.setProviders(List.of(local(s), hosted("claude", s), gpt));

            List<String> warnings = c.getOrderWarnings();
            assertThat(warnings, hasSize(1));
            assertThat(
                    warnings.get(0), containsString("‘local’ runs on your own infrastructure but ‘claude’ is hosted"));
            assertEquals(List.of(), AiProviderConfiguration.localToHosted(List.of(hosted("claude", s), local(s))));

            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.goTo("manage/ai");
                assertThat(page.asNormalizedText(), containsString("Tried in order: local → claude"));
                assertThat(page.asNormalizedText(), containsString("is hosted: when ‘local’ can’t answer"));

                // The order and the warning follow the form before it is saved
                List<HtmlInput> enabled = page.getByXPath("//input[@name='_.enabled']");
                assertTrue(((HtmlCheckBoxInput) enabled.get(0)).isChecked());
                assertFalse(((HtmlCheckBoxInput) enabled.get(2)).isChecked(), "a provider that is off shows off");
                // Providers being added, from the hetero-list's templates, start on
                for (HtmlInput added : enabled.subList(3, enabled.size())) {
                    assertTrue(((HtmlCheckBoxInput) added).isChecked());
                }
                ((HtmlCheckBoxInput) enabled.get(0)).setChecked(false);
                assertThat(page.asNormalizedText(), containsString("Tried in order: claude"));
                assertThat(page.asNormalizedText(), not(containsString("runs on your own infrastructure but")));
                ((HtmlCheckBoxInput) enabled.get(2)).setChecked(true);
                assertThat(page.asNormalizedText(), containsString("Tried in order: claude → gpt"));
            }
        }
    }

    @Test
    void dropDownsListProvidersThatAreOff(JenkinsRule j) throws Exception {
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer s = new FakeModelServer()) {
            OllamaProvider local = local(s);
            local.setEnabled(false);
            chain("local", List.of(), local, hosted("cloud", s));
            var items = AiProviders.fillItems(null);
            assertEquals("Default (cloud)", items.get(0).name);
            assertEquals("local (Ollama · qwen2.5:1.5b) (off)", items.get(1).name);
            assertEquals("local", items.get(1).value);
            assertEquals("cloud", items.get(2).value);
            assertThat(items.get(2).name, startsWith("cloud ("));
            assertFalse(items.get(2).name.endsWith("(off)"));
            local.setEnabled(true);
            assertEquals("Default (local)", AiProviders.fillItems(null).get(0).name);
        }
    }
}
