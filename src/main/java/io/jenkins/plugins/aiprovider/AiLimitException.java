package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;

/**
 * A request was not answered because of a limit: the provider is rate limiting or overloaded, all of the
 * provider's request slots in Jenkins stayed busy, a quota or monthly budget set under Manage Jenkins › AI was
 * reached, the provider is turned off there, or the data sharing settings there do not allow the request to go to
 * it.
 *
 * <p>This is not a fault in the build or the plugin. A plugin that calls a model should treat it as
 * “skipped”, show the message, and carry on; it should never fail a build because of it.</p>
 */
public class AiLimitException extends AiProviderException {

    /** Which limit stopped the request. */
    public enum Reason {
        /** The provider answered HTTP 429, 503 or 529 and kept doing so after the retries. */
        RATE_LIMITED,
        /** Every request slot for the provider stayed busy for as long as the request may wait. */
        BUSY,
        /**
         * A quota for the provider was reached: requests or tokens per hour, or a monthly budget
         * ({@link AiBudgetExceededException}).
         */
        QUOTA,
        /** An administrator turned the provider off. */
        DISABLED,
        /**
         * The data sharing settings on the AI page do not allow the request to go to the provider
         * ({@link AiPolicyException}).
         */
        NOT_ALLOWED
    }

    private final Reason reason;
    private final Duration retryAfter;

    public AiLimitException(
            @NonNull String message, @NonNull Reason reason, int status, @CheckForNull Duration retryAfter) {
        super(message, status, null);
        this.reason = reason;
        this.retryAfter = retryAfter;
    }

    @NonNull
    public Reason getReason() {
        return reason;
    }

    /**
     * @return how long to wait before trying again, if known
     */
    @CheckForNull
    public Duration getRetryAfter() {
        return retryAfter;
    }
}
