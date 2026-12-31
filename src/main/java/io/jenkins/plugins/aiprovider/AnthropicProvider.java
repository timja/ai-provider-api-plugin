package io.jenkins.plugins.aiprovider;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.util.ComboBoxModel;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/** Claude models through the Anthropic Messages API. */
public class AnthropicProvider extends AiProvider {

    static final String DEFAULT_URL = "https://api.anthropic.com";
    static final int DEFAULT_MAX_TOKENS = 4096;

    private String baseUrl;
    private final String credentialsId;

    /**
     * @param credentialsId a Secret text credential holding an API key, or an {@link AnthropicWorkloadIdentityCredentials}
     */
    @DataBoundConstructor
    public AnthropicProvider(String name, String model, String credentialsId) {
        super(name, model);
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    @DataBoundSetter
    public void setBaseUrl(String baseUrl) {
        this.baseUrl = Util.fixEmptyAndTrim(baseUrl);
    }

    String root() {
        return root(baseUrl);
    }

    /** The API root of a base URL, without {@code /v1}; the Anthropic API for {@code null}. */
    static String root(@CheckForNull String baseUrl) {
        String s = Endpoints.stripTrailingSlashes(baseUrl != null ? baseUrl : DEFAULT_URL);
        return s.endsWith("/v1") ? s.substring(0, s.length() - 3) : s;
    }

    /**
     * Refuses a workload identity credential for an API URL on another server than the credential's API, unless the
     * credential allows that, so that whoever can set a provider's URL cannot collect its access tokens.
     */
    private void checkApi(AnthropicWorkloadIdentityCredentials wif) throws AiProviderException {
        URI provider = URI.create(root());
        URI api = URI.create(wif.apiRoot());
        if (!wif.isAllowOtherBaseUrls() && !sameServer(provider, api)) {
            throw new AiProviderException(Messages.AnthropicProvider_OtherApi(
                    AiDataPolicy.origin(provider), wif.getId(), AiDataPolicy.origin(api)));
        }
    }

    /** Whether two URLs have the same scheme, host and port. */
    static boolean sameServer(URI a, URI b) {
        return a.getScheme() != null
                && a.getHost() != null
                && a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && port(a) == port(b);
    }

    private static int port(URI u) {
        if (u.getPort() != -1) {
            return u.getPort();
        }
        return "http".equalsIgnoreCase(u.getScheme()) ? 80 : 443;
    }

    private Map<String, String> headers() throws IOException, InterruptedException {
        Map<String, String> h = new HashMap<>();
        StandardCredentials c = Secrets.credentials(credentialsId);
        if (c instanceof AnthropicWorkloadIdentityCredentials wif) {
            checkApi(wif);
            h.put("Authorization", "Bearer " + AnthropicFederation.of(wif).accessToken(Duration.ofSeconds(30)));
        } else if (c instanceof StringCredentials key) {
            h.put("x-api-key", key.getSecret().getPlainText());
        } else {
            throw new AiProviderException(Messages.AnthropicProvider_KeyRequired());
        }
        h.put("anthropic-version", "2023-06-01");
        return h;
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    @Override
    public URI endpoint() {
        return URI.create(root());
    }

    @NonNull
    @Override
    protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
        Integer maxTokens = request.maxOutputTokens();
        JSONObject body = new JSONObject()
                .element("model", getModel())
                .element("max_tokens", maxTokens != null ? maxTokens : DEFAULT_MAX_TOKENS)
                .element(
                        "messages",
                        new JSONArray()
                                .element(
                                        new JSONObject().element("role", "user").element("content", request.user())));
        if (request.system() != null) {
            body.element("system", request.system());
        }
        // Current Claude models reject sampling parameters, so request.temperature() is not sent.
        Instant start = Instant.now();
        AiHttp.Response response =
                AiHttp.exchange("Anthropic", URI.create(root() + "/v1/messages"), headers(), body, getTimeout());
        rememberServerLimits(response.headers());
        JSONObject r = response.json();
        StringBuilder text = new StringBuilder();
        JSONArray content = r.optJSONArray("content");
        if (content != null) {
            for (Object o : content) {
                JSONObject block = (JSONObject) o;
                if ("text".equals(block.optString("type"))) {
                    text.append(block.optString("text", ""));
                }
            }
        }
        JSONObject usage = r.optJSONObject("usage");
        return new ChatResponse(
                text.toString(),
                r.optString("model", null),
                usage != null && usage.has("input_tokens") ? usage.getInt("input_tokens") : null,
                usage != null && usage.has("output_tokens") ? usage.getInt("output_tokens") : null,
                Duration.between(start, Instant.now()));
    }

    /** Current Claude models, offered until the live list from {@code /v1/models} can be fetched. */
    static final List<String> SUGGESTED_MODELS =
            List.of("claude-opus-5-6", "claude-sonnet-5-6", "claude-haiku-5-5", "claude-fable-5-2");

    @NonNull
    @Override
    public List<String> suggestedModels() {
        return SUGGESTED_MODELS;
    }

    @NonNull
    @Override
    protected String modelListKey() {
        return root() + "|" + credentialsId;
    }

    @NonNull
    @Override
    public List<String> listModels() throws IOException, InterruptedException {
        return describeModels().stream().map(ModelInfo::id).toList();
    }

    @NonNull
    @Override
    public List<ModelInfo> describeModels() throws IOException, InterruptedException {
        JSONObject r = AiHttp.get(URI.create(root() + "/v1/models?limit=100"), headers(), Duration.ofSeconds(15));
        List<ModelInfo> models = new ArrayList<>();
        JSONArray data = r.optJSONArray("data");
        if (data != null) {
            for (Object o : data) {
                JSONObject m = (JSONObject) o;
                models.add(new ModelInfo(
                        m.getString("id"),
                        Util.fixEmptyAndTrim(m.optString("display_name", null)),
                        m.has("max_input_tokens") ? m.getInt("max_input_tokens") : null));
            }
        }
        return models;
    }

    @Extension
    @Symbol("anthropic")
    public static class DescriptorImpl extends AiProviderDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AnthropicProvider_DisplayName();
        }

        /** API keys, and workload identity federation credentials. */
        @Override
        @POST
        public ListBoxModel doFillCredentialsIdItems(@AncestorInPath Item item, @QueryParameter String credentialsId) {
            return credentialsItems(
                    item, credentialsId, AnthropicWorkloadIdentityCredentials.class, StringCredentials.class);
        }

        @POST
        public ComboBoxModel doFillModelItems(
                @AncestorInPath Item item, @QueryParameter String credentialsId, @QueryParameter String baseUrl) {
            AnthropicProvider p = in(new AnthropicProvider("test", null, credentialsId), item);
            p.setBaseUrl(baseUrl);
            return models(p);
        }

        @POST
        public FormValidation doCheckModel(
                @AncestorInPath Item item,
                @QueryParameter String value,
                @QueryParameter String credentialsId,
                @QueryParameter String baseUrl) {
            AnthropicProvider p = in(new AnthropicProvider("test", null, credentialsId), item);
            p.setBaseUrl(baseUrl);
            return checkModel(p, value);
        }

        @POST
        public FormValidation doTestConnection(
                @AncestorInPath Item item,
                @QueryParameter String name,
                @QueryParameter String model,
                @QueryParameter String credentialsId,
                @QueryParameter String baseUrl,
                @QueryParameter Integer timeoutSeconds) {
            AnthropicProvider p = in(new AnthropicProvider(name, model, credentialsId), item);
            p.setBaseUrl(baseUrl);
            p.setTimeoutSeconds(timeoutSeconds);
            return testConnection(p);
        }
    }
}
