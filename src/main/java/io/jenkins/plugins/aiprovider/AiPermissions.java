package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Item;
import hudson.security.AccessControlled;
import hudson.security.Permission;
import hudson.security.PermissionGroup;
import hudson.security.PermissionScope;
import io.jenkins.plugins.aiprovider.config.AiAccess;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.DoNotUse;

/**
 * The AI/Use permission: who may have a model answer for them, on which jobs and folders.
 *
 * <p>It is checked only while <em>Require the AI/Use permission</em> is on under Manage Jenkins › AI
 * ({@link AiAccess}). Then {@link AiProviders#chat} and {@link AiProvider#chat} refuse a request, as
 * {@linkplain AiPolicyException not allowed}, if the authentication the call runs as lacks it on the job or folder the
 * request is about, or on Jenkins for a request about neither. A call that runs as the system is not checked: a build
 * runs as the system unless an authorization plugin gives it an authentication of its own, which is then checked.</p>
 *
 * <p>It is implied by Overall/Administer only, so that turning the switch on takes AI away from everyone else until
 * it is granted, per folder if the authorization strategy allows that. Plugins should check {@link #hasUse(Item)}
 * before offering an action that asks a model, such as a button.</p>
 */
public final class AiPermissions {

    private static final Logger LOGGER = Logger.getLogger(AiPermissions.class.getName());

    private AiPermissions() {}

    public static final PermissionGroup GROUP =
            new PermissionGroup(AiPermissions.class, Messages._AiPermissions_Group());

    public static final Permission USE = new Permission(
            GROUP, "Use", Messages._AiPermissions_Use_Description(), Jenkins.ADMINISTER, true, new PermissionScope[] {
                PermissionScope.JENKINS, PermissionScope.ITEM_GROUP, PermissionScope.ITEM
            });

    /** Registers the permission before authorization strategies load their settings, which may grant it. */
    @Initializer(after = InitMilestone.PLUGINS_STARTED, before = InitMilestone.SYSTEM_CONFIG_LOADED)
    @Restricted(DoNotUse.class)
    public static void register() {
        LOGGER.fine(() -> "Registered " + USE.getId());
    }

    /**
     * @return whether {@link AiProviders#chat} checks {@link #USE}
     */
    public static boolean isRequired() {
        return AiAccess.get().isRequireUsePermission();
    }

    /**
     * @param item the job or folder the request would be about, or {@code null} for Jenkins
     * @return whether the current user may have a model answer about {@code item}: always while the permission is not
     *     required
     */
    public static boolean hasUse(@CheckForNull Item item) {
        if (!isRequired()) {
            return true;
        }
        AccessControlled target = item != null ? item : Jenkins.get();
        return target.hasPermission(USE);
    }
}
