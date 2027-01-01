package io.jenkins.plugins.aiprovider.policy;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * One entry of the allowed endpoints in the data sharing settings, and whether a URL matches it.
 *
 * <ul>
 * <li>{@code https://api.anthropic.com}: that scheme and host, on the port given or else the scheme's default
 *     (443 for https, 80 for http).</li>
 * <li>{@code ollama:11434}: that host and port, over http or https.</li>
 * <li>{@code ollama}: that host on any port, over http or https.</li>
 * <li>{@code *.example.com}: any host under {@code example.com}, at any depth, but not {@code example.com} itself.
 *     A wildcard is allowed only as the whole first label, and works with a scheme and port as above.</li>
 * </ul>
 *
 * <p>Host names are compared without case and without a trailing dot. Paths are not allowed: a host is trusted or
 * not. IPv6 addresses are written in brackets, {@code [fd00::1]:11434}.</p>
 *
 * @param scheme {@code http} or {@code https}, or {@code null} for either
 * @param host the host in lower case, starting with {@code *.} for a wildcard
 * @param port the port, or -1 for the scheme's default port if a scheme is given, or any port if not
 */
@Restricted(NoExternalUse.class)
public record AiEndpointRule(
        @CheckForNull String scheme, @NonNull String host, int port) {

    private static final Pattern NAME = Pattern.compile(
            "(?:\\*\\.)?[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?)*");

    private static final Pattern IPV6 = Pattern.compile("\\[[0-9a-f:.]+]");

    /**
     * @throws IllegalArgumentException with a message for the administrator if the entry is not a host or URL
     */
    @NonNull
    public static AiEndpointRule parse(@NonNull String entry) {
        String s = entry.strip().toLowerCase(Locale.ROOT);
        String scheme = null;
        int sep = s.indexOf("://");
        if (sep >= 0) {
            scheme = s.substring(0, sep);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new IllegalArgumentException("use http:// or https://");
            }
            s = s.substring(sep + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            if (!s.substring(slash).matches("/*")) {
                throw new IllegalArgumentException("leave out the path; a host is allowed or not");
            }
            s = s.substring(0, slash);
        }
        if (s.contains("@")) {
            throw new IllegalArgumentException("leave out the user name");
        }
        int port = -1;
        int colon = s.lastIndexOf(':');
        if (colon >= 0 && colon > s.lastIndexOf(']')) {
            try {
                port = Integer.parseInt(s.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("the port is not a number");
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("the port is not between 1 and 65535");
            }
            s = s.substring(0, colon);
        }
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty()) {
            throw new IllegalArgumentException("there is no host");
        }
        if (!NAME.matcher(s).matches() && !IPV6.matcher(s).matches()) {
            throw new IllegalArgumentException(
                    s.contains("*") ? "a wildcard can only be a whole first label, as in *.example.com" : "not a host");
        }
        return new AiEndpointRule(scheme, s, port);
    }

    public static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    public boolean matches(@NonNull URI uri) {
        String uriScheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(uriScheme) && !"https".equals(uriScheme)) {
            return false;
        }
        if (scheme != null && !scheme.equals(uriScheme)) {
            return false;
        }
        int uriPort = uri.getPort() != -1 ? uri.getPort() : defaultPort(uriScheme);
        if (port != -1 ? port != uriPort : scheme != null && defaultPort(scheme) != uriPort) {
            return false;
        }
        String h = uri.getHost();
        if (h == null) {
            return false;
        }
        h = h.toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (host.startsWith("*.")) {
            String suffix = host.substring(1);
            return h.endsWith(suffix) && h.length() > suffix.length();
        }
        return host.equals(h);
    }
}
