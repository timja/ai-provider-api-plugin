package io.jenkins.plugins.aiprovider.provider.ollama;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.domains.Domain;
import hudson.util.FormValidation;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import java.util.List;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class OllamaProviderTest {

    private static final String TAGS = "{\"models\":[{\"name\":\"qwen2.5:1.5b\"},{\"name\":\"llama3.1:latest\"}]}";
    private static final String CHAT =
            "{\"model\":\"qwen2.5:1.5b\",\"message\":{\"role\":\"assistant\",\"content\":\"OK\"},\"prompt_eval_count\":12,\"eval_count\":2}";

    @Test
    void sendsContextWindowKeepAliveAndJsonFormat(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, CHAT)) {
            OllamaProvider p = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            ChatResponse r = p.chat(ChatRequest.builder("why did it fail?")
                    .system("You explain build failures.")
                    .maxOutputTokens(400)
                    .temperature(0.2)
                    .json(true)
                    .build());

            assertEquals("OK", r.text());
            assertEquals(12, r.inputTokens());
            assertEquals(2, r.outputTokens());
            JSONObject body = JSONObject.fromObject(s.last("/api/chat").body());
            assertEquals(8192, body.getJSONObject("options").getInt("num_ctx"));
            assertEquals(400, body.getJSONObject("options").getInt("num_predict"));
            assertEquals("30m", body.getString("keep_alive"));
            assertEquals("json", body.getString("format"));
            assertEquals(false, body.getBoolean("stream"));
            assertEquals(
                    "system", body.getJSONArray("messages").getJSONObject(0).getString("role"));
        }
    }

    @Test
    void configuredContextWindowAndKeepAlive(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, CHAT)) {
            OllamaProvider p = new OllamaProvider("local", s.url() + "/v1/", "qwen2.5:1.5b");
            p.setContextLength(32768);
            p.setKeepAlive("2h");
            p.chat(ChatRequest.builder("hi").build());
            JSONObject body = JSONObject.fromObject(s.last("/api/chat").body());
            assertEquals(32768, body.getJSONObject("options").getInt("num_ctx"));
            assertEquals("2h", body.getString("keep_alive"));
        }
    }

    @Test
    void urlWithV1OrApiSuffixReachesTheNativeApi(JenkinsRule j) {
        assertEquals("http://ollama:11434", new OllamaProvider("a", "http://ollama:11434/v1/", "m").root());
        assertEquals("http://ollama:11434", new OllamaProvider("a", "http://ollama:11434/api", "m").root());
        assertEquals("http://localhost:11434", new OllamaProvider("a", null, "m").root());
    }

    @Test
    void listsModels(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/tags", 200, TAGS)) {
            assertEquals(
                    List.of("qwen2.5:1.5b", "llama3.1:latest"), new OllamaProvider("local", s.url(), "x").listModels());
        }
    }

    @Test
    void modelNotPulledGivesThePullCommand(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 404, "{\"error\":\"model \\\"gemma3:1b\\\" not found, try pulling it first\"}")) {
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> new OllamaProvider("local", s.url(), "gemma3:1b")
                            .chat(ChatRequest.builder("hi").build()));
            assertThat(e.getMessage(), containsString("ollama pull gemma3:1b"));
        }
    }

    @Test
    void testConnectionChecksTheModelIsPulled(JenkinsRule j) throws Exception {
        try (FakeModelServer s =
                new FakeModelServer().respond("/api/tags", 200, TAGS).respond("/api/chat", 200, CHAT)) {
            OllamaProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(OllamaProvider.DescriptorImpl.class);

            FormValidation missing = d.doTestConnection(null, "local", s.url(), "gemma3:1b", null, null, null, null);
            assertThat(missing.kind, is(FormValidation.Kind.ERROR));
            assertThat(missing.getMessage(), containsString("ollama pull gemma3:1b"));

            assertThat(
                    d.doTestConnection(null, "local", s.url(), "llama3.1", null, null, null, null).kind,
                    is(FormValidation.Kind.OK));
            assertThat(
                    d.doTestConnection(null, "local", s.url(), "qwen2.5:1.5b", null, null, null, null).kind,
                    is(FormValidation.Kind.OK));
        }
    }

    @Test
    void localServerGetsLongerDefaultTimeout(JenkinsRule j) {
        assertEquals(
                300,
                new OllamaProvider("a", "http://192.168.1.20:11434", "m")
                        .getTimeout()
                        .toSeconds());
        assertEquals(
                120,
                new OllamaProvider("a", "https://ollama.example.com", "m")
                        .getTimeout()
                        .toSeconds());
        OllamaProvider p = new OllamaProvider("a", null, "m");
        p.setTimeoutSeconds(42);
        assertEquals(42, p.getTimeout().toSeconds());
    }

    @Test
    void apiKeyIsSentAsBearerToken(JenkinsRule j) throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(
                                CredentialsScope.GLOBAL, "ollama-key", "", Secret.fromString("ollama-secret")));
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 200, "{\"model\":\"m\",\"message\":{\"content\":\"OK\"}}")
                .respond("/api/tags", 200, "{\"models\":[{\"name\":\"m\"}]}")) {
            OllamaProvider p = new OllamaProvider("remote", s.url(), "m");
            p.setCredentialsId("ollama-key");
            assertEquals("OK", p.chat(ChatRequest.builder("hi").build()).text());
            assertEquals(
                    List.of("Bearer ollama-secret"),
                    s.last("/api/chat").headers().get("Authorization"));
            assertEquals(List.of("m"), p.listModels());
            assertEquals(
                    List.of("Bearer ollama-secret"),
                    s.last("/api/tags").headers().get("Authorization"));
        }
    }
}
