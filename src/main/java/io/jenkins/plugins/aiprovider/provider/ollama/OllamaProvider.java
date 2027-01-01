package io.jenkins.plugins.aiprovider.provider.ollama;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.util.ComboBoxModel;
import hudson.util.FormValidation;
import io.jenkins.plugins.aiprovider.AiCredentials;
import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiLimitException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiProviderUnavailableException;
import io.jenkins.plugins.aiprovider.AiToolsNotSupportedException;
import io.jenkins.plugins.aiprovider.ChatMessage;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.Secrets;
import io.jenkins.plugins.aiprovider.ToolCall;
import io.jenkins.plugins.aiprovider.policy.Endpoints;
import io.jenkins.plugins.aiprovider.provider.ToolJson;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * A model served by Ollama, through its native API so that the context window and keep-alive can be set.
 * Ollama otherwise uses a small default context and silently drops the start of longer prompts.
 */
public class OllamaProvider extends AiProvider {

    static final String DEFAULT_URL = "http://localhost:11434";
    static final int DEFAULT_CONTEXT_LENGTH = 8192;
    static final String DEFAULT_KEEP_ALIVE = "30m";

    private final String baseUrl;
    private String credentialsId;
    private Integer contextLength;
    private String keepAlive;

    @DataBoundConstructor
    public OllamaProvider(String name, String baseUrl, String model) {
        super(name, model);
        this.baseUrl = Util.fixEmptyAndTrim(baseUrl);
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    /** A Secret text credential sent as a bearer token, for a server behind a proxy that asks for one. */
    @Override
    public String getCredentialsId() {
        return credentialsId;
    }

    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    private Map<String, String> headers() throws AiProviderException {
        String override = Secrets.apiKeyOverride();
        String key = override != null ? override : AiCredentials.secretText(credentialsId);
        return key == null ? Map.of() : Map.of("Authorization", "Bearer " + key);
    }

    public Integer getContextLength() {
        return contextLength;
    }

    @DataBoundSetter
    public void setContextLength(Integer contextLength) {
        this.contextLength = contextLength == null || contextLength <= 0 ? null : contextLength;
    }

    public String getKeepAlive() {
        return keepAlive;
    }

    @DataBoundSetter
    public void setKeepAlive(String keepAlive) {
        this.keepAlive = Util.fixEmptyAndTrim(keepAlive);
    }

    int effectiveContextLength() {
        return contextLength != null ? contextLength : DEFAULT_CONTEXT_LENGTH;
    }

    /** What {@link #detect} found at a URL. */
    public enum Detected {
        /** An Ollama server: use an {@link OllamaProvider}. */
        OLLAMA,
        /** A server that answered but is not Ollama, such as one with only an OpenAI-compatible API. */
        OTHER,
        /**
         * It could not be told: the server could not be reached, did not answer in time, failed, or the data sharing
         * settings do not allow connecting to it. Guess from the URL, such as port 11434 for Ollama.
         */
        UNKNOWN
    }

    /** How long {@link #detect} waits for each reply. */
    static final Duration DETECT_TIMEOUT = Duration.ofSeconds(3);

    /**
     * Whether a server is Ollama, for a migration that has only a URL, whatever its port: it asks for
     * {@code /api/version}, then {@code /api/tags}, which only Ollama answers, through {@link AiHttp} and so within
     * the data sharing settings, waiting a few seconds for each.
     *
     * @param url the server's URL, with or without {@code /v1} or {@code /api} on the end
     */
    @NonNull
    public static Detected detect(@NonNull String url) throws InterruptedException {
        String root = new OllamaProvider("detect", url, null).root();
        boolean answered = false;
        for (String path : new String[] {"/api/version", "/api/tags"}) {
            try {
                JSONObject r = AiHttp.get(URI.create(root + path), Map.of(), DETECT_TIMEOUT);
                if (r.opt("version") instanceof String || r.opt("models") instanceof JSONArray) {
                    return Detected.OLLAMA;
                }
                answered = true;
            } catch (AiLimitException | AiProviderUnavailableException e) {
                // Refused by the data sharing settings or a limit, unreachable, too slow, or a server error.
                return answered ? Detected.OTHER : Detected.UNKNOWN;
            } catch (AiProviderException e) {
                // An HTTP error such as 404, or a reply that is not JSON: the server is there but not Ollama.
                answered = true;
            } catch (IOException | IllegalArgumentException e) {
                return answered ? Detected.OTHER : Detected.UNKNOWN;
            }
        }
        return Detected.OTHER;
    }

    /** The server root, accepting a URL entered with {@code /v1} or {@code /api} on the end. */
    String root() {
        String s = Endpoints.stripTrailingSlashes(baseUrl != null ? baseUrl : DEFAULT_URL);
        for (String suffix : new String[] {"/v1", "/api"}) {
            if (s.endsWith(suffix)) {
                s = s.substring(0, s.length() - suffix.length());
            }
        }
        return s;
    }

    @Override
    public boolean isLocal() {
        return baseUrl == null || Endpoints.isPrivate(baseUrl);
    }

    @Override
    public URI endpoint() {
        return URI.create(root());
    }

    @Override
    public boolean supportsConversations() {
        return true;
    }

    /** Ollama's API can; the model must too, and Ollama refuses tools for one that cannot. */
    @Override
    public boolean supportsTools() {
        return true;
    }

    @Override
    public boolean supportsApiKeyOverride() {
        return true;
    }

    @NonNull
    @Override
    protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
        JSONObject options = new JSONObject().element("num_ctx", effectiveContextLength());
        if (request.maxOutputTokens() != null) {
            options.element("num_predict", request.maxOutputTokens());
        }
        if (request.temperature() != null) {
            options.element("temperature", request.temperature());
        }
        JSONObject body = new JSONObject()
                .element("model", getModel())
                .element("stream", false)
                .element("messages", messages(request))
                .element("options", options)
                .element("keep_alive", keepAlive != null ? keepAlive : DEFAULT_KEEP_ALIVE);
        if (request.json()) {
            body.element("format", "json");
        }
        if (!request.tools().isEmpty()) {
            body.element("tools", ToolJson.functions(request.tools()));
        }
        Instant start = Instant.now();
        JSONObject r;
        try {
            r = AiHttp.exchange("Ollama", URI.create(root() + "/api/chat"), headers(), body, getTimeout())
                    .json();
        } catch (AiProviderException e) {
            if (e.getStatus() == 404 && e.getMessage().contains("not found")) {
                throw new AiProviderException(Messages.OllamaProvider_ModelNotPulled(getModel()), 404, e);
            }
            if (e.getStatus() == 400 && e.getMessage().contains("does not support tools")) {
                throw new AiToolsNotSupportedException(Messages.OllamaProvider_NoTools(getModel()));
            }
            throw e;
        }
        return parse(r, Duration.between(start, Instant.now()));
    }

    /** The conversation as {@code /api/chat} messages, whose tool call arguments are objects. */
    static JSONArray messages(ChatRequest request) {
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
                                    .element(
                                            "function",
                                            new JSONObject()
                                                    .element("name", c.name())
                                                    .element("arguments", ToolJson.object(c.arguments()))));
                        }
                        a.element("tool_calls", calls);
                    }
                    messages.add(a);
                }
                case TOOL ->
                    messages.add(new JSONObject()
                            .element("role", "tool")
                            .element("tool_name", m.toolName())
                            .element("tool_call_id", m.toolCallId())
                            .element("content", ToolJson.resultWithError(m)));
            }
        }
        return messages;
    }

    static ChatResponse parse(JSONObject r, Duration duration) {
        JSONObject message = r.optJSONObject("message");
        List<ToolCall> calls = new ArrayList<>();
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
        ChatResponse.StopReason stop = switch (r.optString("done_reason", "")) {
            case "stop" -> calls.isEmpty() ? ChatResponse.StopReason.END_TURN : ChatResponse.StopReason.TOOL_USE;
            case "length" -> ChatResponse.StopReason.MAX_TOKENS;
            case "", "null" -> null;
            default -> ChatResponse.StopReason.OTHER;
        };
        return new ChatResponse(
                message != null ? message.optString("content", "") : "",
                r.optString("model", null),
                r.has("prompt_eval_count") ? r.getInt("prompt_eval_count") : null,
                r.has("eval_count") ? r.getInt("eval_count") : null,
                duration,
                calls,
                stop);
    }

    @NonNull
    @Override
    protected String modelListKey() {
        return baseUrl + "|" + credentialsId;
    }

    @NonNull
    @Override
    public List<String> listModels() throws IOException, InterruptedException {
        JSONObject r = AiHttp.get(URI.create(root() + "/api/tags"), headers(), Duration.ofSeconds(15));
        List<String> names = new ArrayList<>();
        JSONArray models = r.optJSONArray("models");
        if (models != null) {
            for (Object o : models) {
                names.add(((JSONObject) o).getString("name"));
            }
        }
        return names;
    }

    @Extension
    @Symbol("ollama")
    public static class DescriptorImpl extends AiProviderDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.OllamaProvider_DisplayName();
        }

        public String getDefaultBaseUrl() {
            return DEFAULT_URL;
        }

        public int getDefaultContextLength() {
            return DEFAULT_CONTEXT_LENGTH;
        }

        public String getDefaultKeepAlive() {
            return DEFAULT_KEEP_ALIVE;
        }

        @POST
        public ComboBoxModel doFillModelItems(
                @AncestorInPath Item item, @QueryParameter String baseUrl, @QueryParameter String credentialsId) {
            OllamaProvider p = in(new OllamaProvider("test", baseUrl, null), item);
            p.setCredentialsId(credentialsId);
            return models(p);
        }

        @POST
        public FormValidation doCheckModel(
                @AncestorInPath Item item,
                @QueryParameter String value,
                @QueryParameter String baseUrl,
                @QueryParameter String credentialsId) {
            OllamaProvider p = in(new OllamaProvider("test", baseUrl, null), item);
            p.setCredentialsId(credentialsId);
            return checkModel(p, value);
        }

        @POST
        public FormValidation doTestConnection(
                @AncestorInPath Item item,
                @QueryParameter String name,
                @QueryParameter String baseUrl,
                @QueryParameter String model,
                @QueryParameter String credentialsId,
                @QueryParameter Integer contextLength,
                @QueryParameter String keepAlive,
                @QueryParameter Integer timeoutSeconds) {
            OllamaProvider p = in(new OllamaProvider(name, baseUrl, model), item);
            p.setCredentialsId(credentialsId);
            p.setContextLength(contextLength);
            p.setKeepAlive(keepAlive);
            p.setTimeoutSeconds(timeoutSeconds);
            return testConnection(p);
        }

        @Override
        protected String missingModel(AiProvider provider, List<String> models) {
            return Messages.OllamaProvider_ModelNotPulled(provider.getModel());
        }
    }
}
