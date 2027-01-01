package io.jenkins.plugins.aiprovider.provider.anthropic;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.impl.BaseStandardCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.User;
import hudson.security.ACL;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.policy.Endpoints;
import java.net.URI;
import java.net.URISyntaxException;
import jenkins.model.Jenkins;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * Access to the Claude API through workload identity federation: an OpenID Connect identity token from Jenkins
 * is exchanged for a short-lived Anthropic access token, so no API key is stored.
 *
 * <p>AI providers use it on the controller, and the {@code anthropicWorkloadIdentity} binding gives builds the
 * environment variables the Anthropic SDKs and Claude Code read.
 *
 * @see <a href="https://platform.claude.com/docs/en/manage-claude/workload-identity-federation">Workload Identity Federation</a>
 */
public class AnthropicWorkloadIdentityCredentials extends BaseStandardCredentials {

    private static final long serialVersionUID = 1L;

    private final String identityTokenCredentialsId;
    private final String federationRuleId;
    private final String organizationId;
    private String serviceAccountId;
    private String workspaceId;
    private String apiUrl;
    private boolean allowOtherBaseUrls;

    @DataBoundConstructor
    public AnthropicWorkloadIdentityCredentials(
            @CheckForNull CredentialsScope scope,
            @CheckForNull String id,
            @CheckForNull String description,
            String identityTokenCredentialsId,
            String federationRuleId,
            String organizationId) {
        super(scope, id, description);
        this.identityTokenCredentialsId = Util.fixEmptyAndTrim(identityTokenCredentialsId);
        this.federationRuleId = Util.fixEmptyAndTrim(federationRuleId);
        this.organizationId = Util.fixEmptyAndTrim(organizationId);
    }

    /** The ID of the Secret text credential that mints identity tokens, such as an OpenID Connect id token. */
    public String getIdentityTokenCredentialsId() {
        return identityTokenCredentialsId;
    }

    public String getFederationRuleId() {
        return federationRuleId;
    }

    public String getOrganizationId() {
        return organizationId;
    }

    public String getServiceAccountId() {
        return serviceAccountId;
    }

    @DataBoundSetter
    public void setServiceAccountId(String serviceAccountId) {
        this.serviceAccountId = Util.fixEmptyAndTrim(serviceAccountId);
    }

    public String getWorkspaceId() {
        return workspaceId;
    }

    @DataBoundSetter
    public void setWorkspaceId(String workspaceId) {
        this.workspaceId = Util.fixEmptyAndTrim(workspaceId);
    }

    /**
     * @return the Claude API the identity token is exchanged with and the access token is for, or {@code null} for
     *     {@code https://api.anthropic.com}
     */
    @CheckForNull
    public String getApiUrl() {
        return apiUrl;
    }

    @DataBoundSetter
    public void setApiUrl(@CheckForNull String apiUrl) {
        String u = Util.fixEmptyAndTrim(apiUrl);
        this.apiUrl = u == null ? null : Endpoints.stripTrailingSlashes(u);
    }

    /**
     * @return whether providers whose API URL is on another server may use the access token. The identity token
     *     still only goes to {@link #getApiUrl()}.
     */
    public boolean isAllowOtherBaseUrls() {
        return allowOtherBaseUrls;
    }

    @DataBoundSetter
    public void setAllowOtherBaseUrls(boolean allowOtherBaseUrls) {
        this.allowOtherBaseUrls = allowOtherBaseUrls;
    }

    /** The API the identity token is exchanged with, without {@code /v1}. */
    @NonNull
    String apiRoot() {
        return AnthropicProvider.root(apiUrl);
    }

    /** The settings that decide what the token exchange returns, so a changed credential gets a new exchange. */
    @NonNull
    String fingerprint() {
        return String.join(
                "|",
                getClass().getName(),
                getId(),
                String.valueOf(identityTokenCredentialsId),
                String.valueOf(federationRuleId),
                String.valueOf(organizationId),
                String.valueOf(serviceAccountId),
                String.valueOf(workspaceId),
                apiRoot(),
                AnthropicFederation.AUDIENCE);
    }

    @Extension
    @Symbol("anthropicWorkloadIdentity")
    public static class DescriptorImpl extends BaseStandardCredentialsDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AnthropicWorkloadIdentityCredentials_DisplayName();
        }

        public String getAudience() {
            return AnthropicFederation.AUDIENCE;
        }

        @POST
        public ListBoxModel doFillIdentityTokenCredentialsIdItems(
                @AncestorInPath ItemGroup<?> context,
                @AncestorInPath Item item,
                @QueryParameter String identityTokenCredentialsId) {
            boolean allowed = item != null
                    ? item.hasPermission(Item.EXTENDED_READ)
                    : Jenkins.get().hasPermission(Jenkins.ADMINISTER);
            if (!allowed) {
                return new StandardListBoxModel().includeCurrentValue(identityTokenCredentialsId);
            }
            StandardListBoxModel m = new StandardListBoxModel();
            m.includeEmptyValue();
            if (item != null) {
                m.includeAs(ACL.SYSTEM2, item, StringCredentials.class);
            } else {
                m.includeAs(ACL.SYSTEM2, context != null ? context : Jenkins.get(), StringCredentials.class);
            }
            return m.includeCurrentValue(identityTokenCredentialsId);
        }

        public FormValidation doCheckIdentityTokenCredentialsId(@QueryParameter String value) {
            return Util.fixEmptyAndTrim(value) == null
                    ? FormValidation.error(Messages.AnthropicFederation_Required())
                    : FormValidation.ok();
        }

        public FormValidation doCheckFederationRuleId(@QueryParameter String value) {
            return AnthropicFederation.check(
                    value, AnthropicFederation.RULE_ID, true, Messages.AnthropicFederation_BadRuleId());
        }

        public FormValidation doCheckOrganizationId(@QueryParameter String value) {
            return AnthropicFederation.check(
                    value, AnthropicFederation.ORGANIZATION_ID, true, Messages.AnthropicFederation_BadOrganizationId());
        }

        public FormValidation doCheckServiceAccountId(@QueryParameter String value) {
            return AnthropicFederation.check(
                    value,
                    AnthropicFederation.SERVICE_ACCOUNT_ID,
                    false,
                    Messages.AnthropicFederation_BadServiceAccountId());
        }

        /**
         * An error for a URL that is not http or https, and a warning on a credential that is not in Jenkins' own
         * store, where the API URL is ignored.
         */
        public FormValidation doCheckApiUrl(
                @QueryParameter String value, @AncestorInPath Item item, @AncestorInPath User user) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.ok();
            }
            try {
                URI u = new URI(v);
                if (u.getHost() == null || !("https".equals(u.getScheme()) || "http".equals(u.getScheme()))) {
                    return FormValidation.error(Messages.AnthropicFederation_BadApiUrl());
                }
            } catch (URISyntaxException e) {
                return FormValidation.error(Messages.AnthropicFederation_BadApiUrl());
            }
            return notAtRoot(item, user);
        }

        public FormValidation doCheckAllowOtherBaseUrls(
                @QueryParameter boolean value, @AncestorInPath Item item, @AncestorInPath User user) {
            return value ? notAtRoot(item, user) : FormValidation.ok();
        }

        /** A warning for a form in a folder's or a user's credentials, whose API settings are ignored. */
        static FormValidation notAtRoot(@CheckForNull Item item, @CheckForNull User user) {
            return item != null || user != null
                    ? FormValidation.warning(Messages.AnthropicFederation_NotAtRoot())
                    : FormValidation.ok();
        }

        public FormValidation doCheckWorkspaceId(@QueryParameter String value) {
            return AnthropicFederation.check(
                    value, AnthropicFederation.WORKSPACE_ID, false, Messages.AnthropicFederation_BadWorkspaceId());
        }
    }
}
