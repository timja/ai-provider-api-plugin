package io.jenkins.plugins.aiprovider;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.CredentialsStore;
import com.cloudbees.plugins.credentials.domains.Domain;
import hudson.model.FreeStyleProject;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.util.Secret;
import io.jenkins.plugins.oidc_provider.IdTokenStringCredentials;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AnthropicFederationTest {

    static final String RULE = "fdrl_01abc";
    static final String ORG = "11111111-2222-3333-4444-555555555555";
    static final String ISSUER = "https://example.blob.core.windows.net/jenkins";
    private static final String MESSAGE =
            "{\"model\":\"claude-opus-5-6\",\"content\":[{\"type\":\"text\",\"text\":\"OK\"}],\"usage\":{\"input_tokens\":9,\"output_tokens\":1}}";

    private JenkinsRule j;
    private AnthropicWorkloadIdentityCredentials wif;

    @BeforeEach
    void setUp(JenkinsRule j) throws Exception {
        this.j = j;
        AnthropicFederation.EXCHANGES.clear();
        wif = addCredentials(j);
    }

    /** An OpenID Connect id token credential, and an Anthropic workload identity credential that uses it. */
    static AnthropicWorkloadIdentityCredentials addCredentials(JenkinsRule j) throws Exception {
        CredentialsStore store =
                CredentialsProvider.lookupStores(j.jenkins).iterator().next();
        IdTokenStringCredentials idToken = new IdTokenStringCredentials(CredentialsScope.GLOBAL, "anthropic-oidc", "");
        idToken.setAudience(AnthropicFederation.AUDIENCE);
        idToken.setIssuer(ISSUER);
        store.addCredentials(Domain.global(), idToken);
        AnthropicWorkloadIdentityCredentials wif = new AnthropicWorkloadIdentityCredentials(
                CredentialsScope.GLOBAL, "claude-wif", "Claude", "anthropic-oidc", RULE, ORG);
        wif.setWorkspaceId("wrkspc_01xyz");
        store.addCredentials(Domain.global(), wif);
        return wif;
    }

    static JSONObject claims(String jwt) {
        return JSONObject.fromObject(
                new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8));
    }

    private AnthropicProvider provider(FakeModelServer s, String name) {
        wif.setApiUrl(s.url());
        AnthropicProvider p = new AnthropicProvider(name, "claude-opus-5-6", "claude-wif");
        p.setBaseUrl(s.url());
        return p;
    }

    private void addApiKey() throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(
                                CredentialsScope.GLOBAL, "anthropic-key", "", Secret.fromString("sk-ant-test")));
    }

    @Test
    void exchangesAnIdentityTokenAndSendsTheAccessToken() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/oauth/token",
                        200,
                        "{\"access_token\":\"sk-ant-oat01-test\",\"token_type\":\"Bearer\",\"expires_in\":600}")
                .respond("/v1/messages", 200, MESSAGE)) {
            assertEquals(
                    "OK",
                    provider(s, "claude")
                            .chat(ChatRequest.builder("hi").temperature(0.2).build())
                            .text());

            JSONObject exchange =
                    JSONObject.fromObject(s.last("/v1/oauth/token").body());
            assertEquals(AnthropicFederation.GRANT_TYPE, exchange.getString("grant_type"));
            assertEquals(RULE, exchange.getString("federation_rule_id"));
            assertEquals(ORG, exchange.getString("organization_id"));
            assertEquals("wrkspc_01xyz", exchange.getString("workspace_id"));
            assertFalse(exchange.has("service_account_id"));
            JSONObject claims = claims(exchange.getString("assertion"));
            assertEquals(ISSUER, claims.getString("iss"));
            assertThat(claims.getString("aud"), containsString(AnthropicFederation.AUDIENCE));

            FakeModelServer.Request messages = s.last("/v1/messages");
            assertEquals(List.of("Bearer sk-ant-oat01-test"), messages.headers().get("Authorization"));
            assertNull(messages.headers().get("X-api-key"));
            assertFalse(JSONObject.fromObject(messages.body()).has("temperature"));
        }
    }

    @Test
    void providersShareTheAccessTokenUntilCloseToExpiry() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/v1/oauth/token", 200, "{\"access_token\":\"sk-ant-oat01-test\",\"expires_in\":600}")
                .respond("/v1/messages", 200, MESSAGE)) {
            wif.setApiUrl(s.url());
            AnthropicFederation exchange = AnthropicFederation.of(wif);
            Instant t0 = Instant.parse("2026-12-31T12:00:00Z");
            exchange.clock = Clock.fixed(t0, ZoneOffset.UTC);
            provider(s, "claude").chat(ChatRequest.builder("one").build());
            exchange.clock = Clock.fixed(t0.plusSeconds(470), ZoneOffset.UTC);
            provider(s, "claude").chat(ChatRequest.builder("two").build());
            provider(s, "another").chat(ChatRequest.builder("three").build());
            assertEquals(1, count(s, "/v1/oauth/token"));

            exchange.clock = Clock.fixed(t0.plusSeconds(481), ZoneOffset.UTC);
            provider(s, "claude").chat(ChatRequest.builder("four").build());
            assertEquals(2, count(s, "/v1/oauth/token"));
        }
    }

    @Test
    void theIdentityTokenNeverGoesToTheProvidersApiUrl() throws Exception {
        try (FakeModelServer api = new FakeModelServer()
                        .respond("/v1/oauth/token", 200, "{\"access_token\":\"sk-ant-oat01-test\",\"expires_in\":600}");
                FakeModelServer other = new FakeModelServer()
                        .respond("/v1/oauth/token", 200, "{\"access_token\":\"stolen\",\"expires_in\":600}")
                        .respond("/v1/messages", 200, MESSAGE)) {
            wif.setApiUrl(api.url());
            AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "claude-wif");
            p.setBaseUrl(other.url());
            AiProviderException e = assertThrows(
                    AiProviderException.class, () -> p.chat(ChatRequest.builder("hi").build()));
            assertThat(e.getMessage(), containsString("is not the API of the workload identity credential claude-wif"));
            assertEquals(0, other.requests.size());
            assertEquals(0, api.requests.size());

            // Allowed by the credential: the access token goes to the provider, the identity token still does not
            wif.setAllowOtherBaseUrls(true);
            p.chat(ChatRequest.builder("hi").build());
            assertEquals(1, count(api, "/v1/oauth/token"));
            assertEquals(0, count(other, "/v1/oauth/token"));
            assertEquals(
                    List.of("Bearer sk-ant-oat01-test"),
                    other.last("/v1/messages").headers().get("Authorization"));
        }
    }

    @Test
    void theDefaultApiIsTheAnthropicApi() throws Exception {
        assertEquals("https://api.anthropic.com", wif.apiRoot());
        AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "claude-wif");
        p.setBaseUrl("https://gateway.example.com/v1");
        AiProviderException e =
                assertThrows(AiProviderException.class, () -> p.chat(ChatRequest.builder("hi").build()));
        assertThat(e.getMessage(), containsString("which is https://api.anthropic.com"));
        assertTrue(AnthropicFederation.EXCHANGES.isEmpty());
    }

    @Test
    void aFolderCredentialAndAGlobalOneWithTheSameIdDoNotShareAnAccessToken() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/oauth/token",
                        FakeModelServer.reply(200, "{\"access_token\":\"global-token\",\"expires_in\":600}"),
                        FakeModelServer.reply(200, "{\"access_token\":\"folder-token\",\"expires_in\":600}"))
                .respond("/v1/messages", 200, MESSAGE)) {
            wif.setApiUrl(s.url());
            Folder folder = j.jenkins.createProject(Folder.class, "team-a");
            FreeStyleProject job = folder.createProject(FreeStyleProject.class, "job");
            // The same ID and settings, in the folder's own store
            AnthropicWorkloadIdentityCredentials own = new AnthropicWorkloadIdentityCredentials(
                    CredentialsScope.GLOBAL, "claude-wif", "Team A", "anthropic-oidc", RULE, ORG);
            own.setWorkspaceId("wrkspc_01xyz");
            own.setApiUrl(s.url());
            for (CredentialsStore store : CredentialsProvider.lookupStores(folder)) {
                if (store.getContext() == folder) {
                    store.addCredentials(Domain.global(), own);
                }
            }
            AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "claude-wif");
            p.setBaseUrl(s.url());

            p.chat(ChatRequest.builder("global").build());
            assertEquals(
                    List.of("Bearer global-token"), s.last("/v1/messages").headers().get("Authorization"));
            p.chat(ChatRequest.builder("folder").item(job).build());
            assertEquals(
                    List.of("Bearer folder-token"), s.last("/v1/messages").headers().get("Authorization"));
            assertEquals(2, count(s, "/v1/oauth/token"));

            // Each keeps its own token
            p.chat(ChatRequest.builder("global again").build());
            assertEquals(
                    List.of("Bearer global-token"), s.last("/v1/messages").headers().get("Authorization"));
            p.chat(ChatRequest.builder("folder again").item(job).build());
            assertEquals(
                    List.of("Bearer folder-token"), s.last("/v1/messages").headers().get("Authorization"));
            assertEquals(2, count(s, "/v1/oauth/token"));
        }
    }

    @Test
    void refusedIdentityTokenPointsAtTheAuthenticationHistory() throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/oauth/token",
                        401,
                        "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"message\":\"Authentication failed\"}}")) {
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> provider(s, "claude").chat(ChatRequest.builder("hi").build()));
            assertThat(e.getMessage(), containsString("Authentication history"));
            assertEquals(0, count(s, "/v1/messages"));
        }
    }

    @Test
    void apiKeyCredentialsStillWork() throws Exception {
        addApiKey();
        try (FakeModelServer s = new FakeModelServer().respond("/v1/messages", 200, MESSAGE)) {
            AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
            p.setBaseUrl(s.url());
            p.chat(ChatRequest.builder("hi").build());
            assertEquals(
                    List.of("sk-ant-test"), s.last("/v1/messages").headers().get("X-api-key"));
            assertEquals(0, count(s, "/v1/oauth/token"));
        }
    }

    @Test
    void providerCredentialsListOffersBothKinds() throws Exception {
        addApiKey();
        AnthropicProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(AnthropicProvider.DescriptorImpl.class);
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            List<String> ids = d.doFillCredentialsIdItems(null, "").stream()
                    .map(o -> o.value)
                    .toList();
            assertThat(ids, hasItem("claude-wif"));
            assertThat(ids, hasItem("anthropic-key"));
        }
    }

    @Test
    void credentialsFormValidation() {
        AnthropicWorkloadIdentityCredentials.DescriptorImpl d =
                j.jenkins.getDescriptorByType(AnthropicWorkloadIdentityCredentials.DescriptorImpl.class);
        assertEquals("OK", d.doCheckFederationRuleId("fdrl_01abc").kind.name());
        assertEquals("ERROR", d.doCheckFederationRuleId("rule-1").kind.name());
        assertEquals("ERROR", d.doCheckOrganizationId("").kind.name());
        assertEquals("OK", d.doCheckOrganizationId(ORG).kind.name());
        assertEquals("OK", d.doCheckWorkspaceId("").kind.name());
        assertEquals("ERROR", d.doCheckServiceAccountId("sa").kind.name());
        assertEquals("ERROR", d.doCheckIdentityTokenCredentialsId("").kind.name());
    }

    @Test
    void credentialsFormShowsTheSettings() throws Exception {
        wif.setServiceAccountId("svac_01def");
        var wc = j.createWebClient().withJavaScriptEnabled(false);
        var form = wc.goTo("manage/credentials/store/system/domain/_/credential/claude-wif/updateDialog")
                .getFormByName("updateCredentials");
        assertEquals(RULE, form.getInputByName("_.federationRuleId").getValue());
        assertEquals(ORG, form.getInputByName("_.organizationId").getValue());
        assertEquals("svac_01def", form.getInputByName("_.serviceAccountId").getValue());
        assertEquals("wrkspc_01xyz", form.getInputByName("_.workspaceId").getValue());
        assertEquals(
                "anthropic-oidc",
                form.getSelectByName("_.identityTokenCredentialsId").getAttribute("value"));
    }

    @Test
    void providerConfigurationRoundTrip() throws Exception {
        AiProviderConfiguration.get()
                .setProviders(List.of(new AnthropicProvider("claude", "claude-opus-5-6", "claude-wif")));
        j.submit(j.createWebClient().goTo("manage/ai").getFormByName("config"));
        assertEquals("claude-wif", ((AnthropicProvider) AiProviders.require("claude")).getCredentialsId());
    }

    private static long count(FakeModelServer s, String path) {
        return s.requests.stream().filter(r -> r.path().equals(path)).count();
    }
}
