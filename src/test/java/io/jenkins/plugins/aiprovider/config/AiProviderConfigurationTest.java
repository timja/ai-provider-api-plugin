package io.jenkins.plugins.aiprovider.config;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.Secrets;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicWorkloadIdentityCredentials;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.Test;

@WithJenkinsConfiguredWithCode
class AiProviderConfigurationTest {

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void configurationAsCodeImport(JenkinsConfiguredWithCodeRule j) throws Exception {
        AiProviderConfiguration c = AiProviderConfiguration.get();
        assertEquals(
                List.of("local", "lmstudio", "claude", "claude-federated"),
                c.getProviders().stream().map(AiProvider::getName).toList());

        assertTrue(c.isAllowFolderProviders());

        OllamaProvider local = (OllamaProvider) AiProviders.require(null);
        assertEquals("local", local.getName());
        assertEquals(16384, local.getContextLength());
        assertEquals("1h", local.getKeepAlive());
        assertEquals(600, local.getTimeout().toSeconds());
        assertTrue(local.isLocal());
        assertEquals(2, local.getEffectiveMaxConcurrentRequests());
        assertEquals(100, local.getRequestsPerHour());
        assertEquals(50000, local.getTokensPerHour());
        assertNull(AiProviders.require("claude").getRequestsPerHour());
        assertEquals(4, AiProviders.require("claude").getEffectiveMaxConcurrentRequests());

        assertNewSettings();

        assertThat(AiProviders.require("claude"), instanceOf(AnthropicProvider.class));
        assertEquals("anthropic-key", ((AnthropicProvider) AiProviders.require("claude")).getCredentialsId());
        assertEquals("claude-wif", ((AnthropicProvider) AiProviders.require("claude-federated")).getCredentialsId());
        AnthropicWorkloadIdentityCredentials wif =
                (AnthropicWorkloadIdentityCredentials) Secrets.credentials("claude-wif");
        assertEquals("fdrl_01abc", wif.getFederationRuleId());
        assertEquals("wrkspc_01xyz", wif.getWorkspaceId());
        AiProviderException e = assertThrows(AiProviderException.class, () -> AiProviders.require("missing"));
        assertThat(e.getMessage(), containsString("Manage Jenkins › AI"));
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void configurationAsCodeExportUsesTheAiRoot(JenkinsConfiguredWithCodeRule j) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String yaml = out.toString(StandardCharsets.UTF_8);
        assertThat(yaml, containsString("\nai:\n  access:\n"));
        assertThat(yaml, containsString("\n  dataSharing:\n"));
        assertThat(yaml.indexOf("name: \"local\""), lessThan(yaml.indexOf("name: \"claude\"")));
        assertThat(yaml, containsString("allowFolderProviders: true"));
        assertThat(yaml, containsString("contextLength: 16384"));
        assertThat(yaml, containsString("maxConcurrentRequests: 2"));
        assertThat(yaml, containsString("requestsPerHour: 100"));
        assertThat(yaml, containsString("tokensPerHour: 50000"));
        assertThat(yaml, not(containsString("unclassified:\n  models:")));
        assertThat(yaml, containsString("requestsPerMonth: 1000"));
        assertThat(yaml, containsString("tokensPerMonth: 5000000"));
        assertThat(yaml, containsString("inputPricePerMillion: \"3.0\""));
        assertThat(yaml, containsString("outputPricePerMillion: \"15.5\""));
        assertThat(yaml, containsString("costPerMonth: \"50.0\""));
        assertThat(yaml, containsString("enabled: false"));
    }

    private static void assertNewSettings() throws AiProviderException {
        AiProvider claude = AiProviders.require("claude");
        assertTrue(claude.isEnabled());
        assertEquals(1000L, claude.getRequestsPerMonth());
        assertEquals(5_000_000L, claude.getTokensPerMonth());
        assertEquals(3.0, claude.getInputPricePerMillion());
        assertEquals(15.5, claude.getOutputPricePerMillion());
        assertEquals(50.0, claude.getCostPerMonth());
        assertFalse(AiProviders.require("lmstudio").isEnabled());
        AiProvider local = AiProviders.require("local");
        assertTrue(local.isEnabled());
        assertNull(local.getTokensPerMonth());
        assertNull(local.getCostPerMonth());
        assertNull(local.getInputPricePerMillion());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void aiPageShowsProvidersAndSavesThem(JenkinsConfiguredWithCodeRule j) throws Exception {
        HtmlPage page = j.createWebClient().goTo("manage/ai");
        String body = page.getWebResponse().getContentAsString();
        assertThat(body, containsString("Model providers"));
        assertThat(body, containsString("qwen2.5:7b"));
        assertThat(
                j.createWebClient().goTo("manage/configure").getWebResponse().getContentAsString(),
                not(containsString("Model providers")));

        j.submit(page.getFormByName("config"));

        AiProviderConfiguration c = AiProviderConfiguration.get();
        assertEquals(
                List.of("local", "lmstudio", "claude", "claude-federated"),
                c.getProviders().stream().map(AiProvider::getName).toList());
        OllamaProvider local = (OllamaProvider) AiProviders.require("local");
        assertEquals(16384, local.getContextLength());
        assertEquals(600, local.getTimeoutSeconds());
        assertEquals(2, local.getMaxConcurrentRequests());
        assertEquals(100, local.getRequestsPerHour());
        assertEquals(50000, local.getTokensPerHour());
        assertNull(AiProviders.require("claude").getTokensPerHour());
        assertNewSettings();
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void thePageShowsTheOrderAndSavesFallingBackFromChosenProviders(JenkinsConfiguredWithCodeRule j) throws Exception {
        AiProviderConfiguration c = AiProviderConfiguration.get();
        HtmlPage page = j.createWebClient().goTo("manage/ai");
        assertThat(page.asNormalizedText(), containsString("Tried in order: local → claude → claude-federated"));
        assertFalse(c.isFallbackForChosenProviders());
        HtmlForm form = page.getFormByName("config");
        ((HtmlCheckBoxInput) form.getInputByName("_.fallbackForChosenProviders")).setChecked(true);
        j.submit(form);
        assertTrue(c.isFallbackForChosenProviders());
        assertTrue(c.isAllowFolderProviders());
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void fillItemsForConsumers(JenkinsConfiguredWithCodeRule j) {
        var items = AiProviders.fillItems("removed");
        assertEquals("Default (local)", items.get(0).name);
        assertEquals("", items.get(0).value);
        assertEquals("removed", items.get(items.size() - 1).value);
    }
}
