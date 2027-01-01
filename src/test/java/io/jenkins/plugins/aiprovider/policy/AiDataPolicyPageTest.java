package io.jenkins.plugins.aiprovider.policy;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import jenkins.model.Jenkins;
import org.htmlunit.FailingHttpStatusCodeException;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;

@WithJenkinsConfiguredWithCode
class AiDataPolicyPageTest {

    @Test
    @ConfiguredWithCode("data-sharing.yml")
    void configurationAsCodeRoundTrip(JenkinsConfiguredWithCodeRule j) throws Exception {
        AiDataPolicy p = AiDataPolicy.get();
        assertEquals(List.of("https://api.anthropic.com", "ollama.internal:11434"), p.getAllowedEndpoints());
        assertFalse(p.isHostedProvidersAllowed());
        assertEquals(List.of("build-log"), p.getHostedDataClasses());
        assertTrue(p.isMaskSecrets());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String yaml = out.toString(StandardCharsets.UTF_8);
        assertThat(
                yaml,
                containsString("  dataSharing:\n    allowedEndpoints:\n    - \"https://api.anthropic.com\"\n"
                        + "    - \"ollama.internal:11434\"\n"));
        assertThat(yaml, containsString("    hostedDataClasses:\n    - \"build-log\"\n"));
        assertThat(yaml, containsString("    hostedProvidersAllowed: false\n"));
        assertThat(yaml, containsString("    maskSecrets: true\n"));
    }

    @Test
    @ConfiguredWithCode("data-sharing.yml")
    void theFormSavesTheSettings(JenkinsConfiguredWithCodeRule j) throws Exception {
        HtmlPage page = j.createWebClient().goTo("manage/ai");
        String body = page.getWebResponse().getContentAsString();
        assertThat(body, containsString("Data sharing"));
        assertThat(body, containsString("Hosted: claude. On your own infrastructure: local."));
        HtmlForm form = page.getFormByName("config");
        form.getTextAreaByName("_.allowedEndpoints").setText("ollama.internal:11434\n*.anthropic.com\n");
        ((HtmlCheckBoxInput) form.getInputByName("limitDataClasses")).setChecked(false);
        ((HtmlCheckBoxInput) form.getInputByName("_.hostedProvidersAllowed")).setChecked(true);
        ((HtmlCheckBoxInput) form.getInputByName("_.maskSecrets")).setChecked(false);
        j.submit(form);

        AiDataPolicy p = AiDataPolicy.get();
        assertEquals(List.of("ollama.internal:11434", "*.anthropic.com"), p.getAllowedEndpoints());
        assertTrue(p.isHostedProvidersAllowed());
        assertEquals(List.of(), p.getHostedDataClasses());
        assertFalse(p.isMaskSecrets());
        assertEquals(2, AiProviderConfiguration.get().getProviders().size());
    }

    @Test
    @ConfiguredWithCode("data-sharing.yml")
    void theDataClassesArePickedFromTheRegisteredOnes(JenkinsConfiguredWithCodeRule j) throws Exception {
        AiDataPolicy.get().setHostedDataClasses(List.of("build-log", "gone-plugin-data"));
        HtmlPage page = j.createWebClient().goTo("manage/ai");
        String text = page.asNormalizedText();
        assertThat(text, containsString("Source code (often sensitive)"));
        assertThat(text, containsString("Files from a workspace or repository"));
        assertThat(text, containsString("No installed plugin registers the kind of data ‘gone-plugin-data’."));
        HtmlForm form = page.getFormByName("config");
        assertTrue(((HtmlCheckBoxInput) form.getInputByName("limitDataClasses")).isChecked());
        assertTrue(dataClass(form, "build-log").isChecked());
        assertTrue(dataClass(form, "gone-plugin-data").isChecked());
        dataClass(form, "tool-result").setChecked(true);
        dataClass(form, "gone-plugin-data").setChecked(false);
        j.submit(form);
        assertEquals(List.of("build-log", "tool-result"), AiDataPolicy.get().getHostedDataClasses());

        HtmlForm none = j.createWebClient().goTo("manage/ai").getFormByName("config");
        dataClass(none, "build-log").setChecked(false);
        dataClass(none, "tool-result").setChecked(false);
        FailingHttpStatusCodeException e = assertThrows(FailingHttpStatusCodeException.class, () -> j.submit(none));
        assertThat(e.getResponse().getContentAsString(), containsString("Check at least one kind of data"));
        assertEquals(List.of("build-log", "tool-result"), AiDataPolicy.get().getHostedDataClasses());
    }

    private static HtmlCheckBoxInput dataClass(HtmlForm form, String id) {
        return form.getFirstByXPath(".//input[@name='hostedDataClasses' and @json='" + id + "']");
    }

    @Test
    @ConfiguredWithCode("data-sharing.yml")
    void theFormRefusesAnAllowedListThatLeavesOutAProvider(JenkinsConfiguredWithCodeRule j) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        HtmlForm form = wc.goTo("manage/ai").getFormByName("config");
        form.getTextAreaByName("_.allowedEndpoints").setText("ollama.internal:11434");
        FailingHttpStatusCodeException e = assertThrows(FailingHttpStatusCodeException.class, () -> j.submit(form));
        assertThat(
                e.getResponse().getContentAsString(),
                containsString("The AI provider ‘claude’ sends to https://api.anthropic.com, which is not an allowed"
                        + " endpoint."));
        assertEquals(
                List.of("https://api.anthropic.com", "ollama.internal:11434"),
                AiDataPolicy.get().getAllowedEndpoints());

        HtmlForm again = wc.goTo("manage/ai").getFormByName("config");
        again.getTextAreaByName("_.allowedEndpoints")
                .setText("https://api.anthropic.com\nollama.internal:11434\nhttps://models.example.com/v1");
        e = assertThrows(FailingHttpStatusCodeException.class, () -> j.submit(again));
        assertThat(
                e.getResponse().getContentAsString(),
                containsString("‘https://models.example.com/v1’ is not a host or URL: leave out the path"));
    }

    @Test
    @ConfiguredWithCode("data-sharing.yml")
    void usersWithSystemReadSeeTheSettingsButCannotSaveThem(JenkinsConfiguredWithCodeRule j) throws Exception {
        Jenkins.SYSTEM_READ.setEnabled(true);
        try {
            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                    .grant(Jenkins.ADMINISTER)
                    .everywhere()
                    .to("admin")
                    .grant(Jenkins.READ, Jenkins.SYSTEM_READ)
                    .everywhere()
                    .to("reader"));
            JenkinsRule.WebClient wc = j.createWebClient().login("reader");
            // Core's form script fails for read-only users on the System page too: it looks for a Save button.
            wc.getOptions().setThrowExceptionOnScriptError(false);
            HtmlPage page = wc.goTo("manage/ai");
            String body = page.getWebResponse().getContentAsString();
            assertThat(body, containsString("Data sharing"));
            assertThat(body, containsString("Allowed endpoints"));
            assertThat(body, containsString("ollama.internal:11434"));
            assertThat(body, containsString("Mask secrets in prompts"));
            assertThat(body, not(containsString("name=\"_.allowedEndpoints\"")));

            wc.setThrowExceptionOnFailingStatusCode(false);
            WebRequest post = new WebRequest(new URL(j.getURL(), "manage/ai/configure"), HttpMethod.POST);
            assertEquals(403, wc.getPage(wc.addCrumb(post)).getWebResponse().getStatusCode());
        } finally {
            Jenkins.SYSTEM_READ.setEnabled(false);
        }
    }
}
