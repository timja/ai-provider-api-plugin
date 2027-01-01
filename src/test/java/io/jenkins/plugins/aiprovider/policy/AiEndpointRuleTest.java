package io.jenkins.plugins.aiprovider.policy;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import org.junit.jupiter.api.Test;

class AiEndpointRuleTest {

    private static boolean allows(String rule, String url) {
        return AiEndpointRule.parse(rule).matches(URI.create(url));
    }

    @Test
    void aUrlMatchesItsSchemeHostAndDefaultPort() {
        assertTrue(allows("https://api.anthropic.com", "https://api.anthropic.com/v1/messages"));
        assertTrue(allows("https://api.anthropic.com/", "https://API.Anthropic.com:443"));
        assertTrue(allows("https://api.anthropic.com", "https://api.anthropic.com./v1"));
        assertFalse(allows("https://api.anthropic.com", "http://api.anthropic.com"));
        assertFalse(allows("https://api.anthropic.com", "https://api.anthropic.com:8443"));
        assertFalse(allows("https://api.anthropic.com", "https://api.anthropic.com.evil.example"));
        assertTrue(allows("http://ollama:11434", "http://ollama:11434/api/chat"));
        assertFalse(allows("http://ollama", "http://ollama:11434"));
    }

    @Test
    void aHostWithoutSchemeMatchesHttpAndHttpsOnItsPortOrAny() {
        assertTrue(allows("ollama:11434", "http://ollama:11434"));
        assertTrue(allows("ollama:11434", "https://ollama:11434"));
        assertFalse(allows("ollama:11434", "http://ollama:8080"));
        assertTrue(allows("ollama", "http://ollama:8080"));
        assertTrue(allows("ollama", "https://ollama"));
        assertFalse(allows("ollama", "ftp://ollama"));
        assertTrue(allows("127.0.0.1", "http://127.0.0.1:41234"));
        assertTrue(allows("[fd00::1]:11434", "http://[fd00::1]:11434"));
    }

    @Test
    void aWildcardMatchesSubdomainsAtAnyDepthButNotTheDomain() {
        assertTrue(allows("*.example.com", "https://models.example.com"));
        assertTrue(allows("*.example.com", "https://a.b.example.com:8443"));
        assertFalse(allows("*.example.com", "https://example.com"));
        assertFalse(allows("*.example.com", "https://badexample.com"));
        assertFalse(allows("*.example.com", "https://example.com.evil.test"));
        assertTrue(allows("https://*.openai.azure.com", "https://mine.openai.azure.com/openai"));
        assertFalse(allows("https://*.openai.azure.com", "http://mine.openai.azure.com"));
    }

    @Test
    void entriesThatAreNotAHostAreRejected() {
        assertThat(
                assertThrows(IllegalArgumentException.class, () -> AiEndpointRule.parse("https://host/v1"))
                        .getMessage(),
                containsString("path"));
        assertThat(
                assertThrows(IllegalArgumentException.class, () -> AiEndpointRule.parse("api.*.example.com"))
                        .getMessage(),
                containsString("wildcard"));
        assertThrows(IllegalArgumentException.class, () -> AiEndpointRule.parse("ftp://host"));
        assertThrows(IllegalArgumentException.class, () -> AiEndpointRule.parse("host:99999"));
        assertThrows(IllegalArgumentException.class, () -> AiEndpointRule.parse("user@host"));
        assertThrows(IllegalArgumentException.class, () -> AiEndpointRule.parse("*"));
        assertEquals(
                new AiEndpointRule("https", "*.example.com", 8443), AiEndpointRule.parse("HTTPS://*.Example.COM:8443"));
    }
}
