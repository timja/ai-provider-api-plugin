package io.jenkins.plugins.aiprovider;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.CredentialsStore;
import com.cloudbees.plugins.credentials.domains.Domain;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.FreeStyleProject;
import hudson.model.ItemGroup;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.policy.Endpoints;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

/** A provider written as docs/writing-a-provider.md describes, as another plugin would. */
@WithJenkins
class ThirdPartyProviderTest {

    public static class EchoProvider extends AiProvider {
        private final String url;
        private final String credentialsId;

        @DataBoundConstructor
        public EchoProvider(String name, String url, String model, String credentialsId) {
            super(name, model);
            this.url = url;
            this.credentialsId = credentialsId;
        }

        public String getUrl() {
            return url;
        }

        public String getCredentialsId() {
            return credentialsId;
        }

        @Override
        public boolean isLocal() {
            return Endpoints.isPrivate(url);
        }

        @Override
        public URI endpoint() {
            return URI.create(url);
        }

        @NonNull
        @Override
        protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
            String key = AiCredentials.secretText(credentialsId);
            AiHttp.Response r = AiHttp.exchange(
                    "Echo",
                    URI.create(url + "/echo"),
                    Map.of("X-Key", key),
                    new JSONObject().element("prompt", request.user()),
                    getTimeout());
            rememberServerLimits(r.headers());
            return new ChatResponse(r.json().getString("text"), getModel(), 1, 1, Duration.ZERO);
        }

        @NonNull
        @Override
        public List<String> listModels() {
            return List.of();
        }

        @TestExtension
        public static class DescriptorImpl extends AiProviderDescriptor {}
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

    @Test
    void credentialsResolveWhereTheRequestIs(JenkinsRule j) throws Exception {
        Folder team = j.jenkins.createProject(Folder.class, "team");
        addSecret(j.jenkins, "echo-key", "global-secret");
        addSecret(team, "echo-key", "team-secret");
        try (FakeModelServer s = new FakeModelServer().respond("/echo", 200, "{\"text\":\"hello\"}")) {
            AiProviderConfiguration.get().setProviders(List.of(new EchoProvider("echo", s.url(), "m", "echo-key")));

            ChatResponse global =
                    AiProviders.chat("echo", ChatRequest.builder("hi").build());
            assertEquals("hello", global.text());
            assertEquals(List.of("global-secret"), s.last("/echo").headers().get("X-key"));

            FreeStyleProject job = team.createProject(FreeStyleProject.class, "job");
            AiProviders.chat("echo", ChatRequest.builder("hi").item(job).build());
            assertEquals(List.of("team-secret"), s.last("/echo").headers().get("X-key"));
        }
    }
}
