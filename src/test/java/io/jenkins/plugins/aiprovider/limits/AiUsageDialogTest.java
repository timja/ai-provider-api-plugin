package io.jenkins.plugins.aiprovider.limits;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.ExtensionList;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import java.util.List;
import jenkins.ai.AiGlobalConfiguration;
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

    /** The usage page, which the View usage dialog links to. */
    static final String PAGE = "manage/ai/usage";

    /** The fragment the View usage dialog loads. */
    static final String DIALOG = PAGE + "/dialog";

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
                .grant(Jenkins.READ, Jenkins.MANAGE)
                .everywhere()
                .to("manager")
                .grant(Jenkins.READ)
                .everywhere()
                .to("user"));
    }

    @Test
    void theAiPageAppBarHasAButtonThatOpensTheUsageDialog(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", null, "qwen2.5:1.5b")));
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            HtmlPage page = wc.goTo("manage/ai");
            assertThat(page.getWebResponse().getContentAsString(), not(containsString("Latest requests")));

            DomElement button = page.querySelector(".jenkins-app-bar [data-type='dialog-opener']");
            assertNotNull(button);
            assertThat(button.asNormalizedText(), containsString("View usage"));
            assertEquals(j.contextPath + "/" + DIALOG, button.getAttribute("data-dialog-url"));
            button.click();
            wc.waitForBackgroundJavaScript(5000);
            DomElement dialog = page.querySelector(".jenkins-dialog");
            assertNotNull(dialog);
            assertThat(dialog.asNormalizedText(), containsString("AI usage"));
            assertThat(dialog.asNormalizedText(), containsString("Latest requests"));

            DomElement open = dialog.querySelector("a.ai-usage-dialog__open");
            assertNotNull(open);
            assertEquals(j.contextPath + "/" + PAGE, open.getAttribute("href"));
            assertEquals("_blank", open.getAttribute("target"));
            assertEquals("noopener", open.getAttribute("rel"));
        }
    }

    @Test
    void theUsageHasAPageOfItsOwnBelowTheAiPage(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", null, "qwen2.5:1.5b")));
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            HtmlPage page = wc.goTo(PAGE);
            assertThat(
                    page.querySelector("#main-panel .jenkins-app-bar").asNormalizedText(), containsString("AI usage"));
            assertThat(page.querySelector(".ai-usage__providers").asNormalizedText(), containsString("local"));
            assertThat(page.asNormalizedText(), containsString("Latest requests"));
            List<String> crumbs = page.querySelectorAll("#breadcrumbs a").stream()
                    .map(a -> ((DomElement) a).getAttribute("href"))
                    .toList();
            assertThat(crumbs, hasItems(j.contextPath + "/manage/", j.contextPath + "/manage/ai/"));
        }
    }

    @Test
    void theUsageIsForAdministratorsManageAndSystemReadOnly(JenkinsRule j) throws Exception {
        users(j);
        for (String user : List.of("admin", "auditor", "manager")) {
            try (JenkinsRule.WebClient wc = j.createWebClient().login(user)) {
                String dialog = wc.goTo(DIALOG).getWebResponse().getContentAsString();
                assertThat(user, dialog, containsString("Latest requests"));
                assertThat(user, dialog, not(containsString("<html")));
                HtmlPage page = wc.goTo(PAGE);
                assertThat(user, page.asNormalizedText(), containsString("Latest requests"));
            }
        }
        try (JenkinsRule.WebClient wc = j.createWebClient().login("user")) {
            wc.setThrowExceptionOnFailingStatusCode(false);
            assertEquals(403, wc.goTo(DIALOG).getWebResponse().getStatusCode());
            assertEquals(403, wc.goTo(PAGE).getWebResponse().getStatusCode());
        }
    }

    @Test
    void theUsageButtonIsForUsersWhoCanSeeTheUsage(JenkinsRule j) throws Exception {
        users(j);
        AiProviderConfiguration.get().setProviders(List.of(new OllamaProvider("local", null, "qwen2.5:1.5b")));
        for (String user : List.of("admin", "auditor", "manager")) {
            try (JenkinsRule.WebClient wc = j.createWebClient().login(user)) {
                // Core's form script fails for read-only users on the System page too: it looks for a Save button.
                wc.getOptions().setThrowExceptionOnScriptError(false);
                assertNotNull(wc.goTo("manage/ai").querySelector(".jenkins-app-bar [data-type='dialog-opener']"), user);
            }
        }
        try (ACLContext ignored = ACL.as2(User.getById("user", true).impersonate2())) {
            assertTrue(new AiUsageAction.Factory()
                    .createFor(ExtensionList.lookupSingleton(AiGlobalConfiguration.class))
                    .isEmpty());
        }
    }
}
