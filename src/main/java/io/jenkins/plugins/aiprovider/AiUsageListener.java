package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.ExtensionList;
import hudson.ExtensionPoint;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Told about every call of {@link AiProvider#chat}, for example to publish metrics or keep an audit trail.
 *
 * <p>Listeners run on the thread that made the call, after it ends, so they should return quickly.
 * An exception from a listener is logged and does not affect the call.</p>
 */
public abstract class AiUsageListener implements ExtensionPoint {

    private static final Logger LOGGER = Logger.getLogger(AiUsageListener.class.getName());

    public abstract void onUsage(@NonNull AiUsageRecord record);

    @Restricted(NoExternalUse.class)
    public static void fire(AiUsageRecord record) {
        for (AiUsageListener l : ExtensionList.lookup(AiUsageListener.class)) {
            try {
                l.onUsage(record);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "AI usage listener " + l.getClass().getName() + " failed", e);
            }
        }
    }
}
