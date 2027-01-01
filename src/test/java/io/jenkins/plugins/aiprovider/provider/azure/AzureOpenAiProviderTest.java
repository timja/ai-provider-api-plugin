package io.jenkins.plugins.aiprovider.provider.azure;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.microsoft.azure.util.AzureBaseCredentials;
import com.microsoft.azure.util.AzureCredentials;
import com.microsoft.azure.util.AzureImdsCredentials;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider.ApiType;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.mockito.MockedStatic;
import reactor.core.publisher.Mono;

@WithJenkins
class AzureOpenAiProviderTest {

    private static final String CHAT =
            "{\"model\":\"gpt-5.1\",\"choices\":[{\"message\":{\"content\":[{\"type\":\"text\","
                    + "\"text\":\"OK\"}]}}],\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":1}}";
    private static final String RESPONSES =
            "{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"OK\"}]}],"
                    + "\"usage\":{\"input_tokens\":4,\"output_tokens\":1}}";
    private static final String CHAT_PATH = "/openai/deployments/my-gpt/chat/completions";

    private static void apiKey(String id, String key) {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new StringCredentialsImpl(CredentialsScope.GLOBAL, id, "", Secret.fromString(key)));
    }

    private static FakeModelServer server() throws Exception {
        return new FakeModelServer().respond(CHAT_PATH, 200, CHAT).respond("/openai/v1/responses", 200, RESPONSES);
    }

    @Test
    void apiKeyWithBothApis(JenkinsRule j) throws Exception {
        apiKey("azure-key", "azure-secret");
        try (FakeModelServer s = server()) {
            AzureOpenAiProvider p = new AzureOpenAiProvider("azure", s.url() + "/", "my-gpt", "azure-key");
            ChatResponse r =
                    p.chat(ChatRequest.builder("hi").system("sys").json(true).build());
            assertEquals("OK", r.text());
            assertEquals(4, r.inputTokens());
            FakeModelServer.Request chat = s.last(CHAT_PATH);
            assertEquals(List.of("azure-secret"), chat.headers().get("Api-key"));
            assertNull(chat.headers().get("Authorization"));
            JSONObject body = JSONObject.fromObject(chat.body());
            assertFalse(body.has("model"), "the deployment is in the URL");
            assertEquals("json_object", body.getJSONObject("response_format").getString("type"));
            assertEquals(
                    URI.create(s.url() + CHAT_PATH + "?api-version=" + AzureOpenAiProvider.DEFAULT_API_VERSION),
                    p.chatUri());

            p.setApiType(ApiType.RESPONSES);
            p.setReasoningEffort("low");
            p.setVerbosity("medium");
            assertEquals("OK", p.chat(ChatRequest.builder("hi").build()).text());
            JSONObject responses =
                    JSONObject.fromObject(s.last("/openai/v1/responses").body());
            assertEquals("my-gpt", responses.getString("model"));
            assertEquals("low", responses.getJSONObject("reasoning").getString("effort"));
            assertEquals("medium", responses.getJSONObject("text").getString("verbosity"));
            assertFalse(responses.getBoolean("store"));
        }
    }

    @Test
    void entraTokenForAManagedIdentity(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new AzureImdsCredentials(CredentialsScope.GLOBAL, "identity", "", "Azure US Government"));
        List<String> scopes = new ArrayList<>();
        TokenCredential tokens = request -> {
            scopes.addAll(request.getScopes());
            return Mono.just(new AccessToken("entra-token", OffsetDateTime.now().plusHours(1)));
        };
        try (FakeModelServer s = server();
                MockedStatic<AzureCredentials> azure = mockStatic(AzureCredentials.class);
                MockedStatic<AzureEntraToken> fakeIsAzure = mockStatic(
                        AzureEntraToken.class,
                        call -> call.getMethod().getName().equals("isAzureEndpoint")
                                ? call.<URI>getArgument(0).toString().startsWith(s.url() + "/")
                                : call.callRealMethod())) {
            azure.when(() -> AzureCredentials.getTokenCredential(any(AzureBaseCredentials.class)))
                    .thenReturn(tokens);
            for (ApiType api : ApiType.values()) {
                AzureOpenAiProvider p = new AzureOpenAiProvider("azure", s.url(), "my-gpt", "identity");
                p.setApiType(api);
                assertEquals("OK", p.chat(ChatRequest.builder("hi").build()).text());
            }
            assertEquals(
                    List.of("Bearer entra-token"), s.last(CHAT_PATH).headers().get("Authorization"));
            assertNull(s.last(CHAT_PATH).headers().get("Api-key"));
            assertEquals(
                    List.of("Bearer entra-token"),
                    s.last("/openai/v1/responses").headers().get("Authorization"));
            assertEquals(
                    List.of(
                            "https://cognitiveservices.azure.us/.default",
                            "https://cognitiveservices.azure.us/.default"),
                    scopes);
        }
    }

    @Test
    void entraTokensOnlyGoToAzure(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new AzureImdsCredentials(CredentialsScope.GLOBAL, "identity", "", "Azure"));
        try (FakeModelServer s = server()) {
            AzureOpenAiProvider p = new AzureOpenAiProvider("azure", s.url(), "my-gpt", "identity");
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> p.chat(ChatRequest.builder("hi").build()));
            assertThat(e.getMessage(), containsString("can only be used with the https endpoint of an Azure"));
            assertEquals(0, s.requests.size());
        }
        assertTrue(AzureEntraToken.isAzureEndpoint(URI.create("https://res.openai.azure.com/openai/v1/responses")));
        assertTrue(AzureEntraToken.isAzureEndpoint(URI.create("https://res.services.ai.azure.us/x")));
        assertFalse(AzureEntraToken.isAzureEndpoint(URI.create("http://res.openai.azure.com/x")));
        assertFalse(AzureEntraToken.isAzureEndpoint(URI.create("https://res.azure-api.net/x")));
        assertFalse(AzureEntraToken.isAzureEndpoint(URI.create("https://openai.azure.com.evil.example/x")));
    }

    @Test
    void missingCredentialsSayWhatIsNeeded(JenkinsRule j) {
        AzureOpenAiProvider p = new AzureOpenAiProvider("azure", "https://res.openai.azure.com", "my-gpt", null);
        AiProviderException e = assertThrows(
                AiProviderException.class,
                () -> p.chat(ChatRequest.builder("hi").build()));
        assertThat(e.getMessage(), containsString("Secret text API key, or a managed identity"));
    }
}
