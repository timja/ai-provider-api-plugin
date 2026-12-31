package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.util.ComboBoxModel;
import hudson.util.FormValidation;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
 * Google Gemini models through the Gemini API ({@code generateContent}), at Google or at a server that offers the
 * same API, such as a gateway in front of it.
 */
public class GeminiProvider extends AiProvider {

    static final String DEFAULT_URL = "https://generativelanguage.googleapis.com/v1beta";

    private String baseUrl;
    private final String credentialsId;

    /**
     * @param credentialsId a Secret text credential holding the Gemini API key
     */
    @DataBoundConstructor
    public GeminiProvider(String name, String model, String credentialsId) {
        super(name, model);
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    /** The API root that {@code /models/…} is appended to; Google's if not set. */
    @DataBoundSetter
    public void setBaseUrl(String baseUrl) {
        this.baseUrl = Util.fixEmptyAndTrim(baseUrl);
    }

    String root() {
        return Endpoints.stripTrailingSlashes(baseUrl != null ? baseUrl : DEFAULT_URL);
    }

    /** The model ID without the {@code models/} the API puts in front of it. */
    static String modelId(String model) {
        return model != null && model.startsWith("models/") ? model.substring("models/".length()) : model;
    }

    private Map<String, String> headers() throws AiProviderException {
        String key = AiCredentials.secretText(credentialsId);
        return key == null ? Map.of() : Map.of("x-goog-api-key", key);
    }

    @Override
    public boolean isLocal() {
        return baseUrl != null && Endpoints.isPrivate(baseUrl);
    }

    @Override
    public URI endpoint() {
        return URI.create(root());
    }

    @NonNull
    @Override
    protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
        JSONObject body = new JSONObject()
                .element(
                        "contents",
                        new JSONArray()
                                .element(new JSONObject()
                                        .element("role", "user")
                                        .element("parts", parts(request.user()))));
        if (request.system() != null) {
            body.element("systemInstruction", new JSONObject().element("parts", parts(request.system())));
        }
        JSONObject config = new JSONObject();
        if (request.maxOutputTokens() != null) {
            config.element("maxOutputTokens", request.maxOutputTokens());
        }
        if (request.temperature() != null) {
            config.element("temperature", request.temperature());
        }
        if (request.json()) {
            config.element("responseMimeType", "application/json");
        }
        if (!config.isEmpty()) {
            body.element("generationConfig", config);
        }
        String model = URLEncoder.encode(modelId(getModel()), StandardCharsets.UTF_8);
        Instant start = Instant.now();
        JSONObject r = AiHttp.exchange(
                        "Gemini",
                        URI.create(root() + "/models/" + model + ":generateContent"),
                        headers(),
                        body,
                        getTimeout())
                .json();
        JSONObject feedback = r.optJSONObject("promptFeedback");
        if (feedback != null && feedback.optString("blockReason", null) != null) {
            throw new AiProviderException("Gemini blocked the request: " + feedback.getString("blockReason"));
        }
        StringBuilder text = new StringBuilder();
        JSONArray candidates = r.optJSONArray("candidates");
        if (candidates != null && !candidates.isEmpty()) {
            JSONObject content = candidates.getJSONObject(0).optJSONObject("content");
            JSONArray parts = content != null ? content.optJSONArray("parts") : null;
            if (parts != null) {
                for (Object o : parts) {
                    JSONObject part = (JSONObject) o;
                    if (!part.optBoolean("thought")) {
                        text.append(part.optString("text", ""));
                    }
                }
            }
        }
        JSONObject usage = r.optJSONObject("usageMetadata");
        return new ChatResponse(
                text.toString(),
                r.optString("modelVersion", null),
                usage != null && usage.has("promptTokenCount") ? usage.getInt("promptTokenCount") : null,
                usage != null && usage.has("candidatesTokenCount") ? usage.getInt("candidatesTokenCount") : null,
                Duration.between(start, Instant.now()));
    }

    private static JSONArray parts(String text) {
        return new JSONArray().element(new JSONObject().element("text", text));
    }

    @NonNull
    @Override
    protected String modelListKey() {
        return baseUrl + "|" + credentialsId;
    }

    @NonNull
    @Override
    public List<String> listModels() throws IOException, InterruptedException {
        return describeModels().stream().map(ModelInfo::id).toList();
    }

    @NonNull
    @Override
    public List<ModelInfo> describeModels() throws IOException, InterruptedException {
        JSONObject r = AiHttp.get(URI.create(root() + "/models?pageSize=1000"), headers(), Duration.ofSeconds(15));
        List<ModelInfo> models = new ArrayList<>();
        JSONArray list = r.optJSONArray("models");
        if (list != null) {
            for (Object o : list) {
                JSONObject m = (JSONObject) o;
                JSONArray methods = m.optJSONArray("supportedGenerationMethods");
                if (methods != null && !methods.contains("generateContent")) {
                    continue;
                }
                models.add(new ModelInfo(
                        modelId(m.getString("name")),
                        m.optString("displayName", null),
                        m.has("inputTokenLimit") ? m.getInt("inputTokenLimit") : null));
            }
        }
        return models;
    }

    @NonNull
    @Override
    public List<String> suggestedModels() {
        return List.of("gemini-3.6-flash", "gemini-3.6-pro");
    }

    @Extension
    @Symbol("gemini")
    public static class DescriptorImpl extends AiProviderDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.GeminiProvider_DisplayName();
        }

        public String getDefaultBaseUrl() {
            return DEFAULT_URL;
        }

        @POST
        public ComboBoxModel doFillModelItems(
                @AncestorInPath Item item, @QueryParameter String baseUrl, @QueryParameter String credentialsId) {
            GeminiProvider p = in(new GeminiProvider("test", null, credentialsId), item);
            p.setBaseUrl(baseUrl);
            return models(p);
        }

        @POST
        public FormValidation doCheckModel(
                @AncestorInPath Item item,
                @QueryParameter String value,
                @QueryParameter String baseUrl,
                @QueryParameter String credentialsId) {
            GeminiProvider p = in(new GeminiProvider("test", null, credentialsId), item);
            p.setBaseUrl(baseUrl);
            return checkModel(p, value);
        }

        @POST
        public FormValidation doTestConnection(
                @AncestorInPath Item item,
                @QueryParameter String name,
                @QueryParameter String baseUrl,
                @QueryParameter String model,
                @QueryParameter String credentialsId,
                @QueryParameter Integer timeoutSeconds) {
            GeminiProvider p = in(new GeminiProvider(name, model, credentialsId), item);
            p.setBaseUrl(baseUrl);
            p.setTimeoutSeconds(timeoutSeconds);
            return testConnection(p);
        }
    }
}
