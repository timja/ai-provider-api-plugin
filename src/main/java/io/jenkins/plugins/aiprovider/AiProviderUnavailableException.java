package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * The provider could not be reached, did not answer in time, or failed with a server error (HTTP 5xx other than
 * the 503 and 529 that are retried as {@link AiLimitException}). The request itself may be fine, so another
 * provider, or the same one later, might answer it.
 *
 * <p>Other {@link AiProviderException}s mean the request was rejected, for example HTTP 400, 401, 403 or 404,
 * and sending it again unchanged would fail the same way.</p>
 */
public class AiProviderUnavailableException extends AiProviderException {

    public AiProviderUnavailableException(@NonNull String message, int status, @CheckForNull Throwable cause) {
        super(message, status, cause);
    }
}
