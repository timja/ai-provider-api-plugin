package io.jenkins.plugins.aiprovider;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.DescriptorExtensionList;
import hudson.Util;
import hudson.model.Descriptor;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.security.ACL;
import hudson.util.ComboBoxModel;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.limits.AiLimits;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicy;
import java.io.IOException;
import java.text.DecimalFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.Timer;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/** Descriptor for {@link AiProvider}, with the form helpers every provider shares. */
public abstract class AiProviderDescriptor extends Descriptor<AiProvider> {

    private static final Logger LOGGER = Logger.getLogger(AiProviderDescriptor.class.getName());

    /** How long a model list is reused, so the model field and its hint do not call the server on every change. */
    static final Duration MODEL_LIST_TTL = Duration.ofMinutes(5);

    /** The {@link ChatRequest#purpose()} of the request that Test connection sends. */
    static final String TEST_CONNECTION = "test-connection";

    private record ModelList(List<ModelInfo> models, Instant fetched) {}

    private final transient Map<String, ModelList> modelLists = new ConcurrentHashMap<>();

    /** Display names by provider key and model ID, kept for as long as Jenkins runs. */
    private final transient Map<String, String> displayNames = new ConcurrentHashMap<>();

    /** Providers whose display names are being looked up in the background. */
    private final transient Set<String> lookingUp = ConcurrentHashMap.newKeySet();

    private static String key(AiProvider provider) {
        return provider.getClass().getName() + "|" + provider.getFolder() + "|" + provider.modelListKey();
    }

    /**
     * Places a provider being edited in a form where it is defined: in the folder if the form is a folder's, so
     * that its credentials are looked up there and Configure on the folder is enough to use the form's buttons.
     *
     * @param context the {@link AncestorInPath} item of the form, or {@code null} for Manage Jenkins › AI
     */
    protected static <P extends AiProvider> P in(P provider, @CheckForNull Item context) {
        provider.setFolder(context instanceof ItemGroup<?> ? context.getFullName() : null);
        return provider;
    }

    /** The folder that defines the provider, or {@code null} for one on the AI page or a folder that is gone. */
    @CheckForNull
    private static Item folderOf(AiProvider provider) {
        String folder = provider.getFolder();
        if (folder == null) {
            return null;
        }
        Item i = Jenkins.get().getItemByFullName(folder);
        return i instanceof ItemGroup<?> ? i : null;
    }

    /**
     * @return whether the current user may configure the provider where it is defined: Overall/Administer for a
     *     provider on the AI page, Item/Configure on the folder for a folder's
     */
    static boolean canConfigure(AiProvider provider) {
        if (provider.getFolder() == null) {
            return Jenkins.get().hasPermission(Jenkins.ADMINISTER);
        }
        Item folder = folderOf(provider);
        return folder != null && folder.hasPermission(Item.CONFIGURE);
    }

    private static void checkConfigure(AiProvider provider) {
        Item folder = folderOf(provider);
        if (provider.getFolder() == null || folder == null) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        } else {
            folder.checkPermission(Item.CONFIGURE);
        }
    }

    /**
     * @return whether folders can define this kind of provider. Providers that use the controller's own identity,
     *     rather than credentials looked up where they are used, return false, so that only an administrator can
     *     define them, under Manage Jenkins › AI.
     */
    public boolean isApplicableToFolders() {
        return true;
    }

    public static DescriptorExtensionList<AiProvider, AiProviderDescriptor> all() {
        return Jenkins.get().getDescriptorList(AiProvider.class);
    }

    public FormValidation doCheckName(@QueryParameter String value) {
        String v = Util.fixEmptyAndTrim(value);
        if (v == null) {
            return FormValidation.error(Messages.AiProviderDescriptor_NameRequired());
        }
        if (!v.matches("[A-Za-z0-9._-]+")) {
            return FormValidation.error(Messages.AiProviderDescriptor_NameInvalid());
        }
        return FormValidation.ok();
    }

    /** Secret text credentials: global ones on the AI page, those a folder's jobs can use in a folder's form. */
    @POST
    public ListBoxModel doFillCredentialsIdItems(@AncestorInPath Item item, @QueryParameter String credentialsId) {
        return credentialsItems(item, credentialsId, StringCredentials.class);
    }

    /**
     * Credentials of the given types to pick from: global ones on the AI page, and in a folder's form the ones its
     * jobs can use, which leaves out system-scoped ones. Only the current value for users who cannot configure the
     * provider.
     */
    @SafeVarargs
    public static ListBoxModel credentialsItems(
            @CheckForNull Item item, String credentialsId, Class<? extends StandardCredentials>... types) {
        if (item instanceof ItemGroup<?>) {
            if (!item.hasPermission(Item.CONFIGURE)) {
                return new StandardListBoxModel().includeCurrentValue(credentialsId);
            }
            StandardListBoxModel m = new StandardListBoxModel();
            m.includeEmptyValue();
            for (Class<? extends StandardCredentials> type : types) {
                m.includeAs(ACL.SYSTEM2, item, type);
            }
            return m.includeCurrentValue(credentialsId);
        }
        if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
            return new StandardListBoxModel().includeCurrentValue(credentialsId);
        }
        StandardListBoxModel m = new StandardListBoxModel();
        m.includeEmptyValue();
        for (Class<? extends StandardCredentials> type : types) {
            m.includeAs(ACL.SYSTEM2, Jenkins.get(), type);
        }
        return m.includeCurrentValue(credentialsId);
    }

    /** What the model list shows under a model's display name: its ID and context size. */
    @CheckForNull
    static String describe(ModelInfo model) {
        Integer context = model.contextWindow();
        if (model.displayName() == null) {
            return context == null ? null : Messages.AiProviderDescriptor_Context(contextSize(context));
        }
        return context == null
                ? model.id()
                : Messages.AiProviderDescriptor_ModelDescription(model.id(), contextSize(context));
    }

    /** Token counts as people say them: 1M, 200K. */
    @Restricted(NoExternalUse.class)
    public static String contextSize(int tokens) {
        if (tokens >= 1_000_000) {
            return new DecimalFormat("0.#").format(tokens / 1_000_000.0) + "M";
        }
        if (tokens >= 1_000) {
            return Math.round(tokens / 1000.0) + "K";
        }
        return Integer.toString(tokens);
    }

    /** The provider's models, reused for {@link #MODEL_LIST_TTL}. Failures are not cached. */
    List<ModelInfo> cachedModels(AiProvider provider) throws IOException, InterruptedException {
        ModelList cached = modelLists.get(key(provider));
        if (cached != null && cached.fetched().plus(MODEL_LIST_TTL).isAfter(Instant.now())) {
            return cached.models();
        }
        return fetchModels(provider);
    }

    /** The provider's models from the server, remembered for {@link #cachedModels} and {@link #knownDisplayName}. */
    @Restricted(NoExternalUse.class)
    public List<ModelInfo> fetchModels(AiProvider provider) throws IOException, InterruptedException {
        AiDataPolicy.get().checkProvider(provider, null);
        String key = key(provider);
        List<ModelInfo> models =
                List.copyOf(Secrets.with(Secrets.Context.of(provider, null), provider::describeModels));
        if (!models.isEmpty()) {
            modelLists.put(key, new ModelList(models, Instant.now()));
        }
        for (ModelInfo m : models) {
            if (m.displayName() != null) {
                displayNames.put(key + "|" + m.id(), m.displayName());
            }
        }
        return models;
    }

    /**
     * The model's display name if it is already known, without waiting on the server.
     * An unknown name is looked up in the background, for next time.
     */
    @CheckForNull
    String knownDisplayName(AiProvider provider, String model) {
        return knownDisplayName(provider, model, true);
    }

    /**
     * @param lookUp whether to look an unknown name up in the background
     */
    @CheckForNull
    String knownDisplayName(AiProvider provider, String model, boolean lookUp) {
        String key = key(provider);
        String name = displayNames.get(key + "|" + model);
        if (name == null && lookUp && lookingUp.add(key)) {
            Timer.get().submit(() -> {
                try {
                    fetchModels(provider);
                } catch (IOException e) {
                    LOGGER.log(Level.FINE, "Could not list models", e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    lookingUp.remove(key);
                }
            });
        }
        return name;
    }

    /** The display name from the list, or the ID if the list has none. */
    static String displayName(List<ModelInfo> models, String id) {
        return models.stream()
                .filter(m -> m.id().equals(id) && m.displayName() != null)
                .map(ModelInfo::displayName)
                .findFirst()
                .orElse(id);
    }

    /**
     * The check for the model field: an error if it is empty, otherwise the model's display name and context size,
     * or a warning if the server lists models but not this one. Each provider's descriptor calls it from a
     * {@code doCheckModel} method that takes the fields its model list depends on.
     */
    protected FormValidation checkModel(AiProvider provider, @CheckForNull String model) {
        String id = Util.fixEmptyAndTrim(model);
        if (id == null) {
            return FormValidation.error(Messages.AiProviderDescriptor_ModelRequired());
        }
        if (!canConfigure(provider)) {
            return FormValidation.ok();
        }
        List<ModelInfo> models;
        try {
            models = cachedModels(provider);
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Could not list models", e);
            return FormValidation.ok();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FormValidation.ok();
        }
        for (ModelInfo m : models) {
            if (m.id().equals(id)) {
                String hint = hint(m);
                return hint == null ? FormValidation.ok() : FormValidation.ok(hint);
            }
        }
        return models.isEmpty()
                ? FormValidation.ok()
                : FormValidation.warning(Messages.AiProviderDescriptor_UnknownModel(id));
    }

    /** For example {@code Claude Opus 5.6 · 1M context}. */
    @CheckForNull
    static String hint(ModelInfo model) {
        Integer context = model.contextWindow();
        if (model.displayName() == null) {
            return context == null ? null : Messages.AiProviderDescriptor_Context(contextSize(context));
        }
        return context == null
                ? model.displayName()
                : Messages.AiProviderDescriptor_ModelDescription(model.displayName(), contextSize(context));
    }

    protected ComboBoxModel models(AiProvider provider) {
        ComboBoxModel m = new ComboBoxModel();
        if (!canConfigure(provider)) {
            return m;
        }
        try {
            for (ModelInfo model : cachedModels(provider)) {
                m.add(model.id(), model.displayName(), describe(model));
            }
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Could not list models", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (m.isEmpty()) {
            m.addAll(provider.suggestedModels());
        }
        return m;
    }

    /**
     * Checks that the server is reachable, offers the configured model and answers a one-line request. A failure
     * shows the status and a fixed message, never what the server sent, which is logged at FINE.
     */
    @Restricted(NoExternalUse.class)
    public FormValidation testConnection(AiProvider provider) {
        checkConfigure(provider);
        if (provider.getModel() == null) {
            return FormValidation.error(Messages.AiProviderDescriptor_ModelRequired());
        }
        try {
            AiDataPolicy.get().checkProvider(provider, null);
            List<ModelInfo> described = fetchModels(provider);
            List<String> models = described.stream().map(ModelInfo::id).toList();
            if (!models.isEmpty() && !offers(models, provider.getModel())) {
                return FormValidation.error(missingModel(provider, models));
            }
            ChatResponse r = AiLimits.get()
                    .call(
                            provider,
                            ChatRequest.builder("Reply with the single word OK.")
                                    .maxOutputTokens(512)
                                    .purpose(TEST_CONNECTION)
                                    .build(),
                            true);
            String answered = r.model() != null ? r.model() : provider.getModel();
            String name = displayName(described, answered);
            if (name.equals(answered)) {
                name = displayName(described, provider.getModel());
            }
            return FormValidation.ok(
                    Messages.AiProviderDescriptor_Connected(name, r.duration().toMillis()));
        } catch (AiProviderException e) {
            LOGGER.log(Level.FINE, "Test connection of " + provider.getQualifiedName() + " failed", e);
            return FormValidation.error(e.getFormMessage());
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Test connection of " + provider.getQualifiedName() + " failed", e);
            return FormValidation.error(Messages.AiProviderDescriptor_Failed());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FormValidation.error(Messages.AiProviderDescriptor_Failed());
        }
    }

    /** Whether the server lists the model, ignoring a {@code :latest} tag. */
    static boolean offers(List<String> models, String model) {
        String wanted = model.endsWith(":latest") ? model.substring(0, model.length() - 7) : model;
        return models.stream()
                .map(m -> m.endsWith(":latest") ? m.substring(0, m.length() - 7) : m)
                .anyMatch(wanted::equals);
    }

    /** The error shown when the server does not offer the configured model. */
    protected String missingModel(AiProvider provider, List<String> models) {
        return Messages.AiProviderDescriptor_MissingModel(provider.getModel(), String.join(", ", models));
    }
}
