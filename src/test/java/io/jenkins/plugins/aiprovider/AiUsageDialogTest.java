package io.jenkins.plugins.aiprovider;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.List;
import jenkins.model.Jenkins;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AiUsageDialogTest {

    /** The fragment the View usage dialog loads. */
    static final String USAGE = "descriptorByName/io.jenkins.plugins.aiprovider.AiProviderConfiguration/usage";

    @AfterEach
    void disableSystemRead() {
        Jenkins.SYSTEM_READ.setEnabled(false);
    }

    private static void users(JenkinsRule j) {
        Jenkins.SYSTEM_READ.setEnabled(true);
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ, Jenkins.SYSTEM_READ)
                .everywhere()
                .to("auditor")
                .grant(Jenkins.READ)
                .everywhere()
                .to("user"));
    }

    @Test
    void theAiPageHasAButtonThatOpensTheUsageDialog(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", null, "qwen2.5:1.5b")));
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            HtmlPage page = wc.goTo("manage/ai");
            String html = page.getWebResponse().getContentAsString();
            assertThat(html, containsString("data-type=\"dialog-opener\""));
            assertThat(html, not(containsString("Latest requests")));

            DomElement button = page.querySelector(".ai-usage-button");
            assertNotNull(button);
            button.click();
            wc.waitForBackgroundJavaScript(5000);
            assertThat(page.querySelector(".jenkins-dialog").asNormalizedText(), containsString("Latest requests"));
            assertEquals("ai-usage", page.getUrl().getRef());
        }
    }

    @Test
    void theUrlOpensTheDialog(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", null, "qwen2.5:1.5b")));
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            // The page's own URL ends in a slash; HtmlUnit drops the hash when it follows the redirect to it
            HtmlPage page = wc.goTo("manage/ai/#ai-usage");
            wc.waitForBackgroundJavaScript(5000);
            DomElement dialog = page.querySelector(".jenkins-dialog");
            assertNotNull(dialog);
            assertThat(dialog.asNormalizedText(), containsString("AI usage"));
            assertThat(dialog.asNormalizedText(), containsString("Latest requests"));
        }
    }

    @Test
    void theUsageIsForAdministratorsAndSystemReadOnly(JenkinsRule j) throws Exception {
        users(j);
        for (String user : List.of("admin", "auditor")) {
            try (JenkinsRule.WebClient wc = j.createWebClient().login(user)) {
                String usage = wc.goTo(USAGE).getWebResponse().getContentAsString();
                assertThat(user, usage, containsString("Latest requests"));
                assertThat(user, usage, not(containsString("<html")));
            }
        }
        try (JenkinsRule.WebClient wc = j.createWebClient().login("user")) {
            wc.setThrowExceptionOnFailingStatusCode(false);
            assertEquals(403, wc.goTo(USAGE).getWebResponse().getStatusCode());
        }
    }
}
