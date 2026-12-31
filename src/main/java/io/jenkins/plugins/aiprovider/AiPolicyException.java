package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * The data sharing settings under Manage Jenkins › AI do not allow the request to go to the provider: its endpoint
 * is not in the allowed list, it is hosted while only providers on your own infrastructure are allowed, or the
 * request holds a kind of data that may not go to hosted providers. Nothing was sent.
 *
 * <p>Like the other {@link AiLimitException}s, a {@linkplain AiProviders#chat fallback} moves on to the next
 * provider, and plugins should report the request as skipped, never fail a build because of it.</p>
 */
public class AiPolicyException extends AiLimitException {

    private final String shortReason;

    public AiPolicyException(@NonNull String message, @NonNull String shortReason) {
        super(message, Reason.NOT_ALLOWED, -1, null);
        this.shortReason = shortReason;
    }

    /**
     * @return why, short enough to show next to a reply, such as {@code hosted providers are not allowed}
     */
    @NonNull
    public String getShortReason() {
        return shortReason;
    }
}
