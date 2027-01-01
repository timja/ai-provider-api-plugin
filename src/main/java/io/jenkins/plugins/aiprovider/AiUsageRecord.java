package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.time.Instant;

/**
 * One call of {@link AiProvider#chat}: who made it, which provider answered, and how it went.
 * It holds no prompt or reply text.
 *
 * @param time when the call started
 * @param provider the provider's name
 * @param model the model that answered, or the configured model if the call did not get an answer
 * @param outcome how the call ended
 * @param inputTokens tokens in the prompt, if the server reported them
 * @param outputTokens tokens generated, if the server reported them
 * @param duration how long the call took, waiting for a free request slot included
 * @param waited how long the call waited for a free request slot
 * @param purpose what the call was for, from {@link ChatRequest#purpose()}
 * @param userId the Jenkins user the call was made for
 * @param runId the externalizable ID of the build the call was about
 * @param masked how many secrets the data sharing settings masked in the prompt; 0 if masking is off
 * @param test whether this was Test connection on the AI page, which does not count towards quotas, budgets or the
 *     usage totals
 * @param ownKey whether the call used an API key the request brought ({@link ChatRequest.Builder#apiKeyOverride}),
 *     such as the user's own, so its tokens and spend are not the provider's: they count towards no token or spending
 *     budget, only towards the request counts
 */
public record AiUsageRecord(
        @NonNull Instant time,
        @NonNull String provider,
        @CheckForNull String model,
        @NonNull Outcome outcome,
        @CheckForNull Integer inputTokens,
        @CheckForNull Integer outputTokens,
        @NonNull Duration duration,
        @NonNull Duration waited,
        @CheckForNull String purpose,
        @CheckForNull String userId,
        @CheckForNull String runId,
        int masked,
        boolean test,
        boolean ownKey) {

    /** A record of a call made with the provider's own credential. */
    public AiUsageRecord(
            @NonNull Instant time,
            @NonNull String provider,
            @CheckForNull String model,
            @NonNull Outcome outcome,
            @CheckForNull Integer inputTokens,
            @CheckForNull Integer outputTokens,
            @NonNull Duration duration,
            @NonNull Duration waited,
            @CheckForNull String purpose,
            @CheckForNull String userId,
            @CheckForNull String runId,
            int masked,
            boolean test) {
        this(
                time,
                provider,
                model,
                outcome,
                inputTokens,
                outputTokens,
                duration,
                waited,
                purpose,
                userId,
                runId,
                masked,
                test,
                false);
    }

    /** A record of a call that was not a test and in which nothing was masked. */
    public AiUsageRecord(
            @NonNull Instant time,
            @NonNull String provider,
            @CheckForNull String model,
            @NonNull Outcome outcome,
            @CheckForNull Integer inputTokens,
            @CheckForNull Integer outputTokens,
            @NonNull Duration duration,
            @NonNull Duration waited,
            @CheckForNull String purpose,
            @CheckForNull String userId,
            @CheckForNull String runId) {
        this(
                time,
                provider,
                model,
                outcome,
                inputTokens,
                outputTokens,
                duration,
                waited,
                purpose,
                userId,
                runId,
                0,
                false,
                false);
    }

    /** How a call ended. */
    public enum Outcome {
        /** The model answered. */
        OK,
        /** The request failed, for example because the server could not be reached or rejected it. */
        ERROR,
        /** The provider kept rate limiting or was overloaded. */
        RATE_LIMITED,
        /** Every request slot for the provider stayed busy. */
        BUSY,
        /** A quota for the last hour set on the AI page was reached, so nothing was sent. */
        QUOTA,
        /** A daily or monthly budget set on the AI page was reached, so nothing was sent. */
        BUDGET,
        /** The provider is turned off on the AI page, so nothing was sent. */
        OFF,
        /** The data sharing settings on the AI page do not allow the request to go to the provider, so nothing was sent. */
        BLOCKED;

        /**
         * @return whether the request reached the server, so that it counts towards the monthly budgets
         */
        public boolean sent() {
            return this == OK || this == ERROR || this == RATE_LIMITED;
        }
    }

    /**
     * @return input and output tokens together, counting unreported ones as 0
     */
    public long totalTokens() {
        return (inputTokens != null ? inputTokens : 0L) + (outputTokens != null ? outputTokens : 0L);
    }
}
