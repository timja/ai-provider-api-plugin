package io.jenkins.plugins.aiprovider.config;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Descriptor;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.folder.AiContext;
import io.jenkins.plugins.aiprovider.folder.AiFolders;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicy;
import io.jenkins.plugins.aiprovider.policy.AiEndpointRule;
import io.jenkins.plugins.aiprovider.policy.Endpoints;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;
import jenkins.ai.AiCategory;
import jenkins.model.GlobalConfiguration;
import jenkins.model.GlobalConfigurationCategory;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * The model providers that plugins can use, shown on the AI page under Manage Jenkins.
 *
 * <p>The order of the providers is the order they are tried in: a request that names no provider goes to the first
 * one that is turned on, and then to each one after it that is turned on, if one cannot answer. A request about a
 * job or folder tries the folders' providers first; see {@link AiContext}.</p>
 *
 * <p>In Configuration as Code:</p>
 * <pre>{@code
 * ai:
 *   models:
 *     fallbackForChosenProviders: false
 *     providers:
 *     - anthropic:
 *         name: "claude"
 *         model: "claude-sonnet-5-6"
 *         credentialsId: "anthropic-key"
 *         tokensPerMonth: 5000000
 *         inputPricePerMillion: 3
 *         outputPricePerMillion: 15
 *         costPerMonth: 50
 *     - ollama:
 *         name: "local"
 *         baseUrl: "http://ollama:11434"
 *         model: "qwen2.5:7b"
 *         maxConcurrentRequests: 1
 *         requestsPerHour: 200
 *         tokensPerHour: 500000
 * }</pre>
 *
 * <p>Set {@code enabled: false} on a provider to turn it off and keep its settings. Folders can define providers of
 * their own only if {@code allowFolderProviders: true} is set.</p>
 */
@Extension(ordinal = 200)
@Symbol("models")
public class AiProviderConfiguration extends GlobalConfiguration {

    private static final Logger LOGGER = Logger.getLogger(AiProviderConfiguration.class.getName());

    private volatile List<AiProvider> providers = new ArrayList<>();
    private boolean fallbackForChosenProviders;

    /** {@code null} until set, or decided by {@link #decideFolderProviders} once folders are loaded. */
    @CheckForNull
    private Boolean allowFolderProviders;

    public AiProviderConfiguration() {
        load();
    }

    public static AiProviderConfiguration get() {
        return ExtensionList.lookupSingleton(AiProviderConfiguration.class);
    }

    @NonNull
    @Override
    public GlobalConfigurationCategory getCategory() {
        return GlobalConfigurationCategory.get(AiCategory.class);
    }

    /**
     * @return the providers in the order they are tried in
     */
    @NonNull
    public synchronized List<AiProvider> getProviders() {
        return providers == null ? List.of() : List.copyOf(providers);
    }

    /**
     * Replaces every provider. A plugin that moves its own settings into a provider uses {@link #findOrAdd} instead,
     * which cannot lose a provider another plugin adds at the same time.
     */
    @DataBoundSetter
    public synchronized void setProviders(List<AiProvider> providers) {
        this.providers = providers == null ? new ArrayList<>() : new ArrayList<>(providers);
        save();
    }

    /**
     * The provider to use for settings a plugin moves over, such as its own model URL and key: an existing provider
     * on the AI page of the same type with the same {@linkplain AiProvider#endpoint() endpoint}, model and
     * credential, or else {@code candidate}, added at the end and saved. Plugins that migrate in parallel
     * initializers share one provider this way instead of each adding one.
     *
     * <p>If the candidate is added and its name is taken, it gets the first free name with {@code -2}, {@code -3}
     * and so on after it. Store the returned provider's {@linkplain AiProvider#getName() name}.</p>
     *
     * @param candidate a new provider, with the settings to migrate
     * @return the provider found, or {@code candidate}
     * @throws IllegalArgumentException if the candidate has no name, or belongs to a folder
     */
    @NonNull
    public synchronized AiProvider findOrAdd(@NonNull AiProvider candidate) {
        if (candidate.getName() == null) {
            throw new IllegalArgumentException(Messages.AiProviderDescriptor_NameRequired());
        }
        if (candidate.getFolder() != null) {
            throw new IllegalArgumentException("findOrAdd is for providers on the AI page");
        }
        List<AiProvider> current = providers == null ? new ArrayList<>() : new ArrayList<>(providers);
        for (AiProvider p : current) {
            if (p == candidate || sameProvider(p, candidate)) {
                return p;
            }
        }
        Set<String> names = new HashSet<>();
        current.forEach(p -> names.add(p.getName()));
        if (names.contains(candidate.getName())) {
            String base = candidate.getName();
            int i = 2;
            while (names.contains(base + "-" + i)) {
                i++;
            }
            candidate.setName(base + "-" + i);
        }
        current.add(candidate);
        this.providers = current;
        save();
        LOGGER.info(() -> "Added the AI provider " + candidate.getName() + " (" + candidate.label(false) + ")");
        return candidate;
    }

    /** Whether two providers reach the same model at the same place with the same identity. */
    static boolean sameProvider(AiProvider a, AiProvider b) {
        return a.getClass() == b.getClass()
                && Objects.equals(endpointOf(a), endpointOf(b))
                && Objects.equals(a.getModel(), b.getModel())
                && Objects.equals(AiProvider.identityKeyOf(a), AiProvider.identityKeyOf(b));
    }

    @CheckForNull
    private static String endpointOf(AiProvider p) {
        try {
            URI e = p.endpoint();
            return e == null
                    ? null
                    : Endpoints.stripTrailingSlashes(e.normalize().toString()).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** {@code providers} with those named in {@code first} at the top, in that order, then the others in order. */
    @Restricted(NoExternalUse.class)
    public static List<AiProvider> ordered(List<AiProvider> providers, List<String> first) {
        List<AiProvider> out = new ArrayList<>();
        for (String n : first) {
            for (AiProvider p : providers) {
                if (n.equals(p.getName()) && !out.contains(p)) {
                    out.add(p);
                }
            }
        }
        for (AiProvider p : providers) {
            if (!out.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * @return whether a provider that a plugin picks falls back when it can't answer: to the providers of the
     *     request's folders, nearest first, then to those here, in order. Off by default, so a plugin set to a
     *     provider on your own infrastructure stays on it. Folders can set this for themselves.
     */
    public boolean isFallbackForChosenProviders() {
        return fallbackForChosenProviders;
    }

    @DataBoundSetter
    public void setFallbackForChosenProviders(boolean fallbackForChosenProviders) {
        this.fallbackForChosenProviders = fallbackForChosenProviders;
        save();
    }

    /**
     * @return whether folders may define providers of their own, for their jobs. Off by default: whoever can
     *     configure a folder could otherwise send its jobs' data to any server they like, and have Jenkins connect
     *     to it. When off, the providers folders define are kept but not used.
     */
    public boolean isAllowFolderProviders() {
        return Boolean.TRUE.equals(allowFolderProviders);
    }

    /**
     * Lets folders define providers of their own, or stops them. A plugin that moves settings of its own into
     * providers a folder defines, as a migration, should turn this on and tell the administrator, for example in an
     * administrative monitor, so the folder keeps working.
     */
    @DataBoundSetter
    public void setAllowFolderProviders(boolean allowFolderProviders) {
        this.allowFolderProviders = allowFolderProviders;
        save();
    }

    /**
     * Settles {@link #isAllowFolderProviders()} the first time Jenkins starts with this setting, once plugins have
     * migrated folder settings: on if a folder already defines a provider, so that it keeps working, else off.
     */
    @Initializer(after = InitMilestone.JOB_CONFIG_ADAPTED)
    public static void decideFolderProviders() {
        AiProviderConfiguration c = get();
        if (c.allowFolderProviders != null) {
            return;
        }
        List<String> folders = AiFolders.available() ? AiFolders.foldersWithProviders() : List.of();
        c.allowFolderProviders = !folders.isEmpty();
        if (!folders.isEmpty()) {
            LOGGER.warning(() -> "Folders may define AI providers of their own, as these folders already do: "
                    + String.join(", ", folders) + ". Turn it off under Manage Jenkins › AI to use only the"
                    + " providers there.");
        }
        c.save();
    }

    /** The providers tried in order for a request that names none, such as {@code claude → local}. */
    @Restricted(NoExternalUse.class)
    public String getEffectiveChain() {
        return AiProviderForm.chain(order().stream().map(AiProvider::getName).toList());
    }

    /** Warnings about the saved order, such as a hosted provider after one on your own infrastructure. */
    @Restricted(NoExternalUse.class)
    public List<String> getOrderWarnings() {
        return localToHosted(order());
    }

    /** The providers a request that names none tries, in order. */
    private List<AiProvider> order() {
        List<AiProvider> out = new ArrayList<>();
        for (AiContext.Candidate c : AiContext.of((hudson.model.Item) null).order()) {
            if (c.provider() != null) {
                out.add(c.provider());
            }
        }
        return out;
    }

    /**
     * The saved providers in order, each with whether it is on your own infrastructure, as a JSON array of
     * {@code {"name", "local"}}, for the form to follow changes to the order.
     */
    @Restricted(NoExternalUse.class)
    public String getProviderLocality() {
        JSONArray out = new JSONArray();
        for (AiProvider p : getProviders()) {
            out.add(new JSONObject().element("name", p.getName()).element("local", p.isLocal()));
        }
        return out.toString();
    }

    @Restricted(NoExternalUse.class)
    public String getNoneLabel() {
        return Messages.AiProviderForm_None();
    }

    /** The local to hosted warning with {@code {0}} and {@code {1}} for the names, for the form. */
    @Restricted(NoExternalUse.class)
    public String getLocalToHostedTemplate() {
        return Messages.AiProviderConfiguration_LocalToHosted("{0}", "{1}");
    }

    /** Trimmed names without blanks or repeats, in order. */
    private static ArrayList<String> names(@CheckForNull Collection<String> names) {
        Set<String> out = new LinkedHashSet<>();
        if (names != null) {
            for (String n : names) {
                String t = Util.fixEmptyAndTrim(n);
                if (t != null) {
                    out.add(t);
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** Names typed one per line, or separated by commas. */
    @Restricted(NoExternalUse.class)
    public static List<String> parseNames(@CheckForNull String text) {
        return text == null ? List.of() : names(Arrays.asList(text.split("[,\\s]+")));
    }

    /** The providers that are turned on, in order. */
    @NonNull
    List<AiProvider> enabled() {
        return getProviders().stream().filter(AiProvider::isEnabled).toList();
    }

    public List<AiProviderDescriptor> getProviderDescriptors() {
        return AiProviderDescriptor.all();
    }

    /**
     * @param name a provider name, or {@code null} for the default: the first provider that is turned on, else the
     *     first provider
     */
    @CheckForNull
    @Restricted(NoExternalUse.class)
    public AiProvider findProvider(@CheckForNull String name) {
        List<AiProvider> all = getProviders();
        String wanted = Util.fixEmptyAndTrim(name);
        if (wanted == null) {
            List<AiProvider> on = enabled();
            return !on.isEmpty() ? on.get(0) : all.isEmpty() ? null : all.get(0);
        }
        for (AiProvider p : all) {
            if (wanted.equals(p.getName())) {
                return p;
            }
        }
        return null;
    }

    @Override
    public synchronized boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        // Each provider is built by its descriptor, so a provider can adjust its own form data.
        List<AiProvider> bound =
                Descriptor.newInstancesFromHeteroList(req, json, "providers", AiProviderDescriptor.all());
        Set<String> names = new HashSet<>();
        for (AiProvider p : bound) {
            if (p.getName() == null) {
                throw new FormException(Messages.AiProviderDescriptor_NameRequired(), "providers");
            }
            if (!names.add(p.getName())) {
                throw new FormException(Messages.AiProviderConfiguration_DuplicateName(p.getName()), "providers");
            }
        }
        List<String> endpoints = AiDataPolicy.submittedEndpoints(req);
        List<AiEndpointRule> rules = new ArrayList<>();
        for (String e : endpoints) {
            try {
                rules.add(AiEndpointRule.parse(e));
            } catch (IllegalArgumentException x) {
                // The data sharing section reports it.
            }
        }
        for (AiProvider p : bound) {
            String problem = p.isEnabled() ? AiDataPolicy.endpointProblem(p, !endpoints.isEmpty(), rules) : null;
            if (problem != null) {
                throw new FormException(problem, "providers");
            }
        }
        this.providers = new ArrayList<>(bound);
        this.fallbackForChosenProviders = json.optBoolean("fallbackForChosenProviders");
        this.allowFolderProviders = json.optBoolean("allowFolderProviders");
        save();
        return true;
    }

    /**
     * Warnings about a provider on your own infrastructure followed by a hosted one, which sends prompts outside it
     * when the first can't answer.
     *
     * @param chain providers in the order they are tried in
     */
    @NonNull
    @Restricted(NoExternalUse.class)
    public static List<String> localToHosted(@NonNull List<AiProvider> chain) {
        List<String> problems = new ArrayList<>();
        for (int i = 1; i < chain.size(); i++) {
            AiProvider previous = chain.get(i - 1);
            AiProvider p = chain.get(i);
            if (previous.isLocal() && !p.isLocal()) {
                problems.add(Messages.AiProviderConfiguration_LocalToHosted(
                        previous.getQualifiedName(), p.getQualifiedName()));
            }
        }
        return problems;
    }
}
