package io.jenkins.plugins.aiprovider.policy;

import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.ANTHROPIC_CHAT;
import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OLLAMA_CHAT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.util.FormValidation;
import io.jenkins.plugins.aiprovider.AiDataClass;
import io.jenkins.plugins.aiprovider.AiHttpRetryTest;
import io.jenkins.plugins.aiprovider.AiLimitException;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.config.AiProviderForm;
import io.jenkins.plugins.aiprovider.limits.AiUsage;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicFederation;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicFederationTest;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicWorkloadIdentityCredentials;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
public class AiDataPolicyTest {

    private static final String GITHUB_TOKEN = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8";

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule j) throws Exception {
        this.j = j;
        AiHttpRetryTest.addAnthropicKey(j);
        AnthropicFederation.EXCHANGES.clear();
    }

    private static OllamaProvider local(FakeModelServer s) {
        // localhost rather than 127.0.0.1, so that an allowed endpoint can tell it from the hosted provider
        return new OllamaProvider("local", s.url().replace("127.0.0.1", "localhost"), "qwen2.5:1.5b");
    }

    private static AnthropicProvider claude(FakeModelServer s) {
        AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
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

    private static AiUsageRecord lastRecord() {
        List<AiUsageRecord> all = AiUsage.get().records();
        return all.get(all.size() - 1);
    }

    @Test
    void anEndpointNotAllowedIsNeverConnectedTo() throws Exception {
        AnthropicWorkloadIdentityCredentials wif = AnthropicFederationTest.addCredentials(j);
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/tags", 200, "{\"models\":[{\"name\":\"qwen2.5:1.5b\"}]}")
                .respond("/api/chat", 200, OLLAMA_CHAT)
                .respond("/v1/oauth/token", 200, "{\"access_token\":\"sk-ant-oat01-test\",\"expires_in\":600}")
                .respond("/v1/messages", 200, ANTHROPIC_CHAT)) {
            OllamaProvider local = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            AnthropicProvider federated = new AnthropicProvider("federated", "claude-opus-5-6", "claude-wif");
            federated.setBaseUrl(s.url());
            wif.setApiUrl(s.url());
            chain("local", List.of(), local, federated);
            AiDataPolicy.get().setAllowedEndpoints(List.of("https://api.anthropic.com", "*.example.com"));

            AiPolicyException chat = assertThrows(
                    AiPolicyException.class,
                    () -> local.chat(ChatRequest.builder("hi").build()));
            assertThat(chat.getMessage(), containsString("sends to " + s.url() + ", which is not an allowed endpoint"));
            assertEquals(AiLimitException.Reason.NOT_ALLOWED, chat.getReason());
            assertEquals(AiUsageRecord.Outcome.BLOCKED, lastRecord().outcome());

            OllamaProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(OllamaProvider.DescriptorImpl.class);
            FormValidation test = d.doTestConnection(null, "local", s.url(), "qwen2.5:1.5b", null, null, null, null);
            assertEquals(FormValidation.Kind.ERROR, test.kind);
            assertThat(test.getMessage(), containsString("not an allowed endpoint"));
            assertThrows(AiPolicyException.class, () -> d.fetchModels(local));
            assertThrows(AiPolicyException.class, local::listModels);
            d.doFillModelItems(null, s.url(), null);
            assertEquals(FormValidation.Kind.OK, d.doCheckModel(null, "qwen2.5:1.5b", s.url(), null).kind);

            assertThrows(
                    AiPolicyException.class,
                    () -> federated.chat(ChatRequest.builder("hi").build()));
            AiPolicyException exchange = assertThrows(
                    AiPolicyException.class, () -> AnthropicFederation.of(wif).accessToken(Duration.ofSeconds(5)));
            assertThat(exchange.getMessage(), containsString(s.url() + " is not an allowed endpoint"));

            assertThat(s.requests, empty());
        }
    }

    @Test
    void anAllowedEndpointIsUsed() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider local = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            chain("local", List.of(), local);
            AiDataPolicy.get().setAllowedEndpoints(List.of("127.0.0.1"));
            assertEquals("OK", local.chat(ChatRequest.builder("hi").build()).text());
            AiDataPolicy.get().setAllowedEndpoints(List.of(s.url()));
            assertEquals("OK", local.chat(ChatRequest.builder("hi").build()).text());
            assertEquals(2, s.count("/api/chat"));
        }
    }

    @Test
    void aDefaultWhoseEndpointIsNotAllowedFallsBackToTheNextProvider() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 200, OLLAMA_CHAT)
                .respond("/v1/messages", 200, ANTHROPIC_CHAT)) {
            chain("claude", List.of("local"), claude(s), local(s));
            AiDataPolicy.get().setAllowedEndpoints(List.of("localhost"));

            ChatResponse r = AiProviders.chat(null, ChatRequest.builder("why").build());
            assertEquals("local", r.provider());
            assertThat(r.answeredBy(), containsString("(claude: its endpoint is not allowed)"));
            assertEquals(0, s.count("/v1/messages"));
        }
    }

    @Test
    void withHostedProvidersOffOnlyLocalOnesAreUsed() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 200, OLLAMA_CHAT)
                .respond("/v1/models", 200, "{\"data\":[{\"id\":\"claude-opus-5-6\"}]}")
                .respond("/v1/messages", 200, ANTHROPIC_CHAT)) {
            AnthropicProvider claude = claude(s);
            OllamaProvider local = local(s);
            chain("claude", List.of("local"), claude, local);
            AiDataPolicy.get().setHostedProvidersAllowed(false);

            AiPolicyException refused = assertThrows(
                    AiPolicyException.class,
                    () -> claude.chat(ChatRequest.builder("hi").build()));
            assertThat(refused.getMessage(), containsString("‘claude’ is hosted"));
            assertEquals(AiUsageRecord.Outcome.BLOCKED, lastRecord().outcome());

            ChatResponse r = AiProviders.chat(null, ChatRequest.builder("why").build());
            assertEquals("local", r.provider());
            assertThat(r.answeredBy(), containsString("(claude: hosted providers are not allowed)"));
            assertEquals("OK", local.chat(ChatRequest.builder("hi").build()).text());

            AnthropicProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(AnthropicProvider.DescriptorImpl.class);
            FormValidation test = d.doTestConnection(null, "claude", "claude-opus-5-6", "anthropic-key", s.url(), null);
            assertEquals(FormValidation.Kind.ERROR, test.kind);
            assertEquals(0, s.count("/v1/messages"));
            assertEquals(0, s.count("/v1/models"));
            assertEquals(2, s.count("/api/chat"));
        }
    }

    @Test
    void withHostedProvidersOffANameThatOnlyLooksLocalIsRefused() throws Exception {
        OllamaProvider proxy = new OllamaProvider("proxy", "http://no-such-ollama-host.internal:11434", "qwen2.5:1.5b");
        assertTrue(proxy.isLocal(), "judged from the name alone");
        chain("proxy", List.of(), proxy);
        AiDataPolicy.get().setHostedProvidersAllowed(false);
        AiPolicyException e = assertThrows(
                AiPolicyException.class,
                () -> proxy.chat(ChatRequest.builder("hi").build()));
        assertThat(e.getMessage(), containsString("is not on this machine or a private network"));
    }

    @Test
    void hostedProvidersGetOnlyTheKindsOfDataListed() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 200, OLLAMA_CHAT)
                .respond("/v1/messages", 200, ANTHROPIC_CHAT)) {
            chain("claude", List.of("local"), claude(s), local(s));
            AiDataPolicy.get().setHostedDataClasses(List.of(AiDataClass.SourceCode.ID));

            ChatResponse log = AiProviders.chat(
                    null,
                    ChatRequest.builder("log")
                            .dataClass(AiDataClass.BuildLog.get())
                            .build());
            assertEquals("local", log.provider());
            assertThat(log.answeredBy(), containsString("(claude: Build log data may not go to hosted providers)"));
            assertEquals(
                    "local",
                    AiProviders.chat(null, ChatRequest.builder("unlabelled").build())
                            .provider());
            assertEquals(0, s.count("/v1/messages"));

            ChatResponse code = AiProviders.chat(
                    null, ChatRequest.builder("code").dataClass("source-code").build());
            assertEquals("claude", code.provider());
        }
    }

    @Test
    void aDataClassFromAnotherPluginIsPickedAndUsed() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 200, OLLAMA_CHAT)
                .respond("/v1/messages", 200, ANTHROPIC_CHAT)) {
            chain("claude", List.of("local"), claude(s), local(s));
            AiDataPolicy policy = AiDataPolicy.get();
            AiProviderForm.Allowed option = policy.getDataClassOptions().stream()
                    .filter(o -> o.getValue().equals(TestReport.ID))
                    .findFirst()
                    .orElseThrow();
            assertEquals("Test report", option.getLabel());
            assertEquals("Names and stack traces of failed tests.", option.getNote());
            assertFalse(option.isChecked());

            policy.setHostedDataClasses(List.of(TestReport.ID));
            assertTrue(policy.getDataClassOptions().stream()
                    .filter(o -> o.getValue().equals(TestReport.ID))
                    .findFirst()
                    .orElseThrow()
                    .isChecked());
            assertEquals(
                    "claude",
                    AiProviders.chat(
                                    null,
                                    ChatRequest.builder("tests")
                                            .dataClass(j.jenkins
                                                    .getExtensionList(AiDataClass.class)
                                                    .get(TestReport.class))
                                            .build())
                            .provider());
            ChatResponse log = AiProviders.chat(
                    null,
                    ChatRequest.builder("log")
                            .dataClass(AiDataClass.BuildLog.get())
                            .build());
            assertEquals("local", log.provider());
        }
    }

    @TestExtension("aDataClassFromAnotherPluginIsPickedAndUsed")
    public static class TestReport extends AiDataClass {
        static final String ID = "test-report";

        @NonNull
        @Override
        public String getId() {
            return ID;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Test report";
        }

        @NonNull
        @Override
        public String getDescription() {
            return "Names and stack traces of failed tests.";
        }
    }

    @Test
    void aDataClassNoPluginRegistersCountsAsOther() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 200, OLLAMA_CHAT)
                .respond("/v1/messages", 200, ANTHROPIC_CHAT)) {
            chain("claude", List.of("local"), claude(s), local(s));
            AiDataPolicy policy = AiDataPolicy.get();
            policy.setHostedDataClasses(List.of(AiDataClass.Other.ID, "gone-plugin-data"));
            assertEquals(
                    AiDataClass.Other.ID,
                    ChatRequest.builder("x").dataClass("made-up").build().effectiveDataClass());
            assertEquals(
                    "claude",
                    AiProviders.chat(
                                    null,
                                    ChatRequest.builder("x")
                                            .dataClass("made-up")
                                            .build())
                            .provider());

            AiProviderForm.Allowed unknown = policy.getDataClassOptions().stream()
                    .filter(o -> o.getValue().equals("gone-plugin-data"))
                    .findFirst()
                    .orElseThrow();
            assertTrue(unknown.isChecked());
            assertTrue(unknown.isMissing());
            assertThat(unknown.getNote(), containsString("No installed plugin registers the kind of data"));
            assertEquals(List.of(AiDataClass.Other.ID, "gone-plugin-data"), policy.getHostedDataClasses());
        }
    }

    @Test
    void secretsAreSentAsTheyAreByDefault() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider local = local(s);
            chain("local", List.of(), local);
            assertFalse(AiDataPolicy.get().isMaskSecrets());
            local.chat(ChatRequest.builder("token " + GITHUB_TOKEN).build());
            assertThat(s.last("/api/chat").body(), containsString("token " + GITHUB_TOKEN));
            assertEquals(0, lastRecord().masked());
        }
    }

    @Test
    void maskingReplacesTokensForLocalProvidersToo() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider local = local(s);
            chain("local", List.of(), local);
            AiDataPolicy.get().setMaskSecrets(true);

            local.chat(ChatRequest.builder("deploying with DB_PASSWORD=Tr0ub4dor3horse, pushed with " + GITHUB_TOKEN)
                    .system("Never repeat " + GITHUB_TOKEN + ".")
                    .build());

            String body = s.last("/api/chat").body();
            assertThat(body, not(containsString("Tr0ub4dor")));
            assertThat(body, not(containsString(GITHUB_TOKEN)));
            assertThat(body, containsString("deploying with DB_PASSWORD=[secret], pushed with [github-token]"));
            assertThat(body, containsString("Never repeat [github-token]."));
            assertEquals(3, lastRecord().masked());
            assertThat(AiUsage.get().getRecent().get(0).outcome(), containsString("Answered · 3 secrets masked"));
        }
    }

    @Test
    void maskingCoversTheListedTokenShapes() throws Exception {
        AiPromptFilter.Context context =
                new AiPromptFilter.Context(ChatRequest.builder("").build(), new OllamaProvider("x", null, "m"));
        String key = "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEAx3kZ9Q0b1TQ1aGVyZSBpcyBubyBrZXkgaGVyZQ\n"
                + "aGVyZSBpcyBubyBrZXkgaGVyZSBlaXRoZXI=\n-----END RSA PRIVATE KEY-----";
        String text = String.join(
                "\n",
                key,
                "aws AKIAIOSFODNN7EXAMPLE",
                "openai sk-proj-abc123DEF456ghi789JKL0",
                "jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
                "Authorization: Bearer abc.def123ghi",
                "DB_PASSWORD=hunter2hunter2 api_key: \"k3y-value\" token=null max_tokens: 4096 password=${PASSWORD}",
                "a well-known-dashed-word sk-this-is-not-a-key-at-all");
        String masked = new TokenPatternsFilter().filter(text, context);
        assertEquals(
                String.join(
                        "\n",
                        "[private-key]",
                        "aws [aws-access-key]",
                        "openai [api-key]",
                        "jwt [jwt]",
                        "Authorization: Bearer [secret]",
                        "DB_PASSWORD=[secret] api_key: \"[secret]\" token=null max_tokens: 4096 password=${PASSWORD}",
                        "a well-known-dashed-word sk-this-is-not-a-key-at-all"),
                masked);
        assertEquals(7, context.getMasked());
    }

    @Test
    void aFilterFromAnotherPluginRuns() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider local = local(s);
            chain("local", List.of(), local);
            local.chat(ChatRequest.builder("host build-07.corp.example failed").build());
            assertThat(s.last("/api/chat").body(), containsString("build-07.corp.example"));

            AiDataPolicy.get().setMaskSecrets(true);
            local.chat(ChatRequest.builder("host build-07.corp.example failed")
                    .purpose("explain-error")
                    .build());
            JSONObject sent = JSONObject.fromObject(s.last("/api/chat").body());
            assertEquals(
                    "host [host] failed",
                    sent.getJSONArray("messages").getJSONObject(0).getString("content"));
            assertEquals(1, lastRecord().masked());
        }
    }

    @TestExtension("aFilterFromAnotherPluginRuns")
    public static class HostNames extends AiPromptFilter {
        @NonNull
        @Override
        public String filter(@NonNull String text, @NonNull Context context) {
            if (!"explain-error".equals(context.getRequest().purpose()) || !text.contains(".corp.example")) {
                return text;
            }
            context.masked(1);
            return text.replaceAll("[a-z0-9-]+\\.corp\\.example", "[host]");
        }
    }

    @Test
    void aFilterThatFailsStopsTheRequest() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            OllamaProvider local = local(s);
            chain("local", List.of(), local);
            AiDataPolicy.get().setMaskSecrets(true);
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> local.chat(ChatRequest.builder("anything").build()));
            assertThat(e.getMessage(), containsString("masking secrets in it failed"));
            assertEquals(0, s.count("/api/chat"));
            assertEquals(AiUsageRecord.Outcome.ERROR, lastRecord().outcome());
        }
    }

    @TestExtension("aFilterThatFailsStopsTheRequest")
    public static class Broken extends AiPromptFilter {
        @NonNull
        @Override
        public String filter(@NonNull String text, @NonNull Context context) {
            throw new IllegalStateException("broken");
        }
    }
}
