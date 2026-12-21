package io.jenkins.plugins.batchcontrol.ops.export;

import java.util.Locale;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: how a database record export target encrypts its connection (docs/DESIGN-RECORD-EXPORT.md
 * section 8). The two {@code verify} modes check the server certificate against the Java trust
 * store of the controller; {@link #REQUIRE} encrypts without checking it; {@link #DISABLE}, a
 * connection without TLS, is accepted only to a loopback address.
 */
@Restricted(NoExternalUse.class)
public enum TlsMode {
    VERIFY_FULL("verify-full", "org.postgresql.ssl.DefaultJavaSSLFactory"),
    VERIFY_CA("verify-ca", "org.postgresql.ssl.DefaultJavaSSLFactory"),
    REQUIRE("require", "org.postgresql.ssl.NonValidatingFactory"),
    DISABLE("disable", null);

    private final String sslMode;
    private final String sslFactory;

    TlsMode(String sslMode, String sslFactory) {
        this.sslMode = sslMode;
        this.sslFactory = sslFactory;
    }

    /** The driver's {@code sslmode} value. */
    public String sslMode() {
        return sslMode;
    }

    /** The driver's {@code sslfactory} class name (a fixed name, never linked), or {@code null}. */
    public String sslFactory() {
        return sslFactory;
    }

    /** The name the screens show, for example {@code verify-full}. */
    public String getDisplayName() {
        return sslMode.toLowerCase(Locale.ROOT);
    }
}
