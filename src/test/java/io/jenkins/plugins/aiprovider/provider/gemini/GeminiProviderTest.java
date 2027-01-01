package io.jenkins.plugins.aiprovider.provider.gemini;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.domains.Domain;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.ModelInfo;
import java.util.List;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GeminiProviderTest {

    @Test
    void generateContentWithKeySystemAndJson(JenkinsRule j) throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(
                                CredentialsScope.GLOBAL, "gemini-key", "", Secret.fromString("AIza-test")));
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1beta/models/gemini-3.6-flash:generateContent",
                        200,
                        "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"thinking\",\"thought\":true},"
                                + "{\"text\":\"{\\\"a\\\":1}\"}]}}],\"usageMetadata\":{\"promptTokenCount\":7,"
                                + "\"candidatesTokenCount\":3},\"modelVersion\":\"gemini-3.6-flash-001\"}")
                .respond(
                        "/v1beta/models",
                        200,
                        "{\"models\":[{\"name\":\"models/gemini-3.6-flash\",\"displayName\":\"Gemini 3.6 Flash\","
                                + "\"inputTokenLimit\":1048576,\"supportedGenerationMethods\":[\"generateContent\"]},"
                                + "{\"name\":\"models/text-embedding\",\"supportedGenerationMethods\":[\"embedContent\"]}]}")) {
            GeminiProvider p = new GeminiProvider("gemini", "models/gemini-3.6-flash", "gemini-key");
            p.setBaseUrl(s.url() + "/v1beta/");
            ChatResponse r = p.chat(ChatRequest.builder("why")
                    .system("be brief")
                    .json(true)
                    .maxOutputTokens(50)
                    .temperature(0.2)
                    .build());

            assertEquals("{\"a\":1}", r.text());
            assertEquals(7, r.inputTokens());
            assertEquals(3, r.outputTokens());
            assertEquals("gemini-3.6-flash-001", r.model());
            FakeModelServer.Request req = s.last("/v1beta/models/gemini-3.6-flash:generateContent");
            assertEquals(List.of("AIza-test"), req.headers().get("X-goog-api-key"));
            JSONObject body = JSONObject.fromObject(req.body());
            assertEquals(
                    "be brief",
                    body.getJSONObject("systemInstruction")
                            .getJSONArray("parts")
                            .getJSONObject(0)
                            .getString("text"));
            JSONObject config = body.getJSONObject("generationConfig");
            assertEquals("application/json", config.getString("responseMimeType"));
            assertEquals(50, config.getInt("maxOutputTokens"));

            List<ModelInfo> models = p.describeModels();
            assertEquals(List.of(new ModelInfo("gemini-3.6-flash", "Gemini 3.6 Flash", 1048576)), models);
        }
    }

    @Test
    void blockedPromptIsAnError(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/models/m:generateContent", 200, "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}")) {
            GeminiProvider p = new GeminiProvider("gemini", "m", null);
            p.setBaseUrl(s.url());
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> p.chat(ChatRequest.builder("x").build()));
            assertEquals("Gemini blocked the request: SAFETY", e.getMessage());
        }
    }

    @Test
    void googleIsHosted(JenkinsRule j) {
        GeminiProvider p = new GeminiProvider("gemini", "m", null);
        assertFalse(p.isLocal());
        assertEquals(
                "https://generativelanguage.googleapis.com/v1beta", p.endpoint().toString());
    }
}
