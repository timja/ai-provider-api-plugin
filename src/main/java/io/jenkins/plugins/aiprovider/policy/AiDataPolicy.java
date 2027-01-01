package io.jenkins.plugins.aiprovider.policy;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.util.FormValidation;
import io.jenkins.plugins.aiprovider.AiDataClass;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.ChatMessage;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.config.AiProviderForm;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import jenkins.ai.AiCategory;
import jenkins.model.GlobalConfiguration;
import jenkins.model.GlobalConfigurationCategory;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * What Jenkins may send to AI providers, and where. Shown on the AI page under Manage Jenkins as Data sharing.
 *
 * <ul>
 * <li>Allowed endpoints: if any are listed, providers may only connect to those hosts; see {@link AiEndpointRule}.
 *     This is checked before every HTTP request a provider makes, model lists, Test connection and the Anthropic
 *     workload identity token exchange included.</li>
 * <li>Hosted providers allowed: when off, only providers on your own infrastructure ({@link AiProvider#isLocal()})
 *     may be used, and every host they connect to must resolve to this machine or a private network.</li>
 * <li>Kinds of data for hosted providers: if any {@linkplain AiDataClass data classes} are picked, a request to a
 *     hosted provider must hold only those ({@link ChatRequest#effectiveDataClasses()}).</li>
 * <li>Mask secrets in prompts: off by default. When on, every {@link AiPromptFilter} runs on the prompt before it is
 *     sent, to every provider: the shapes of common tokens are replaced, and whatever other plugins' filters
 *     mask.</li>
 * </ul>
 *
 * <p>A request these settings do not allow fails with an {@link AiPolicyException} before anything is sent, so the
 * {@linkplain AiProviders#chat fallback providers} are tried next.</p>
 *
 * <p>In Configuration as Code:</p>
 * <pre>{@code
 * ai:
 *   dataSharing:
 *     allowedEndpoints:
 *     - "https://api.anthropic.com"
 *     - "ollama:11434"
 *     hostedProvidersAllowed: true
 *     hostedDataClasses:
 *     - "build-log"
 *     maskSecrets: true
 * }</pre>
 */
@Extension(ordinal = 100)
@Symbol("dataSharing")
public class AiDataPolicy extends GlobalConfiguration {

    private static final Logger LOGGER = Logger.getLogger(AiDataPolicy.class.getName());

    private List<String> allowedEndpoints = new ArrayList<>();
    /** Stored inverted so that the default, hosted providers allowed, is false. */
    private boolean localOnly;

    private List<String> hostedDataClasses = new ArrayList<>();
    private boolean maskSecrets;

    /** The parsed {@link #allowedEndpoints}, leaving out entries that are not a host or URL. */
    private transient volatile List<AiEndpointRule> rules;

    public AiDataPolicy() {
        load();
    }

    public static AiDataPolicy get() {
        return ExtensionList.lookupSingleton(AiDataPolicy.class);
    }

    @NonNull
    @Override
    public GlobalConfigurationCategory getCategory() {
        return GlobalConfigurationCategory.get(AiCategory.class);
    }

    @NonNull
    @Override
    public String getDisplayName() {
        return Messages.AiDataPolicy_DisplayName();
    }

    /**
     * @return the hosts and URLs providers may connect to; empty for any
     */
    @NonNull
    public List<String> getAllowedEndpoints() {
        return allowedEndpoints == null ? List.of() : List.copyOf(allowedEndpoints);
    }

    /** Entries that are not a host or URL are kept, so they can be fixed, but allow nothing. */
    @DataBoundSetter
    public void setAllowedEndpoints(List<String> allowedEndpoints) {
        this.allowedEndpoints = lines(allowedEndpoints);
        this.rules = null;
        for (String e : this.allowedEndpoints) {
            try {
                AiEndpointRule.parse(e);
            } catch (IllegalArgumentException x) {
                LOGGER.warning(() -> "The allowed AI endpoint ‘" + e + "’ allows nothing: " + x.getMessage());
            }
        }
        save();
    }

    /**
     * @return false if only providers on your own infrastructure may be used
     */
    public boolean isHostedProvidersAllowed() {
        return !localOnly;
    }

    @DataBoundSetter
    public void setHostedProvidersAllowed(boolean hostedProvidersAllowed) {
        this.localOnly = !hostedProvidersAllowed;
        save();
    }

    /**
     * @return the {@linkplain AiDataClass#getId() IDs} of the kinds of data that may go to hosted providers; empty
     *     for any
     */
    @NonNull
    public List<String> getHostedDataClasses() {
        return hostedDataClasses == null ? List.of() : List.copyOf(hostedDataClasses);
    }

    /** IDs that no plugin registers are kept, so they work again once the plugin is back, and logged. */
    @DataBoundSetter
    public void setHostedDataClasses(List<String> hostedDataClasses) {
        this.hostedDataClasses = lines(hostedDataClasses);
        for (String id : this.hostedDataClasses) {
            if (AiDataClass.byId(id) == null) {
                LOGGER.warning(() -> "No plugin registers the AI data class ‘" + id + "’ that may go to hosted"
                        + " providers; it matches only requests that name it once a plugin does.");
            }
        }
        save();
    }

    /**
     * @return whether the {@link AiPromptFilter}s run on prompts before they are sent
     */
    public boolean isMaskSecrets() {
        return maskSecrets;
    }

    @DataBoundSetter
    public void setMaskSecrets(boolean maskSecrets) {
        this.maskSecrets = maskSecrets;
        save();
    }

    @Restricted(NoExternalUse.class)
    public String getAllowedEndpointsText() {
        return String.join("\n", getAllowedEndpoints());
    }

    /**
     * The check boxes of the data classes: each registered class, checked if it is picked, then each picked ID that no
     * plugin registers, checked and with a warning.
     */
    @Restricted(NoExternalUse.class)
    public List<AiProviderForm.Allowed> getDataClassOptions() {
        List<String> left = new ArrayList<>(getHostedDataClasses());
        List<AiProviderForm.Allowed> out = new ArrayList<>();
        for (AiDataClass c : AiDataClass.all()) {
            String label =
                    c.isSensitive() ? Messages.AiDataPolicy_DataClassSensitive(c.getDisplayName()) : c.getDisplayName();
            out.add(new AiProviderForm.Allowed(
                    c.getId(), label, left.remove(c.getId()), false, c.getDescription(), false));
        }
        for (String id : left) {
            out.add(new AiProviderForm.Allowed(id, id, true, false, Messages.AiDataPolicy_UnknownDataClass(id), true));
        }
        return out;
    }

    /** Which configured providers are hosted and which are on your own infrastructure, for the form. */
    @Restricted(NoExternalUse.class)
    public String getProviderLocations() {
        List<AiProvider> all = AiProviderConfiguration.get().getProviders();
        if (all.isEmpty()) {
            return "";
        }
        return Messages.AiDataPolicy_Locations(
                names(all.stream().filter(p -> !p.isLocal()).toList()),
                names(all.stream().filter(AiProvider::isLocal).toList()));
    }

    private static String names(List<AiProvider> providers) {
        return providers.isEmpty()
                ? Messages.AiDataPolicy_None()
                : providers.stream().map(AiProvider::getName).collect(Collectors.joining(", "));
    }

    /** Trimmed entries without blanks or repeats, in order. */
    private static ArrayList<String> lines(@CheckForNull Collection<String> values) {
        Set<String> out = new LinkedHashSet<>();
        if (values != null) {
            for (String v : values) {
                String t = Util.fixEmptyAndTrim(v);
                if (t != null) {
                    out.add(t);
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** Entries typed one per line, or separated by commas or spaces. */
    static List<String> parseLines(@CheckForNull String text) {
        return text == null ? List.of() : lines(Arrays.asList(text.split("[,\\s]+")));
    }

    private List<AiEndpointRule> rules() {
        List<AiEndpointRule> r = rules;
        if (r == null) {
            r = parseRules(getAllowedEndpoints());
            rules = r;
        }
        return r;
    }

    private static List<AiEndpointRule> parseRules(List<String> entries) {
        List<AiEndpointRule> r = new ArrayList<>();
        for (String e : entries) {
            try {
                r.add(AiEndpointRule.parse(e));
            } catch (IllegalArgumentException x) {
                // Allows nothing; the setter and the form report it.
            }
        }
        return r;
    }

    /** The scheme, host and port of a URL, for messages: the path is not what the allowed endpoints decide on. */
    @Restricted(NoExternalUse.class)
    public static String origin(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme() + "://";
        return scheme + uri.getHost() + (uri.getPort() != -1 ? ":" + uri.getPort() : "");
    }

    /**
     * @return the provider's endpoint, or {@code null} if it does not say or its URL is not valid
     */
    @CheckForNull
    static URI endpointOf(AiProvider provider) {
        try {
            return provider.endpoint();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * @param restricted whether allowed endpoints are listed at all; if so and none match, nothing is allowed
     * @return why the provider's endpoint is not allowed, or {@code null} if it is
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public static String endpointProblem(AiProvider provider, boolean restricted, List<AiEndpointRule> rules) {
        if (!restricted) {
            return null;
        }
        URI e = endpointOf(provider);
        if (e == null) {
            return Messages.AiDataPolicy_NoEndpoint(provider.getQualifiedName());
        }
        return rules.stream().anyMatch(r -> r.matches(e))
                ? null
                : Messages.AiDataPolicy_EndpointNotAllowed(provider.getQualifiedName(), origin(e));
    }

    /**
     * @return why the saved allowed endpoints do not allow the provider's endpoint, or {@code null} if they do
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public static String endpointProblem(AiProvider provider) {
        AiDataPolicy policy = get();
        return endpointProblem(provider, !policy.getAllowedEndpoints().isEmpty(), policy.rules());
    }

    /**
     * Refuses an HTTP request to a host the settings do not allow. Every request a provider makes goes through this,
     * so a provider that is not allowed cannot connect anywhere.
     */
    @Restricted(NoExternalUse.class)
    public void checkUri(@NonNull URI uri) throws AiPolicyException {
        if (!getAllowedEndpoints().isEmpty() && rules().stream().noneMatch(r -> r.matches(uri))) {
            throw new AiPolicyException(
                    Messages.AiDataPolicy_UriNotAllowed(origin(uri)), Messages.AiDataPolicy_Reason_Endpoint());
        }
        if (localOnly && !Endpoints.resolvesPrivate(uri)) {
            throw new AiPolicyException(
                    Messages.AiDataPolicy_UriNotLocal(origin(uri)), Messages.AiDataPolicy_Reason_Hosted());
        }
    }

    /**
     * Refuses a provider, or a request to it, that the settings do not allow.
     *
     * @param request the request about to be sent, or {@code null} to check only the provider, as Test connection
     *     and model lists do
     */
    @Restricted(NoExternalUse.class)
    public void checkProvider(@NonNull AiProvider provider, @CheckForNull ChatRequest request)
            throws AiPolicyException {
        if (provider.getFolder() != null && !AiProviderConfiguration.get().isAllowFolderProviders()) {
            throw new AiPolicyException(
                    Messages.AiDataPolicy_FolderProvidersOff(provider.getQualifiedName()),
                    Messages.AiDataPolicy_Reason_FolderProviders());
        }
        String problem = endpointProblem(provider, !getAllowedEndpoints().isEmpty(), rules());
        if (problem != null) {
            throw new AiPolicyException(problem, Messages.AiDataPolicy_Reason_Endpoint());
        }
        if (localOnly) {
            if (!provider.isLocal()) {
                throw new AiPolicyException(
                        Messages.AiDataPolicy_HostedNotAllowed(provider.getQualifiedName()),
                        Messages.AiDataPolicy_Reason_Hosted());
            }
            URI e = endpointOf(provider);
            if (e != null) {
                checkUri(e);
            }
        }
        List<String> classes = getHostedDataClasses();
        if (request != null && !provider.isLocal() && !classes.isEmpty()) {
            for (String kind : request.effectiveDataClasses()) {
                if (!classes.contains(kind)) {
                    AiDataClass c = AiDataClass.byId(kind);
                    String name = c != null ? c.getDisplayName() : kind;
                    throw new AiPolicyException(
                            Messages.AiDataPolicy_DataClassNotAllowed(provider.getQualifiedName(), name),
                            Messages.AiDataPolicy_Reason_DataClass(name));
                }
            }
        }
    }

    /** A request after the filters ran, and how many replacements they made. */
    @Restricted(NoExternalUse.class)
    public record Masked(@NonNull ChatRequest request, int count) {}

    /**
     * Runs every {@link AiPromptFilter} on the system prompt and the text of every message, tool results included,
     * if masking is on. Tool definitions and the arguments of tool calls are sent as they are.
     *
     * @throws AiProviderException if a filter failed, so that nothing unmasked is sent
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public Masked mask(@NonNull ChatRequest request, @NonNull AiProvider provider) throws AiProviderException {
        if (!maskSecrets) {
            return new Masked(request, 0);
        }
        AiPromptFilter.Context context = new AiPromptFilter.Context(request, provider);
        String system = request.system();
        List<ChatMessage> messages = new ArrayList<>();
        for (AiPromptFilter f : AiPromptFilter.all()) {
            try {
                if (system != null) {
                    system = f.filter(system, context);
                }
            } catch (RuntimeException | StackOverflowError e) {
                throw filterFailed(f, e);
            }
        }
        for (ChatMessage m : request.messages()) {
            String text = m.text();
            for (AiPromptFilter f : AiPromptFilter.all()) {
                try {
                    if (text != null) {
                        text = f.filter(text, context);
                    }
                } catch (RuntimeException | StackOverflowError e) {
                    throw filterFailed(f, e);
                }
            }
            messages.add(m.withText(text));
        }
        return new Masked(request.withMessages(system, messages), context.getMasked());
    }

    private static AiProviderException filterFailed(AiPromptFilter f, Throwable e) {
        // The message could quote the prompt, so only the type is shown.
        LOGGER.log(Level.WARNING, "The AI prompt filter " + f.getClass().getName() + " failed", e);
        return new AiProviderException(
                Messages.AiDataPolicy_FilterFailed(f.getClass().getName()), -1, null);
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        List<String> endpoints = parseLines(json.optString("allowedEndpoints"));
        List<String> bad = new ArrayList<>();
        for (String e : endpoints) {
            try {
                AiEndpointRule.parse(e);
            } catch (IllegalArgumentException x) {
                bad.add(Messages.AiDataPolicy_BadEndpoint(e, x.getMessage()));
            }
        }
        if (!bad.isEmpty()) {
            throw new FormException(Messages.AiDataPolicy_BadEndpoints(String.join(" ", bad)), "allowedEndpoints");
        }
        List<AiEndpointRule> parsed = parseRules(endpoints);
        for (AiProvider p : AiProviderConfiguration.get().getProviders()) {
            String problem = p.isEnabled() ? endpointProblem(p, !endpoints.isEmpty(), parsed) : null;
            if (problem != null) {
                throw new FormException(problem, "allowedEndpoints");
            }
        }
        this.allowedEndpoints = new ArrayList<>(endpoints);
        this.rules = parsed;
        this.localOnly = !json.optBoolean("hostedProvidersAllowed", true);
        Object limit = json.opt("limitDataClasses");
        List<String> classes =
                limit instanceof JSONObject l ? AiProviderForm.names(l.opt("hostedDataClasses")) : List.of();
        if (limit instanceof JSONObject && classes.isEmpty()) {
            throw new FormException(Messages.AiDataPolicy_PickDataClass(), "hostedDataClasses");
        }
        this.hostedDataClasses = new ArrayList<>(classes);
        this.maskSecrets = json.optBoolean("maskSecrets", false);
        save();
        return true;
    }

    /**
     * The allowed endpoints as submitted with the rest of the AI page, so that providers saved in the same
     * submission are checked against them; the saved ones if the page did not include this section.
     */
    @Restricted(NoExternalUse.class)
    public static List<String> submittedEndpoints(StaplerRequest2 req) {
        AiDataPolicy policy = get();
        try {
            JSONObject form = req.getSubmittedForm();
            Object section = form.opt(policy.getJsonSafeClassName());
            if (section instanceof JSONObject s && s.has("allowedEndpoints")) {
                return parseLines(s.optString("allowedEndpoints"));
            }
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Could not read the submitted form", e);
        }
        return policy.getAllowedEndpoints();
    }

    /**
     * Errors for entries that are not a host or URL, and a warning naming the enabled providers the list would not
     * allow. A GET, as {@code f:textarea} sends no check method; it changes nothing and shows nothing to users
     * without Administer.
     */
    public FormValidation doCheckAllowedEndpoints(@QueryParameter String value) {
        if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
            return FormValidation.ok();
        }
        List<String> endpoints = parseLines(value);
        if (endpoints.isEmpty()) {
            return FormValidation.ok(Messages.AiDataPolicy_AnyEndpoint());
        }
        List<FormValidation> problems = new ArrayList<>();
        for (String e : endpoints) {
            try {
                AiEndpointRule.parse(e);
            } catch (IllegalArgumentException x) {
                problems.add(FormValidation.error(Messages.AiDataPolicy_BadEndpoint(e, x.getMessage())));
            }
        }
        List<AiEndpointRule> parsed = parseRules(endpoints);
        List<String> refused = AiProviderConfiguration.get().getProviders().stream()
                .filter(p -> p.isEnabled() && endpointProblem(p, true, parsed) != null)
                .map(AiProvider::getName)
                .toList();
        if (!refused.isEmpty()) {
            problems.add(FormValidation.warning(Messages.AiDataPolicy_ProvidersNotAllowed(String.join(", ", refused))));
        }
        return problems.isEmpty() ? FormValidation.ok() : FormValidation.aggregate(problems);
    }
}
