package io.jenkins.plugins.aiprovider.folder;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;
import hudson.model.Item;
import hudson.model.Run;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.AccessControlled;
import io.jenkins.plugins.aiprovider.AiPermissions;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.Secrets;
import io.jenkins.plugins.aiprovider.config.AiAccess;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.config.AiProviderForm;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.springframework.security.core.Authentication;

/**
 * The AI settings that apply to a request: those of the folders around the job or folder it is about, nearest
 * first, over the AI page.
 *
 * <ul>
 * <li>AI turned off in any of the folders refuses the request.</li>
 * <li>A request that names no provider tries, in order: the preferred provider of the nearest folder that sets
 *     one, the providers of each folder, nearest folder first and each folder's in their order, then the providers
 *     of the AI page in their order. Each is tried once, and providers that are turned off are left out.</li>
 * <li>A request that names a provider tries that one. If it can't answer, the others follow in the order above only
 *     if falling back from a chosen provider is on: as the nearest folder that says sets it, else the AI page.</li>
 * <li>A provider name alone, such as {@code local}, means the AI page's provider of that name. A name with the
 *     folder in front, such as {@code team-a/local}, means the provider that folder defines. A folder's provider
 *     never hides the AI page's provider of the same name.</li>
 * <li>A folder that lists allowed providers refuses every other provider, except those it defines itself.
 *     Each folder's list applies, so a subfolder can only narrow it.</li>
 * <li>A provider a folder defines is only used for requests about that folder or what is in it.</li>
 * </ul>
 *
 * <p>The data sharing settings, the providers' limits and the AI/Use permission are not set per folder.</p>
 */
@Restricted(NoExternalUse.class)
public final class AiContext {

    /** One folder's AI settings. */
    public record Level(
            @NonNull String folder,
            boolean disabled,
            @CheckForNull String preferredProvider,
            @CheckForNull Boolean fallbackForChosen,
            @NonNull List<String> allowedProviders,
            @NonNull List<AiProvider> providers) {}

    /** The job or folder the request is about, or {@code null}. */
    @CheckForNull
    public final Item item;

    /** The build the request is about, or {@code null}. */
    @CheckForNull
    public final Run<?, ?> run;

    /** The folders around {@link #item} that have AI settings, nearest first. */
    public final List<Level> levels;

    private AiContext(@CheckForNull Item item, @CheckForNull Run<?, ?> run) {
        this.item = item;
        this.run = run;
        this.levels = item != null && AiFolders.available() ? AiFolders.levels(item) : List.of();
    }

    /** The settings for a request about the job or folder it names, or the job of its build. */
    @NonNull
    public static AiContext of(@NonNull ChatRequest request) {
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            String runId = request.runId();
            Run<?, ?> run = runId != null ? Secrets.run(runId) : null;
            Item item = null;
            String name = Util.fixEmptyAndTrim(request.item());
            if (name != null) {
                item = Jenkins.get().getItemByFullName(name);
            }
            if (item == null && run != null) {
                item = run.getParent();
            }
            return new AiContext(item, run);
        }
    }

    /** The settings for requests about {@code item}, or the AI page's alone if it is {@code null}. */
    @NonNull
    public static AiContext of(@CheckForNull Item item) {
        return new AiContext(item, null);
    }

    /** Whether {@code item} is the folder with that full name or is inside it. */
    public static boolean within(@CheckForNull Item item, @NonNull String folder) {
        if (item == null) {
            return false;
        }
        String n = item.getFullName();
        return n.equals(folder) || n.startsWith(folder + "/");
    }

    /**
     * Refuses the request if AI is turned off in one of the folders, or the AI/Use permission is required and the
     * authentication the call runs as lacks it on the job or folder, or on Jenkins for a request about neither.
     * A call that runs as the system, such as a build that has no authentication of its own, is not checked.
     */
    public void checkRequest() throws AiPolicyException {
        for (Level l : levels) {
            if (l.disabled()) {
                throw new AiPolicyException(
                        Messages.AiContext_FolderOff(l.folder()), Messages.AiContext_FolderOffShort(l.folder()));
            }
        }
        if (!AiAccess.get().isRequireUsePermission()) {
            return;
        }
        Authentication a = Jenkins.getAuthentication2();
        if (ACL.SYSTEM2.equals(a)) {
            return;
        }
        AccessControlled target = item != null ? item : Jenkins.get();
        if (!target.getACL().hasPermission2(a, AiPermissions.USE)) {
            throw new AiPolicyException(
                    item != null
                            ? Messages.AiContext_NoUse(a.getName(), item.getFullDisplayName())
                            : Messages.AiContext_NoUseGlobal(a.getName()),
                    Messages.AiContext_NoUseShort(a.getName()));
        }
    }

    /**
     * Refuses a provider that a folder defines if the request is not about that folder or something in it, and a
     * provider that a folder's list of allowed providers leaves out.
     */
    public void checkProvider(@NonNull AiProvider p) throws AiPolicyException {
        String owner = p.getFolder();
        if (owner != null && !within(item, owner)) {
            throw new AiPolicyException(
                    Messages.AiContext_OtherFolder(p.getQualifiedName(), owner),
                    Messages.AiContext_OtherFolderShort(owner));
        }
        String refusedBy = refusedBy(p);
        if (refusedBy != null) {
            throw new AiPolicyException(
                    Messages.AiContext_NotAllowed(p.getQualifiedName(), refusedBy),
                    Messages.AiContext_NotAllowedShort(refusedBy));
        }
    }

    /** The folder whose list of allowed providers leaves the provider out, or {@code null} if none does. */
    @CheckForNull
    public String refusedBy(@NonNull AiProvider p) {
        for (Level l : levels) {
            List<String> allowed = l.allowedProviders();
            if (allowed.isEmpty() || l.folder().equals(p.getFolder())) {
                continue;
            }
            if (!allowed.contains(p.getQualifiedName())) {
                return l.folder();
            }
        }
        return null;
    }

    /** The preferred provider's name and the folder that sets it, or {@code null} if no folder sets one. */
    public record Preferred(@NonNull String name, @NonNull String folder) {}

    @CheckForNull
    public Preferred preferred() {
        for (Level l : levels) {
            String name = l.preferredProvider();
            if (name != null) {
                return new Preferred(name, l.folder());
            }
        }
        return null;
    }

    /**
     * Whether a provider a plugin picks, or that is not in the fallback list, falls back through the chains of the
     * folders and the AI page: as the nearest folder that says sets it, else the AI page.
     */
    public boolean fallbackForChosen() {
        for (Level l : levels) {
            Boolean own = l.fallbackForChosen();
            if (own != null) {
                return own;
            }
        }
        return AiProviderConfiguration.get().isFallbackForChosenProviders();
    }

    /**
     * @param name a provider name, a name with its folder in front, or {@code null} for the default provider: the
     *     first that {@link #chain} tries, before leaving out those the folders do not allow
     * @return the provider, or {@code null} if there is none by that name here
     */
    @CheckForNull
    public AiProvider find(@CheckForNull String name) {
        String wanted = Util.fixEmptyAndTrim(name);
        if (wanted != null) {
            return named(wanted);
        }
        for (Candidate c : order()) {
            if (c.provider() != null) {
                return c.provider();
            }
        }
        return null;
    }

    /**
     * @param wanted a provider name, which means the AI page's provider, or a name with its folder in front
     * @return the provider, or {@code null} if there is none by that name in the folders or on the AI page
     */
    @CheckForNull
    private AiProvider named(@NonNull String wanted) {
        if (wanted.contains("/")) {
            for (Level l : levels) {
                for (AiProvider p : l.providers()) {
                    if (wanted.equals(p.getQualifiedName())) {
                        return p;
                    }
                }
            }
            return null;
        }
        for (AiProvider p : AiProviderConfiguration.get().getProviders()) {
            if (wanted.equals(p.getName())) {
                return p;
            }
        }
        return null;
    }

    /** A name in a chain of providers, and the provider it means, or {@code null} if there is none. */
    public record Candidate(
            @NonNull String name, @CheckForNull AiProvider provider) {}

    /**
     * The providers {@link AiProviders#chat} tries, in order: with no name, the {@linkplain #order() order} of the
     * folders and the AI page; with a name, that provider, followed by the rest of the order only if
     * {@linkplain #fallbackForChosen() chosen providers fall back}. Providers the folders do not allow are left out.
     *
     * @throws AiPolicyException if a provider was named that the folders do not allow, or none they allow is left
     */
    @NonNull
    public List<AiProvider> chain(@CheckForNull String name) throws AiPolicyException {
        List<Candidate> candidates = candidates(name);
        List<AiProvider> out = new ArrayList<>();
        String folder = null;
        for (Candidate c : candidates) {
            AiProvider p = c.provider();
            if (p == null) {
                continue;
            }
            String refused = refusedBy(p);
            if (refused == null) {
                out.add(p);
            } else if (folder == null) {
                folder = refused;
            }
        }
        if (out.isEmpty() && folder != null) {
            throw new AiPolicyException(
                    Messages.AiContext_NoneAllowed(folder), Messages.AiContext_NotAllowedShort(folder));
        }
        return out;
    }

    /**
     * The names {@link #chain} goes through, in order, before leaving out those the folders do not allow; for the
     * forms, which show why they are skipped. Empty if there is no such provider.
     *
     * @throws AiPolicyException if a provider was named that the folders do not allow
     */
    @NonNull
    public List<Candidate> candidates(@CheckForNull String name) throws AiPolicyException {
        String wanted = Util.fixEmptyAndTrim(name);
        if (wanted == null) {
            return order();
        }
        AiProvider first = find(wanted);
        if (first == null) {
            return List.of();
        }
        checkProvider(first);
        List<Candidate> out = new ArrayList<>();
        out.add(new Candidate(first.getQualifiedName(), first));
        if (fallbackForChosen()) {
            for (Candidate c : order()) {
                add(out, c.name(), c.provider());
            }
        }
        return out;
    }

    /**
     * The order for a request that names no provider: the preferred provider, then the folders' providers, nearest
     * folder first, then the AI page's, each once and leaving out those that are turned off. If every provider is
     * off, the first one, so that the request says so.
     */
    @NonNull
    public List<Candidate> order() {
        List<Candidate> out = new ArrayList<>();
        Preferred preferred = preferred();
        if (preferred != null) {
            AiProvider p = find(preferred.name());
            if (p == null) {
                add(out, preferred.name(), null);
            } else if (p.isEnabled()) {
                add(out, p.getQualifiedName(), p);
            }
        }
        AiProvider firstOff = null;
        for (AiProvider p : visible()) {
            if (p.isEnabled()) {
                add(out, p.getQualifiedName(), p);
            } else if (firstOff == null) {
                firstOff = p;
            }
        }
        if (out.stream().noneMatch(c -> c.provider() != null) && firstOff != null) {
            add(out, firstOff.getQualifiedName(), firstOff);
        }
        return out;
    }

    /** Adds a name unless it, or the provider it means, is already there. */
    private static void add(List<Candidate> chain, String name, @CheckForNull AiProvider p) {
        for (Candidate c : chain) {
            if (p != null ? p.equals(c.provider()) : name.equals(c.name())) {
                return;
            }
        }
        chain.add(new Candidate(p != null ? p.getQualifiedName() : name, p));
    }

    /**
     * How a name in a chain is shown in the forms: the provider's name, or the name with why it is skipped, such as
     * {@code x (not allowed in the folder team-a)}.
     */
    @NonNull
    public String label(@NonNull Candidate c) {
        AiProvider p = c.provider();
        if (p == null) {
            return missing(c.name());
        }
        String refused = refusedBy(p);
        return refused == null ? c.name() : Messages.AiContext_SkippedNotAllowed(c.name(), refused);
    }

    /**
     * How a name that means no provider is shown: a folder's provider while folders may not define providers says
     * so, anything else is "no such provider".
     */
    @NonNull
    public static String missing(@NonNull String name) {
        return name.contains("/") && !AiProviderConfiguration.get().isAllowFolderProviders()
                ? Messages.AiContext_SkippedFolderProvidersOff(name)
                : Messages.AiContext_SkippedMissing(name);
    }

    /** {@link #label}s of the names, joined with arrows, or "none". */
    @NonNull
    public String labels(@NonNull List<Candidate> chain) {
        return AiProviderForm.chain(chain.stream().map(this::label).toList());
    }

    /**
     * The providers that can be picked here: those the folders define, nearest folder first, then those of the AI
     * page. Folders' providers go by their names with the folder in front, so none hides another.
     */
    @NonNull
    public List<AiProvider> visible() {
        List<AiProvider> out = new ArrayList<>();
        for (Level l : levels) {
            out.addAll(l.providers());
        }
        out.addAll(AiProviderConfiguration.get().getProviders());
        return out;
    }
}
