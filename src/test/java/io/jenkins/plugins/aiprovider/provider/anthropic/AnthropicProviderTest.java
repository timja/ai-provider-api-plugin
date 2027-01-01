package io.jenkins.plugins.aiprovider.provider.anthropic;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.domains.Domain;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.util.FormValidation;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import java.util.ArrayList;
import java.util.List;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AnthropicProviderTest {

    @Test
    void modelFieldSuggestsClaudeModelsBeforeAuthenticationWorks(JenkinsRule j) {
        AnthropicProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(AnthropicProvider.DescriptorImpl.class);
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            assertEquals(AnthropicProvider.SUGGESTED_MODELS, new ArrayList<>(d.doFillModelItems(null, null, null)));
        }
    }

    @Test
    void modelFieldListsTheModelsTheAccountOffers(JenkinsRule j) throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(
                                CredentialsScope.GLOBAL, "anthropic-key", "", Secret.fromString("sk-ant-test")));
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/models",
                        200,
                        "{\"data\":[{\"id\":\"claude-opus-5-6\",\"display_name\":\"Claude Opus 5.6\",\"max_input_tokens\":1000000},"
                                + "{\"id\":\"claude-haiku-5-5\"}]}")) {
            AnthropicProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(AnthropicProvider.DescriptorImpl.class);
            try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                assertEquals(
                        List.of("claude-opus-5-6", "claude-haiku-5-5"),
                        new ArrayList<>(d.doFillModelItems(null, "anthropic-key", s.url())));
            }
            assertEquals(List.of("sk-ant-test"), s.last("/v1/models").headers().get("X-api-key"));
            try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                FormValidation hint = d.doCheckModel(null, "claude-opus-5-6", "anthropic-key", s.url());
                assertEquals(FormValidation.Kind.OK, hint.kind);
                assertEquals("Claude Opus 5.6 · 1M context", hint.getMessage());
                FormValidation unknown = d.doCheckModel(null, "claude-opus-9", "anthropic-key", s.url());
                assertEquals(FormValidation.Kind.WARNING, unknown.kind);
                assertEquals(
                        FormValidation.Kind.OK,
                        d.doCheckModel(null, "claude-haiku-5-5", "anthropic-key", s.url()).kind);
            }
            assertEquals(
                    1,
                    s.requests.stream()
                            .filter(r -> r.path().equals("/v1/models"))
                            .count(),
                    "the list is reused");
            try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                assertEquals(
                        "[{\"value\":\"claude-opus-5-6\",\"displayName\":\"Claude Opus 5.6\",\"description\":\"claude-opus-5-6 · 1M context\"},"
                                + "\"claude-haiku-5-5\"]",
                        d.doFillModelItems(null, "anthropic-key", s.url())
                                .toJSON()
                                .toString());
            }
        }
    }

    @Test
    void contextSizes() {
        assertEquals("1M", AiProviderDescriptor.contextSize(1_000_000));
        assertEquals("1.5M", AiProviderDescriptor.contextSize(1_500_000));
        assertEquals("1M", AiProviderDescriptor.contextSize(1_048_576));
        assertEquals("200K", AiProviderDescriptor.contextSize(200_000));
        assertEquals("128K", AiProviderDescriptor.contextSize(128_000));
        assertEquals("33K", AiProviderDescriptor.contextSize(32_768));
        assertEquals("512", AiProviderDescriptor.contextSize(512));
    }

    @Test
    void modelFieldShowsTheModelNameAndContextSizeUnderIt(JenkinsRule j) throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(
                                CredentialsScope.GLOBAL, "anthropic-key", "", Secret.fromString("sk-ant-test")));
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/models",
                        200,
                        "{\"data\":[{\"id\":\"claude-opus-5-6\",\"display_name\":\"Claude Opus 5.6\",\"max_input_tokens\":1000000}]}")) {
            AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
            p.setBaseUrl(s.url());
            AiProviderConfiguration.get().setProviders(List.of(p));

            HtmlPage page = j.createWebClient().goTo("manage/ai");
            page.getWebClient().waitForBackgroundJavaScript(5000);
            HtmlElement model = page.getElementByName("_.model");
            HtmlElement area =
                    model.getFirstByXPath("ancestor::*[contains(concat(' ', @class, ' '), ' jenkins-form-item ')][1]"
                            + "//*[contains(concat(' ', @class, ' '), ' validation-error-area ')]");
            assertEquals("Claude Opus 5.6 · 1M context", area.getTextContent().trim());
        }
    }

    @Test
    void testConnectionAndLabelUseTheDisplayName(JenkinsRule j) throws Exception {
        CredentialsProvider.lookupStores(j.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(
                                CredentialsScope.GLOBAL, "anthropic-key", "", Secret.fromString("sk-ant-test")));
        try (FakeModelServer s = new FakeModelServer()
                .respond(
                        "/v1/models",
                        200,
                        "{\"data\":[{\"id\":\"claude-opus-5-6\",\"display_name\":\"Claude Opus 5.6\"}]}")
                .respond(
                        "/v1/messages",
                        200,
                        "{\"model\":\"claude-opus-5-6\",\"content\":[{\"type\":\"text\",\"text\":\"OK\"}]}")) {
            AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
            p.setBaseUrl(s.url());
            assertEquals("Anthropic · claude-opus-5-6", p.getLabel(), "the name is not known yet");

            AnthropicProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(AnthropicProvider.DescriptorImpl.class);
            FormValidation result =
                    d.doTestConnection(null, "claude", "claude-opus-5-6", "anthropic-key", s.url(), null);
            assertEquals(FormValidation.Kind.OK, result.kind, result::getMessage);
            assertThat(result.getMessage(), startsWith("Connected: Claude Opus 5.6 answered in "));
            assertEquals("Anthropic · Claude Opus 5.6", p.getLabel());
        }
    }
}
