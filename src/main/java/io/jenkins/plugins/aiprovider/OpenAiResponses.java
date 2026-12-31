package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

/**
 * Requests and replies of the OpenAI Responses API ({@code POST /responses}), which some models and gateways offer
 * instead of Chat Completions. Replies are not stored at the provider.
 */
final class OpenAiResponses {

    private OpenAiResponses() {}

    /**
     * @param reasoningEffort the {@code reasoning.effort} to send, or {@code null} for the model's default
     * @param verbosity the {@code text.verbosity} to send, or {@code null} for the model's default
     */
    static JSONObject body(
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
        body.element("input", request.user());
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

    static ChatResponse parse(@NonNull JSONObject r, @NonNull Duration duration) throws AiProviderException {
        Object error = r.opt("error");
        if (error instanceof JSONObject e && e.optString("message", null) != null) {
            throw new AiProviderException("The Responses API returned an error: " + e.getString("message"));
        }
        StringBuilder text = new StringBuilder();
        if (r.opt("output_text") instanceof String s) {
            text.append(s);
        } else {
            JSONArray output = r.optJSONArray("output");
            if (output != null) {
                for (Object o : output) {
                    if (o instanceof JSONObject item && "message".equals(item.optString("type"))) {
                        JSONArray content = item.optJSONArray("content");
                        if (content != null) {
                            for (Object c : content) {
                                if (c instanceof JSONObject part && "output_text".equals(part.optString("type"))) {
                                    text.append(part.optString("text", ""));
                                }
                            }
                        }
                    }
                }
            }
        }
        JSONObject usage = r.optJSONObject("usage");
        return new ChatResponse(
                text.toString(),
                r.optString("model", null),
                usage != null && usage.has("input_tokens") ? usage.getInt("input_tokens") : null,
                usage != null && usage.has("output_tokens") ? usage.getInt("output_tokens") : null,
                duration);
    }

    /** The text of a Chat Completions reply, whose content is a string or a list of parts. */
    @NonNull
    static String chatCompletionText(@NonNull JSONObject r) {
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

    /** A Chat Completions reply. */
    static ChatResponse parseChatCompletion(@NonNull JSONObject r, @NonNull Duration duration) {
        JSONObject usage = r.optJSONObject("usage");
        return new ChatResponse(
                chatCompletionText(r),
                r.optString("model", null),
                usage != null && usage.has("prompt_tokens") ? usage.getInt("prompt_tokens") : null,
                usage != null && usage.has("completion_tokens") ? usage.getInt("completion_tokens") : null,
                duration);
    }

    /** A Chat Completions request. */
    static JSONObject chatCompletionBody(@CheckForNull String model, @NonNull ChatRequest request) {
        JSONArray messages = new JSONArray();
        if (request.system() != null) {
            messages.add(new JSONObject().element("role", "system").element("content", request.system()));
        }
        messages.add(new JSONObject().element("role", "user").element("content", request.user()));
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
        return body;
    }
}
