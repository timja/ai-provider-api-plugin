package io.jenkins.plugins.aiprovider;

import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OLLAMA_CHAT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.cloudbees.hudson.plugins.folder.properties.AuthorizationMatrixProperty;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.ProjectMatrixAuthorizationStrategy;
import io.jenkins.plugins.aiprovider.config.AiAccess;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.limits.AiUsage;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.matrixauth.PermissionEntry;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AiPermissionsTest {

    private static ChatRequest about(Item item) {
        return ChatRequest.builder("hi").purpose("test").item(item).build();
    }

    private static ChatResponse as(String user, ChatRequest request) throws Exception {
        try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
            return AiProviders.chat(null, request);
        }
    }

    private static boolean hasUse(String user, Item item) {
        try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
            return AiPermissions.hasUse(item);
        }
    }

    @Test
    void anyoneCanUseAiUntilThePermissionIsRequired(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", s.url(), "m")));
            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                    .grant(Jenkins.READ, Item.READ)
                    .everywhere()
                    .to("bob"));
            FreeStyleProject job = j.createFreeStyleProject("job");

            assertFalse(AiAccess.get().isRequireUsePermission());
            assertFalse(AiPermissions.isRequired());
            assertEquals("local", as("bob", about(job)).provider());
            assertTrue(hasUse("bob", job));
        }
    }

    @Test
    void aUserNeedsAiUseOnTheFolderWhenRequired(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", s.url(), "m")));
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            FreeStyleProject inside = team.createProject(FreeStyleProject.class, "job");
            FreeStyleProject outside = j.createFreeStyleProject("outside");
            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                    .grant(Jenkins.ADMINISTER)
                    .everywhere()
                    .to("admin")
                    .grant(Jenkins.READ, Item.READ, Item.BUILD)
                    .everywhere()
                    .to("bob", "alice")
                    .grant(AiPermissions.USE)
                    .onFolders(team)
                    .to("alice"));
            AiAccess.get().setRequireUsePermission(true);

            AiPolicyException e = assertThrows(AiPolicyException.class, () -> as("bob", about(inside)));
            assertEquals(AiLimitException.Reason.NOT_ALLOWED, e.getReason());
            assertThat(e.getMessage(), containsString("bob does not have the AI/Use permission on team-a » job"));
            assertFalse(hasUse("bob", inside));
            assertThrows(
                    AiPolicyException.class,
                    () -> as("bob", ChatRequest.builder("hi").build()));

            assertEquals("local", as("alice", about(inside)).provider());
            assertTrue(hasUse("alice", inside));
            assertTrue(hasUse("alice", team));
            assertThrows(AiPolicyException.class, () -> as("alice", about(outside)));
            assertFalse(hasUse("alice", outside));

            // Calling one provider directly is checked too
            try (ACLContext ignored = ACL.as2(User.getById("bob", true).impersonate2())) {
                AiProvider local = AiProviders.require("local");
                assertThrows(AiPolicyException.class, () -> local.chat(about(inside)));
            }

            assertEquals("local", as("admin", about(outside)).provider());
            assertEquals(2, s.count("/api/chat"));
            AiUsageRecord refused = AiUsage.get().records().get(0);
            assertEquals(AiUsageRecord.Outcome.BLOCKED, refused.outcome());
            assertEquals("bob", refused.userId());
        }
    }

    @Test
    void matrixAuthorizationGrantsAiUsePerFolder(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", s.url(), "m")));
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            FreeStyleProject inside = team.createProject(FreeStyleProject.class, "job");
            FreeStyleProject outside = j.createFreeStyleProject("outside");
            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            ProjectMatrixAuthorizationStrategy matrix = new ProjectMatrixAuthorizationStrategy();
            matrix.add(Jenkins.ADMINISTER, PermissionEntry.user("admin"));
            matrix.add(Jenkins.READ, PermissionEntry.user("bob"));
            matrix.add(Item.READ, PermissionEntry.user("bob"));
            j.jenkins.setAuthorizationStrategy(matrix);
            AuthorizationMatrixProperty folderMatrix = new AuthorizationMatrixProperty(Map.of());
            folderMatrix.add(AiPermissions.USE, PermissionEntry.user("bob"));
            team.addProperty(folderMatrix);
            AiAccess.get().setRequireUsePermission(true);

            assertEquals("local", as("bob", about(inside)).provider());
            assertThrows(AiPolicyException.class, () -> as("bob", about(outside)));
            assertEquals("local", as("admin", about(outside)).provider());

            try (JenkinsRule.WebClient wc = j.createWebClient().login("admin")) {
                String page = wc.getPage(team, "configure").getWebResponse().getContentAsString();
                assertThat(page, containsString(AiPermissions.USE.getId()));
            }
        }
    }

    @Test
    void aBuildRunningAsTheSystemIsNotChecked(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", s.url(), "m")));
            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy());
            AiAccess.get().setRequireUsePermission(true);
            FreeStyleBuild b = j.buildAndAssertSuccess(j.createFreeStyleProject("job"));

            try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                assertEquals(
                        "local",
                        AiProviders.chat(
                                        null,
                                        ChatRequest.builder("hi")
                                                .run(b)
                                                .userId("bob")
                                                .build())
                                .provider());
            }
        }
    }

    @Test
    void theSwitchIsOnTheAiPage(JenkinsRule j) throws Exception {
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            j.submit(wc.goTo("manage/ai").getFormByName("config"));
        }
        assertFalse(AiAccess.get().isRequireUsePermission());
        AiAccess.get().setRequireUsePermission(true);
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            assertThat(wc.goTo("manage/ai").asNormalizedText(), containsString("Require the AI/Use permission"));
            j.submit(wc.goTo("manage/ai").getFormByName("config"));
        }
        assertTrue(AiAccess.get().isRequireUsePermission());
    }
}
