package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.ExtensionPoint;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.limits.AiLimits;
import io.jenkins.plugins.aiprovider.limits.AiUsage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.time.Duration;
import java.util.List;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * A configured connection to a model: where it is, which model, and how to authenticate.
 * Administrators configure providers once under Manage Jenkins › AI; plugins look them up by name through
 * {@link AiProviders} and call {@link #chat(ChatRequest)}.
 *
 * <p>Implementations add a {@link AiProviderDescriptor} and a {@code config.jelly}.</p>
 */
public abstract class AiProvider extends AbstractDescribableImpl<AiProvider> implements ExtensionPoint {

    private String name;
    private final String model;
    private Integer timeoutSeconds;
    private Integer maxConcurrentRequests;
    private Integer requestsPerHour;
    private Integer tokensPerHour;
    /** Stored inverted so that configurations saved before the switch existed load as turned on. */
    private boolean disabled;

    private Long requestsPerMonth;
    private Long tokensPerMonth;
    private Double inputPricePerMillion;
    private Double outputPricePerMillion;
    private Double costPerMonth;

    private Long requestsPerDay;
    private Long tokensPerDay;
    private Double costPerDay;

    /** The full name of the folder that defines this provider, or {@code null} for one on the AI page. */
    @CheckForNull
    private transient volatile String folder;

    protected AiProvider(String name, String model) {
        this.name = Util.fixEmptyAndTrim(name);
        this.model = Util.fixEmptyAndTrim(model);
    }

    /**
     * @return the name that plugins and Configuration as Code use to refer to this provider
     */
    public String getName() {
        return name;
    }

    /** Renames a provider being added, whose name another provider has. */
    @Restricted(NoExternalUse.class)
    public void setName(@NonNull String name) {
        this.name = name;
    }

    /**
     * @return the ID of the credential the provider authenticates with, or {@code null} for none. Providers with a
     *     credential override it.
     */
    @CheckForNull
    public String getCredentialsId() {
        return null;
    }

    /**
     * What {@link AiProviderConfiguration#findOrAdd} compares besides the type, endpoint and model: by default the
     * {@linkplain #getCredentialsId() credential}. A provider whose identity depends on more overrides it.
     */
    @CheckForNull
    protected String identityKey() {
        return getCredentialsId();
    }

    /**
     * @return the {@linkplain hudson.model.Item#getFullName() full name} of the folder that defines this provider,
     *     or {@code null} for a provider under Manage Jenkins › AI
     */
    @CheckForNull
    public String getFolder() {
        return folder;
    }

    @Restricted(NoExternalUse.class)
    public void setFolder(@CheckForNull String folder) {
        this.folder = folder;
    }

    /**
     * @return the name with the folder that defines the provider in front, such as {@code team-a/local}; the
     *     {@linkplain #getName() name} alone for a provider under Manage Jenkins › AI. Usage, limits and replies
     *     use this name.
     */
    public String getQualifiedName() {
        String f = folder;
        return f == null || name == null ? name : f + "/" + name;
    }

    public String getModel() {
        return model;
    }

    @CheckForNull
    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    @DataBoundSetter
    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds == null || timeoutSeconds <= 0 ? null : timeoutSeconds;
    }

    /**
     * @return the configured limit on requests sent at once, or {@code null} for the default
     */
    @CheckForNull
    public Integer getMaxConcurrentRequests() {
        return maxConcurrentRequests;
    }

    @DataBoundSetter
    public void setMaxConcurrentRequests(Integer maxConcurrentRequests) {
        this.maxConcurrentRequests = positive(maxConcurrentRequests);
    }

    /**
     * @return how many requests may be sent at once: the configured limit, or 1 for a model on this machine or
     *     a private network, which usually answers one request at a time, and 4 otherwise
     */
    public int getEffectiveMaxConcurrentRequests() {
        return maxConcurrentRequests != null ? maxConcurrentRequests : isLocal() ? 1 : 4;
    }

    /**
     * @return the most requests allowed in any hour, or {@code null} for no limit
     */
    @CheckForNull
    public Integer getRequestsPerHour() {
        return requestsPerHour;
    }

    @DataBoundSetter
    public void setRequestsPerHour(Integer requestsPerHour) {
        this.requestsPerHour = positive(requestsPerHour);
    }

    /**
     * @return the most input and output tokens, as the server reports them, allowed in any hour, or {@code null}
     *     for no limit
     */
    @CheckForNull
    public Integer getTokensPerHour() {
        return tokensPerHour;
    }

    @DataBoundSetter
    public void setTokensPerHour(Integer tokensPerHour) {
        this.tokensPerHour = positive(tokensPerHour);
    }

    /**
     * @return false if an administrator turned the provider off. Its settings are kept, but requests to it are
     *     refused with an {@link AiLimitException} whose reason is
     *     {@link AiLimitException.Reason#DISABLED DISABLED}, so a {@linkplain AiProviders#chat fallback} moves on.
     */
    public boolean isEnabled() {
        return !disabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.disabled = !enabled;
    }

    /**
     * @return the most requests sent to the provider in a calendar month, or {@code null} for no limit
     */
    @CheckForNull
    public Long getRequestsPerMonth() {
        return requestsPerMonth;
    }

    @DataBoundSetter
    public void setRequestsPerMonth(Long requestsPerMonth) {
        this.requestsPerMonth = positive(requestsPerMonth);
    }

    /**
     * @return the most input and output tokens, as the server reports them, in a calendar month, or {@code null}
     *     for no limit
     */
    @CheckForNull
    public Long getTokensPerMonth() {
        return tokensPerMonth;
    }

    @DataBoundSetter
    public void setTokensPerMonth(Long tokensPerMonth) {
        this.tokensPerMonth = positive(tokensPerMonth);
    }

    /**
     * @return the price of a million input tokens, used to estimate spend, or {@code null} if not set.
     *     It has no currency; it is in whatever unit {@link #getCostPerMonth()} uses.
     */
    @CheckForNull
    public Double getInputPricePerMillion() {
        return inputPricePerMillion;
    }

    @DataBoundSetter
    public void setInputPricePerMillion(Double inputPricePerMillion) {
        this.inputPricePerMillion = notNegative(inputPricePerMillion);
    }

    /**
     * @return the price of a million output tokens, used to estimate spend, or {@code null} if not set
     */
    @CheckForNull
    public Double getOutputPricePerMillion() {
        return outputPricePerMillion;
    }

    @DataBoundSetter
    public void setOutputPricePerMillion(Double outputPricePerMillion) {
        this.outputPricePerMillion = notNegative(outputPricePerMillion);
    }

    /**
     * @return the most estimated spend in a calendar month, from the token prices, or {@code null} for no limit
     */
    @CheckForNull
    public Double getCostPerMonth() {
        return costPerMonth;
    }

    @DataBoundSetter
    public void setCostPerMonth(Double costPerMonth) {
        Double c = notNegative(costPerMonth);
        this.costPerMonth = c == null || c == 0 ? null : c;
    }

    /**
     * @return the most requests sent to the provider in a calendar day, or {@code null} for no limit
     */
    @CheckForNull
    public Long getRequestsPerDay() {
        return requestsPerDay;
    }

    @DataBoundSetter
    public void setRequestsPerDay(Long requestsPerDay) {
        this.requestsPerDay = positive(requestsPerDay);
    }

    /**
     * @return the most input and output tokens, as the server reports them, in a calendar day, or {@code null} for
     *     no limit
     */
    @CheckForNull
    public Long getTokensPerDay() {
        return tokensPerDay;
    }

    @DataBoundSetter
    public void setTokensPerDay(Long tokensPerDay) {
        this.tokensPerDay = positive(tokensPerDay);
    }

    /**
     * @return the most estimated spend in a calendar day, from the token prices, or {@code null} for no limit
     */
    @CheckForNull
    public Double getCostPerDay() {
        return costPerDay;
    }

    @DataBoundSetter
    public void setCostPerDay(Double costPerDay) {
        Double c = notNegative(costPerDay);
        this.costPerDay = c == null || c == 0 ? null : c;
    }

    /**
     * @return whether a price is set for input or output tokens, so spend can be estimated
     */
    public boolean hasPrices() {
        return inputPricePerMillion != null || outputPricePerMillion != null;
    }

    /**
     * @return the estimated cost of the tokens with this provider's prices; unset prices count as 0
     */
    public double estimateCost(long inputTokens, long outputTokens) {
        return (inputTokens * (inputPricePerMillion != null ? inputPricePerMillion : 0)
                        + outputTokens * (outputPricePerMillion != null ? outputPricePerMillion : 0))
                / 1_000_000;
    }

    @CheckForNull
    private static Integer positive(@CheckForNull Integer i) {
        return i == null || i <= 0 ? null : i;
    }

    @CheckForNull
    private static Long positive(@CheckForNull Long i) {
        return i == null || i <= 0 ? null : i;
    }

    @CheckForNull
    private static Double notNegative(@CheckForNull Double d) {
        return d == null || d < 0 || d.isNaN() || d.isInfinite() ? null : d;
    }

    /**
     * @return the request timeout: the configured one, or a default that suits where the model runs
     */
    @NonNull
    public Duration getTimeout() {
        return Duration.ofSeconds(timeoutSeconds != null ? timeoutSeconds : getDefaultTimeoutSeconds());
    }

    /**
     * @return the timeout used when none is configured. Models on the same machine or network usually run on
     *     smaller hardware and get a longer default.
     */
    protected int getDefaultTimeoutSeconds() {
        return isLocal() ? 300 : 120;
    }

    /**
     * @return true if the model runs on infrastructure the organisation controls, so prompts do not leave it
     */
    public abstract boolean isLocal();

    /**
     * @return the server this provider sends requests to, for the allowed endpoints in the data sharing settings on
     *     the AI page, or {@code null} if it does not say. A provider that does not say cannot be used while allowed
     *     endpoints are listed.
     * @throws IllegalArgumentException if the configured URL is not valid
     */
    @CheckForNull
    public URI endpoint() {
        return null;
    }

    /**
     * Sends one request and waits for the full reply. This is how plugins call a model.
     *
     * <p>Only this provider is tried; {@link AiProviders#chat} also tries the fallbacks set on the AI page.
     * The provider's limits apply: the request is refused if the provider is {@linkplain #isEnabled() turned off}
     * or a daily or monthly budget is reached, waits for a free slot if
     * {@linkplain #getEffectiveMaxConcurrentRequests() too many} are running, is refused if a quota for the last
     * hour is reached, and is retried if the server is rate limiting. The data sharing settings apply too: the request
     * is refused if they do not allow it to go to this provider, and secrets in it are masked if they ask for that.
     * Every call is recorded for the Usage
     * section of the AI page and passed to {@link AiUsageListener}s.</p>
     *
     * <p>Set {@link ChatRequest.Builder#purpose} to your plugin's ID, and {@link ChatRequest.Builder#run} when the
     * request is about a build, so administrators can see who uses the model.</p>
     *
     * @return the reply, with {@link ChatResponse#provider()} set to this provider
     * @throws AiLimitException if a limit stopped the request, the provider is turned off, or the data sharing
     *     settings do not allow the request ({@link AiPolicyException}). Report it as skipped;
     *     never fail a build for it.
     * @throws AiToolsNotSupportedException if the request has tools and the provider does not
     *     {@linkplain #supportsTools() support them}
     * @throws AiProviderException with a message for the user if the provider rejected the request or did not reply
     */
    @NonNull
    public ChatResponse chat(@NonNull ChatRequest request) throws IOException, InterruptedException {
        if (!request.tools().isEmpty() && !supportsTools()) {
            throw new AiToolsNotSupportedException(Messages.AiProvider_NoTools(getQualifiedName()));
        }
        if (request.apiKeyOverride() != null && !supportsApiKeyOverride()) {
            throw new AiProviderException(Messages.AiProvider_NoApiKeyOverride(getQualifiedName()));
        }
        if (Jenkins.getInstanceOrNull() == null) {
            ChatRequest sent = supportsConversations() ? request : request.flattened();
            return Secrets.withApiKey(request.apiKeyOverride(), () -> sendChat(sent));
        }
        return AiLimits.get().call(this, request);
    }

    /**
     * @return whether {@link #sendChat} sends the API key a request brings ({@link AiCredentials#apiKeyOverride()})
     *     instead of the provider's credential. If not, such a request is refused.
     */
    public boolean supportsApiKeyOverride() {
        return false;
    }

    /**
     * @return whether {@link #sendChat} sends {@linkplain ChatRequest#messages() every message} as the model's own
     *     conversation. If not, it gets one user message holding the conversation as text. Providers that implement
     *     this override it to return true.
     */
    public boolean supportsConversations() {
        return false;
    }

    /**
     * @return whether the provider can offer {@linkplain ChatRequest#tools() tools} to the model and return its
     *     {@linkplain ChatResponse#toolCalls() tool calls}. If not, a request with tools is refused with an
     *     {@link AiToolsNotSupportedException}, so callers check this first and fall back to asking for a JSON reply
     *     that names the tool. Some models cannot call tools even where the API can; their server rejects the
     *     request.
     */
    public boolean supportsTools() {
        return false;
    }

    /**
     * Sends one request to the server and waits for the full reply, without the limits and usage records of
     * {@link #chat}. Every provider implements this; plugins call {@link #chat}.
     *
     * @throws AiProviderException with a message for the user if the provider rejected the request or did not reply
     */
    @NonNull
    protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
        throw new AiProviderException(getClass().getName() + " does not implement sendChat.");
    }

    /** Calls {@link #sendChat} for {@link io.jenkins.plugins.aiprovider.limits.AiLimits}, which applies the limits. */
    @Restricted(NoExternalUse.class)
    public static ChatResponse send(@NonNull AiProvider provider, @NonNull ChatRequest request)
            throws IOException, InterruptedException {
        return provider.sendChat(request);
    }

    /** {@link #identityKey()} for {@link io.jenkins.plugins.aiprovider.config.AiProviderConfiguration#findOrAdd}. */
    @Restricted(NoExternalUse.class)
    @CheckForNull
    public static String identityKeyOf(@NonNull AiProvider provider) {
        return provider.identityKey();
    }

    /**
     * Remembers the rate limits the server reported in the headers of a reply, such as {@code x-ratelimit-*} or
     * {@code anthropic-ratelimit-*}, for the View usage dialog of the AI page. Call it from {@link #sendChat} with
     * {@link AiHttp.Response#headers()}.
     */
    protected final void rememberServerLimits(@CheckForNull HttpHeaders headers) {
        if (Jenkins.getInstanceOrNull() != null && name != null) {
            AiUsage.get().serverLimits(getQualifiedName(), headers);
        }
    }

    /** Models to offer when {@link #listModels} fails, for example before credentials are set up. */
    @NonNull
    public List<String> suggestedModels() {
        return List.of();
    }

    /**
     * @return the model names the server offers, or an empty list if it cannot list them
     */
    @NonNull
    public abstract List<String> listModels() throws IOException, InterruptedException;

    /**
     * What decides which models {@link #describeModels} returns, such as the server URL and credentials,
     * so model lists can be cached for providers configured alike.
     */
    @NonNull
    protected String modelListKey() {
        return "";
    }

    /**
     * The models the server offers, with display names and context sizes where the server gives them.
     * By default, the models from {@link #listModels} with only their IDs.
     */
    @NonNull
    public List<ModelInfo> describeModels() throws IOException, InterruptedException {
        return listModels().stream().map(ModelInfo::of).toList();
    }

    /**
     * @return a short label such as {@code Anthropic · Claude Opus 5.6} or {@code Ollama · qwen2.5:7b}, for showing
     *     which model produced something. It uses the model's display name once the provider has listed its models.
     */
    @NonNull
    public String getLabel() {
        return label(true);
    }

    /**
     * @param lookUp whether to look the model's display name up in the background if it is not known yet; replies
     *     do not, so that a server that gives no display names is not asked for its models on every request
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public String label(boolean lookUp) {
        if (model == null) {
            return getDescriptor().getDisplayName();
        }
        String name = getDescriptor().knownDisplayName(this, model, lookUp);
        return getDescriptor().getDisplayName() + " · " + (name != null ? name : model);
    }

    @Override
    public AiProviderDescriptor getDescriptor() {
        return (AiProviderDescriptor) super.getDescriptor();
    }
}
