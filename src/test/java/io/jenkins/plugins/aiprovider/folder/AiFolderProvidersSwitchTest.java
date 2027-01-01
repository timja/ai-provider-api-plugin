package io.jenkins.plugins.aiprovider.folder;

import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OLLAMA_CHAT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.util.FormValidation;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import java.lang.reflect.Field;
import java.util.List;
import jenkins.model.Jenkins;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;

@WithJenkins
class AiFolderProvidersSwitchTest {

    private static Folder teamWithProvider(JenkinsRule j, FakeModelServer s) throws Exception {
        Folder team = j.jenkins.createProject(Folder.class, "team-a");
        AiFolderProperty p = new AiFolderProperty();
        p.setProviders(List.of(new OllamaProvider("local", s.url(), "qwen2.5:1.5b")));
        p.setPreferredProvider("team-a/local");
        team.addProperty(p);
        return team;
    }

    @Test
    void foldersMayNotDefineProvidersByDefault(JenkinsRule j) throws Exception {
        assertFalse(AiProviderConfiguration.get().isAllowFolderProviders());
        try (FakeModelServer folder = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT);
                FakeModelServer global = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            AiProviderConfiguration.get()
                    .setProviders(List.of(new OllamaProvider("local", global.url(), "qwen2.5:1.5b")));
            Folder team = teamWithProvider(j, folder);
            FreeStyleProject job = team.createProject(FreeStyleProject.class, "job");
            ChatRequest about = ChatRequest.builder("hi").item(job).build();

            assertEquals("local", AiProviders.chat(null, about).provider());
            assertTrue(AiProviders.get("team-a/local", job).isEmpty());
            assertEquals(List.of("local"), names(AiProviders.visible(job)));
            assertEquals(0, folder.requests.size());

            // A provider the folder defines refuses requests too, however it is reached
            OllamaProvider stored = (OllamaProvider) team.getProperties()
                    .get(AiFolderProperty.class)
                    .getProviders()
                    .get(0);
            AiPolicyException e = assertThrows(AiPolicyException.class, () -> stored.chat(about));
            assertThat(e.getMessage(), containsString("folders may not define their own providers"));
            assertEquals(0, folder.requests.size());

            // Stored, not deleted
            assertEquals(
                    List.of("local"),
                    names(team.getProperties().get(AiFolderProperty.class).getProviders()));

            AiProviderConfiguration.get().setAllowFolderProviders(true);
            assertEquals("team-a/local", AiProviders.chat(null, about).provider());
            assertEquals(1, folder.count("/api/chat"));
        }
    }

    @Test
    void folderTestConnectionNeedsConfigureAndTheSwitch(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/tags", 200, "{\"models\":[{\"name\":\"qwen2.5:1.5b\"}]}")
                .respond("/api/chat", 200, OLLAMA_CHAT)) {
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                    .grant(Jenkins.READ, Item.READ)
                    .everywhere()
                    .to("reader")
                    .grant(Jenkins.READ, Item.READ, Item.CONFIGURE)
                    .everywhere()
                    .to("team"));
            OllamaProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(OllamaProvider.DescriptorImpl.class);

            try (ACLContext ignored =
                    ACL.as2(hudson.model.User.getById("reader", true).impersonate2())) {
                assertThrows(
                        AccessDeniedException.class,
                        () -> d.doTestConnection(team, "local", s.url(), "qwen2.5:1.5b", null, null, null, null));
            }
            try (ACLContext ignored =
                    ACL.as2(hudson.model.User.getById("team", true).impersonate2())) {
                FormValidation off = d.doTestConnection(team, "local", s.url(), "qwen2.5:1.5b", null, null, null, null);
                assertEquals(FormValidation.Kind.ERROR, off.kind);
                assertThat(off.getMessage(), containsString("folders may not define their own providers"));
                assertEquals(0, s.requests.size());

                AiProviderConfiguration.get().setAllowFolderProviders(true);
                FormValidation on = d.doTestConnection(team, "local", s.url(), "qwen2.5:1.5b", null, null, null, null);
                assertEquals(FormValidation.Kind.OK, on.kind, on::getMessage);
            }
        }
    }

    @Test
    void theFolderFormKeepsStoredProvidersWhileTheSwitchIsOff(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()) {
            Folder team = teamWithProvider(j, s);
            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.getPage(team, "configure");
                String text = page.asNormalizedText();
                assertThat(text, containsString("Folders can’t define their own providers"));
                assertThat(text, containsString("not used while folder providers are not allowed: local"));
                assertThat(text, containsString("team-a/local (folder providers not allowed)"));
                assertThat(page.getWebResponse().getContentAsString(), not(containsString("Add provider")));
                j.submit(page.getFormByName("config"));
            }
            AiFolderProperty p = team.getProperties().get(AiFolderProperty.class);
            assertEquals(List.of("local"), names(p.getProviders()));
            assertEquals("team-a/local", p.getPreferredProvider());

            AiProviderConfiguration.get().setAllowFolderProviders(true);
            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.getPage(team, "configure");
                assertThat(page.asNormalizedText(), not(containsString("Folders can’t define their own providers")));
                assertThat(page.getWebResponse().getContentAsString(), containsString("Add provider"));
                j.submit(page.getFormByName("config"));
            }
            assertEquals(
                    List.of("local"),
                    names(team.getProperties().get(AiFolderProperty.class).getProviders()));
        }
    }

    @Test
    void theAiPageSavesTheSwitch(JenkinsRule j) throws Exception {
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            HtmlPage page = wc.goTo("manage/ai");
            assertThat(page.asNormalizedText(), containsString("Allow folders to define their own providers"));
            var form = page.getFormByName("config");
            ((org.htmlunit.html.HtmlCheckBoxInput) form.getInputByName("_.allowFolderProviders")).setChecked(true);
            j.submit(form);
        }
        assertTrue(AiProviderConfiguration.get().isAllowFolderProviders());
    }

    @Test
    void foldersThatAlreadyDefineProvidersKeepThemWhenTheSettingIsNew(JenkinsRule j) throws Exception {
        AiProviderConfiguration c = AiProviderConfiguration.get();
        unset(c);
        AiProviderConfiguration.decideFolderProviders();
        assertFalse(c.isAllowFolderProviders(), "no folder defines a provider");

        try (FakeModelServer s = new FakeModelServer()) {
            teamWithProvider(j, s);
            AiProviderConfiguration.decideFolderProviders();
            assertFalse(c.isAllowFolderProviders(), "decided once, then kept");

            unset(c);
            AiProviderConfiguration.decideFolderProviders();
            assertTrue(c.isAllowFolderProviders());
            assertTrue(new AiProviderConfiguration().isAllowFolderProviders(), "saved");
        }
    }

    private static void unset(AiProviderConfiguration c) throws Exception {
        Field f = AiProviderConfiguration.class.getDeclaredField("allowFolderProviders");
        f.setAccessible(true);
        f.set(c, null);
    }

    private static List<String> names(List<AiProvider> providers) {
        return providers.stream().map(AiProvider::getName).toList();
    }
}
