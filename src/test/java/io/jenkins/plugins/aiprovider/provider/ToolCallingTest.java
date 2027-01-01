package io.jenkins.plugins.aiprovider.provider;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.AiDataClass;
import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiHttpRetryTest;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.AiToolsNotSupportedException;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.ChatMessage;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.ChatTool;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.ToolCall;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.limits.AiUsage;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicy;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicyTest;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.azure.AzureOpenAiProvider;
import io.jenkins.plugins.aiprovider.provider.bedrock.BedrockProvider;
import io.jenkins.plugins.aiprovider.provider.gemini.GeminiProvider;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider.ApiType;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

/** Conversations and tool calls, as each provider sends and parses them. */
@WithJenkins
public class ToolCallingTest {

    static final ChatTool GET_TIME = new ChatTool(
            "getTime",
            "The current time in a time zone.",
            "{\"type\":\"object\",\"properties\":{\"zone\":{\"type\":\"string\"}},\"required\":[\"zone\"]}");

    /** A result that looks like JSON, which must still go as text. */
    static final String RESULT = "{\"time\":\"12:00\"}";

    private static final String GITHUB_TOKEN = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8";

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule j) throws Exception {
        this.j = j;
        AiHttpRetryTest.addAnthropicKey(j);
        apiKey("gemini-key", "AIza-test");
        apiKey("azure-key", "azure-secret");
        System.setProperty("aws.accessKeyId", "AKIDFAKEFAKEFAKE");
        System.setProperty("aws.secretAccessKey", "not-a-real-secret");
    }

    @AfterEach
    void clearKeys() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
    }

    public static void apiKey(String id, String key) {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new StringCredentialsImpl(CredentialsScope.GLOBAL, id, "", Secret.fromString(key)));
    }

    /** A question, the model's call to getTime, and its result. */
    static ChatRequest conversation(ToolCall call) {
        return ChatRequest.builder("What time is it in UTC?")
                .system("You tell the time.")
                .tool(GET_TIME)
                .message(ChatMessage.assistant(new ChatResponse(
                        "Let me check.",
                        null,
                        null,
                        null,
                        Duration.ZERO,
                        List.of(call),
                        ChatResponse.StopReason.TOOL_USE)))
                .message(ChatMessage.toolResult(call, RESULT))
                .build();
    }

    private static void assertGetTime(ChatResponse r, String id) {
        assertTrue(r.hasToolCalls());
        assertEquals(ChatResponse.StopReason.TOOL_USE, r.stopReason());
        assertEquals(1, r.toolCalls().size());
        ToolCall c = r.toolCalls().get(0);
        assertEquals("getTime", c.name());
        assertEquals("UTC", JSONObject.fromObject(c.arguments()).getString("zone"));
        if (id != null) {
            assertEquals(id, c.id());
        } else {
            assertFalse(c.id().isBlank());
        }
    }

    @Test
    void anthropicToolUseAndToolResultBlocks() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/messages",
                        200,
                        "{\"model\":\"claude-opus-5-6\",\"content\":[{\"type\":\"text\",\"text\":\"Checking.\"},"
                                + "{\"type\":\"tool_use\",\"id\":\"toolu_2\",\"name\":\"getTime\",\"input\":{\"zone\":\"UTC\"}}],"
                                + "\"stop_reason\":\"tool_use\",\"usage\":{\"input_tokens\":30,\"output_tokens\":9}}")) {
            AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
            p.setBaseUrl(s.url());
            ChatResponse r = p.chat(conversation(new ToolCall("toolu_1", "getTime", "{\"zone\":\"UTC\"}")));

            assertGetTime(r, "toolu_2");
            assertEquals("Checking.", r.text());
            JSONObject body = JSONObject.fromObject(s.last("/v1/messages").body());
            JSONObject tool = body.getJSONArray("tools").getJSONObject(0);
            assertEquals("getTime", tool.getString("name"));
            assertEquals("object", tool.getJSONObject("input_schema").getString("type"));
            JSONArray messages = body.getJSONArray("messages");
            assertEquals(3, messages.size());
            assertEquals("What time is it in UTC?", messages.getJSONObject(0).getString("content"));
            JSONArray assistant = messages.getJSONObject(1).getJSONArray("content");
            assertEquals("assistant", messages.getJSONObject(1).getString("role"));
            assertEquals("Let me check.", assistant.getJSONObject(0).getString("text"));
            JSONObject use = assistant.getJSONObject(1);
            assertEquals("tool_use", use.getString("type"));
            assertEquals("toolu_1", use.getString("id"));
            assertEquals("UTC", use.getJSONObject("input").getString("zone"));
            JSONObject result =
                    messages.getJSONObject(2).getJSONArray("content").getJSONObject(0);
            assertEquals("user", messages.getJSONObject(2).getString("role"));
            assertEquals("tool_result", result.getString("type"));
            assertEquals("toolu_1", result.getString("tool_use_id"));
            assertTrue(result.get("content") instanceof String, "the result goes as text: " + result);
            assertEquals(RESULT, result.getString("content"));
        }
    }

    @Test
    void openAiChatCompletionsToolCallsAndToolMessages() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/chat/completions",
                        200,
                        "{\"model\":\"gpt-5.1\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,"
                                + "\"tool_calls\":[{\"id\":\"call_b\",\"type\":\"function\",\"function\":{\"name\":\"getTime\","
                                + "\"arguments\":\"{\\\"zone\\\":\\\"UTC\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}")) {
            OpenAiCompatibleProvider p = new OpenAiCompatibleProvider("openai", s.url(), "gpt-5.1");
            ChatResponse r = p.chat(conversation(new ToolCall("call_a", "getTime", "{\"zone\":\"UTC\"}")));

            assertGetTime(r, "call_b");
            assertEquals("", r.text());
            JSONObject body =
                    JSONObject.fromObject(s.last("/v1/chat/completions").body());
            JSONObject f = body.getJSONArray("tools").getJSONObject(0);
            assertEquals("function", f.getString("type"));
            assertEquals("getTime", f.getJSONObject("function").getString("name"));
            assertEquals(
                    "string",
                    f.getJSONObject("function")
                            .getJSONObject("parameters")
                            .getJSONObject("properties")
                            .getJSONObject("zone")
                            .getString("type"));
            JSONArray messages = body.getJSONArray("messages");
            assertEquals("system", messages.getJSONObject(0).getString("role"));
            assertEquals("user", messages.getJSONObject(1).getString("role"));
            JSONObject assistant = messages.getJSONObject(2);
            JSONObject call = assistant.getJSONArray("tool_calls").getJSONObject(0);
            assertEquals("call_a", call.getString("id"));
            assertTrue(call.getJSONObject("function").get("arguments") instanceof String);
            JSONObject tool = messages.getJSONObject(3);
            assertEquals("tool", tool.getString("role"));
            assertEquals("call_a", tool.getString("tool_call_id"));
            assertTrue(tool.get("content") instanceof String);
            assertEquals(RESULT, tool.getString("content"));
        }
    }

    @Test
    void openAiResponsesFunctionCallsAndOutputs() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/responses",
                        200,
                        "{\"status\":\"completed\",\"model\":\"gpt-5.1\",\"output\":[{\"type\":\"reasoning\",\"summary\":[]},"
                                + "{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_r\",\"name\":\"getTime\","
                                + "\"arguments\":\"{\\\"zone\\\":\\\"UTC\\\"}\"}]}")) {
            OpenAiCompatibleProvider p = new OpenAiCompatibleProvider("openai", s.url(), "gpt-5.1");
            p.setApiType(ApiType.RESPONSES);
            ChatResponse r = p.chat(conversation(new ToolCall("call_q", "getTime", "{\"zone\":\"UTC\"}")));

            assertGetTime(r, "call_r");
            JSONObject body = JSONObject.fromObject(s.last("/v1/responses").body());
            JSONObject tool = body.getJSONArray("tools").getJSONObject(0);
            assertEquals("function", tool.getString("type"));
            assertEquals("getTime", tool.getString("name"));
            assertFalse(tool.getBoolean("strict"));
            assertEquals("You tell the time.", body.getString("instructions"));
            JSONArray input = body.getJSONArray("input");
            assertEquals("user", input.getJSONObject(0).getString("role"));
            assertEquals("assistant", input.getJSONObject(1).getString("role"));
            JSONObject call = input.getJSONObject(2);
            assertEquals("function_call", call.getString("type"));
            assertEquals("call_q", call.getString("call_id"));
            assertTrue(call.get("arguments") instanceof String);
            JSONObject output = input.getJSONObject(3);
            assertEquals("function_call_output", output.getString("type"));
            assertEquals("call_q", output.getString("call_id"));
            assertEquals(RESULT, output.getString("output"));

            p.chat(ChatRequest.builder("just text").build());
            assertEquals(
                    "just text",
                    JSONObject.fromObject(s.last("/v1/responses").body()).getString("input"),
                    "one user message is still sent as a string");
        }
    }

    @Test
    void azureOpenAiSendsToolsAsOpenAiDoes() throws Exception {
        String path = "/openai/deployments/my-gpt/chat/completions";
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        path,
                        200,
                        "{\"choices\":[{\"message\":{\"tool_calls\":[{\"id\":\"call_z\",\"type\":\"function\","
                                + "\"function\":{\"name\":\"getTime\",\"arguments\":\"{\\\"zone\\\":\\\"UTC\\\"}\"}}]},"
                                + "\"finish_reason\":\"tool_calls\"}]}")) {
            AzureOpenAiProvider p = new AzureOpenAiProvider("azure", s.url(), "my-gpt", "azure-key");
            ChatResponse r = p.chat(conversation(new ToolCall("call_y", "getTime", "{\"zone\":\"UTC\"}")));
            assertGetTime(r, "call_z");
            JSONObject body = JSONObject.fromObject(s.last(path).body());
            assertEquals(
                    "getTime",
                    body.getJSONArray("tools")
                            .getJSONObject(0)
                            .getJSONObject("function")
                            .getString("name"));
            assertEquals("tool", body.getJSONArray("messages").getJSONObject(3).getString("role"));
        }
    }

    @Test
    void ollamaToolsWithObjectArgumentsAndTheContextLength() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/api/chat",
                        200,
                        "{\"model\":\"qwen2.5:1.5b\",\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":"
                                + "[{\"function\":{\"index\":0,\"name\":\"getTime\",\"arguments\":{\"zone\":\"UTC\"}}}]},"
                                + "\"done_reason\":\"stop\",\"prompt_eval_count\":40,\"eval_count\":8}")) {
            OllamaProvider p = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            ChatResponse r = p.chat(conversation(new ToolCall("call_o", "getTime", "{\"zone\":\"UTC\"}")));

            assertGetTime(r, null);
            JSONObject body = JSONObject.fromObject(s.last("/api/chat").body());
            assertEquals(8192, body.getJSONObject("options").getInt("num_ctx"));
            assertEquals(
                    "getTime",
                    body.getJSONArray("tools")
                            .getJSONObject(0)
                            .getJSONObject("function")
                            .getString("name"));
            JSONArray messages = body.getJSONArray("messages");
            JSONObject call =
                    messages.getJSONObject(2).getJSONArray("tool_calls").getJSONObject(0);
            assertEquals(
                    "UTC",
                    call.getJSONObject("function").getJSONObject("arguments").getString("zone"));
            JSONObject tool = messages.getJSONObject(3);
            assertEquals("tool", tool.getString("role"));
            assertEquals("getTime", tool.getString("tool_name"));
            assertEquals(RESULT, tool.getString("content"));
        }
    }

    @Test
    void ollamaModelWithoutToolsSaysSo() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/api/chat",
                        400,
                        "{\"error\":\"registry.ollama.ai/library/gemma:2b does not support tools\"}")) {
            OllamaProvider p = new OllamaProvider("local", s.url(), "gemma:2b");
            AiToolsNotSupportedException e = assertThrows(
                    AiToolsNotSupportedException.class,
                    () -> p.chat(ChatRequest.builder("hi").tool(GET_TIME).build()));
            assertThat(e.getMessage(), containsString("gemma:2b"));
        }
    }

    @Test
    void geminiFunctionCallsKeepTheirThoughtSignature() throws Exception {
        String path = "/v1beta/models/gemini-3.6-flash:generateContent";
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        path,
                        200,
                        "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"getTime\","
                                + "\"args\":{\"zone\":\"UTC\"}},\"thoughtSignature\":\"c2ln\"}]},\"finishReason\":\"STOP\"}]}")) {
            GeminiProvider p = new GeminiProvider("gemini", "gemini-3.6-flash", "gemini-key");
            p.setBaseUrl(s.url() + "/v1beta");
            ChatResponse r = p.chat(ChatRequest.builder("What time is it in UTC?")
                    .tool(GET_TIME)
                    .build());
            assertGetTime(r, null);
            assertEquals("c2ln", r.toolCalls().get(0).signature());
            JSONObject first = JSONObject.fromObject(s.last(path).body());
            JSONObject declaration = first.getJSONArray("tools")
                    .getJSONObject(0)
                    .getJSONArray("functionDeclarations")
                    .getJSONObject(0);
            assertEquals("getTime", declaration.getString("name"));
            assertEquals(
                    "zone",
                    declaration
                            .getJSONObject("parametersJsonSchema")
                            .getJSONArray("required")
                            .getString(0));

            ToolCall call = r.toolCalls().get(0);
            p.chat(ChatRequest.builder("What time is it in UTC?")
                    .tool(GET_TIME)
                    .message(ChatMessage.assistant(r))
                    .message(ChatMessage.toolResult(call, RESULT))
                    .build());
            JSONArray contents = JSONObject.fromObject(s.last(path).body()).getJSONArray("contents");
            assertEquals(3, contents.size());
            JSONObject model = contents.getJSONObject(1);
            assertEquals("model", model.getString("role"));
            JSONObject part = model.getJSONArray("parts").getJSONObject(0);
            assertEquals("c2ln", part.getString("thoughtSignature"));
            assertEquals(call.id(), part.getJSONObject("functionCall").getString("id"));
            JSONObject response = contents.getJSONObject(2)
                    .getJSONArray("parts")
                    .getJSONObject(0)
                    .getJSONObject("functionResponse");
            assertEquals("user", contents.getJSONObject(2).getString("role"));
            assertEquals("getTime", response.getString("name"));
            assertEquals(call.id(), response.getString("id"));
            assertEquals(RESULT, response.getJSONObject("response").getString("result"));
        }
    }

    @Test
    void bedrockConverseToolConfigToolUseAndToolResult() throws Exception {
        String model = "anthropic.claude-sonnet-4-6-v1:0";
        String path = "/model/" + model + "/converse";
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        path,
                        200,
                        "{\"output\":{\"message\":{\"role\":\"assistant\",\"content\":[{\"text\":\"Checking.\"},"
                                + "{\"toolUse\":{\"toolUseId\":\"tooluse_2\",\"name\":\"getTime\",\"input\":{\"zone\":\"UTC\"}}}]}},"
                                + "\"stopReason\":\"tool_use\",\"usage\":{\"inputTokens\":30,\"outputTokens\":9}}")) {
            BedrockProvider p = new BedrockProvider("bedrock", model, "eu-west-1");
            p.setUrl(s.url());
            ToolCall call = new ToolCall("tooluse_1", "getTime", "{\"zone\":\"UTC\"}");
            ChatRequest request = ChatRequest.builder("What time is it in UTC?")
                    .tool(GET_TIME)
                    .message(ChatMessage.assistant(new ChatResponse(
                            "", null, null, null, Duration.ZERO, List.of(call), ChatResponse.StopReason.TOOL_USE)))
                    .message(ChatMessage.toolError(call, "The clock is broken."))
                    .message(ChatMessage.user("Try again."))
                    .build();
            ChatResponse r = p.chat(request);

            assertGetTime(r, "tooluse_2");
            JSONObject body = JSONObject.fromObject(s.last(path).body());
            JSONObject spec = body.getJSONObject("toolConfig")
                    .getJSONArray("tools")
                    .getJSONObject(0)
                    .getJSONObject("toolSpec");
            assertEquals("getTime", spec.getString("name"));
            assertEquals(
                    "object",
                    spec.getJSONObject("inputSchema").getJSONObject("json").getString("type"));
            JSONArray messages = body.getJSONArray("messages");
            assertEquals(3, messages.size(), "the tool result and the next user message make one user message");
            JSONObject use = messages.getJSONObject(1)
                    .getJSONArray("content")
                    .getJSONObject(0)
                    .getJSONObject("toolUse");
            assertEquals("tooluse_1", use.getString("toolUseId"));
            JSONArray last = messages.getJSONObject(2).getJSONArray("content");
            JSONObject result = last.getJSONObject(0).getJSONObject("toolResult");
            assertEquals("tooluse_1", result.getString("toolUseId"));
            assertEquals("error", result.getString("status"));
            assertEquals(
                    "The clock is broken.",
                    result.getJSONArray("content").getJSONObject(0).getString("text"));
            assertEquals("Try again.", last.getJSONObject(1).getString("text"));
        }
    }

    @Test
    void aToolCallAndItsResultMakeARoundTrip() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/api/chat",
                        FakeModelServer.reply(
                                200,
                                "{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"id\":\"call_7\","
                                        + "\"function\":{\"name\":\"getTime\",\"arguments\":{\"zone\":\"UTC\"}}}]},"
                                        + "\"done_reason\":\"stop\"}"),
                        FakeModelServer.reply(
                                200,
                                "{\"message\":{\"role\":\"assistant\",\"content\":\"It is 12:00 UTC.\"},"
                                        + "\"done_reason\":\"stop\"}"))) {
            AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", s.url(), "qwen2.5:1.5b")));
            ChatRequest.Builder conversation = ChatRequest.builder("What time is it in UTC?")
                    .tool(GET_TIME)
                    .purpose("tool-test");
            ChatResponse r = AiProviders.chat("local", conversation.build());
            int calls = 0;
            while (r.hasToolCalls()) {
                conversation.message(ChatMessage.assistant(r));
                for (ToolCall c : r.toolCalls()) {
                    calls++;
                    assertEquals("getTime", c.name());
                    conversation.message(ChatMessage.toolResult(c, "12:00"));
                }
                r = AiProviders.chat("local", conversation.build());
            }
            assertEquals(1, calls);
            assertEquals("It is 12:00 UTC.", r.text());
            assertEquals(ChatResponse.StopReason.END_TURN, r.stopReason());
            JSONArray sent = JSONObject.fromObject(s.last("/api/chat").body()).getJSONArray("messages");
            assertEquals(3, sent.size());
            assertEquals(
                    "call_7",
                    sent.getJSONObject(1)
                            .getJSONArray("tool_calls")
                            .getJSONObject(0)
                            .getString("id"));
            assertEquals("12:00", sent.getJSONObject(2).getString("content"));
            List<AiUsageRecord> records = AiUsage.get().records();
            assertEquals(
                    2,
                    records.stream()
                            .filter(u -> "tool-test".equals(u.purpose()))
                            .count());
        }
    }

    @Test
    void aProviderWithoutToolsSaysSoAndIsSkipped() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/echo", 200, "{\"text\":\"echoed\"}")
                .respond("/api/chat", 200, AiHttpRetryTest.OLLAMA_CHAT)) {
            Plain plain = new Plain("plain", s.url());
            assertFalse(plain.supportsTools());
            assertFalse(plain.supportsConversations());
            assertTrue(new OllamaProvider("local", s.url(), "m").supportsTools());
            assertThrows(
                    AiToolsNotSupportedException.class,
                    () -> plain.chat(ChatRequest.builder("hi").tool(GET_TIME).build()));
            assertEquals(0, s.count("/echo"));

            AiDataPolicyTest.chain(
                    "plain", List.of("local"), plain, new OllamaProvider("local", s.url(), "qwen2.5:1.5b"));
            ChatResponse r = AiProviders.chat(
                    null, ChatRequest.builder("hi").tool(GET_TIME).build());
            assertEquals("local", r.provider());
            assertThat(r.answeredBy(), containsString("plain: can’t call tools"));
            assertEquals(0, s.count("/echo"));
        }
    }

    @Test
    void aProviderThatTakesOneMessageGetsTheConversationAsText() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/echo", 200, "{\"text\":\"echoed\"}")) {
            Plain plain = new Plain("plain", s.url());
            plain.chat(ChatRequest.builder("What time is it?")
                    .message(ChatMessage.assistant("I will check."))
                    .message(ChatMessage.user("Thanks."))
                    .build());
            String prompt = JSONObject.fromObject(s.last("/echo").body()).getString("prompt");
            assertThat(prompt, containsString("User: What time is it?"));
            assertThat(prompt, containsString("Assistant: I will check."));
            assertThat(prompt, containsString("User: Thanks."));
        }
    }

    @Test
    void everyKindOfDataInARequestIsChecked() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 200, AiHttpRetryTest.OLLAMA_CHAT)
                .respond("/v1/messages", 200, AiHttpRetryTest.ANTHROPIC_CHAT)) {
            AnthropicProvider claude = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
            claude.setBaseUrl(s.url());
            OllamaProvider local = new OllamaProvider("local", s.url().replace("127.0.0.1", "localhost"), "m");
            AiDataPolicyTest.chain("claude", List.of("local"), claude, local);
            AiDataPolicy.get().setHostedDataClasses(List.of(AiDataClass.Other.ID, AiDataClass.ToolResult.ID));
            ToolCall call = new ToolCall("c1", "getBuildLog", "{}");

            ChatRequest plainResult = ChatRequest.builder("why?")
                    .message(ChatMessage.assistant(new ChatResponse(
                            "", null, null, null, Duration.ZERO, List.of(call), ChatResponse.StopReason.TOOL_USE)))
                    .message(ChatMessage.toolResult(call, "a result"))
                    .build();
            assertEquals(Set.of(AiDataClass.ToolResult.ID), plainResult.effectiveDataClasses());
            assertEquals("claude", AiProviders.chat(null, plainResult).provider());

            ChatRequest logResult = ChatRequest.builder("why?")
                    .message(ChatMessage.assistant(new ChatResponse(
                            "", null, null, null, Duration.ZERO, List.of(call), ChatResponse.StopReason.TOOL_USE)))
                    .message(ChatMessage.toolResult(call, "[Pipeline] sh").withDataClass(AiDataClass.BuildLog.get()))
                    .build();
            assertEquals(Set.of(AiDataClass.BuildLog.ID), logResult.effectiveDataClasses());
            ChatResponse r = AiProviders.chat(null, logResult);
            assertEquals("local", r.provider());
            assertThat(r.answeredBy(), containsString("Build log data may not go to hosted providers"));

            ChatRequest both = ChatRequest.builder("why?")
                    .dataClass(AiDataClass.Other.get())
                    .addDataClass(AiDataClass.SourceCode.get())
                    .build();
            assertEquals(Set.of(AiDataClass.Other.ID, AiDataClass.SourceCode.ID), both.effectiveDataClasses());
            assertEquals("local", AiProviders.chat(null, both).provider());
            assertEquals(
                    Set.of(AiDataClass.Other.ID),
                    ChatRequest.builder("hi").build().effectiveDataClasses());
        }
    }

    @Test
    void toolResultsAreMasked() throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, AiHttpRetryTest.OLLAMA_CHAT)) {
            AiDataPolicy.get().setMaskSecrets(true);
            OllamaProvider p = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            ToolCall call = new ToolCall("c1", "readFile", "{}");
            p.chat(ChatRequest.builder("what is in the file?")
                    .tool(new ChatTool("readFile", "Reads a file.", null))
                    .message(ChatMessage.assistant(new ChatResponse(
                            "", null, null, null, Duration.ZERO, List.of(call), ChatResponse.StopReason.TOOL_USE)))
                    .message(ChatMessage.toolResult(call, "token=" + GITHUB_TOKEN))
                    .build());
            String body = s.last("/api/chat").body();
            assertThat(body, not(containsString(GITHUB_TOKEN)));
            assertThat(body, containsString("token="));
            List<AiUsageRecord> records = AiUsage.get().records();
            assertEquals(1, records.get(records.size() - 1).masked());
        }
    }

    @Test
    void toolsAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> new ChatTool("get time", "", null));
        assertThrows(IllegalArgumentException.class, () -> new ChatTool("getTime", "", "[1]"));
        assertThrows(
                IllegalArgumentException.class,
                () -> ChatRequest.builder("hi").tool(GET_TIME).tool(GET_TIME).build());
        assertThrows(IllegalArgumentException.class, () -> ChatRequest.builder().build());
        JSONObject schema = JSONObject.fromObject(ChatTool.of(
                        "t", "", Map.of("type", "object", "properties", Map.of("a", Map.of("type", "string"))))
                .inputSchema());
        assertEquals(
                "string", schema.getJSONObject("properties").getJSONObject("a").getString("type"));
        assertEquals(ChatTool.NO_ARGUMENTS, new ChatTool("t", null, null).inputSchema());
        assertEquals("{}", new ToolCall("c", "t", "").arguments());
        ChatMessage failed = ChatMessage.toolResult("c1", "getTime", "no clock", true);
        assertTrue(failed.error());
        assertEquals("c1", failed.toolCallId());
        assertThrows(IllegalArgumentException.class, () -> ChatMessage.assistant(null, List.of()));
    }

    /** A provider that sends one prompt and cannot call tools, as a plugin's provider might. */
    public static class Plain extends AiProvider {
        private final String url;

        @DataBoundConstructor
        public Plain(String name, String url) {
            super(name, "echo");
            this.url = url;
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public URI endpoint() {
            return URI.create(url);
        }

        @NonNull
        @Override
        protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
            assertEquals(1, request.messages().size());
            AiHttp.Response r = AiHttp.exchange(
                    "Plain",
                    URI.create(url + "/echo"),
                    Map.of(),
                    new JSONObject().element("prompt", request.user()),
                    getTimeout());
            return new ChatResponse(r.json().getString("text"), getModel(), 1, 1, Duration.ZERO);
        }

        @NonNull
        @Override
        public List<String> listModels() {
            return List.of();
        }

        @TestExtension
        public static class DescriptorImpl extends AiProviderDescriptor {
            @NonNull
            @Override
            public String getDisplayName() {
                return "Plain";
            }
        }
    }
}
