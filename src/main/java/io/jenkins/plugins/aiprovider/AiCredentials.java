package io.jenkins.plugins.aiprovider;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;

/**
 * Finds the credentials a provider refers to by ID, where the provider is being used. Providers of other plugins call
 * this from {@link AiProvider#sendChat}, {@link AiProvider#listModels} and the like, never
 * {@link com.cloudbees.plugins.credentials.CredentialsProvider} directly, so that their credentials resolve as the
 * built-in providers' do:
 * <ul>
 * <li>A provider a folder defines finds the credentials that folder's jobs can use: those in the folder, in the
 *     folders above it, and global ones with global scope. System-scoped credentials are not found, as they are not
 *     for jobs.</li>
 * <li>A provider under Manage Jenkins › AI finds credentials of the job or build the request is about first, so a
 *     folder can hold its own API key under the same ID, then any global credential, system-scoped ones included.</li>
 * </ul>
 *
 * <p>Where to look comes from the request being sent: {@link AiProvider#chat} and the form buttons of
 * {@link AiProviderDescriptor} set it. Outside them only global credentials are found.</p>
 */
public final class AiCredentials {

    private AiCredentials() {}

    /**
     * @return the credential with that ID, of any type, or {@code null} if no ID is set
     * @throws AiProviderException if an ID is set but no credential has it
     */
    @CheckForNull
    public static StandardCredentials get(@CheckForNull String credentialsId) throws AiProviderException {
        return Secrets.credentials(credentialsId);
    }

    /**
     * @param kind what the credential is, for the error message, such as {@code Username with password credential}
     * @return the credential of that type with that ID, or {@code null} if no ID is set
     * @throws AiProviderException if an ID is set but no credential of that type has it
     */
    @CheckForNull
    public static <C extends StandardCredentials> C get(
            @CheckForNull String credentialsId, @NonNull Class<C> type, @NonNull String kind)
            throws AiProviderException {
        return Secrets.credentials(credentialsId, type, kind);
    }

    /**
     * @return the credential of that type with that ID, or {@code null} if no ID is set or none of that type has it,
     *     for credentials that may be of one of several types
     */
    @CheckForNull
    public static <C extends StandardCredentials> C find(@CheckForNull String credentialsId, @NonNull Class<C> type) {
        String id = Util.fixEmptyAndTrim(credentialsId);
        return id == null ? null : Secrets.find(id, type);
    }

    /**
     * @return the secret of the Secret text credential with that ID, such as an API key, or {@code null} if no ID is
     *     set
     * @throws AiProviderException if an ID is set but no Secret text credential has it
     */
    @CheckForNull
    public static String secretText(@CheckForNull String credentialsId) throws AiProviderException {
        return Secrets.apiKey(credentialsId);
    }

    /**
     * @return the API key the request being sent brings ({@link ChatRequest.Builder#apiKeyOverride}), to send instead
     *     of the provider's credential, or {@code null}. Only set while {@link AiProvider#sendChat} runs for a
     *     provider that {@linkplain AiProvider#supportsApiKeyOverride() takes one}. Never log it.
     */
    @CheckForNull
    public static String apiKeyOverride() {
        return Secrets.apiKeyOverride();
    }
}
