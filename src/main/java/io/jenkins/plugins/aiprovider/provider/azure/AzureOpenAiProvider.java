package io.jenkins.plugins.aiprovider.provider.azure;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.AiCredentials;
import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.Secrets;
import io.jenkins.plugins.aiprovider.policy.Endpoints;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider.ApiType;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiResponses;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * A model deployed in Azure OpenAI or Microsoft Foundry, authenticated with an API key or, with the Azure Credentials
 * plugin, a managed identity or service principal.
 *
 * <p>The {@linkplain #getModel() model} is the deployment name. Chat Completions requests go to
 * {@code /openai/deployments/<deployment>/chat/completions?api-version=…}; Responses requests to the v1 API,
 * {@code /openai/v1/responses}, which needs no API version.</p>
 */
public class AzureOpenAiProvider extends AiProvider {

    static final String DEFAULT_API_VERSION = "2025-01-01-preview";
    static final String AZURE_CREDENTIALS_PLUGIN = "azure-credentials";

    private final String endpoint;
    private final String credentialsId;
    private String apiVersion;
    private ApiType apiType;
    private String reasoningEffort;
    private String verbosity;

    /**
     * @param endpoint the resource endpoint, such as {@code https://my-resource.openai.azure.com}
     * @param model the deployment name
     * @param credentialsId a Secret text credential holding an API key, or a credential of the Azure Credentials
     *     plugin, such as a managed identity
     */
    @DataBoundConstructor
    public AzureOpenAiProvider(String name, String endpoint, String model, String credentialsId) {
        super(name, model);
        this.endpoint = Util.fixEmptyAndTrim(endpoint);
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    public String getEndpoint() {
        return endpoint;
    }

    @Override
    public String getCredentialsId() {
        return credentialsId;
    }

    /** The {@code api-version} of Chat Completions requests; a recent one if not set. */
    public String getApiVersion() {
        return apiVersion;
    }

    @DataBoundSetter
    public void setApiVersion(String apiVersion) {
        this.apiVersion = Util.fixEmptyAndTrim(apiVersion);
    }

    @NonNull
    public ApiType getApiType() {
        return apiType != null ? apiType : ApiType.CHAT_COMPLETIONS;
    }

    @DataBoundSetter
    public void setApiType(ApiType apiType) {
        this.apiType = apiType == ApiType.CHAT_COMPLETIONS ? null : apiType;
    }

    /** The {@code reasoning.effort} sent with Responses requests, or {@code null} for the model's default. */
    public String getReasoningEffort() {
        return reasoningEffort;
    }

    @DataBoundSetter
    public void setReasoningEffort(String reasoningEffort) {
        this.reasoningEffort = Util.fixEmptyAndTrim(reasoningEffort);
    }

    /** The {@code text.verbosity} sent with Responses requests, or {@code null} for the model's default. */
    public String getVerbosity() {
        return verbosity;
    }

    @DataBoundSetter
    public void setVerbosity(String verbosity) {
        this.verbosity = Util.fixEmptyAndTrim(verbosity);
    }

    String root() {
        if (endpoint == null) {
            throw new IllegalArgumentException(Messages.AzureOpenAiProvider_EndpointRequired());
        }
        String s = Endpoints.stripTrailingSlashes(endpoint);
        for (String suffix : new String[] {"/openai/v1", "/openai"}) {
            if (s.endsWith(suffix)) {
                s = s.substring(0, s.length() - suffix.length());
            }
        }
        return s;
    }

    URI chatUri() {
        if (getApiType() == ApiType.RESPONSES) {
            return URI.create(root() + "/openai/v1/responses");
        }
        return URI.create(root() + "/openai/deployments/" + URLEncoder.encode(getModel(), StandardCharsets.UTF_8)
                + "/chat/completions?api-version="
                + URLEncoder.encode(apiVersion != null ? apiVersion : DEFAULT_API_VERSION, StandardCharsets.UTF_8));
    }

    private Map<String, String> headers(URI uri) throws AiProviderException {
        String override = Secrets.apiKeyOverride();
        if (override != null) {
            Map<String, String> h = new HashMap<>();
            h.put("api-key", override);
            return h;
        }
        if (credentialsId == null) {
            throw new AiProviderException(Messages.AzureOpenAiProvider_CredentialsRequired());
        }
        Map<String, String> h = new HashMap<>();
        StringCredentials key = AiCredentials.find(credentialsId, StringCredentials.class);
        if (key != null) {
            h.put("api-key", key.getSecret().getPlainText());
            return h;
        }
        StandardCredentials identity = azureCredentialsInstalled() ? AzureEntraToken.find(credentialsId) : null;
        if (identity == null) {
            throw new AiProviderException(
                    AiCredentials.get(credentialsId) == null
                            ? Messages.AzureOpenAiProvider_CredentialsRequired()
                            : Messages.AzureOpenAiProvider_WrongCredentials(credentialsId));
        }
        h.put("Authorization", "Bearer " + AzureEntraToken.request(identity, uri));
        return h;
    }

    static boolean azureCredentialsInstalled() {
        Jenkins j = Jenkins.getInstanceOrNull();
        return j != null && j.getPlugin(AZURE_CREDENTIALS_PLUGIN) != null;
    }

    @Override
    public boolean isLocal() {
        return Endpoints.isPrivate(endpoint);
    }

    @Override
    public URI endpoint() {
        return endpoint == null ? null : URI.create(root());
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
                ? OpenAiResponses.body(getModel(), request, reasoningEffort, verbosity)
                : OpenAiResponses.chatCompletionBody(null, request);
        URI uri = chatUri();
        Instant start = Instant.now();
        AiHttp.Response response = AiHttp.exchange("Azure OpenAI", uri, headers(uri), body, getTimeout());
        rememberServerLimits(response.headers());
        Duration took = Duration.between(start, Instant.now());
        return responses
                ? OpenAiResponses.parse(response.json(), took)
                : OpenAiResponses.parseChatCompletion(response.json(), took);
    }

    /** Azure has no data-plane list of deployments, so the deployment is checked by Test connection only. */
    @NonNull
    @Override
    public List<String> listModels() {
        return List.of();
    }

    @Extension
    @Symbol("azureOpenAi")
    public static class DescriptorImpl extends AiProviderDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AzureOpenAiProvider_DisplayName();
        }

        public String getDefaultApiVersion() {
            return DEFAULT_API_VERSION;
        }

        /** Secret text credentials, and the Azure Credentials plugin's when it is installed. */
        @POST
        @Override
        public ListBoxModel doFillCredentialsIdItems(@AncestorInPath Item item, @QueryParameter String credentialsId) {
            if (azureCredentialsInstalled()) {
                return AzureEntraToken.credentialsItems(item, credentialsId);
            }
            return super.doFillCredentialsIdItems(item, credentialsId);
        }

        public ListBoxModel doFillApiTypeItems() {
            return new OpenAiCompatibleProvider.DescriptorImpl().doFillApiTypeItems();
        }

        @POST
        public FormValidation doCheckEndpoint(@QueryParameter String value) {
            return Util.fixEmptyAndTrim(value) == null
                    ? FormValidation.error(Messages.AzureOpenAiProvider_EndpointRequired())
                    : FormValidation.ok();
        }

        @POST
        public FormValidation doCheckModel(@QueryParameter String value) {
            return Util.fixEmptyAndTrim(value) == null
                    ? FormValidation.error(Messages.AzureOpenAiProvider_DeploymentRequired())
                    : FormValidation.ok();
        }

        @POST
        public FormValidation doTestConnection(
                @AncestorInPath Item item,
                @QueryParameter String name,
                @QueryParameter String endpoint,
                @QueryParameter String model,
                @QueryParameter String credentialsId,
                @QueryParameter String apiVersion,
                @QueryParameter String apiType,
                @QueryParameter String reasoningEffort,
                @QueryParameter String verbosity,
                @QueryParameter Integer timeoutSeconds) {
            AzureOpenAiProvider p = in(new AzureOpenAiProvider(name, endpoint, model, credentialsId), item);
            p.setApiVersion(apiVersion);
            p.setApiType(OpenAiCompatibleProvider.DescriptorImpl.apiType(apiType));
            p.setReasoningEffort(reasoningEffort);
            p.setVerbosity(verbosity);
            p.setTimeoutSeconds(timeoutSeconds);
            return testConnection(p);
        }
    }
}
