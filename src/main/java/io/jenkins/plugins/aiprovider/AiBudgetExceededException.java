package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.time.LocalDate;

/**
 * A daily or monthly budget set for the provider under Manage Jenkins › AI was reached, so the request was not sent.
 * The provider can be used again at the start of the next calendar day or month, which {@link #getRetryAfter()} and
 * {@link #getResetsOn()} give.
 */
public class AiBudgetExceededException extends AiLimitException {

    private final LocalDate resetsOn;
    private final boolean daily;

    /** A monthly budget was reached. */
    public AiBudgetExceededException(
            @NonNull String message, @NonNull Duration retryAfter, @NonNull LocalDate resetsOn) {
        this(message, retryAfter, resetsOn, false);
    }

    /**
     * @param daily whether a daily budget was reached, rather than a monthly one
     */
    public AiBudgetExceededException(
            @NonNull String message, @NonNull Duration retryAfter, @NonNull LocalDate resetsOn, boolean daily) {
        super(message, Reason.QUOTA, -1, retryAfter);
        this.resetsOn = resetsOn;
        this.daily = daily;
    }

    /**
     * @return whether a daily budget was reached; false for a monthly one
     */
    public boolean isDaily() {
        return daily;
    }

    /**
     * @return the day the budget starts again, in the controller's time zone: tomorrow for a daily budget, the first
     *     day of the next month for a monthly one
     */
    @NonNull
    public LocalDate getResetsOn() {
        return resetsOn;
    }
}
