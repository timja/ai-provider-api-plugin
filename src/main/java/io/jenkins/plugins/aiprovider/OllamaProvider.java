package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.util.ComboBoxModel;
import hudson.util.FormValidation;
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
    public String getCredentialsId() {
        return credentialsId;
    }

    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    private Map<String, String> headers() throws AiProviderException {
        String key = AiCredentials.secretText(credentialsId);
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

    @NonNull
    @Override
    protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
        JSONArray messages = new JSONArray();
        if (request.system() != null) {
            messages.add(new JSONObject().element("role", "system").element("content", request.system()));
        }
        messages.add(new JSONObject().element("role", "user").element("content", request.user()));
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
                .element("messages", messages)
                .element("options", options)
                .element("keep_alive", keepAlive != null ? keepAlive : DEFAULT_KEEP_ALIVE);
        if (request.json()) {
            body.element("format", "json");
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
            throw e;
        }
        return new ChatResponse(
                r.optJSONObject("message") != null ? r.getJSONObject("message").optString("content", "") : "",
                r.optString("model", null),
                r.has("prompt_eval_count") ? r.getInt("prompt_eval_count") : null,
                r.has("eval_count") ? r.getInt("eval_count") : null,
                Duration.between(start, Instant.now()));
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
