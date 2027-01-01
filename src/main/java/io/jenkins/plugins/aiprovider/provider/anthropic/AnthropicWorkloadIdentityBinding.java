package io.jenkins.plugins.aiprovider.provider.anthropic;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.Extension;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Run;
import hudson.model.TaskListener;
import io.jenkins.plugins.aiprovider.Messages;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.credentialsbinding.BindingDescriptor;
import org.jenkinsci.plugins.credentialsbinding.MultiBinding;
import org.jenkinsci.plugins.credentialsbinding.impl.UnbindableDir;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.DataBoundConstructor;

/**
 * Gives a build the environment variables that the Anthropic SDKs and Claude Code read for workload identity
 * federation, with an identity token minted for that build.
 *
 * <pre>{@code
 * withCredentials([anthropicWorkloadIdentity('claude')]) {
 *     sh 'claude -p "Summarise the failing tests"'
 * }
 * }</pre>
 */
public class AnthropicWorkloadIdentityBinding extends MultiBinding<AnthropicWorkloadIdentityCredentials> {

    static final String RULE_VARIABLE = "ANTHROPIC_FEDERATION_RULE_ID";
    static final String ORGANIZATION_VARIABLE = "ANTHROPIC_ORGANIZATION_ID";
    static final String SERVICE_ACCOUNT_VARIABLE = "ANTHROPIC_SERVICE_ACCOUNT_ID";
    static final String WORKSPACE_VARIABLE = "ANTHROPIC_WORKSPACE_ID";
    static final String TOKEN_FILE_VARIABLE = "ANTHROPIC_IDENTITY_TOKEN_FILE";

    @DataBoundConstructor
    public AnthropicWorkloadIdentityBinding(String credentialsId) {
        super(credentialsId);
    }

    @Override
    protected Class<AnthropicWorkloadIdentityCredentials> type() {
        return AnthropicWorkloadIdentityCredentials.class;
    }

    @Override
    public Set<String> variables() {
        return Set.of(
                RULE_VARIABLE,
                ORGANIZATION_VARIABLE,
                SERVICE_ACCOUNT_VARIABLE,
                WORKSPACE_VARIABLE,
                TOKEN_FILE_VARIABLE);
    }

    @Override
    public MultiEnvironment bind(
            @NonNull Run<?, ?> build, FilePath workspace, Launcher launcher, @NonNull TaskListener listener)
            throws IOException, InterruptedException {
        AnthropicWorkloadIdentityCredentials c = getCredentials(build);
        // Looked up for this build, so an OpenID Connect id token names the job and build in its claims.
        StringCredentials idToken = CredentialsProvider.findCredentialById(
                c.getIdentityTokenCredentialsId(), StringCredentials.class, build);
        if (idToken == null) {
            throw new AbortException(
                    Messages.AnthropicWorkloadIdentityBinding_NoIdentityToken(c.getIdentityTokenCredentialsId()));
        }
        if (workspace == null) {
            throw new AbortException(Messages.AnthropicWorkloadIdentityBinding_NoWorkspace());
        }
        UnbindableDir dir = UnbindableDir.create(workspace);
        FilePath tokenFile = dir.getDirPath().child("identity-token");
        tokenFile.write(idToken.getSecret().getPlainText(), StandardCharsets.UTF_8.name());
        tokenFile.chmod(0400);

        Map<String, String> values = new LinkedHashMap<>();
        values.put(RULE_VARIABLE, c.getFederationRuleId());
        values.put(ORGANIZATION_VARIABLE, c.getOrganizationId());
        if (c.getServiceAccountId() != null) {
            values.put(SERVICE_ACCOUNT_VARIABLE, c.getServiceAccountId());
        }
        if (c.getWorkspaceId() != null) {
            values.put(WORKSPACE_VARIABLE, c.getWorkspaceId());
        }
        values.put(TOKEN_FILE_VARIABLE, tokenFile.getRemote());
        // None of these is a secret; the token itself is only in the file, which is deleted afterwards.
        return new MultiEnvironment(Map.of(), values, dir.getUnbinder());
    }

    @Extension
    @Symbol("anthropicWorkloadIdentity")
    public static class DescriptorImpl extends BindingDescriptor<AnthropicWorkloadIdentityCredentials> {

        @Override
        protected Class<AnthropicWorkloadIdentityCredentials> type() {
            return AnthropicWorkloadIdentityCredentials.class;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AnthropicWorkloadIdentityBinding_DisplayName();
        }

        @Override
        public boolean requiresWorkspace() {
            return true;
        }
    }
}
