package io.jenkins.plugins.aiprovider.provider.openai;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.ChatMessage;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.ChatTool;
import io.jenkins.plugins.aiprovider.ToolCall;
import io.jenkins.plugins.aiprovider.provider.ToolJson;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Requests and replies of the OpenAI Responses API ({@code POST /responses}), which some models and gateways offer
 * instead of Chat Completions. Replies are not stored at the provider.
 */
@Restricted(NoExternalUse.class)
public final class OpenAiResponses {

    private OpenAiResponses() {}

    /**
     * @param reasoningEffort the {@code reasoning.effort} to send, or {@code null} for the model's default
     * @param verbosity the {@code text.verbosity} to send, or {@code null} for the model's default
     */
    public static JSONObject body(
            @CheckForNull String model,
            @NonNull ChatRequest request,
            @CheckForNull String reasoningEffort,
            @CheckForNull String verbosity) {
        JSONObject body = new JSONObject().element("store", false);
        if (model != null) {
            body.element("model", model);
        }
        if (request.system() != null) {
            body.element("instructions", request.system());
        }
        if (request.isConversation()) {
            body.element("input", responsesInput(request));
        } else {
            body.element("input", request.user());
        }
        if (!request.tools().isEmpty()) {
            JSONArray tools = new JSONArray();
            for (ChatTool t : request.tools()) {
                JSONObject tool = new JSONObject().element("type", "function").element("name", t.name());
                if (!t.description().isEmpty()) {
                    tool.element("description", t.description());
                }
                // Strict schemas need every property required and no others allowed, which most tools' are not.
                tools.add(tool.element("parameters", t.schema()).element("strict", false));
            }
            body.element("tools", tools);
        }
        if (request.maxOutputTokens() != null) {
            body.element("max_output_tokens", request.maxOutputTokens());
        }
        if (request.temperature() != null) {
            body.element("temperature", request.temperature());
        }
        if (reasoningEffort != null) {
            body.element("reasoning", new JSONObject().element("effort", reasoningEffort));
        }
        JSONObject text = new JSONObject();
        if (request.json()) {
            text.element("format", new JSONObject().element("type", "json_object"));
        }
        if (verbosity != null) {
            text.element("verbosity", verbosity);
        }
        if (!text.isEmpty()) {
            body.element("text", text);
        }
        return body;
    }

    /** The conversation as Responses API input items: messages, function calls and their outputs. */
    public static JSONArray responsesInput(@NonNull ChatRequest request) {
        JSONArray input = new JSONArray();
        for (ChatMessage m : request.messages()) {
            switch (m.role()) {
                case USER -> input.add(new JSONObject().element("role", "user").element("content", m.content()));
                case ASSISTANT -> {
                    if (!m.content().isEmpty()) {
                        input.add(new JSONObject().element("role", "assistant").element("content", m.content()));
                    }
                    for (ToolCall c : m.toolCalls()) {
                        input.add(new JSONObject()
                                .element("type", "function_call")
                                .element("call_id", c.id())
                                .element("name", c.name())
                                .element("arguments", c.arguments()));
                    }
                }
                case TOOL ->
                    input.add(new JSONObject()
                            .element("type", "function_call_output")
                            .element("call_id", m.toolCallId())
                            .element("output", ToolJson.resultWithError(m)));
            }
        }
        return input;
    }

    public static ChatResponse parse(@NonNull JSONObject r, @NonNull Duration duration) throws AiProviderException {
        Object error = r.opt("error");
        if (error instanceof JSONObject e && e.optString("message", null) != null) {
            throw new AiProviderException("The Responses API returned an error: " + e.getString("message"));
        }
        StringBuilder text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        JSONArray output = r.optJSONArray("output");
        if (output != null) {
            for (Object o : output) {
                if (!(o instanceof JSONObject item)) {
                    continue;
                }
                if ("message".equals(item.optString("type"))) {
                    JSONArray content = item.optJSONArray("content");
                    if (content != null) {
                        for (Object c : content) {
                            if (c instanceof JSONObject part && "output_text".equals(part.optString("type"))) {
                                text.append(part.optString("text", ""));
                            }
                        }
                    }
                } else if ("function_call".equals(item.optString("type"))) {
                    calls.add(new ToolCall(
                            ToolJson.id(item.optString("call_id", null)),
                            item.optString("name", ""),
                            ToolJson.arguments(item.opt("arguments"))));
                }
            }
        }
        if (text.isEmpty() && r.opt("output_text") instanceof String s) {
            text.append(s);
        }
        ChatResponse.StopReason stop;
        JSONObject incomplete = r.optJSONObject("incomplete_details");
        if (!calls.isEmpty()) {
            stop = ChatResponse.StopReason.TOOL_USE;
        } else if ("incomplete".equals(r.optString("status"))) {
            stop = incomplete != null && "max_output_tokens".equals(incomplete.optString("reason"))
                    ? ChatResponse.StopReason.MAX_TOKENS
                    : ChatResponse.StopReason.OTHER;
        } else if ("completed".equals(r.optString("status"))) {
            stop = ChatResponse.StopReason.END_TURN;
        } else {
            stop = null;
        }
        JSONObject usage = r.optJSONObject("usage");
        return new ChatResponse(
                text.toString(),
                r.optString("model", null),
                usage != null && usage.has("input_tokens") ? usage.getInt("input_tokens") : null,
                usage != null && usage.has("output_tokens") ? usage.getInt("output_tokens") : null,
                duration,
                calls,
                stop);
    }

    /** The text of a Chat Completions reply, whose content is a string or a list of parts. */
    @NonNull
    public static String chatCompletionText(@NonNull JSONObject r) {
        JSONArray choices = r.optJSONArray("choices");
        if (choices == null || choices.isEmpty()) {
            return "";
        }
        JSONObject message = choices.getJSONObject(0).optJSONObject("message");
        if (message == null) {
            return "";
        }
        Object content = message.opt("content");
        if (content instanceof JSONArray parts) {
            StringBuilder text = new StringBuilder();
            for (Object p : parts) {
                if (p instanceof String s) {
                    text.append(s);
                } else if (p instanceof JSONObject part) {
                    text.append(part.optString("text", ""));
                }
            }
            return text.toString();
        }
        return content instanceof String s ? s : "";
    }

    /** A Chat Completions reply, with the tool calls of its first choice. */
    public static ChatResponse parseChatCompletion(@NonNull JSONObject r, @NonNull Duration duration) {
        List<ToolCall> calls = new ArrayList<>();
        ChatResponse.StopReason stop = null;
        JSONArray choices = r.optJSONArray("choices");
        if (choices != null && !choices.isEmpty()) {
            JSONObject choice = choices.getJSONObject(0);
            JSONObject message = choice.optJSONObject("message");
            JSONArray toolCalls = message != null ? message.optJSONArray("tool_calls") : null;
            if (toolCalls != null) {
                for (Object o : toolCalls) {
                    if (o instanceof JSONObject call && call.optJSONObject("function") != null) {
                        JSONObject f = call.getJSONObject("function");
                        calls.add(new ToolCall(
                                ToolJson.id(call.optString("id", null)),
                                f.optString("name", ""),
                                ToolJson.arguments(f.opt("arguments"))));
                    }
                }
            }
            stop = switch (choice.optString("finish_reason", "")) {
                case "stop" -> ChatResponse.StopReason.END_TURN;
                case "tool_calls", "function_call" -> ChatResponse.StopReason.TOOL_USE;
                case "length" -> ChatResponse.StopReason.MAX_TOKENS;
                case "", "null" -> null;
                default -> ChatResponse.StopReason.OTHER;
            };
            if (!calls.isEmpty()) {
                stop = ChatResponse.StopReason.TOOL_USE;
            }
        }
        JSONObject usage = r.optJSONObject("usage");
        return new ChatResponse(
                chatCompletionText(r),
                r.optString("model", null),
                usage != null && usage.has("prompt_tokens") ? usage.getInt("prompt_tokens") : null,
                usage != null && usage.has("completion_tokens") ? usage.getInt("completion_tokens") : null,
                duration,
                calls,
                stop);
    }

    /** A Chat Completions request. */
    public static JSONObject chatCompletionBody(@CheckForNull String model, @NonNull ChatRequest request) {
        JSONArray messages = new JSONArray();
        if (request.system() != null) {
            messages.add(new JSONObject().element("role", "system").element("content", request.system()));
        }
        for (ChatMessage m : request.messages()) {
            switch (m.role()) {
                case USER ->
                    messages.add(new JSONObject().element("role", "user").element("content", m.content()));
                case ASSISTANT -> {
                    JSONObject a = new JSONObject()
                            .element("role", "assistant")
                            .element("content", m.text() != null ? m.text() : "");
                    if (!m.toolCalls().isEmpty()) {
                        JSONArray calls = new JSONArray();
                        for (ToolCall c : m.toolCalls()) {
                            calls.add(new JSONObject()
                                    .element("id", c.id())
                                    .element("type", "function")
                                    .element(
                                            "function",
                                            new JSONObject()
                                                    .element("name", c.name())
                                                    .element("arguments", c.arguments())));
                        }
                        a.element("tool_calls", calls);
                    }
                    messages.add(a);
                }
                case TOOL ->
                    messages.add(new JSONObject()
                            .element("role", "tool")
                            .element("tool_call_id", m.toolCallId())
                            .element("content", ToolJson.resultWithError(m)));
            }
        }
        JSONObject body = new JSONObject();
        if (model != null) {
            body.element("model", model);
        }
        body.element("messages", messages);
        if (request.maxOutputTokens() != null) {
            body.element("max_tokens", request.maxOutputTokens());
        }
        if (request.temperature() != null) {
            body.element("temperature", request.temperature());
        }
        if (request.json()) {
            body.element("response_format", new JSONObject().element("type", "json_object"));
        }
        if (!request.tools().isEmpty()) {
            body.element("tools", ToolJson.functions(request.tools()));
        }
        return body;
    }
}
