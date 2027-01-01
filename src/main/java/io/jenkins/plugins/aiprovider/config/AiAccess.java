package io.jenkins.plugins.aiprovider.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import io.jenkins.plugins.aiprovider.AiPermissions;
import io.jenkins.plugins.aiprovider.Messages;
import jenkins.ai.AiCategory;
import jenkins.model.GlobalConfiguration;
import jenkins.model.GlobalConfigurationCategory;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * Who may use AI, shown on the AI page under Manage Jenkins as Access.
 *
 * <p>In Configuration as Code:</p>
 * <pre>{@code
 * ai:
 *   access:
 *     requireUsePermission: true
 * }</pre>
 *
 * @see AiPermissions
 */
@Extension(ordinal = 150)
@Symbol("access")
public class AiAccess extends GlobalConfiguration {

    private boolean requireUsePermission;

    public AiAccess() {
        load();
    }

    public static AiAccess get() {
        return ExtensionList.lookupSingleton(AiAccess.class);
    }

    @NonNull
    @Override
    public GlobalConfigurationCategory getCategory() {
        return GlobalConfigurationCategory.get(AiCategory.class);
    }

    @NonNull
    @Override
    public String getDisplayName() {
        return Messages.AiAccess_DisplayName();
    }

    /**
     * @return whether a user needs {@link AiPermissions#USE} on the job or folder to have a model answer about it.
     *     Off by default, so that anyone who can use a plugin's AI features keeps using them.
     */
    public boolean isRequireUsePermission() {
        return requireUsePermission;
    }

    @DataBoundSetter
    public void setRequireUsePermission(boolean requireUsePermission) {
        this.requireUsePermission = requireUsePermission;
        save();
    }
}
