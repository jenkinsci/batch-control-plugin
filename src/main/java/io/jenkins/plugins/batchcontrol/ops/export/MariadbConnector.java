package io.jenkins.plugins.batchcontrol.ops.export;

import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89b (docs/DESIGN-RECORD-EXPORT.md section 11a "Driver" and "Connection"): the only class that
 * reaches MariaDB Connector/J, which the optional MariaDB API plugin carries and which serves MySQL
 * and MariaDB servers alike. No class of this plugin links an {@code org.mariadb} type: the driver is
 * loaded by name, as a {@link Driver}, through this plugin's class loader (which sees the MariaDB API
 * plugin as a dependency), only when a MySQL / MariaDB target connects. It is never registered with
 * or taken from {@code DriverManager}: {@code org.mariadb.jdbc.Driver}, whose class initialisation
 * registers itself, is never touched.
 *
 * <p>The driver must be 4.0.0 or later, the first version that checks a certificate against the Java
 * trust store only ({@code deferCertificateValidation=false}). 3.5.10, the version the plugin BOM
 * manages, has no {@code NonRegisteringDriver} (3.5.11 added it); a driver below the floor gets no
 * connection at all. The version the driver reports is not trusted alone (a jar without its
 * {@code mariadb.properties} reports 5): the driver must also read the fixed properties as set.
 *
 * <p>The URL carries host, port and database only, all validated, and no parameter (the driver lets
 * a URL parameter override a property). The properties are the fixed keys of section 11a, set here;
 * none comes from the user, and the password is never logged or returned.
 */
@Restricted(NoExternalUse.class)
final class MariadbConnector {

    /** The plugin that carries the driver. */
    static final String PLUGIN = "mariadb-api";

    /** The driver class, loaded by name; 4.0.0 has it, 3.5.10 does not. */
    static final String DRIVER_CLASS = "org.mariadb.jdbc.NonRegisteringDriver";

    /** The lowest major version of the driver this plugin connects with. */
    static final int DRIVER_FLOOR = 4;

    static final String NO_DRIVER = "the MariaDB API plugin is not installed";
    static final String OLD_DRIVER = "the MariaDB API plugin 4.0.0 or later is required";

    /** The authentication methods allowed in every mode: none of them sends the password itself. */
    static final String AUTH_EVERY_MODE = "mysql_native_password,client_ed25519,parsec";

    /**
     * MySQL's default method. It sends the password in clear text inside TLS when the server asks for
     * its full authentication, so it is allowed only where that TLS reaches the checked server
     * ({@code verify-full}) or the controller itself (a loopback address).
     */
    static final String CACHING_SHA2 = "caching_sha2_password";

    /**
     * The methods a server may ask for that the allow-list refuses (always, or for
     * {@value #CACHING_SHA2} in some modes), by the name the driver's refusal quotes. A refusal is
     * named only with one of these; anything else is reported without a name (e2e-24 UX-15).
     */
    static final List<String> REFUSED_METHODS = List.of(CACHING_SHA2, "sha256_password", "mysql_clear_password", "dialog",
            "mysql_old_password", "auth_gssapi_client", "authentication_kerberos_client", "authentication_ldap_sasl_client",
            "authentication_windows_client", "authentication_oci_client", "authentication_fido_client",
            "authentication_webauthn_client", "authentication_openid_connect_client");

    /**
     * Where Connector/J 4 quotes the method it refused (SQL state 08004, error 1251): "doesn't permit
     * requested plugin ('dialog')" for one not on {@code restrictedAuth}, "plugin type was =
     * 'dialog'" for one it does not know.
     */
    private static final Pattern REFUSED_METHOD = Pattern.compile("(?:requested plugin \\(|plugin type was = )'([A-Za-z0-9_]{1,64})'");

    /** The database identifier (design section 11a): MySQL has no schemas, the database holds the tables. */
    static final Pattern DATABASE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    /**
     * A host name, an IPv4 address, or an IPv6 literal with or without brackets. Never {@code ?},
     * {@code &}, {@code ;}, {@code (}, {@code =}, {@code /}, {@code ,} or a space, so neither URL
     * parameters nor the driver's {@code address=(...)} and multi-host forms can be written.
     */
    static final Pattern HOST = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[[0-9A-Fa-f:.]{2,45}]|[0-9A-Fa-f.]{0,40}:[0-9A-Fa-f:.]{1,44}");

    /** Strict SQL mode (a value too long fails instead of being cut), UTC, and lock waits of 30 s. */
    static final String SESSION = "SET SESSION sql_mode = 'STRICT_ALL_TABLES,NO_ZERO_IN_DATE,NO_ZERO_DATE,"
            + "ERROR_FOR_DIVISION_BY_ZERO,NO_ENGINE_SUBSTITUTION', time_zone = '+00:00', innodb_lock_wait_timeout = 30,"
            + " lock_wait_timeout = 30";

    /** Which server answered, from {@code DatabaseMetaData.getDatabaseProductName()}. */
    enum Flavour {
        MYSQL("utf8mb4_0900_bin", "SET SESSION max_execution_time = 30000"),
        MARIADB("utf8mb4_nopad_bin", "SET SESSION max_statement_time = 30");

        private final String collation;
        private final String statementLimit;

        Flavour(String collation, String statementLimit) {
            this.collation = collation;
            this.statementLimit = statementLimit;
        }

        /** The binary NO PAD collation of key columns. */
        String collation() {
            return collation;
        }

        /** The statement that limits a statement to 30 s. */
        String statementLimit() {
            return statementLimit;
        }
    }

    private MariadbConnector() {
    }

    /** Whether the MariaDB API plugin is installed. */
    static boolean pluginInstalled() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        return jenkins != null && jenkins.getPlugin(PLUGIN) != null;
    }

    /** The driver's {@code sslMode} for a TLS mode: {@code trust} is the driver's name for {@code require}. */
    static String sslMode(TlsMode tls) {
        switch (tls) {
            case VERIFY_FULL:
                return "verify-full";
            case VERIFY_CA:
                return "verify-ca";
            case REQUIRE:
                return "trust";
            case DISABLE:
                return "disable";
            default:
                throw new IllegalArgumentException("Unknown TLS mode");
        }
    }

    /**
     * The allow-list of authentication methods (design section 11a "Passwords"):
     * {@value #AUTH_EVERY_MODE}, plus {@value #CACHING_SHA2} only for {@code verify-full} or a
     * loopback address. No spaces: the driver splits the list on commas without trimming.
     */
    static String restrictedAuth(TlsMode tls, String host) {
        return allowsCachingSha2(tls, host) ? AUTH_EVERY_MODE + "," + CACHING_SHA2 : AUTH_EVERY_MODE;
    }

    /** Whether {@value #CACHING_SHA2} is allowed with {@code tls} to {@code host}. */
    static boolean allowsCachingSha2(TlsMode tls, @CheckForNull String host) {
        return tls == TlsMode.VERIFY_FULL || ExportTarget.isLoopback(host);
    }

    /**
     * The method the server asked for, as the driver's refusal of it quotes it (in {@code e} or a
     * cause), if it is one of {@link #REFUSED_METHODS}; else {@code null}. Only that fixed name is
     * ever returned, never any other part of the driver's message.
     */
    @CheckForNull
    static String refusedMethod(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String message = t.getMessage();
            if (message == null) {
                continue;
            }
            Matcher m = REFUSED_METHOD.matcher(message);
            while (m.find()) {
                int i = REFUSED_METHODS.indexOf(m.group(1));
                if (i >= 0) {
                    return REFUSED_METHODS.get(i);
                }
            }
        }
        return null;
    }

    /** Whether {@code host} is a host this plugin writes into a URL. */
    static boolean validHost(@CheckForNull String host) {
        return host != null && HOST.matcher(host).matches();
    }

    /** Whether {@code database} is a database identifier of section 11a. */
    static boolean validDatabase(@CheckForNull String database) {
        return database != null && DATABASE.matcher(database).matches();
    }

    /** {@code jdbc:mariadb://<host or [ipv6]>:<port>/<database>}, from validated parts, with no parameter. */
    static String url(String host, int port, String database) {
        if (!validHost(host) || !validDatabase(database) || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Not a valid host, port or database");
        }
        String hostPart = host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host;
        return "jdbc:mariadb://" + hostPart + ":" + port + "/" + database;
    }

    /** The fixed driver properties of design section 11a, and the credential. A fresh object per connection. */
    static Properties properties(TlsMode tls, String host, String user, String password) {
        Properties p = fixedProperties(tls, host);
        p.setProperty("user", user);
        p.setProperty("password", password);
        return p;
    }

    /** The fixed driver properties of design section 11a, without the credential. A fresh object per call. */
    static Properties fixedProperties(TlsMode tls, String host) {
        Properties p = new Properties();
        p.setProperty("sslMode", sslMode(tls));
        // The two verify modes check the certificate against the Java trust store of the controller,
        // as every other https connection of Jenkins does; no trust store of the driver's own.
        p.setProperty("fallbackToSystemTrustStore", "true");
        // Never present a client certificate taken from -Djavax.net.ssl.keyStore.
        p.setProperty("fallbackToSystemKeyStore", "false");
        // A certificate the trust store rejects is refused at the handshake (4.0.0 and later), not
        // accepted later for a server that proves it knows the password hash.
        p.setProperty("deferCertificateValidation", "false");
        p.setProperty("permitRedirect", "false");
        p.setProperty("restrictedAuth", restrictedAuth(tls, host));
        p.setProperty("allowPublicKeyRetrieval", "false");
        // The server can never read a file of the controller.
        p.setProperty("allowLocalInfile", "false");
        p.setProperty("allowMultiQueries", "false");
        p.setProperty("useServerPrepStmts", "false");
        p.setProperty("transactionReplay", "false");
        p.setProperty("useAffectedRows", "true");
        p.setProperty("connectTimeout", "10000");
        // Longer than the server's 30 s statement limit, so the server stops a statement first.
        p.setProperty("socketTimeout", "60000");
        return p;
    }

    /**
     * The driver, loaded by name through this plugin's class loader. Below
     * {@value #DRIVER_FLOOR}.0.0 (no {@value #DRIVER_CLASS}, or an older major version) it is
     * refused with {@link #OLD_DRIVER}, before any connection is made.
     */
    static Driver driver() throws DatabaseWriter.SetupProblem {
        Driver driver;
        try {
            Class<? extends Driver> type = Class.forName(DRIVER_CLASS, true, MariadbConnector.class.getClassLoader())
                    .asSubclass(Driver.class);
            driver = type.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | ClassCastException | LinkageError e) {
            throw new DatabaseWriter.SetupProblem(OLD_DRIVER);
        }
        if (driver.getMajorVersion() < DRIVER_FLOOR) {
            throw new DatabaseWriter.SetupProblem(OLD_DRIVER);
        }
        return driver;
    }

    /**
     * Refuses {@code driver} with {@link #OLD_DRIVER} unless it knows every fixed property, reads
     * {@code deferCertificateValidation} as {@code false} and keeps the {@code restrictedAuth}
     * allow-list as set. A driver below 4.0.0 does not know {@code deferCertificateValidation} and
     * would ignore it, whatever major version it reports. {@code getPropertyInfo} only parses the URL
     * and the properties (no credential among them): it opens no socket.
     */
    static void checkFixedProperties(Driver driver, String url, TlsMode tls, String host) throws DatabaseWriter.SetupProblem {
        Properties fixed = fixedProperties(tls, host);
        Map<String, String> read = new HashMap<>();
        try {
            // A copy: the driver cannot change what its answer is compared with.
            for (DriverPropertyInfo info : driver.getPropertyInfo(url, fixedProperties(tls, host))) {
                read.put(info.name, info.value);
            }
        } catch (SQLException | RuntimeException | LinkageError e) {
            throw new DatabaseWriter.SetupProblem(OLD_DRIVER);
        }
        if (!read.keySet().containsAll(fixed.stringPropertyNames()) || !"false".equals(read.get("deferCertificateValidation"))
                || !fixed.getProperty("restrictedAuth").equals(read.get("restrictedAuth"))) {
            throw new DatabaseWriter.SetupProblem(OLD_DRIVER);
        }
    }

    /**
     * A connection to {@code database} as the Username with password credential
     * {@code credentialsId}, with the fixed properties, its session set up (strict SQL mode, UTC,
     * the flavour's 30 s statement limit) and {@code READ COMMITTED}.
     */
    static Connection connect(String host, int port, String database, TlsMode tls, @CheckForNull String credentialsId)
            throws SQLException, DatabaseWriter.SetupProblem {
        if (!pluginInstalled()) {
            throw new DatabaseWriter.SetupProblem(NO_DRIVER);
        }
        String url = url(host, port, database);
        // The driver is checked before the credential is read: below the floor nothing is attempted.
        Driver driver = driver();
        checkFixedProperties(driver, url, tls, host);
        StandardUsernamePasswordCredentials credentials = DatabaseWriter.credentials(credentialsId);
        Connection c = driver.connect(url, properties(tls, host, credentials.getUsername(),
                credentials.getPassword().getPlainText()));
        if (c == null) {
            throw new SQLException("The driver did not accept the connection", "08001");
        }
        try {
            Flavour flavour = flavour(c);
            try (Statement s = c.createStatement()) {
                s.execute(SESSION);
                s.execute(flavour.statementLimit());
            }
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        } catch (SQLException | RuntimeException e) {
            DatabaseWriter.closeQuietly(c);
            throw e;
        }
        return c;
    }

    /** {@link Flavour#MARIADB} when the driver names the server MariaDB, else {@link Flavour#MYSQL}. */
    static Flavour flavour(Connection c) throws SQLException {
        String product = c.getMetaData().getDatabaseProductName();
        return product != null && product.toLowerCase(Locale.ROOT).contains("mariadb") ? Flavour.MARIADB : Flavour.MYSQL;
    }
}
