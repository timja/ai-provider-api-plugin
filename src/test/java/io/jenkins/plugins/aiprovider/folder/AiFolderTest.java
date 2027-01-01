package io.jenkins.plugins.aiprovider.folder;

import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.ANTHROPIC_CHAT;
import static io.jenkins.plugins.aiprovider.AiHttpRetryTest.OLLAMA_CHAT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.CredentialsStore;
import com.cloudbees.plugins.credentials.domains.Domain;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.util.FormValidation;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiLimitException;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiProviderUnavailableException;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.limits.AiFallbackTest;
import io.jenkins.plugins.aiprovider.limits.AiUsage;
import io.jenkins.plugins.aiprovider.provider.anthropic.AnthropicProvider;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import io.jenkins.plugins.aiprovider.provider.openai.OpenAiCompatibleProvider;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.structs.describable.DescribableModel;
import org.jenkinsci.plugins.structs.describable.UninstantiatedDescribable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;

@WithJenkins
class AiFolderTest {

    @BeforeEach
    void noRealSleeps() {
        AiHttp.retry = new AiHttp.RetryPolicy(
                3, Duration.ofSeconds(60), Duration.ofSeconds(1), d -> {}, Clock.systemUTC(), () -> 0.0);
    }

    @AfterEach
    void restore() {
        AiHttp.retry = AiHttp.RetryPolicy.DEFAULT;
    }

    private static final String OPENAI_CHAT =
            "{\"model\":\"m\",\"choices\":[{\"message\":{\"content\":\"OK\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":1}}";

    private static OllamaProvider ollama(String name, FakeModelServer s) {
        return new OllamaProvider(name, s.url(), "qwen2.5:1.5b");
    }

    /** Anthropic counts as hosted wherever its API URL points. */
    private static AnthropicProvider claude(FakeModelServer s) {
        AnthropicProvider p = new AnthropicProvider("claude", "claude-opus-5-6", "anthropic-key");
        p.setBaseUrl(s.url());
        return p;
    }

    /** The providers of the AI page, ordered with {@code def} first, then {@code fallbacks}, then the others. */
    private static void global(String def, List<String> fallbacks, AiProvider... providers) {
        AiFallbackTest.chain(def, fallbacks, providers);
    }

    private static AiFolderProperty settings(Folder folder) throws Exception {
        AiFolderProperty p = folder.getProperties().get(AiFolderProperty.class);
        if (p == null) {
            p = new AiFolderProperty();
            folder.addProperty(p);
        }
        return p;
    }

    private static void addSecret(ItemGroup<?> context, String id, String secret) throws Exception {
        for (CredentialsStore store : CredentialsProvider.lookupStores(context)) {
            if (store.getContext() == context) {
                store.addCredentials(
                        Domain.global(),
                        new StringCredentialsImpl(CredentialsScope.GLOBAL, id, "", Secret.fromString(secret)));
                return;
            }
        }
        throw new AssertionError("No credentials store in " + context);
    }

    private static ChatRequest about(Item item) {
        return ChatRequest.builder("hi").purpose("test").item(item).build();
    }

    @Test
    void theFoldersProvidersComeFirstNearestFolderFirst(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        addSecret(j.jenkins, "anthropic-key", "sk-ant-test");
        try (FakeModelServer hosted = new FakeModelServer().respond("/v1/messages", 200, ANTHROPIC_CHAT);
                FakeModelServer down = new FakeModelServer().respond("/api/chat", 500, "{\"error\":\"down\"}");
                FakeModelServer up = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            global(null, List.of(), claude(hosted));
            Folder team = j.jenkins.createProject(Folder.class, "team");
            Folder sub = team.createProject(Folder.class, "sub");
            FreeStyleProject job = sub.createProject(FreeStyleProject.class, "job");
            settings(team).setProviders(List.of(ollama("a", down), ollama("b", up)));
            team.save();

            ChatResponse r = AiProviders.chat(null, about(job));
            assertEquals("team/b", r.provider());
            assertEquals(
                    List.of("team/a"),
                    r.fallbacks().stream().map(ChatResponse.Fallback::provider).toList());
            assertEquals(0, hosted.count("/v1/messages"));

            // The subfolder's own providers come before its parent's; one that is off is skipped
            OllamaProvider off = ollama("off", up);
            off.setEnabled(false);
            settings(sub).setProviders(List.of(off, ollama("c", down)));
            sub.save();
            r = AiProviders.chat(null, about(job));
            assertEquals("team/b", r.provider());
            assertEquals(
                    List.of("team/sub/c", "team/a"),
                    r.fallbacks().stream().map(ChatResponse.Fallback::provider).toList());

            // A preferred provider goes first, even one under Manage Jenkins › AI
            settings(sub).setPreferredProvider("claude");
            sub.save();
            r = AiProviders.chat(null, about(job));
            assertEquals("claude", r.provider());
            assertFalse(r.fellBack());

            // Outside the folders, the AI page decides
            FreeStyleProject outside = j.createFreeStyleProject("outside");
            assertEquals("claude", AiProviders.chat(null, about(outside)).provider());
        }
    }

    @Test
    void aChosenProviderFallsBackThroughTheFoldersOnlyWhenTurnedOn(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        addSecret(j.jenkins, "anthropic-key", "sk-ant-test");
        try (FakeModelServer hosted = new FakeModelServer().respond("/v1/messages", 200, ANTHROPIC_CHAT);
                FakeModelServer down = new FakeModelServer().respond("/api/chat", 500, "{\"error\":\"down\"}");
                FakeModelServer up = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT);
                FakeModelServer refused = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            global(null, List.of(), ollama("picked", down), ollama("x", refused), claude(hosted));
            Folder team = j.jenkins.createProject(Folder.class, "team");
            Folder sub = team.createProject(Folder.class, "sub");
            FreeStyleProject job = sub.createProject(FreeStyleProject.class, "job");
            AiFolderProperty teamSettings = settings(team);
            teamSettings.setProviders(List.of(ollama("t", down), ollama("u", up)));
            teamSettings.setAllowedProviders(List.of("picked", "claude"));
            team.save();
            AiFolderProperty subSettings = settings(sub);

            // Off by default: a provider the plugin picked stays on its own
            assertThrows(AiProviderUnavailableException.class, () -> AiProviders.chat("picked", about(job)));
            assertEquals(0, up.count("/api/chat"));

            // On: the folder's providers in order, each once
            AiProviderConfiguration.get().setFallbackForChosenProviders(true);
            ChatResponse r = AiProviders.chat("picked", about(job));
            assertEquals("team/u", r.provider());
            assertEquals(
                    List.of("picked", "team/t"),
                    r.fallbacks().stream().map(ChatResponse.Fallback::provider).toList());

            // Then the AI page's, leaving out what the folder does not allow
            teamSettings.setProviders(List.of(ollama("t", down)));
            team.save();
            r = AiProviders.chat("picked", about(job));
            assertEquals("claude", r.provider());
            assertEquals(
                    List.of("picked", "team/t"),
                    r.fallbacks().stream().map(ChatResponse.Fallback::provider).toList());
            assertEquals(0, refused.count("/api/chat"));

            // A folder can turn it off for itself, and on when the AI page leaves it off
            subSettings.setFallbackForChosenProviders(false);
            sub.save();
            assertThrows(AiProviderUnavailableException.class, () -> AiProviders.chat("picked", about(job)));
            AiProviderConfiguration.get().setFallbackForChosenProviders(false);
            subSettings.setFallbackForChosenProviders(null);
            teamSettings.setFallbackForChosenProviders(true);
            team.save();
            sub.save();
            assertEquals("claude", AiProviders.chat("picked", about(job)).provider());
        }
    }

    @Test
    void theFolderOfTheBuildApplies(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer hosted = new FakeModelServer().respond("/v1/messages", 200, ANTHROPIC_CHAT);
                FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            global("claude", List.of(), claude(hosted), ollama("local", s));
            Folder team = j.jenkins.createProject(Folder.class, "team");
            settings(team).setPreferredProvider("local");
            team.save();
            FreeStyleBuild b = j.buildAndAssertSuccess(team.createProject(FreeStyleProject.class, "job"));

            ChatResponse r =
                    AiProviders.chat(null, ChatRequest.builder("hi").run(b).build());
            assertEquals("local", r.provider());
        }
    }

    @Test
    void aFolderWithAiTurnedOffRefusesEveryRequestInIt(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            global("local", List.of(), ollama("local", s));
            Folder team = j.jenkins.createProject(Folder.class, "team");
            FreeStyleProject job = team.createProject(Folder.class, "sub").createProject(FreeStyleProject.class, "job");
            settings(team).setDisabled(true);
            team.save();

            AiPolicyException e = assertThrows(AiPolicyException.class, () -> AiProviders.chat(null, about(job)));
            assertThat(e.getMessage(), containsString("AI is turned off in the folder team"));
            assertEquals(AiLimitException.Reason.NOT_ALLOWED, e.getReason());
            AiProvider local = AiProviders.require("local");
            assertThrows(AiPolicyException.class, () -> local.chat(about(job)));
            assertEquals(0, s.count("/api/chat"));
            assertEquals(
                    AiUsageRecord.Outcome.BLOCKED,
                    AiUsage.get().records().get(0).outcome());

            assertEquals(
                    "local",
                    AiProviders.chat(null, about(j.createFreeStyleProject("outside")))
                            .provider());
        }
    }

    @Test
    void aFolderRefusesProvidersItDoesNotAllow(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer hosted = new FakeModelServer().respond("/v1/messages", 200, ANTHROPIC_CHAT);
                FakeModelServer s = new FakeModelServer().respond("/api/chat", 200, OLLAMA_CHAT)) {
            global("claude", List.of("local"), claude(hosted), ollama("local", s));
            Folder team = j.jenkins.createProject(Folder.class, "team");
            Folder sub = team.createProject(Folder.class, "sub");
            FreeStyleProject job = sub.createProject(FreeStyleProject.class, "job");
            settings(team).setAllowedProviders(List.of("local"));
            team.save();

            AiPolicyException e = assertThrows(AiPolicyException.class, () -> AiProviders.chat("claude", about(job)));
            assertThat(e.getMessage(), containsString("The folder team does not allow the provider ‘claude’"));
            AiProvider claude = AiProviders.require("claude");
            assertThrows(AiPolicyException.class, () -> claude.chat(about(job)));

            // The default it does not allow is passed over for the fallback it does
            ChatResponse r = AiProviders.chat(null, about(job));
            assertEquals("local", r.provider());
            assertFalse(r.fellBack());
            assertEquals(0, hosted.count("/v1/messages"));

            // A subfolder cannot allow more
            settings(sub).setAllowedProviders(List.of("claude", "local"));
            sub.save();
            assertThrows(AiPolicyException.class, () -> AiProviders.chat("claude", about(job)));
        }
    }

    @Test
    void aFolderProviderUsesTheFolderCredentialAndOnlyThere(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer().respond("/v1/chat/completions", 200, OPENAI_CHAT)) {
            global(null, List.of());
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            addSecret(team, "team-key", "team-secret");
            OpenAiCompatibleProvider own = new OpenAiCompatibleProvider("local", s.url(), "m");
            own.setCredentialsId("team-key");
            AiFolderProperty p = settings(team);
            p.setProviders(List.of(own));
            team.save();
            FreeStyleProject job = team.createProject(FreeStyleProject.class, "job");

            ChatResponse r = AiProviders.chat(null, about(job));
            assertEquals("team-a/local", r.provider());
            assertThat(r.answeredBy(), startsWith("team-a/local (OpenAI"));
            assertEquals(
                    List.of("Bearer team-secret"),
                    s.last("/v1/chat/completions").headers().get("Authorization"));
            AiUsageRecord record = AiUsage.get().records().get(0);
            assertEquals("team-a/local", record.provider());
            assertEquals(AiUsageRecord.Outcome.OK, record.outcome());
            assertTrue(AiUsage.get().getProviders().stream()
                    .anyMatch(row -> row.getName().equals("team-a/local")));

            // A build in the folder finds the credential through the build
            FreeStyleBuild b = j.buildAndAssertSuccess(job);
            assertEquals(
                    "team-a/local",
                    AiProviders.chat(null, ChatRequest.builder("hi").run(b).build())
                            .provider());

            // Outside the folder there is no such provider, and calling it directly is refused
            FreeStyleProject outside = j.createFreeStyleProject("outside");
            assertThrows(AiProviderException.class, () -> AiProviders.chat("team-a/local", about(outside)));
            assertThrows(AiProviderException.class, () -> AiProviders.chat("local", about(outside)));
            AiProvider folderProvider = AiProviders.require("team-a/local", job);
            AiPolicyException e = assertThrows(AiPolicyException.class, () -> folderProvider.chat(about(outside)));
            assertThat(e.getMessage(), containsString("belongs to the folder team-a"));
            assertEquals(2, s.count("/v1/chat/completions"));
        }
    }

    @Test
    void aFolderProviderCannotUseSystemCredentials(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer().respond("/v1/chat/completions", 200, OPENAI_CHAT)) {
            CredentialsProvider.lookupStores(j.jenkins)
                    .iterator()
                    .next()
                    .addCredentials(
                            Domain.global(),
                            new StringCredentialsImpl(
                                    CredentialsScope.SYSTEM, "admin-key", "", Secret.fromString("admin-secret")));
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            OpenAiCompatibleProvider own = new OpenAiCompatibleProvider("local", s.url(), "m");
            own.setCredentialsId("admin-key");
            settings(team).setProviders(List.of(own));
            team.save();

            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> AiProviders.chat("team-a/local", about(team.createProject(FreeStyleProject.class, "job"))));
            assertThat(e.getMessage(), containsString("in the folder team-a"));
            assertEquals(0, s.count("/v1/chat/completions"));
        }
    }

    @Test
    void aProviderOnTheAiPageFindsAKeyTheFolderHoldsFirst(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer hosted = new FakeModelServer().respond("/v1/messages", 200, ANTHROPIC_CHAT)) {
            CredentialsProvider.lookupStores(j.jenkins)
                    .iterator()
                    .next()
                    .addCredentials(
                            Domain.global(),
                            new StringCredentialsImpl(
                                    CredentialsScope.SYSTEM, "anthropic-key", "", Secret.fromString("global-key")));
            global("claude", List.of(), claude(hosted));
            Folder team = j.jenkins.createProject(Folder.class, "team-b");
            addSecret(team, "anthropic-key", "team-b-key");

            AiProviders.chat(null, about(team.createProject(FreeStyleProject.class, "job")));
            assertEquals(
                    List.of("team-b-key"), hosted.last("/v1/messages").headers().get("X-api-key"));
            AiProviders.chat(null, about(j.createFreeStyleProject("outside")));
            assertEquals(
                    List.of("global-key"), hosted.last("/v1/messages").headers().get("X-api-key"));
        }
    }

    @Test
    void theFolderPropertyRoundTripsThroughTheFormAndDataBinding(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer()) {
            global("local", List.of(), ollama("local", s));
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            AiFolderProperty p = settings(team);
            p.setPreferredProvider("team-a/own");
            p.setAllowedProviders(List.of("local"));
            p.setDisabled(true);
            p.setFallbackForChosenProviders(true);
            OllamaProvider own = ollama("own", s);
            own.setRequestsPerDay(10L);
            p.setProviders(List.of(own));
            team.save();

            j.configRoundtrip(team);
            AiFolderProperty after = team.getProperties().get(AiFolderProperty.class);
            assertEquals("team-a/own", after.getPreferredProvider());
            assertEquals(List.of("local"), after.getAllowedProviders());
            assertTrue(after.isDisabled());
            assertEquals(Boolean.TRUE, after.getFallbackForChosenProviders());
            OllamaProvider ownAfter =
                    assertInstanceOf(OllamaProvider.class, after.getProviders().get(0));
            assertEquals("own", ownAfter.getName());
            assertEquals(10L, ownAfter.getRequestsPerDay());

            UninstantiatedDescribable u = new DescribableModel<>(AiFolderProperty.class).uninstantiate2(after);
            assertEquals("team-a/own", u.getArguments().get("preferredProvider"));
            AiFolderProperty bound = new DescribableModel<>(AiFolderProperty.class)
                    .instantiate(Map.of(
                            "preferredProvider",
                            "local",
                            "disabled",
                            true,
                            "providers",
                            List.of(Map.of(
                                    "$class", "OllamaProvider", "name", "own", "baseUrl", s.url(), "model", "m"))));
            assertEquals("local", bound.getPreferredProvider());
            assertTrue(bound.isDisabled());
            assertEquals("own", bound.getProviders().get(0).getName());

            // A folder left without AI settings gets no property
            Folder plain = j.jenkins.createProject(Folder.class, "plain");
            j.configRoundtrip(plain);
            assertNull(plain.getProperties().get(AiFolderProperty.class));
        }
    }

    @Test
    void theConfigurePageShowsTheOrder(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer()) {
            global("claude", List.of(), claude(s), ollama("local", s));
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            Folder sub = team.createProject(Folder.class, "sub");

            assertEquals("claude → local", AiFolderProperty.effectiveChain(sub));
            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.getPage(sub, "configure");
                assertThat(page.asNormalizedText(), containsString("Tried in order, as saved: claude → local"));
            }

            AiFolderProperty p = settings(team);
            p.setProviders(List.of(ollama("local", s)));
            team.save();
            assertEquals("team-a/local → claude → local", AiFolderProperty.effectiveChain(sub));

            p.setAllowedProviders(List.of("claude"));
            team.save();
            assertEquals(
                    "team-a/local → claude → local (not allowed in the folder team-a)",
                    AiFolderProperty.effectiveChain(sub));

            settings(sub).setPreferredProvider("claude");
            sub.save();
            assertEquals(
                    "claude → team-a/local → local (not allowed in the folder team-a)",
                    AiFolderProperty.effectiveChain(sub));

            settings(sub).setPreferredProvider("missing");
            assertEquals(
                    "missing (no such provider) → team-a/local → claude → local (not allowed in the folder team-a)",
                    AiFolderProperty.effectiveChain(sub));

            p.setDisabled(true);
            assertEquals("none, as AI is turned off in the folder team-a", AiFolderProperty.effectiveChain(sub));
            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.getPage(team, "configure");
                assertThat(
                        page.asNormalizedText(),
                        containsString("Tried in order, as saved: none, as AI is turned off in this folder"));
            }
        }
    }

    @Test
    void formsListTheProvidersAFolderCanUse(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer()) {
            global("claude", List.of(), claude(s), ollama("local", s));
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            AiFolderProperty p = settings(team);
            p.setProviders(List.of(ollama("local", s), ollama("extra", s)));
            team.save();
            FreeStyleProject job = team.createProject(FreeStyleProject.class, "job");

            // A folder's provider never hides the AI page's provider of the same name
            List<String> names = AiProviders.visible(job).stream()
                    .map(AiProvider::getQualifiedName)
                    .toList();
            assertEquals(List.of("team-a/local", "team-a/extra", "claude", "local"), names);
            assertNotNull(AiProviders.get("team-a/extra", job).orElse(null));
            assertEquals("local", AiProviders.require("local", job).getQualifiedName());
            assertEquals(
                    "team-a/local", AiProviders.require("team-a/local", job).getQualifiedName());
            assertEquals("local", AiProviders.require("local", null).getQualifiedName());
            assertTrue(AiProviders.get("extra", job).isEmpty());
            assertEquals(
                    List.of("", "team-a/local", "team-a/extra", "claude", "local"),
                    AiProviders.fillItems(null, job).stream()
                            .map(o -> o.value.isEmpty() ? "" : names(o.name))
                            .toList());
        }
    }

    @Test
    void aFolderFormOffersTheFolderCredentialsToThoseWhoCanConfigureIt(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/tags", 200, "{\"models\":[{\"name\":\"qwen2.5:1.5b\"}]}")
                .respond("/api/chat", 200, OLLAMA_CHAT)) {
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            addSecret(team, "team-key", "team-secret");
            addSecret(j.jenkins, "shared-key", "shared-secret");
            CredentialsProvider.lookupStores(j.jenkins)
                    .iterator()
                    .next()
                    .addCredentials(
                            Domain.global(),
                            new StringCredentialsImpl(
                                    CredentialsScope.SYSTEM, "admin-key", "", Secret.fromString("admin-secret")));
            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                    .grant(Jenkins.READ)
                    .everywhere()
                    .to("carol")
                    .grant(Item.READ, Item.CONFIGURE)
                    .onFolders(team)
                    .to("carol"));
            OpenAiCompatibleProvider.DescriptorImpl openAi =
                    j.jenkins.getDescriptorByType(OpenAiCompatibleProvider.DescriptorImpl.class);
            OllamaProvider.DescriptorImpl ollama = j.jenkins.getDescriptorByType(OllamaProvider.DescriptorImpl.class);

            try (ACLContext ignored = ACL.as2(User.getById("carol", true).impersonate2())) {
                List<String> ids = openAi.doFillCredentialsIdItems(team, "").stream()
                        .map(o -> o.value)
                        .toList();
                assertThat(ids, hasItems("team-key", "shared-key"));
                assertFalse(ids.contains("admin-key"));
                assertEquals(
                        FormValidation.Kind.OK,
                        ollama.doTestConnection(team, "local", s.url(), "qwen2.5:1.5b", null, null, null, null).kind);
                assertThat(
                        openAi.doFillCredentialsIdItems(null, "").stream()
                                .map(o -> o.value)
                                .filter(v -> !v.isEmpty())
                                .toList(),
                        empty());
                assertThrows(
                        AccessDeniedException.class,
                        () -> ollama.doTestConnection(null, "local", s.url(), "qwen2.5:1.5b", null, null, null, null));
            }
            assertEquals("team-a/local", AiUsage.get().records().get(0).provider());
        }
    }

    private static HtmlCheckBoxInput allowedBox(HtmlPage page, String name) {
        return page.getFirstByXPath("//input[@type='checkbox' and @json='" + name + "']");
    }

    private static HtmlCheckBoxInput limitSwitch(HtmlPage page) {
        return page.getFirstByXPath("//input[@name='limitProviders']");
    }

    @Test
    void allowedProvidersAreCheckBoxesBehindASwitch(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer()) {
            global("claude", List.of(), claude(s), ollama("local", s), ollama("other", s));
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            Folder sub = team.createProject(Folder.class, "sub");
            AiFolderProperty p = settings(team);
            p.setProviders(List.of(ollama("own", s)));
            p.setAllowedProviders(List.of("claude", "local"));
            team.save();

            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.getPage(sub, "configure");
                assertThat(page.asNormalizedText(), containsString("Allowed here: team-a/own, claude, local"));
                assertFalse(limitSwitch(page).isChecked());
                HtmlCheckBoxInput other = allowedBox(page, "other");
                assertTrue(other.isDisabled());
                assertFalse(other.isChecked());
                assertEquals("aiAllowedInfo", other.getNameAttribute());
                assertThat(page.asXml(), containsString("Not allowed by the folder team-a"));
                assertFalse(allowedBox(page, "team-a/own").isDisabled());

                // Off means all that the parents allow, whatever is checked underneath
                limitSwitch(page).click();
                allowedBox(page, "claude").click();
                limitSwitch(page).click();
                j.submit(page.getFormByName("config"));
            }
            assertNull(sub.getProperties().get(AiFolderProperty.class));

            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.getPage(sub, "configure");
                limitSwitch(page).click();
                allowedBox(page, "claude").click();
                j.submit(page.getFormByName("config"));
            }
            assertEquals(List.of("claude"), settings(sub).getAllowedProviders());
            assertEquals("Allowed here: claude", AiFolderProperty.allowedSummary(sub));

            j.configRoundtrip(sub);
            assertEquals(List.of("claude"), settings(sub).getAllowedProviders());

            // The folder's own providers are always allowed; checking nothing else allows only them
            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.getPage(team, "configure");
                assertTrue(limitSwitch(page).isChecked());
                HtmlCheckBoxInput own = allowedBox(page, "team-a/own");
                assertTrue(own.isChecked());
                assertTrue(own.isDisabled());
                assertThat(page.asNormalizedText(), containsString("Defined in this folder, so always allowed"));
                allowedBox(page, "claude").click();
                allowedBox(page, "local").click();
                j.submit(page.getFormByName("config"));
            }
            assertEquals(List.of("team-a/own"), settings(team).getAllowedProviders());
            assertEquals("Allowed here: team-a/own", AiFolderProperty.allowedSummary(team));

            // A folder without its own providers has to check one
            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                wc.setThrowExceptionOnFailingStatusCode(false);
                HtmlPage page = wc.getPage(sub, "configure");
                allowedBox(page, "claude").click();
                HtmlPage result = j.submit(page.getFormByName("config"));
                assertThat(result.asNormalizedText(), containsString("Check at least one provider"));
            }
            assertEquals(List.of("claude"), settings(sub).getAllowedProviders());
        }
    }

    @Test
    void anAllowedNameWithoutAProviderIsKeptWithAWarning(JenkinsRule j) throws Exception {
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        try (FakeModelServer s = new FakeModelServer()) {
            global("claude", List.of(), claude(s));
            Folder team = j.jenkins.createProject(Folder.class, "team-a");
            settings(team).setAllowedProviders(List.of("claude", "gone"));
            team.save();
            try (JenkinsRule.WebClient wc = j.createWebClient()) {
                HtmlPage page = wc.getPage(team, "configure");
                assertThat(page.asNormalizedText(), containsString("There is no provider named ‘gone’."));
                assertTrue(allowedBox(page, "gone").isChecked());
                j.submit(page.getFormByName("config"));
            }
            assertEquals(List.of("claude", "gone"), settings(team).getAllowedProviders());
        }
    }

    /** The provider name at the start of a drop-down item, before its label. */
    private static String names(String item) {
        return item.substring(0, item.indexOf(' '));
    }
}
