package io.jenkins.plugins.aiprovider.config;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.cloudbees.jenkins.plugins.awscredentials.AWSCredentialsImpl;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.AiBudgetExceededException;
import io.jenkins.plugins.aiprovider.AiHttpRetryTest;
import io.jenkins.plugins.aiprovider.AiLimitException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiProviderUnavailableException;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.limits.AiUsage;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicy;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicyTest;
import io.jenkins.plugins.aiprovider.provider.ToolCallingTest;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.bedrock.BedrockProvider;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** What plugins that move their own AI settings onto providers rely on. */
@WithJenkins
class MigrationApiTest {

    private static final String USER_KEY = "sk-user-" + "0123456789abcdef";

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule j) {
        this.j = j;
        ToolCallingTest.apiKey("admin-key", "sk-admin");
        System.setProperty("aws.accessKeyId", "AKIDFAKEFAKEFAKE");
        System.setProperty("aws.secretAccessKey", "not-a-real-secret");
    }

    @AfterEach
    void clearKeys() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
    }

    @Test
    void parallelMigrationsShareOneProvider() throws Exception {
        AiProviderConfiguration config = AiProviderConfiguration.get();
        config.setProviders(List.of());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AiProvider>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                // Written as different plugins would: with and without a trailing slash, and their own names.
                String url = i % 2 == 0 ? "http://localhost:11434" : "http://localhost:11434/";
                String name = i % 2 == 0 ? "bci-ollama" : "forgeai-ollama";
                Callable<AiProvider> migrate = () -> {
                    start.await();
                    return config.findOrAdd(new OllamaProvider(name, url, "qwen2.5:7b"));
                };
                results.add(pool.submit(migrate));
            }
            start.countDown();
            AiProvider first = results.get(0).get();
            for (Future<AiProvider> f : results) {
                assertSame(first, f.get());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, config.getProviders().size());

        String taken = config.getProviders().get(0).getName();
        AiProvider otherModel = config.findOrAdd(new OllamaProvider(taken, "http://localhost:11434", "llama3.1"));
        assertEquals(2, config.getProviders().size());
        assertEquals(taken + "-2", otherModel.getName());

        OpenAiCompatibleProvider keyed = new OpenAiCompatibleProvider("openai", "https://api.openai.com/v1", "gpt-5.1");
        keyed.setCredentialsId("admin-key");
        OpenAiCompatibleProvider otherKey =
                new OpenAiCompatibleProvider("openai", "https://api.openai.com/v1", "gpt-5.1");
        otherKey.setCredentialsId("team-key");
        AiProvider a = config.findOrAdd(keyed);
        AiProvider b = config.findOrAdd(otherKey);
        assertNotSame(a, b);
        assertEquals("openai-2", b.getName());
        OpenAiCompatibleProvider sameAsKeyed =
                new OpenAiCompatibleProvider("x", "https://API.openai.com/v1/", "gpt-5.1");
        sameAsKeyed.setCredentialsId("admin-key");
        assertSame(a, config.findOrAdd(sameAsKeyed));
        assertEquals(4, config.getProviders().size());

        AiProviderConfiguration reloaded = new AiProviderConfiguration();
        assertEquals(4, reloaded.getProviders().size(), "findOrAdd saves");
    }

    @Test
    void concurrencyIsTheProvidersEffectiveLimit() {
        OllamaProvider local = new OllamaProvider("local", "http://localhost:11434", "m");
        AnthropicProvider claude = new AnthropicProvider("claude", "claude-opus-5-6", "k");
        OllamaProvider big = new OllamaProvider("big", "http://gpu.internal:11434", "m");
        big.setMaxConcurrentRequests(6);
        AiProviderConfiguration.get().setProviders(List.of(local, claude, big));
        assertEquals(1, AiProviders.concurrency(null, null));
        assertEquals(1, AiProviders.concurrency("local", null));
        assertEquals(4, AiProviders.concurrency("claude", null));
        assertEquals(6, AiProviders.concurrency("big", null));
        assertEquals(1, AiProviders.concurrency("missing", null));
    }

    @Test
    void aUsersOwnKeyGoesOnlyToTheProviderAskedFor() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/chat/completions",
                        FakeModelServer.reply(
                                200, "{\"choices\":[{\"message\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}"),
                        FakeModelServer.reply(500, "{\"error\":{\"message\":\"down\"}}"))
                .respond("/api/chat", 200, AiHttpRetryTest.OLLAMA_CHAT)) {
            OpenAiCompatibleProvider openai = new OpenAiCompatibleProvider("openai", s.url(), "gpt-5.1");
            openai.setCredentialsId("admin-key");
            OllamaProvider local = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            AiDataPolicyTest.chain("openai", List.of("local"), openai, local);
            ChatRequest request = ChatRequest.builder("hi")
                    .apiKeyOverride(Secret.fromString(USER_KEY))
                    .build();
            assertThat(request.toString(), not(containsString(USER_KEY)));

            assertEquals("OK", AiProviders.chat(null, request).text());
            assertEquals(
                    List.of("Bearer " + USER_KEY),
                    s.last("/v1/chat/completions").headers().get("Authorization"));

            assertThrows(AiProviderUnavailableException.class, () -> AiProviders.chat(null, request));
            assertEquals(0, s.count("/api/chat"), "the key is not sent to a fallback");
            assertThat(AiUsage.get().records().toString(), not(containsString(USER_KEY)));

            AiProviders.chat(null, ChatRequest.builder("hi").build());
            assertEquals(
                    List.of("Bearer sk-admin"),
                    s.last("/v1/chat/completions").headers().get("Authorization"));
        }
    }

    @Test
    void aProviderWithoutApiKeysRefusesAUsersKey() {
        BedrockProvider bedrock = new BedrockProvider("bedrock", "m", "eu-west-1");
        AiProviderException e = assertThrows(
                AiProviderException.class,
                () -> bedrock.chat(ChatRequest.builder("hi")
                        .apiKeyOverride(Secret.fromString(USER_KEY))
                        .build()));
        assertThat(e.getMessage(), containsString("can’t use an API key of your own"));
    }

    @Test
    void bedrockSignsWithAnAwsCredential() throws Exception {
        String model = "anthropic.claude-sonnet-4-6-v1:0";
        String path = "/model/" + model + "/converse";
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new AWSCredentialsImpl(CredentialsScope.GLOBAL, "aws", "AKIDCREDENTIAL1", "cred-secret", ""));
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        path,
                        200,
                        "{\"output\":{\"message\":{\"role\":\"assistant\",\"content\":[{\"text\":\"OK\"}]}},"
                                + "\"stopReason\":\"end_turn\"}")) {
            BedrockProvider p = new BedrockProvider("bedrock", model, "eu-west-1");
            p.setUrl(s.url());
            p.chat(ChatRequest.builder("hi").build());
            assertThat(
                    s.last(path).headers().get("Authorization").get(0), containsString("Credential=AKIDFAKEFAKEFAKE/"));

            p.setCredentialsId("aws");
            assertEquals("OK", p.chat(ChatRequest.builder("hi").build()).text());
            assertThat(
                    s.last(path).headers().get("Authorization").get(0), containsString("Credential=AKIDCREDENTIAL1/"));

            p.setCredentialsId("missing");
            assertThrows(
                    AiProviderException.class,
                    () -> p.chat(ChatRequest.builder("hi").build()));
        }
        BedrockProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(BedrockProvider.DescriptorImpl.class);
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            ListBoxModel items = d.doFillCredentialsIdItems(null, null);
            assertEquals("", items.get(0).value);
            assertThat(items.get(0).name, containsString("controller’s AWS identity"));
            assertEquals("aws", items.get(1).value);
        }
    }

    private static final String USAGE = "{\"choices\":[{\"message\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":3}}";

    private static ChatRequest ownKey() {
        return ChatRequest.builder("hi")
                .apiKeyOverride(Secret.fromString(USER_KEY))
                .build();
    }

    @Test
    void ownKeyRequestsSkipTheTokenAndSpendingBudgetsButNotTheRequestCounts() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/v1/chat/completions", 200, USAGE)) {
            OpenAiCompatibleProvider p = new OpenAiCompatibleProvider("openai", s.url(), "gpt-5.1");
            p.setCredentialsId("admin-key");
            p.setTokensPerMonth(10L);
            p.setTokensPerDay(10L);
            p.setTokensPerHour(10);
            p.setInputPricePerMillion(1_000_000.0);
            p.setCostPerMonth(5.0);
            AiProviderConfiguration.get().setProviders(List.of(p));

            AiProviders.chat("openai", ChatRequest.builder("hi").build());
            assertThrows(
                    AiLimitException.class,
                    () -> AiProviders.chat("openai", ChatRequest.builder("hi").build()));

            assertEquals("OK", AiProviders.chat("openai", ownKey()).text());
            assertEquals("OK", AiProviders.chat("openai", ownKey()).text());
            AiUsage.Totals month = AiUsage.get().monthTotals("openai");
            assertEquals(13, month.tokens, "own-key tokens are not the provider's");
            assertEquals(2, month.ownKey);
            assertEquals(3, month.sent);
            AiUsageRecord last =
                    AiUsage.get().records().get(AiUsage.get().records().size() - 1);
            assertEquals(true, last.ownKey());
            assertThat(AiUsage.describe(last), containsString("own key"));
            assertThat(AiUsage.get().records().toString(), not(containsString(USER_KEY)));

            p.setRequestsPerHour(4);
            assertEquals("OK", AiProviders.chat("openai", ownKey()).text());
            AiLimitException hourly = assertThrows(AiLimitException.class, () -> AiProviders.chat("openai", ownKey()));
            assertEquals(AiLimitException.Reason.QUOTA, hourly.getReason());
            assertEquals(4, s.count("/v1/chat/completions"));
        }
    }

    @Test
    void ownKeyRequestsAreHeldToTheRequestBudgets() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/v1/chat/completions", 200, USAGE)) {
            OpenAiCompatibleProvider p = new OpenAiCompatibleProvider("openai", s.url(), "gpt-5.1");
            p.setRequestsPerDay(1L);
            AiProviderConfiguration.get().setProviders(List.of(p));
            AiProviders.chat("openai", ownKey());
            assertThrows(AiBudgetExceededException.class, () -> AiProviders.chat("openai", ownKey()));
            assertEquals(1, s.count("/v1/chat/completions"));
        }
    }

    @Test
    void detectsAnOllamaServerWhateverItsPort() throws Exception {
        try (FakeModelServer ollama = new FakeModelServer().respond("/api/version", 200, "{\"version\":\"0.13.5\"}");
                FakeModelServer oldOllama =
                        new FakeModelServer().respond("/api/tags", 200, "{\"models\":[{\"name\":\"qwen2.5:1.5b\"}]}");
                FakeModelServer openAi =
                        new FakeModelServer().respond("/v1/models", 200, "{\"data\":[{\"id\":\"qwen2.5\"}]}")) {
            assertEquals(OllamaProvider.Detected.OLLAMA, OllamaProvider.detect(ollama.url()));
            assertEquals(OllamaProvider.Detected.OLLAMA, OllamaProvider.detect(ollama.url() + "/v1/"));
            assertEquals(OllamaProvider.Detected.OLLAMA, OllamaProvider.detect(oldOllama.url()));
            assertEquals(OllamaProvider.Detected.OTHER, OllamaProvider.detect(openAi.url() + "/v1"));
            assertEquals(2, openAi.requests.size());

            AiDataPolicy.get().setAllowedEndpoints(List.of("api.example.com"));
            assertEquals(OllamaProvider.Detected.UNKNOWN, OllamaProvider.detect(ollama.url()));
            assertEquals(2, ollama.requests.size(), "nothing is sent where the data sharing settings do not allow");
            AiDataPolicy.get().setAllowedEndpoints(List.of());
        }
        int closed;
        try (java.net.ServerSocket free = new java.net.ServerSocket(0)) {
            closed = free.getLocalPort();
        }
        assertEquals(OllamaProvider.Detected.UNKNOWN, OllamaProvider.detect("http://127.0.0.1:" + closed));
    }
}
