package io.jenkins.plugins.aiprovider.provider.bedrock;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.cloudbees.hudson.plugins.folder.Folder;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.FakeModelServer;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.folder.AiFolderProperty;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Amazon Bedrock against a fake server, signed with made-up keys that the AWS SDK reads from system properties. The
 * signature is checked against Signature Version 4 worked out here by hand.
 */
@WithJenkins
class BedrockProviderTest {

    private static final String MODEL = "anthropic.claude-sonnet-4-6-v1:0";
    private static final String PATH = "/model/" + MODEL + "/converse";
    private static final String ANSWER =
            "{\"output\":{\"message\":{\"role\":\"assistant\",\"content\":[{\"text\":\"OK\"}]}},"
                    + "\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":12,\"outputTokens\":1}}";

    @BeforeEach
    void fakeKeys() {
        System.setProperty("aws.accessKeyId", "AKIDFAKEFAKEFAKE");
        System.setProperty("aws.secretAccessKey", "not-a-real-secret");
    }

    @AfterEach
    void clearKeys() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
    }

    private static byte[] sha256(String s) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmac(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static BedrockProvider bedrock(FakeModelServer s) {
        BedrockProvider p = new BedrockProvider("bedrock", MODEL, "eu-west-1");
        p.setUrl(s.url());
        return p;
    }

    @Test
    void conversesSignedWithSigV4(JenkinsRule j) throws Exception {
        try (FakeModelServer s = new FakeModelServer().respond(PATH, 200, ANSWER)) {
            BedrockProvider p = bedrock(s);
            ChatResponse r = p.chat(ChatRequest.builder("why")
                    .system("be brief")
                    .maxOutputTokens(100)
                    .temperature(0.1)
                    .build());

            assertEquals("OK", r.text());
            assertEquals(12, r.inputTokens());
            assertEquals(1, r.outputTokens());
            FakeModelServer.Request req = s.last(PATH);
            String auth = req.headers().get("Authorization").get(0);
            assertThat(auth, startsWith("AWS4-HMAC-SHA256 Credential=AKIDFAKEFAKEFAKE/"));
            assertThat(auth, containsString("/eu-west-1/bedrock/aws4_request"));
            assertThat(auth, containsString("SignedHeaders=host;x-amz-content-sha256;x-amz-date"));
            String date = req.headers().get("X-amz-date").get(0);
            String hash = req.headers().get("X-amz-content-sha256").get(0);
            assertEquals(hex(sha256(req.body())), hash);
            String canonical = "POST\n/model/anthropic.claude-sonnet-4-6-v1%253A0/converse\n\n"
                    + "host:" + URI.create(s.url()).getAuthority() + "\nx-amz-content-sha256:" + hash
                    + "\nx-amz-date:" + date + "\n\nhost;x-amz-content-sha256;x-amz-date\n" + hash;
            String scope = date.substring(0, 8) + "/eu-west-1/bedrock/aws4_request";
            String toSign = "AWS4-HMAC-SHA256\n" + date + "\n" + scope + "\n" + hex(sha256(canonical));
            byte[] key = ("AWS4" + "not-a-real-secret").getBytes(StandardCharsets.UTF_8);
            for (String part : new String[] {date.substring(0, 8), "eu-west-1", "bedrock", "aws4_request"}) {
                key = hmac(key, part);
            }
            assertThat(auth, endsWith("Signature=" + hex(hmac(key, toSign))));
            JSONObject body = JSONObject.fromObject(req.body());
            assertEquals(
                    "be brief", body.getJSONArray("system").getJSONObject(0).getString("text"));
            assertEquals(100, body.getJSONObject("inferenceConfig").getInt("maxTokens"));
            assertFalse(body.has("guardrailConfig"));
        }
    }

    @Test
    void guardrails(JenkinsRule j) throws Exception {
        String blocked = "{\"output\":{\"message\":{\"content\":[{\"text\":\"Sorry, I can't help.\"}]}},"
                + "\"stopReason\":\"guardrail_intervened\",\"trace\":{\"guardrail\":{\"inputAssessment\":{\"g\":"
                + "{\"contentPolicy\":{\"filters\":[{\"action\":\"BLOCKED\"}]}}}}}}";
        String masked = "{\"output\":{\"message\":{\"content\":[{\"text\":\"Token {TOKEN} expired\"}]}},"
                + "\"stopReason\":\"guardrail_intervened\",\"trace\":{\"guardrail\":{\"outputAssessments\":{\"g\":"
                + "[{\"sensitiveInformationPolicy\":{\"regexes\":[{\"action\":\"ANONYMIZED\"}]}}]}}}}";
        try (FakeModelServer s = new FakeModelServer()
                .respond(PATH, FakeModelServer.reply(200, blocked), FakeModelServer.reply(200, masked))) {
            BedrockProvider p = bedrock(s);
            p.setGuardrailIdentifier("abc123");
            p.setGuardrailVersion("1");
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> p.chat(ChatRequest.builder("x").build()));
            assertEquals("The Amazon Bedrock guardrail blocked the request: Sorry, I can't help.", e.getMessage());
            JSONObject guardrail = JSONObject.fromObject(s.last(PATH).body()).getJSONObject("guardrailConfig");
            assertEquals("abc123", guardrail.getString("guardrailIdentifier"));
            assertEquals("1", guardrail.getString("guardrailVersion"));

            assertEquals(
                    "Token {TOKEN} expired",
                    p.chat(ChatRequest.builder("x").build()).text());

            p.setGuardrailVersion(null);
            assertThat(
                    assertThrows(
                                    AiProviderException.class,
                                    () -> p.chat(ChatRequest.builder("x").build()))
                            .getMessage(),
                    containsString("needs both an identifier and a version"));
        }
    }

    @Test
    void onlyAdministratorsDefineIt(JenkinsRule j) throws Exception {
        Folder team = j.jenkins.createProject(Folder.class, "team");
        AiProviderConfiguration.get().setAllowFolderProviders(true);
        AiFolderProperty.DescriptorImpl folders = j.jenkins.getDescriptorByType(AiFolderProperty.DescriptorImpl.class);
        assertFalse(
                folders.getProviderDescriptors().stream().anyMatch(d -> d instanceof BedrockProvider.DescriptorImpl));
        try (FakeModelServer s = new FakeModelServer().respond(PATH, 200, ANSWER)) {
            BedrockProvider inFolder = bedrock(s);
            inFolder.setFolder(team.getFullName());
            AiProviderException e = assertThrows(
                    AiProviderException.class,
                    () -> inFolder.chat(ChatRequest.builder("x").item(team).build()));
            assertThat(e.getMessage(), containsString("only an administrator can define them"));
            assertEquals(0, s.requests.size());
        }
    }
}
