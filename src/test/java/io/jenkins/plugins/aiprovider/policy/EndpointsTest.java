package io.jenkins.plugins.aiprovider.policy;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EndpointsTest {

    @Test
    void loopbackAndPrivateRangesAreLocal() {
        assertTrue(Endpoints.isPrivate("http://localhost:11434"));
        assertTrue(Endpoints.isPrivate("http://127.0.0.1:11434"));
        assertTrue(Endpoints.isPrivate("http://[::1]:11434"));
        assertTrue(Endpoints.isPrivate("http://10.0.0.5:8000"));
        assertTrue(Endpoints.isPrivate("http://172.16.1.1"));
        assertTrue(Endpoints.isPrivate("http://192.168.4.98:11434"));
        assertTrue(Endpoints.isPrivate("http://[fd12:3456::1]"));
        assertTrue(Endpoints.isPrivate("http://ollama.internal:11434"));
    }

    @Test
    void linkLocalUnspecifiedAndDotlessHostsAreNotLocal() {
        assertFalse(Endpoints.isPrivate("http://169.254.169.254/latest/meta-data/"));
        assertFalse(Endpoints.isPrivate("http://169.254.1.1"));
        assertFalse(Endpoints.isPrivate("http://[fe80::1]"));
        assertFalse(Endpoints.isPrivate("http://[fd00:ec2::254]"));
        assertFalse(Endpoints.isPrivate("http://0.0.0.0:11434"));
        assertFalse(Endpoints.isPrivate("http://[::]:11434"));
        assertFalse(Endpoints.isPrivate("http://ollama:11434"));
        assertFalse(Endpoints.isPrivate("https://api.anthropic.com"));
    }

    @Test
    void resolvingChecksEveryAddress() {
        assertTrue(Endpoints.resolvesPrivate(URI.create("http://127.0.0.1:1")));
        assertFalse(Endpoints.resolvesPrivate(URI.create("http://169.254.169.254")));
        assertFalse(Endpoints.resolvesPrivate(URI.create("http://0.0.0.0:1")));
    }

    @Test
    void metadataAddressesAreNeverConnectedTo() {
        for (String url : new String[] {
            "http://169.254.169.254/latest/meta-data/",
            "http://[fe80::1]:80/",
            "http://[fd00:ec2::254]/",
            "http://0.0.0.0:1/"
        }) {
            AiPolicyException e = assertThrows(
                    AiPolicyException.class, () -> AiHttp.get(URI.create(url), Map.of(), Duration.ofSeconds(1)));
            assertThat(e.getMessage(), containsString("link-local or unspecified address"));
        }
        assertDoesNotThrow(() -> Endpoints.checkNotRefused(URI.create("http://127.0.0.1:1/")));
    }
}
