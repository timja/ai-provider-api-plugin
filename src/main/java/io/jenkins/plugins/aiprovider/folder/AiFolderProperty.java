package io.jenkins.plugins.aiprovider.folder;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import com.cloudbees.hudson.plugins.folder.AbstractFolderProperty;
import com.cloudbees.hudson.plugins.folder.AbstractFolderPropertyDescriptor;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Descriptor;
import hudson.model.Item;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.config.AiProviderForm;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;

/**
 * A folder's AI settings: providers only it and what is in it can use, a preferred provider to try first, which
 * providers may be used in it, whether a provider a plugin picks falls back, or AI turned off in it. They apply to
 * requests about the folder's jobs and subfolders, which {@link AiProviders#chat} finds from {@link ChatRequest#item()}
 * or the build's job; see {@link AiContext} for how the folders and the AI page combine.
 *
 * <p>Folders can only narrow what the AI page allows: the data sharing settings, the providers' limits and the
 * AI/Use permission still apply. A provider a folder defines goes by its name with the folder in front, such as
 * {@code team-a/local}, wherever it is named, and has limits and usage of its own under that name. Its credentials
 * are looked up in the folder, so a folder can hold its own API key. Folders' providers are only used while
 * {@linkplain AiProviderConfiguration#isAllowFolderProviders() folders may define providers}.</p>
 *
 * <p>In Configuration as Code or Job DSL, under a folder's {@code properties}:</p>
 * <pre>{@code
 * ai:
 *   preferredProvider: "team-a/local"
 *   allowedProviders: ["claude"]
 *   fallbackForChosenProviders: true
 *   providers:
 *   - openAi:
 *       name: "local"
 *       baseUrl: "http://ollama:11434/v1"
 *       model: "qwen2.5:7b"
 *       credentialsId: "team-a-key"
 * }</pre>
 */
public class AiFolderProperty extends AbstractFolderProperty<AbstractFolder<?>> {

    private List<AiProvider> providers = new ArrayList<>();
    private String preferredProvider;

    /** {@code null} to use the parent folder's or the AI page's. */
    private Boolean fallbackForChosenProviders;

    private List<String> allowedProviders = new ArrayList<>();
    private boolean disabled;

    @DataBoundConstructor
    public AiFolderProperty() {}

    /**
     * @return the providers this folder defines, for it and what is in it, in the order they are tried in. They are
     *     only used while {@linkplain AiProviderConfiguration#isAllowFolderProviders() folders may define providers}.
     */
    @NonNull
    public List<AiProvider> getProviders() {
        return providers == null ? List.of() : List.copyOf(providers);
    }

    @DataBoundSetter
    public void setProviders(List<AiProvider> providers) {
        this.providers = providers == null ? new ArrayList<>() : new ArrayList<>(providers);
    }

    /**
     * @return the name of the provider tried first in this folder when a plugin does not pick one, with its folder in
     *     front if a folder defines it; or {@code null} for the parent folder's, else the order of the providers
     */
    @CheckForNull
    public String getPreferredProvider() {
        return preferredProvider;
    }

    @DataBoundSetter
    public void setPreferredProvider(@CheckForNull String preferredProvider) {
        this.preferredProvider = Util.fixEmptyAndTrim(preferredProvider);
    }

    /**
     * @return whether a provider that a plugin picks falls back when it can't answer, to the providers this folder
     *     and its parent folders try, then those under Manage Jenkins › AI; {@code null} for the parent folder's or
     *     the AI page's setting
     */
    @CheckForNull
    public Boolean getFallbackForChosenProviders() {
        return fallbackForChosenProviders;
    }

    @DataBoundSetter
    public void setFallbackForChosenProviders(@CheckForNull Boolean fallbackForChosenProviders) {
        this.fallbackForChosenProviders = fallbackForChosenProviders;
    }

    /**
     * @return the providers that may be used in this folder: a name alone for a provider under Manage Jenkins › AI,
     *     with its folder in front for one a folder defines; empty for any the parent folders allow. Providers this
     *     folder defines are always allowed in it.
     */
    @NonNull
    public List<String> getAllowedProviders() {
        return allowedProviders == null ? List.of() : List.copyOf(allowedProviders);
    }

    @DataBoundSetter
    public void setAllowedProviders(List<String> allowedProviders) {
        this.allowedProviders = new ArrayList<>(AiProviderConfiguration.parseNames(
                allowedProviders == null ? "" : String.join("\n", allowedProviders)));
    }

    /**
     * @return whether AI is turned off for this folder and everything in it: every request about them is refused
     *     as {@linkplain AiPolicyException not allowed}
     */
    public boolean isDisabled() {
        return disabled;
    }

    @DataBoundSetter
    public void setDisabled(boolean disabled) {
        this.disabled = disabled;
    }

    /**
     * This folder's settings, with its providers saying which folder they belong to; without them if folders may not
     * define providers.
     */
    AiContext.Level level(String folder) {
        List<AiProvider> own = getProviders();
        for (AiProvider p : own) {
            p.setFolder(folder);
        }
        if (!AiProviderConfiguration.get().isAllowFolderProviders()) {
            own = List.of();
        }
        return new AiContext.Level(
                folder, disabled, preferredProvider, fallbackForChosenProviders, getAllowedProviders(), own);
    }

    /** Whether the property would change nothing, so saving the form leaves it out. */
    boolean isEmpty() {
        return !disabled
                && preferredProvider == null
                && fallbackForChosenProviders == null
                && getAllowedProviders().isEmpty()
                && getProviders().isEmpty();
    }

    /** The folder where AI is turned off for {@code folder}, or {@code null}. */
    @CheckForNull
    private static String offIn(AiContext c) {
        for (AiContext.Level l : c.levels) {
            if (l.disabled()) {
                return l.folder();
            }
        }
        return null;
    }

    /**
     * The providers tried in order for a request about something in the folder that names none, for its Configure
     * page, with why any is skipped: such as {@code team-a/local → local → claude (not allowed in the folder team-a)}.
     */
    static String effectiveChain(@NonNull Item folder) {
        AiContext c = AiContext.of(folder);
        String off = offIn(c);
        if (off != null) {
            return off.equals(folder.getFullName())
                    ? Messages.AiFolderProperty_EffectiveOffHere()
                    : Messages.AiFolderProperty_EffectiveOff(off);
        }
        try {
            return c.labels(c.candidates(null));
        } catch (AiPolicyException e) {
            return e.getMessage();
        }
    }

    /**
     * The check boxes of the allowed providers: each provider that can be picked in the folder, checked if the
     * folder lists it. Providers the folder defines are always allowed, so they are checked and cannot be changed;
     * providers a parent folder does not allow cannot be checked, unless the folder already lists them. Names no
     * provider has are kept, with a warning.
     */
    static List<AiProviderForm.Allowed> allowedOptions(@NonNull Item folder, @NonNull List<String> stored) {
        AiContext c = AiContext.of(folder);
        AiContext parent = AiContext.of(folder.getParent() instanceof Item i ? i : null);
        List<String> left = new ArrayList<>(stored);
        List<AiProviderForm.Allowed> out = new ArrayList<>();
        for (AiProvider p : c.visible()) {
            String label = AiProviders.item(p);
            String value = p.getQualifiedName();
            if (folder.getFullName().equals(p.getFolder())) {
                left.remove(value);
                out.add(new AiProviderForm.Allowed(
                        p.getQualifiedName(), label, true, true, Messages.AiFolderProperty_AllowedOwn(), false));
                continue;
            }
            boolean checked = left.remove(value);
            String refusedBy = parent.refusedBy(p);
            if (refusedBy == null) {
                out.add(new AiProviderForm.Allowed(value, label, checked, false, null, false));
            } else {
                out.add(new AiProviderForm.Allowed(
                        value,
                        label,
                        checked,
                        !checked,
                        Messages.AiFolderProperty_AllowedRefused(refusedBy),
                        false,
                        true));
            }
        }
        for (String n : left) {
            out.add(new AiProviderForm.Allowed(n, n, true, false, Messages.AiProviderForm_NoSuchProvider(n), true));
        }
        return out;
    }

    /**
     * What the folder's jobs may use, for its Configure page: "All providers allowed", or the providers left by
     * the lists of this folder and its parents.
     */
    static String allowedSummary(@NonNull Item folder) {
        AiContext c = AiContext.of(folder);
        if (c.levels.stream().allMatch(l -> l.allowedProviders().isEmpty())) {
            return Messages.AiFolderProperty_AllAllowed();
        }
        return only(c.visible().stream()
                .filter(p -> c.refusedBy(p) == null)
                .map(AiProvider::getQualifiedName)
                .toList());
    }

    /**
     * What the folder's jobs could use if the folder did not limit them itself: "All providers allowed", or the
     * providers its parent folders' lists leave.
     */
    static String allowedSummaryWithoutOwnLimit(@NonNull Item folder) {
        AiContext c = AiContext.of(folder);
        AiContext parent = AiContext.of(folder.getParent() instanceof Item i ? i : null);
        if (parent.levels.stream().allMatch(l -> l.allowedProviders().isEmpty())) {
            return Messages.AiFolderProperty_AllAllowed();
        }
        return only(c.visible().stream()
                .filter(p -> parent.refusedBy(p) == null)
                .map(AiProvider::getQualifiedName)
                .toList());
    }

    private static String only(List<String> names) {
        return Messages.AiFolderProperty_OnlyAllowed(
                names.isEmpty() ? Messages.AiProviderForm_None() : String.join(", ", names));
    }

    @Extension(optional = true)
    @Symbol("ai")
    public static class DescriptorImpl extends AbstractFolderPropertyDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AiFolderProperty_DisplayName();
        }

        public List<AiProviderDescriptor> getProviderDescriptors() {
            return AiProviderDescriptor.all().stream()
                    .filter(AiProviderDescriptor::isApplicableToFolders)
                    .toList();
        }

        @Restricted(NoExternalUse.class)
        public String effectiveChainFor(@CheckForNull Object folder) {
            return folder instanceof AbstractFolder<?> f ? effectiveChain(f) : "";
        }

        @Restricted(NoExternalUse.class)
        public List<AiProviderForm.Allowed> allowedFor(@CheckForNull Object folder, @CheckForNull AiFolderProperty p) {
            return folder instanceof AbstractFolder<?> f
                    ? allowedOptions(f, p == null ? List.of() : p.getAllowedProviders())
                    : List.of();
        }

        @Restricted(NoExternalUse.class)
        public String allowedSummaryFor(@CheckForNull Object folder) {
            return folder instanceof AbstractFolder<?> f ? allowedSummary(f) : Messages.AiFolderProperty_AllAllowed();
        }

        @Restricted(NoExternalUse.class)
        public String allowedSummaryOffFor(@CheckForNull Object folder) {
            return folder instanceof AbstractFolder<?> f
                    ? allowedSummaryWithoutOwnLimit(f)
                    : Messages.AiFolderProperty_AllAllowed();
        }

        /** The allowed providers summary with {@code {0}} for the names, for the form. */
        @Restricted(NoExternalUse.class)
        public String getOnlyAllowedTemplate() {
            return Messages.AiFolderProperty_OnlyAllowed("{0}");
        }

        /** Whether folders may define providers, which the form shows the providers' section for. */
        @Restricted(NoExternalUse.class)
        public boolean isFolderProvidersAllowed() {
            return AiProviderConfiguration.get().isAllowFolderProviders();
        }

        /** The names of the providers the folder defines, shown while folders may not define providers. */
        @Restricted(NoExternalUse.class)
        public String storedProvidersFor(@CheckForNull AiFolderProperty p) {
            return p == null || p.getProviders().isEmpty()
                    ? null
                    : String.join(
                            ", ",
                            p.getProviders().stream().map(AiProvider::getName).toList());
        }

        @Restricted(NoExternalUse.class)
        public String getNoneLabel() {
            return Messages.AiProviderForm_None();
        }

        public AbstractFolderProperty<?> newInstance(@CheckForNull StaplerRequest2 req, @NonNull JSONObject json)
                throws FormException {
            AiFolderProperty p = new AiFolderProperty();
            p.setDisabled(json.optBoolean("disabled"));
            p.setPreferredProvider(json.optString("preferredProvider"));
            String chosen = json.optString("fallbackForChosenProviders");
            p.setFallbackForChosenProviders(chosen.isEmpty() ? null : Boolean.valueOf(chosen));
            Object limit = json.opt("limitProviders");
            boolean limited = limit instanceof JSONObject || Boolean.TRUE.equals(limit);
            List<String> allowed = !limited
                    ? List.of()
                    : AiProviderForm.names(
                            limit instanceof JSONObject l ? l.opt("allowedProviders") : json.opt("allowedProviders"));
            AbstractFolder<?> folder = req == null ? null : req.findAncestorObject(AbstractFolder.class);
            AiFolderProperty before =
                    folder == null ? null : folder.getProperties().get(AiFolderProperty.class);
            boolean own = AiProviderConfiguration.get().isAllowFolderProviders();
            List<AiProvider> bound;
            if (!own) {
                // The form does not show them, so the stored ones are kept as they are
                bound = before == null ? List.of() : before.getProviders();
            } else if (req == null) {
                bound = List.of();
            } else {
                bound = Descriptor.newInstancesFromHeteroList(req, json, "providers", AiProviderDescriptor.all());
            }
            Set<String> names = new HashSet<>();
            for (AiProvider provider : own ? bound : List.<AiProvider>of()) {
                if (provider.getName() == null) {
                    throw new FormException(Messages.AiProviderDescriptor_NameRequired(), "providers");
                }
                if (!provider.getDescriptor().isApplicableToFolders()) {
                    throw new FormException(
                            Messages.AiFolderProperty_NotForFolders(
                                    provider.getDescriptor().getDisplayName()),
                            "providers");
                }
                if (!names.add(provider.getName())) {
                    throw new FormException(
                            Messages.AiProviderConfiguration_DuplicateName(provider.getName()), "providers");
                }
                String problem = provider.isEnabled() ? AiDataPolicy.endpointProblem(provider) : null;
                if (problem != null) {
                    throw new FormException(problem, "providers");
                }
            }
            p.setProviders(bound);
            if (limited && allowed.isEmpty()) {
                // Only the folder's own providers, which are always allowed; naming them keeps the others out.
                if (folder == null || bound.isEmpty() || !own) {
                    throw new FormException(Messages.AiFolderProperty_PickAllowed(), "allowedProviders");
                }
                allowed = bound.stream()
                        .map(b -> folder.getFullName() + "/" + b.getName())
                        .toList();
            }
            p.setAllowedProviders(before == null ? allowed : inStoredOrder(allowed, before.getAllowedProviders()));
            return p.isEmpty() ? null : p;
        }

        /** The names the check boxes submitted, those already stored first and in their stored order. */
        private static List<String> inStoredOrder(List<String> submitted, List<String> stored) {
            List<String> out = new ArrayList<>();
            for (String n : stored) {
                if (submitted.contains(n)) {
                    out.add(n);
                }
            }
            for (String n : submitted) {
                if (!out.contains(n)) {
                    out.add(n);
                }
            }
            return out;
        }

        /** "Inherit", saying what the parent folder or the AI page sets, then on and off. */
        @POST
        public ListBoxModel doFillFallbackForChosenProvidersItems(@AncestorInPath Item folder) {
            ListBoxModel m = new ListBoxModel();
            if (folder == null || !folder.hasPermission(Item.CONFIGURE)) {
                return m;
            }
            AiContext parent = AiContext.of(folder.getParent() instanceof Item i ? i : null);
            m.add(
                    parent.fallbackForChosen()
                            ? Messages.AiFolderProperty_InheritChosenOn()
                            : Messages.AiFolderProperty_InheritChosenOff(),
                    "");
            m.add(Messages.AiFolderProperty_ChosenOn(), "true");
            m.add(Messages.AiFolderProperty_ChosenOff(), "false");
            return m;
        }

        /**
         * "Inherit" or "None", then the providers this folder can use, and the stored provider if there is no such
         * provider any more.
         */
        @POST
        public ListBoxModel doFillPreferredProviderItems(@AncestorInPath Item folder) {
            ListBoxModel m = new ListBoxModel();
            if (folder == null || !folder.hasPermission(Item.CONFIGURE)) {
                return m;
            }
            AiContext parent = AiContext.of(folder.getParent() instanceof Item i ? i : null);
            AiContext.Preferred inherited = parent.preferred();
            m.add(
                    inherited == null
                            ? Messages.AiFolderProperty_PreferredNone()
                            : Messages.AiFolderProperty_PreferredInherit(inherited.name(), inherited.folder()),
                    "");
            // The stored value comes from the folder, not the form, so that picking an item does not reload the list
            AiFolderProperty stored =
                    folder instanceof AbstractFolder<?> f ? f.getProperties().get(AiFolderProperty.class) : null;
            String current = stored == null ? null : stored.getPreferredProvider();
            boolean found = current == null;
            for (AiProvider p : AiContext.of(folder).visible()) {
                m.add(AiProviders.item(p), p.getQualifiedName());
                found |= p.getQualifiedName().equals(current);
            }
            if (!found) {
                m.add(AiContext.missing(current), current);
            }
            return m;
        }
    }
}
