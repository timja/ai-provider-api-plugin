package io.jenkins.plugins.aiprovider.limits;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Action;
import io.jenkins.plugins.aiprovider.Messages;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.Collection;
import java.util.List;
import jenkins.ai.AiGlobalConfiguration;
import jenkins.model.Jenkins;
import jenkins.model.TransientActionFactory;
import jenkins.model.menu.Group;
import jenkins.model.menu.event.DialogEvent;
import jenkins.model.menu.event.Event;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.verb.GET;

/**
 * The View usage button in the app bar of the AI page. It opens the usage tables in a dialog, and its page at
 * {@code /manage/ai/usage} shows them on a page of their own. Read only, for administrators and users with
 * Overall/Manage or Overall/System Read.
 */
@Restricted(NoExternalUse.class)
public class AiUsageAction implements Action {

    @Override
    public String getIconFileName() {
        return "symbol-analytics";
    }

    @Override
    public String getDisplayName() {
        return Messages.AiUsageAction_DisplayName();
    }

    @Override
    public String getUrlName() {
        return "usage";
    }

    @Override
    public Group getGroup() {
        return Group.IN_APP_BAR;
    }

    @Override
    public Event getEvent() {
        return DialogEvent.of(getUrlName() + "/dialog");
    }

    /** For the usage tables. */
    public AiUsage getUsage() {
        return AiUsage.get();
    }

    /** The usage tables on a page of their own, which the dialog links to. */
    @GET
    public void doIndex(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        checkPermission();
        req.getView(this, "page.jelly").forward(req, rsp);
    }

    /** The usage tables, without the page layout, which the dialog loads when it opens. */
    @GET
    public void doDialog(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        checkPermission();
        req.getView(this, "dialog.jelly").forward(req, rsp);
    }

    static boolean hasPermission() {
        return Jenkins.get().hasAnyPermission(Jenkins.MANAGE, Jenkins.SYSTEM_READ);
    }

    private static void checkPermission() {
        Jenkins.get().checkAnyPermission(Jenkins.MANAGE, Jenkins.SYSTEM_READ);
    }

    /** Adds the action to the AI page for users who can see the usage. */
    @Extension
    @Restricted(NoExternalUse.class)
    public static class Factory extends TransientActionFactory<AiGlobalConfiguration> {
        @Override
        public Class<AiGlobalConfiguration> type() {
            return AiGlobalConfiguration.class;
        }

        @NonNull
        @Override
        public Collection<? extends Action> createFor(@NonNull AiGlobalConfiguration target) {
            return hasPermission() ? List.of(new AiUsageAction()) : List.of();
        }
    }
}
