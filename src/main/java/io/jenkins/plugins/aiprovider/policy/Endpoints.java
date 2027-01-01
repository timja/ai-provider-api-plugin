package io.jenkins.plugins.aiprovider.policy;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import io.jenkins.plugins.aiprovider.Messages;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/** Helpers for provider base URLs, for providers of other plugins too. */
public final class Endpoints {

    private Endpoints() {}

    /** The URL without the slashes it ends with. */
    @NonNull
    public static String stripTrailingSlashes(@NonNull String url) {
        String s = url.strip();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /**
     * Whether a URL points at this machine or a private network, judged from the host name or literal address only
     * (no DNS lookup, so this is cheap enough for form rendering): {@code localhost}, names under {@code .localhost},
     * {@code .local} or {@code .internal}, loopback addresses, and the private IPv4 and IPv6 unique local ranges.
     * Link-local addresses, such as the cloud metadata address 169.254.169.254, the unspecified addresses
     * {@code 0.0.0.0} and {@code ::}, and host names without dots, which DNS may resolve to anywhere, do not count.
     */
    public static boolean isPrivate(@CheckForNull String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String host;
        try {
            host = URI.create(url.strip()).getHost();
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        if (host.equals("localhost")
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.equals("host.docker.internal")) {
            return true;
        }
        if (host.matches("[0-9.]+") || host.startsWith("[")) {
            try {
                InetAddress a = InetAddress.getByName(host.replace("[", "").replace("]", ""));
                return isPrivate(a);
            } catch (UnknownHostException e) {
                return false;
            }
        }
        return false;
    }

    /** Loopback, and private IPv4 and IPv6 ranges, the IPv6 unique local range fc00::/7 included. */
    static boolean isPrivate(InetAddress a) {
        if (isRefused(a)) {
            return false;
        }
        if (a.isLoopbackAddress() || a.isSiteLocalAddress()) {
            return true;
        }
        return a instanceof Inet6Address && (a.getAddress()[0] & 0xfe) == 0xfc;
    }

    /** The AWS instance metadata service over IPv6, which is in the unique local range. */
    private static final String AWS_METADATA_V6 = "fd00:ec2:0:0:0:0:0:254";

    /**
     * Addresses no provider is on: link-local ones (169.254.0.0/16 and fe80::/10), where cloud metadata services
     * answer, the AWS metadata address fd00:ec2::254, and the unspecified addresses {@code 0.0.0.0} and {@code ::}.
     */
    static boolean isRefused(InetAddress a) {
        return a.isLinkLocalAddress()
                || a.isAnyLocalAddress()
                || a instanceof Inet6Address
                        && AWS_METADATA_V6.equals(a.getHostAddress().replaceAll("%.*", ""));
    }

    /**
     * Refuses a URL whose host is, or resolves to, an address {@linkplain #isRefused(InetAddress) no provider is on},
     * so that a provider URL cannot reach a cloud metadata service. A host that cannot be resolved is left to fail
     * when connecting.
     */
    @Restricted(NoExternalUse.class)
    public static void checkNotRefused(URI uri) throws AiPolicyException {
        String host = uri.getHost();
        if (host == null) {
            return;
        }
        try {
            for (InetAddress a : InetAddress.getAllByName(host.replace("[", "").replace("]", ""))) {
                if (isRefused(a)) {
                    throw new AiPolicyException(
                            Messages.Endpoints_Refused(AiDataPolicy.origin(uri)), Messages.Endpoints_RefusedShort());
                }
            }
        } catch (UnknownHostException e) {
            // Fails when connecting, with the usual message.
        }
    }

    /**
     * Whether every address the URL's host resolves to is on this machine or a private network, as
     * {@link #isPrivate(InetAddress)} decides. Unlike
     * {@link #isPrivate(String)} this looks the name up, so a name that looks private, such as a host without dots
     * or under {@code .internal}, but resolves to a public address does not count.
     *
     * @return false also if the host cannot be resolved
     */
    static boolean resolvesPrivate(URI uri) {
        String host = uri.getHost();
        if (host == null) {
            return false;
        }
        try {
            InetAddress[] all = InetAddress.getAllByName(host.replace("[", "").replace("]", ""));
            if (all.length == 0) {
                return false;
            }
            for (InetAddress a : all) {
                if (!isPrivate(a)) {
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
