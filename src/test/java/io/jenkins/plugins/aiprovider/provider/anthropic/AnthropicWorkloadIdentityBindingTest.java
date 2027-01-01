package io.jenkins.plugins.aiprovider.provider.anthropic;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.FilePath;
import hudson.model.Result;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AnthropicWorkloadIdentityBindingTest {

    @Test
    void buildGetsTheSdkVariablesAndATokenForThatBuild(JenkinsRule j) throws Exception {
        AnthropicFederationTest.addCredentials(j);
        WorkflowJob p = j.createProject(WorkflowJob.class, "claude-job");
        p.setDefinition(new CpsFlowDefinition("""
                node {
                  def tokenFile
                  withCredentials([anthropicWorkloadIdentity('claude-wif')]) {
                    tokenFile = env.ANTHROPIC_IDENTITY_TOKEN_FILE
                    writeFile file: 'token.txt', text: readFile(tokenFile)
                    echo "rule=${env.ANTHROPIC_FEDERATION_RULE_ID} org=${env.ANTHROPIC_ORGANIZATION_ID}"
                    echo "workspace=${env.ANTHROPIC_WORKSPACE_ID} account=${env.ANTHROPIC_SERVICE_ACCOUNT_ID}"
                  }
                  echo "token file left behind: ${fileExists(tokenFile)}"
                }
                """, true));
        WorkflowRun b = j.buildAndAssertSuccess(p);

        j.assertLogContains("rule=" + AnthropicFederationTest.RULE + " org=" + AnthropicFederationTest.ORG, b);
        j.assertLogContains("workspace=wrkspc_01xyz account=null", b);
        j.assertLogContains("token file left behind: false", b);

        FilePath ws = j.jenkins.getWorkspaceFor(p);
        JSONObject claims = AnthropicFederationTest.claims(ws.child("token.txt").readToString());
        assertEquals(AnthropicFederationTest.ISSUER, claims.getString("iss"));
        assertThat(claims.getString("aud"), containsString(AnthropicFederation.AUDIENCE));
        assertEquals(p.getAbsoluteUrl(), claims.getString("sub"));
        assertEquals(1, claims.getInt("build_number"));
    }

    @Test
    void missingIdentityTokenFailsTheBuild(JenkinsRule j) throws Exception {
        com.cloudbees.plugins.credentials.CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        com.cloudbees.plugins.credentials.domains.Domain.global(),
                        new AnthropicWorkloadIdentityCredentials(
                                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                "claude-wif",
                                "",
                                "missing",
                                AnthropicFederationTest.RULE,
                                AnthropicFederationTest.ORG));
        WorkflowJob p = j.createProject(WorkflowJob.class);
        p.setDefinition(new CpsFlowDefinition(
                "node { withCredentials([anthropicWorkloadIdentity('claude-wif')]) { echo 'ran' } }", true));
        WorkflowRun b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("No Secret text credential with ID 'missing'", b);
        j.assertLogNotContains("ran", b);
    }
}
