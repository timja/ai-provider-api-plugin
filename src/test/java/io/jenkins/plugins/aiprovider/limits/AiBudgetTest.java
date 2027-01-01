package io.jenkins.plugins.aiprovider.limits;

import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.ANTHROPIC_CHAT;
import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OLLAMA_CHAT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.util.FormValidation;
import io.jenkins.plugins.aiprovider.AiBudgetExceededException;
import io.jenkins.plugins.aiprovider.AiHttpRetryTest;
import io.jenkins.plugins.aiprovider.AiLimitException;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.MutableClock;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicy;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AiBudgetTest {

    /** 11 pm on New Year's Eve in Auckland, while it is still the morning of 31 December in UTC. */
    private MutableClock clock;

    private static final LocalDate NEW_YEAR = LocalDate.of(2027, 1, 1);

    /** Sets the clocks; Jenkins starts when a test asks for its {@link JenkinsRule}, so tests call this first. */
    private void useClock() {
        clock = new MutableClock(Instant.parse("2026-12-31T10:00:00Z"), ZoneId.of("Pacific/Auckland"));
        AiUsage.get().clock = clock;
        AiLimits.get().clock = clock;
    }

    private static OllamaProvider local(FakeModelServer s) {
        return new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
    }

    private static ChatRequest request() {
        return ChatRequest.builder("hi").build();
    }

    @Test
    void aTokenBudgetRefusesUntilTheMonthEndsInTheControllersTimeZone(JenkinsRule j) throws Exception {
        useClock();
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider p = local(s);
            p.setTokensPerMonth(10L);
            AiProviderConfiguration.get().setProviders(List.of(p));
            p.chat(request());
            assertArrayEquals(new long[] {1, 14}, AiUsage.get().thisMonth("local"));

            AiBudgetExceededException e = assertThrows(AiBudgetExceededException.class, () -> p.chat(request()));
            assertEquals(AiLimitException.Reason.QUOTA, e.getReason());
            assertEquals(Duration.ofHours(1), e.getRetryAfter());
            assertEquals(NEW_YEAR, e.getResetsOn());
            assertEquals(
                    "The provider ‘local’ has used its monthly budget of 10 tokens. It can be used again on "
                            + AiUsage.date(NEW_YEAR) + ".",
                    e.getMessage());
            assertEquals(1, s.count("/api/chat"));
            assertEquals(
                    AiUsageRecord.Outcome.BUDGET, AiUsage.get().records().get(1).outcome());
            assertArrayEquals(new long[] {1, 14}, AiUsage.get().thisMonth("local"), "a refused request is not counted");

            clock.advance(Duration.ofHours(1));
            assertEquals("OK", p.chat(request()).text());
            assertArrayEquals(new long[] {1, 14}, AiUsage.get().thisMonth("local"));
        }
    }

    @Test
    void requestAndSpendingBudgets(JenkinsRule j) throws Exception {
        useClock();
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider p = local(s);
            p.setRequestsPerMonth(2L);
            AiProviderConfiguration.get().setProviders(List.of(p));
            p.chat(request());
            p.chat(request());
            AiBudgetExceededException e = assertThrows(AiBudgetExceededException.class, () -> p.chat(request()));
            assertThat(e.getMessage(), containsString("monthly budget of 2 requests"));

            OllamaProvider priced = new OllamaProvider("priced", s.url(), "qwen2.5:1.5b");
            // 12 input tokens at 1 each, 2 output tokens at 0.5 each
            priced.setInputPricePerMillion(1_000_000.0);
            priced.setOutputPricePerMillion(500_000.0);
            priced.setCostPerMonth(10.0);
            AiProviderConfiguration.get().setProviders(List.of(p, priced));
            priced.chat(request());
            e = assertThrows(AiBudgetExceededException.class, () -> priced.chat(request()));
            assertEquals(
                    "The provider ‘priced’ has reached its monthly spending limit of 10.00. It can be used again on "
                            + AiUsage.date(NEW_YEAR) + ".",
                    e.getMessage());
            assertEquals(13.0, priced.estimateCost(12, 2));
        }
    }

    @Test
    void overBudgetFallsBackAndSaysWhy(JenkinsRule j) throws Exception {
        useClock();
        AiHttpRetryTest.addAnthropicKey(j);
        try (FakeModelServer s = new FakeModelServer()
                .respond("/v1/messages", 200, ANTHROPIC_CHAT)
                .respond("/api/chat", 200, OLLAMA_CHAT)) {
            AnthropicProvider claude = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
            claude.setBaseUrl(s.url());
            claude.setTokensPerMonth(10L);
            AiProviderConfiguration c = AiProviderConfiguration.get();
            c.setProviders(List.of(claude, local(s)));

            assertEquals("claude", AiProviders.chat(null, request()).provider());
            ChatResponse r = AiProviders.chat(null, request());
            assertEquals("local", r.provider());
            assertEquals(
                    List.of(new ChatResponse.Fallback(
                            "claude", "monthly budget reached until " + AiUsage.date(NEW_YEAR))),
                    r.fallbacks());
            assertEquals(1, s.count("/v1/messages"));

            clock.advance(Duration.ofHours(1));
            assertEquals("claude", AiProviders.chat(null, request()).provider());
        }
    }

    @Test
    void usageSectionShowsBudgetsAndStateToAdministratorsAndReadOnlyUsers(JenkinsRule j) throws Exception {
        useClock();
        Jenkins.SYSTEM_READ.setEnabled(true);
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider p = local(s);
            p.setTokensPerMonth(10L);
            p.setRequestsPerMonth(5_000_000L);
            p.setInputPricePerMillion(1_000_000.0);
            p.setCostPerMonth(100.0);
            OllamaProvider off = new OllamaProvider("spare", s.url(), "qwen2.5:1.5b");
            off.setEnabled(false);
            OllamaProvider priced = new OllamaProvider("priced", s.url(), "qwen2.5:1.5b");
            priced.setOutputPricePerMillion(2.5);
            AiProviderConfiguration.get().setProviders(List.of(p, off, priced));
            p.chat(request());
            assertThrows(AiBudgetExceededException.class, () -> p.chat(request()));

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
                wc.getOptions().setThrowExceptionOnScriptError(user.equals("admin"));
                String page = wc.goTo(AiUsageDialogTest.DIALOG).getWebResponse().getContentAsString();
                assertThat(
                        user,
                        page,
                        containsString("1 of 5M requests this month · 14 of 10 tokens this month"
                                + " · about 12.00 of 100.00 spent"));
                assertThat(user, page, containsString("Monthly budget reached until " + AiUsage.date(NEW_YEAR)));
                assertThat(user, page, containsString("about 0.00 spent"));
                assertThat(user, page, containsString(">Off</span>"));
                assertThat(user, page, containsString("Monthly budget reached</td>"));
            }
        } finally {
            Jenkins.SYSTEM_READ.setEnabled(false);
        }
    }

    @Test
    void aDailyBudgetRefusesUntilMidnightAndStartsAgainTheNextDay(JenkinsRule j) throws Exception {
        useClock();
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider p = local(s);
            p.setRequestsPerDay(1L);
            OllamaProvider spare = new OllamaProvider("spare", s.url(), "qwen2.5:1.5b");
            AiProviderConfiguration c = AiProviderConfiguration.get();
            c.setProviders(List.of(p, spare));
            p.chat(request());

            AiBudgetExceededException e = assertThrows(AiBudgetExceededException.class, () -> p.chat(request()));
            assertTrue(e.isDaily());
            assertThat(e.getMessage(), containsString("daily budget of 1 requests"));
            // 23:00 in Auckland: midnight is an hour away, and it is the first day of the next month too.
            assertEquals(NEW_YEAR, e.getResetsOn());
            assertEquals(Duration.ofHours(1), e.getRetryAfter());
            ChatResponse r = AiProviders.chat(null, request());
            assertEquals("spare", r.provider());
            assertEquals(
                    List.of(new ChatResponse.Fallback("local", "daily budget reached until midnight")), r.fallbacks());
            String page = j.createWebClient()
                    .goTo(AiUsageDialogTest.DIALOG)
                    .getWebResponse()
                    .getContentAsString();
            assertThat(page, containsString("1 of 1 requests today"));
            assertThat(page, containsString("Daily budget reached until midnight"));
            assertEquals(2, s.count("/api/chat"));

            clock.advance(Duration.ofHours(1));
            assertArrayEquals(new long[] {0, 0}, AiUsage.get().today("local"));
            assertEquals("local", p.chat(request()).provider());
        }
    }

    @Test
    void testConnectionIsNotRefusedByBudgetsAndDoesNotCount(JenkinsRule j) throws Exception {
        useClock();
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/tags", 200, "{\"models\":[{\"name\":\"qwen2.5:1.5b\"}]}")
                .respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider p = local(s);
            p.setRequestsPerMonth(1L);
            p.setTokensPerDay(1L);
            p.setRequestsPerHour(1);
            AiProviderConfiguration.get().setProviders(List.of(p));
            p.chat(request());
            assertThrows(AiBudgetExceededException.class, () -> p.chat(request()));
            long[] month = AiUsage.get().thisMonth("local");
            long[] today = AiUsage.get().today("local");
            int hour = AiLimits.get().requestsInWindow("local");

            OllamaProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(OllamaProvider.DescriptorImpl.class);
            FormValidation tested = d.testConnection(p);
            assertEquals(FormValidation.Kind.OK, tested.kind, tested::getMessage);
            FormValidation form = d.doTestConnection(null, "local", s.url(), "qwen2.5:1.5b", null, null, null, null);
            assertEquals(FormValidation.Kind.OK, form.kind, form::getMessage);
            assertEquals(3, s.count("/api/chat"));

            assertArrayEquals(month, AiUsage.get().thisMonth("local"));
            assertArrayEquals(today, AiUsage.get().today("local"));
            assertEquals(hour, AiLimits.get().requestsInWindow("local"));
            assertTrue(AiUsage.get()
                    .records()
                    .get(AiUsage.get().records().size() - 1)
                    .test());
            assertThat(AiUsage.get().getRecent().get(0).outcome(), containsString("Answered · test, not counted"));
            assertThrows(AiBudgetExceededException.class, () -> p.chat(request()));

            // A provider that is turned off can still be tested, within the data sharing settings
            p.setEnabled(false);
            assertEquals(
                    AiLimitException.Reason.DISABLED,
                    assertThrows(AiLimitException.class, () -> p.chat(request()))
                            .getReason());
            FormValidation off = d.testConnection(p);
            assertEquals(FormValidation.Kind.OK, off.kind, off::getMessage);
            assertEquals(4, s.count("/api/chat"));
            assertArrayEquals(month, AiUsage.get().thisMonth("local"));
            AiDataPolicy.get().setAllowedEndpoints(List.of("https://elsewhere.example"));
            FormValidation refused = d.testConnection(p);
            assertEquals(FormValidation.Kind.ERROR, refused.kind);
            assertThat(refused.getMessage(), containsString("not an allowed endpoint"));
            assertEquals(4, s.count("/api/chat"));
        }
    }

    @Test
    void budgetsAreBlankByDefaultAndIgnoreNonPositiveValues(JenkinsRule j) {
        useClock();
        OllamaProvider p = new OllamaProvider("local", null, "m");
        assertEquals(null, p.getTokensPerMonth());
        p.setTokensPerMonth(0L);
        p.setRequestsPerMonth(-1L);
        p.setInputPricePerMillion(-2.0);
        p.setCostPerMonth(0.0);
        assertEquals(null, p.getTokensPerMonth());
        assertEquals(null, p.getRequestsPerMonth());
        assertEquals(null, p.getInputPricePerMillion());
        assertEquals(null, p.getCostPerMonth());
        p.setOutputPricePerMillion(0.0);
        assertEquals(0.0, p.getOutputPricePerMillion());
    }
}
