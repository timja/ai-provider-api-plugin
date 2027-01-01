package io.jenkins.plugins.aiprovider.provider.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.domains.Domain;
import hudson.util.Secret;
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
class OpenAiCompatibleProviderTest {

    @Test
    void apiRoot(JenkinsRule j) {
        assertEquals("https://api.openai.com/v1", new OpenAiCompatibleProvider("a", null, "m").apiRoot());
        assertEquals(
                "http://localhost:1234/v1", new OpenAiCompatibleProvider("a", "http://localhost:1234/", "m").apiRoot());
        assertEquals(
                "http://localhost:11434/v1",
                new OpenAiCompatibleProvider("a", "http://localhost:11434/v1", "m").apiRoot());
        assertEquals(
                "https://openrouter.ai/api/v1",
                new OpenAiCompatibleProvider("a", "https://openrouter.ai/api/v1/chat/completions", "m").apiRoot());
        assertEquals(
                "https://generativelanguage.googleapis.com/v1beta/openai",
                new OpenAiCompatibleProvider("a", "https://generativelanguage.googleapis.com/v1beta/openai/", "m")
                        .apiRoot());
    }

    @Test
    void chatSendsKeyAndJsonFormat(JenkinsRule j) throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(
                                CredentialsScope.GLOBAL, "openai-key", "", Secret.fromString("sk-test")));
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/chat/completions",
                        200,
                        "{\"model\":\"m\",\"choices\":[{\"message\":{\"content\":\"{}\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":1}}")
                .respond("/v1/models", 200, "{\"data\":[{\"id\":\"m\"},{\"id\":\"n\"}]}")) {
            OpenAiCompatibleProvider p = new OpenAiCompatibleProvider("lmstudio", s.url(), "m");
            p.setCredentialsId("openai-key");
            ChatResponse r = p.chat(ChatRequest.builder("hi")
                    .system("sys")
                    .json(true)
                    .maxOutputTokens(10)
                    .build());

            assertEquals("{}", r.text());
            assertEquals(5, r.inputTokens());
            FakeModelServer.Request req = s.last("/v1/chat/completions");
            assertEquals(List.of("Bearer sk-test"), req.headers().get("Authorization"));
            JSONObject body = JSONObject.fromObject(req.body());
            assertEquals("json_object", body.getJSONObject("response_format").getString("type"));
            assertEquals(10, body.getInt("max_tokens"));
            assertEquals(List.of("m", "n"), p.listModels());
        }
    }

    @Test
    void responsesApi(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/responses",
                        200,
                        "{\"model\":\"gpt-5.4\",\"output\":[{\"type\":\"reasoning\"},{\"type\":\"message\","
                                + "\"content\":[{\"type\":\"output_text\",\"text\":\"{}\"}]}],"
                                + "\"usage\":{\"input_tokens\":9,\"output_tokens\":2}}")) {
            OpenAiCompatibleProvider p = new OpenAiCompatibleProvider("gateway", s.url() + "/v1/responses", "gpt-5.4");
            p.setApiType(OpenAiCompatibleProvider.ApiType.RESPONSES);
            ChatResponse r = p.chat(ChatRequest.builder("hi")
                    .system("sys")
                    .json(true)
                    .maxOutputTokens(10)
                    .build());

            assertEquals("{}", r.text());
            assertEquals(9, r.inputTokens());
            assertEquals(2, r.outputTokens());
            JSONObject body = JSONObject.fromObject(s.last("/v1/responses").body());
            assertEquals("gpt-5.4", body.getString("model"));
            assertEquals("sys", body.getString("instructions"));
            assertEquals("hi", body.getString("input"));
            assertFalse(body.getBoolean("store"));
            assertEquals(10, body.getInt("max_output_tokens"));
            assertEquals(
                    "json_object",
                    body.getJSONObject("text").getJSONObject("format").getString("type"));
        }
    }

    @Test
    void localDetection(JenkinsRule j) {
        assertTrue(new OpenAiCompatibleProvider("a", "http://localhost:1234", "m").isLocal());
        assertTrue(new OpenAiCompatibleProvider("a", "http://10.0.0.5:8000", "m").isLocal());
        assertTrue(new OpenAiCompatibleProvider("a", "http://vllm.internal:8000", "m").isLocal());
        assertFalse(new OpenAiCompatibleProvider("a", "http://vllm:8000", "m").isLocal());
        assertFalse(new OpenAiCompatibleProvider("a", null, "m").isLocal());
        assertFalse(new OpenAiCompatibleProvider("a", "https://openrouter.ai/api/v1", "m").isLocal());
    }
}
