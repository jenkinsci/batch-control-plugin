package io.jenkins.plugins.batchcontrol.ops;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * The one rule for a loopback host, written as such: {@code localhost}, an IPv4 literal in
 * {@code 127.0.0.0/8}, or the IPv6 loopback literal ({@code ::1} in any form). No name is ever
 * looked up. D-89 accepts a database connection without TLS and a webhook over plain {@code http}
 * only to such a host (docs/DESIGN-RECORD-EXPORT.md section 8), and a record export webhook request
 * to one never goes through the Jenkins proxy (security-42 S-42-06), since that traffic must not
 * leave the controller. D-88 channels keep the proxy for every URL (SPEC 13 criterion 5).
 */
@Restricted(NoExternalUse.class)
public final class LoopbackHost {

    private LoopbackHost() {
    }

    /** Whether {@code host} is a loopback address written as such (brackets around an IPv6 literal are allowed). */
    public static boolean is(@CheckForNull String host) {
        if (host == null) {
            return false;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if (h.equals("localhost")) {
            return true;
        }
        if (h.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
            String[] parts = h.split("\\.");
            for (String p : parts) {
                if (Integer.parseInt(p) > 255) {
                    return false;
                }
            }
            return Integer.parseInt(parts[0]) == 127;
        }
        if (h.indexOf(':') >= 0 && h.matches("[0-9a-f:]+")) {
            // An IPv6 literal: parsed without any name lookup.
            try {
                return InetAddress.getByName(h).isLoopbackAddress();
            } catch (UnknownHostException e) {
                return false;
            }
        }
        return false;
    }

    /**
     * Whether {@code uri} names a loopback host (security-42 S-42-06). A request to one is sent
     * directly, never through the Jenkins proxy: through the proxy, plain {@code http} would leave
     * the controller in clear text, and the proxy's own loopback is not the controller's.
     */
    public static boolean isLoopbackUri(URI uri) {
        return is(uri.getHost());
    }
}
