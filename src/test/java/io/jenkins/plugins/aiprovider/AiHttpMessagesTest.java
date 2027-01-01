package io.jenkins.plugins.aiprovider;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import hudson.util.FormValidation;
import io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class AiHttpMessagesTest {

    private static final String SECRET = "ami-0123 instance-secret-value";

    @Test
    void testConnectionShowsTheStatusButNothingTheServerSent(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/tags", 401, "{\"error\":\"" + SECRET + "\"}")
                .respond("/api/chat", 401, "{\"error\":\"" + SECRET + "\"}")) {
            OllamaProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(OllamaProvider.DescriptorImpl.class);
            FormValidation v = d.doTestConnection(null, "local", s.url(), "qwen2.5:1.5b", null, null, null, null);
            assertEquals(FormValidation.Kind.ERROR, v.kind);
            assertEquals("The server 127.0.0.1 answered 401 Unauthorized.", v.getMessage());
        }
    }

    @Test
    void aReplyThatIsNotJsonIsNotShown(JenkinsRule j) throws Exception {
        try (FakeModelServer s =
                new FakeModelServer().respond("/api/tags", 200, SECRET).respond("/api/chat", 200, SECRET)) {
            OllamaProvider p = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> p.chat(ChatRequest.builder("hi").build()));
            assertThat(e.getMessage(), containsString("answered HTTP 200, but not with JSON"));
            assertThat(e.getMessage(), not(containsString("instance-secret")));

            OllamaProvider.DescriptorImpl d = j.jenkins.getDescriptorByType(OllamaProvider.DescriptorImpl.class);
            FormValidation v = d.doTestConnection(null, "local", s.url(), "qwen2.5:1.5b", null, null, null, null);
            assertThat(v.getMessage(), not(containsString("instance-secret")));
        }
    }

    @Test
    void requestsKeepTheServersErrorMessageButNotTheRestOfTheReply(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer()
                .respond("/api/chat", 500, "{\"error\":\"model runner crashed\",\"debug\":\"" + SECRET + "\"}")) {
            OllamaProvider p = new OllamaProvider("local", s.url(), "qwen2.5:1.5b");
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> p.chat(ChatRequest.builder("hi").build()));
            assertThat(e.getMessage(), containsString("answered 500 Internal Server Error."));
            assertThat(e.getMessage(), containsString("model runner crashed"));
            assertThat(e.getMessage(), not(containsString("instance-secret")));
        }
    }
}
