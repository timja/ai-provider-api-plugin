package io.jenkins.plugins.aiprovider;

import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsStore;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.domains.Domain;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Run;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.aiprovider.folder.AiContext;
import io.jenkins.plugins.aiprovider.limits.AiLimits;
import java.io.IOException;
import java.util.List;
import java.util.function.Predicate;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Resolves the credentials a provider refers to by ID.
 *
 * <p>Where to look comes from the {@link Context} the current thread runs in, which {@link AiLimits} sets for each
 * request and the provider forms set for a folder's providers:</p>
 * <ul>
 * <li>A provider a folder defines finds the credentials that folder's jobs can use: those in the folder, in the
 *     folders above it, and global ones with global scope. System-scoped credentials are not found, as they are not
 *     for jobs.</li>
 * <li>A provider under Manage Jenkins › AI finds credentials of the job or build the request is about first, so a
 *     folder can hold its own API key under the same ID, then any global credential, system-scoped ones included.</li>
 * </ul>
 */
@Restricted(NoExternalUse.class)
public final class Secrets {

    /**
     * Where the credentials of the provider being called are looked up.
     *
     * @param folder the full name of the folder that defines the provider, or {@code null} for a provider on the AI
     *     page
     * @param item the full name of the job or folder the request is about, or {@code null}
     * @param runId the externalizable ID of the build the request is about, or {@code null}
     */
    public record Context(
            @CheckForNull String folder,
            @CheckForNull String item,
            @CheckForNull String runId) {

        public static final Context GLOBAL = new Context(null, null, null);

        public static Context of(@NonNull AiProvider provider, @CheckForNull ChatRequest request) {
            return new Context(
                    provider.getFolder(),
                    request != null ? request.item() : null,
                    request != null ? request.runId() : null);
        }
    }

    private static final ThreadLocal<Context> CONTEXT = new ThreadLocal<>();

    /** The API key the request being sent brings, if any. */
    private static final ThreadLocal<hudson.util.Secret> API_KEY = new ThreadLocal<>();

    /** Runs {@code call} with the API key of a request, or none. */
    public static <T> T withApiKey(@CheckForNull ChatRequest.ApiKeyOverride key, @NonNull Call<T> call)
            throws IOException, InterruptedException {
        hudson.util.Secret previous = API_KEY.get();
        if (key == null) {
            API_KEY.remove();
        } else {
            API_KEY.set(key.secret());
        }
        try {
            return call.call();
        } finally {
            if (previous == null) {
                API_KEY.remove();
            } else {
                API_KEY.set(previous);
            }
        }
    }

    /**
     * @return the API key the request being sent brings, to send instead of the provider's credential, or
     *     {@code null}
     */
    @CheckForNull
    public static String apiKeyOverride() {
        hudson.util.Secret s = API_KEY.get();
        return s == null ? null : s.getPlainText();
    }

    private Secrets() {}

    /** Something that runs with a context and may fail as a provider call does. */
    public interface Call<T> {
        public T call() throws IOException, InterruptedException;
    }

    /** Runs {@code call} with credentials looked up in {@code context}. */
    public static <T> T with(@NonNull Context context, @NonNull Call<T> call) throws IOException, InterruptedException {
        Context previous = CONTEXT.get();
        CONTEXT.set(context);
        try {
            return call.call();
        } finally {
            if (previous == null) {
                CONTEXT.remove();
            } else {
                CONTEXT.set(previous);
            }
        }
    }

    @NonNull
    private static Context context() {
        Context c = CONTEXT.get();
        return c != null ? c : Context.GLOBAL;
    }

    /**
     * @return the credential with that ID, or {@code null} if no ID is set
     * @throws AiProviderException if an ID is set but no credential has it
     */
    @CheckForNull
    public static StandardCredentials credentials(@CheckForNull String credentialsId) throws AiProviderException {
        String id = Util.fixEmptyAndTrim(credentialsId);
        if (id == null) {
            return null;
        }
        StandardCredentials c = find(id, StandardCredentials.class);
        if (c == null) {
            throw new AiProviderException(notFound(id, "credential"));
        }
        return c;
    }

    /**
     * @return the secret of the Secret text credential with that ID, or {@code null} if no ID is set
     * @throws AiProviderException if an ID is set but no Secret text credential has it
     */
    @CheckForNull
    public static String apiKey(@CheckForNull String credentialsId) throws AiProviderException {
        String id = Util.fixEmptyAndTrim(credentialsId);
        if (id == null) {
            return null;
        }
        StringCredentials c = find(id, StringCredentials.class);
        if (c == null) {
            throw new AiProviderException(notFound(id, "Secret text credential"));
        }
        return c.getSecret().getPlainText();
    }

    private static String notFound(String id, String kind) {
        String folder = context().folder();
        return folder != null
                ? "No " + kind + " with ID '" + id + "' is available in the folder " + folder + "."
                : "No " + kind + " with ID '" + id + "'.";
    }

    /**
     * @return the credential of that type with that ID, or {@code null} if no ID is set
     * @throws AiProviderException if an ID is set but no credential of that type has it
     */
    @CheckForNull
    public static <C extends StandardCredentials> C credentials(
            @CheckForNull String credentialsId, @NonNull Class<C> type, @NonNull String kind)
            throws AiProviderException {
        String id = Util.fixEmptyAndTrim(credentialsId);
        if (id == null) {
            return null;
        }
        C c = find(id, type);
        if (c == null) {
            throw new AiProviderException(notFound(id, kind));
        }
        return c;
    }

    @CheckForNull
    public static <C extends StandardCredentials> C find(String id, Class<C> type) {
        Context c = context();
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            String runId = c.runId();
            String itemName = c.item();
            String folderName = c.folder();
            Run<?, ?> run = runId != null ? run(runId) : null;
            Item item = itemName != null ? Jenkins.get().getItemByFullName(itemName) : null;
            if (item == null && run != null) {
                item = run.getParent();
            }
            if (folderName != null) {
                Item folder = Jenkins.get().getItemByFullName(folderName);
                if (!(folder instanceof ItemGroup<?> group)) {
                    return null;
                }
                if (run != null && AiContext.within(run.getParent(), folderName)) {
                    return CredentialsProvider.findCredentialById(id, type, run);
                }
                return CredentialsMatchers.firstOrNull(
                        CredentialsProvider.lookupCredentialsInItemGroup(type, group, ACL.SYSTEM2, List.of()),
                        CredentialsMatchers.withId(id));
            }
            C found = null;
            if (run != null) {
                found = CredentialsProvider.findCredentialById(id, type, run);
            } else if (item != null) {
                found = CredentialsMatchers.firstOrNull(
                        CredentialsProvider.lookupCredentialsInItem(type, item, ACL.SYSTEM2, List.of()),
                        CredentialsMatchers.withId(id));
            }
            if (found != null) {
                return found;
            }
            return CredentialsMatchers.firstOrNull(
                    CredentialsProvider.lookupCredentialsInItemGroup(type, Jenkins.get(), ACL.SYSTEM2, List.of()),
                    CredentialsMatchers.withId(id));
        }
    }

    /**
     * Where a credential that {@link #find} returned is stored: {@code global} for Jenkins, a folder's full name for
     * a folder's store, looked for from the current context outwards as the lookup does. A credential from a store
     * that is not on that path, such as a user's, gives the context itself, so it is only the same as another
     * credential found in the same context.
     *
     * @param same whether a stored credential with the same ID is the one that was found
     */
    @NonNull
    public static String storeOf(@NonNull StandardCredentials found, @NonNull Predicate<Credentials> same) {
        Context c = context();
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            ItemGroup<?> g = group(c);
            while (g != null) {
                for (CredentialsStore store : CredentialsProvider.lookupStores(g)) {
                    if (store.getContext() == g && holds(store, found, same)) {
                        return g instanceof Item folder ? "folder:" + folder.getFullName() : "global";
                    }
                }
                g = g instanceof Item item ? item.getParent() : null;
            }
        }
        return "context:" + c.folder() + "|" + c.item() + "|" + c.runId();
    }

    private static boolean holds(CredentialsStore store, StandardCredentials found, Predicate<Credentials> same) {
        for (Domain d : store.getDomains()) {
            for (Credentials stored : store.getCredentials(d)) {
                if (stored instanceof StandardCredentials s && found.getId().equals(s.getId()) && same.test(stored)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The folder or Jenkins that {@link #find} starts looking from in a context. */
    @CheckForNull
    private static ItemGroup<?> group(Context c) {
        Jenkins j = Jenkins.get();
        if (c.folder() != null) {
            return j.getItemByFullName(c.folder()) instanceof ItemGroup<?> g ? g : null;
        }
        Item item = c.item() != null ? j.getItemByFullName(c.item()) : null;
        if (item == null && c.runId() != null) {
            Run<?, ?> run = run(c.runId());
            item = run != null ? run.getParent() : null;
        }
        if (item instanceof ItemGroup<?> g) {
            return g;
        }
        return item != null ? item.getParent() : j;
    }

    @CheckForNull
    public static Run<?, ?> run(@NonNull String runId) {
        try {
            return Run.fromExternalizableId(runId);
        } catch (IllegalArgumentException | org.springframework.security.access.AccessDeniedException e) {
            return null;
        }
    }
}
