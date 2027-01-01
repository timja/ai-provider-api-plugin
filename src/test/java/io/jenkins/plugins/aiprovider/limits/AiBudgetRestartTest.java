package io.jenkins.plugins.aiprovider.limits;

import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OLLAMA_CHAT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.jenkins.plugins.aiprovider.AiBudgetExceededException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.MutableClock;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class AiBudgetRestartTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void dailyAndMonthlyCountsSurviveARestartAndStartAgainLater() throws Throwable {
        // A time close to now, so that loading after the restart does not drop the month as too old.
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        ZoneId zone = ZoneId.systemDefault();
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            sessions.then(j -> {
                useClock(new MutableClock(now, zone));
                OllamaProvider p = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
                p.setTokensPerMonth(20L);
                AiProviderConfiguration.get().setProviders(List.of(p));
                p.chat(ChatRequest.builder("hi").build());
            });
            sessions.then(j -> {
                MutableClock clock = new MutableClock(now, zone);
                useClock(clock);
                assertArrayEquals(new long[] {1, 14}, AiUsage.get().thisMonth("local"));
                assertArrayEquals(new long[] {1, 14}, AiUsage.get().today("local"));
                AiProvider p = AiProviders.require("local");
                p.chat(ChatRequest.builder("hi").build());
                assertThrows(
                        AiBudgetExceededException.class,
                        () -> p.chat(ChatRequest.builder("hi").build()));
                assertEquals(2, s.count("/api/chat"));

                clock.advance(Duration.ofDays(32));
                assertArrayEquals(new long[] {0, 0}, AiUsage.get().thisMonth("local"));
                assertArrayEquals(new long[] {0, 0}, AiUsage.get().today("local"));
                p.chat(ChatRequest.builder("hi").build());
                assertEquals(3, s.count("/api/chat"));
            });
        }
    }

    private static void useClock(MutableClock clock) {
        AiUsage.get().clock = clock;
        AiLimits.get().clock = clock;
    }
}
