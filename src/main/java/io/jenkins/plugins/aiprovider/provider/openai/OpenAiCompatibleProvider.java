package io.jenkins.plugins.aiprovider.provider.openai;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.util.ComboBoxModel;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.Secrets;
import io.jenkins.plugins.aiprovider.policy.Endpoints;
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
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * OpenAI, or any server with an OpenAI-compatible Chat Completions API: LM Studio, vLLM, llama.cpp server,
 * LiteLLM, OpenRouter, and Ollama's compatibility layer. Servers and models that only offer the Responses API are
 * called with that one instead.
 */
public class OpenAiCompatibleProvider extends AiProvider {

    static final String OPENAI_URL = "https://api.openai.com/v1";

    /** The OpenAI API a server is called with. */
    public enum ApiType {
        /** {@code POST /chat/completions}, which most compatible servers offer. */
        CHAT_COMPLETIONS,
        /** {@code POST /responses}, for models and gateways that only offer it. Replies are not stored. */
        RESPONSES
    }

    private final String baseUrl;
    private String credentialsId;
    private ApiType apiType;

    @DataBoundConstructor
    public OpenAiCompatibleProvider(String name, String baseUrl, String model) {
        super(name, model);
        this.baseUrl = Util.fixEmptyAndTrim(baseUrl);
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    @Override
    public String getCredentialsId() {
        return credentialsId;
    }

    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    @NonNull
    public ApiType getApiType() {
        return apiType != null ? apiType : ApiType.CHAT_COMPLETIONS;
    }

    @DataBoundSetter
    public void setApiType(ApiType apiType) {
        this.apiType = apiType == ApiType.CHAT_COMPLETIONS ? null : apiType;
    }

    /**
     * The API root that {@code /chat/completions} and {@code /models} are appended to. A URL with only a host
     * (such as {@code http://localhost:1234}) gets {@code /v1}; a URL with a path is used as entered, minus a
     * trailing {@code /chat/completions} or {@code /responses}.
     */
    String apiRoot() {
        if (baseUrl == null) {
            return OPENAI_URL;
        }
        String s = Endpoints.stripTrailingSlashes(baseUrl);
        for (String suffix : new String[] {"/chat/completions", "/responses"}) {
            if (s.endsWith(suffix)) {
                s = s.substring(0, s.length() - suffix.length());
            }
        }
        String path = URI.create(s).getPath();
        if (path == null || path.isEmpty()) {
            s += "/v1";
        }
        return s;
    }

    private Map<String, String> headers() throws AiProviderException {
        Map<String, String> h = new HashMap<>();
        String override = Secrets.apiKeyOverride();
        String key = override != null ? override : Secrets.apiKey(credentialsId);
        if (key != null) {
            h.put("Authorization", "Bearer " + key);
        }
        return h;
    }

    @Override
    public boolean isLocal() {
        return Endpoints.isPrivate(baseUrl);
    }

    @Override
    public URI endpoint() {
        return URI.create(apiRoot());
    }

    @Override
    public boolean supportsConversations() {
        return true;
    }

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
        boolean responses = getApiType() == ApiType.RESPONSES;
        JSONObject body = responses
                ? OpenAiResponses.body(getModel(), request, null, null)
                : OpenAiResponses.chatCompletionBody(getModel(), request);
        Instant start = Instant.now();
        AiHttp.Response response = AiHttp.exchange(
                null,
                URI.create(apiRoot() + (responses ? "/responses" : "/chat/completions")),
                headers(),
                body,
                getTimeout());
        rememberServerLimits(response.headers());
        Duration took = Duration.between(start, Instant.now());
        return responses
                ? OpenAiResponses.parse(response.json(), took)
                : OpenAiResponses.parseChatCompletion(response.json(), took);
    }

    @NonNull
    @Override
    protected String modelListKey() {
        return getBaseUrl() + "|" + getCredentialsId();
    }

    @NonNull
    @Override
    public List<String> listModels() throws IOException, InterruptedException {
        JSONObject r = AiHttp.get(URI.create(apiRoot() + "/models"), headers(), Duration.ofSeconds(15));
        List<String> ids = new ArrayList<>();
        JSONArray data = r.optJSONArray("data");
        if (data != null) {
            for (Object o : data) {
                ids.add(((JSONObject) o).getString("id"));
            }
        }
        return ids;
    }

    @Extension
    @Symbol("openAi")
    public static class DescriptorImpl extends AiProviderDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.OpenAiCompatibleProvider_DisplayName();
        }

        public ListBoxModel doFillApiTypeItems() {
            ListBoxModel m = new ListBoxModel();
            m.add(Messages.OpenAiCompatibleProvider_ChatCompletions(), ApiType.CHAT_COMPLETIONS.name());
            m.add(Messages.OpenAiCompatibleProvider_Responses(), ApiType.RESPONSES.name());
            return m;
        }

        @Restricted(NoExternalUse.class)
        public static ApiType apiType(String value) {
            try {
                return value == null || value.isBlank() ? null : ApiType.valueOf(value);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        @POST
        public ComboBoxModel doFillModelItems(
                @AncestorInPath Item item, @QueryParameter String baseUrl, @QueryParameter String credentialsId) {
            OpenAiCompatibleProvider p = in(new OpenAiCompatibleProvider("test", baseUrl, null), item);
            p.setCredentialsId(credentialsId);
            return models(p);
        }

        @POST
        public FormValidation doCheckModel(
                @AncestorInPath Item item,
                @QueryParameter String value,
                @QueryParameter String baseUrl,
                @QueryParameter String credentialsId) {
            OpenAiCompatibleProvider p = in(new OpenAiCompatibleProvider("test", baseUrl, null), item);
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
                @QueryParameter String apiType,
                @QueryParameter Integer timeoutSeconds) {
            OpenAiCompatibleProvider p = in(new OpenAiCompatibleProvider(name, baseUrl, model), item);
            p.setCredentialsId(credentialsId);
            p.setApiType(apiType(apiType));
            p.setTimeoutSeconds(timeoutSeconds);
            return testConnection(p);
        }
    }
}
