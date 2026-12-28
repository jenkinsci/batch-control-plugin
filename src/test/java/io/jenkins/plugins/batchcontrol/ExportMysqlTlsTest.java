package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.ADMIN;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.mysql;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.probe;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.props;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.testConnection;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TLS and authentication methods of the MySQL / MariaDB kind against a MariaDB that offers TLS with
 * a certificate of its own, which the controller's Java trust store does not hold
 * (docs/DESIGN-RECORD-EXPORT.md section 11a "Connection": {@code sslMode} {@code verify-full},
 * {@code verify-ca}, {@code trust} (our {@code require}) or {@code disable};
 * {@code deferCertificateValidation=false} "a certificate the trust store rejects is refused at the
 * handshake"; "Passwords": {@code restrictedAuth} {@code mysql_native_password,client_ed25519,parsec}
 * in every mode). Matrix rows T-14-121 and T-14-123 (note 416).
 *
 * <p>MariaDB 11.4 makes a self-signed certificate when it starts with none configured. MariaDB
 * Connector/J, left to its defaults, accepts such a certificate after the login by a fingerprint
 * derived from the password ("zero-configuration TLS"); the premise of T-14-121 shows that it does
 * so here, and that it refuses the certificate at the handshake once that is turned off, so a
 * refused VERIFY target measures the plugin's {@code deferCertificateValidation=false}.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 8 and 11a and the frozen D-89 contract
 * (section 12); no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlTlsTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static final AtomicInteger USERS = new AtomicInteger();
    private static ExportMysqlFixtures.Mdb mdb;

    private JenkinsRule j;

    @BeforeAll
    public static void startMariadb() throws Exception {
        CLASS_TUNABLES.fast();
        mdb = ExportMysqlFixtures.Mdb.start(ExportMysqlTlsTest.class);
    }

    @AfterAll
    public static void stopMariadb() throws Exception {
        CLASS_TUNABLES.restore();
        if (mdb != null) {
            mdb.close();
        }
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        ExportFixtures.secure(j);
        ExportDatabaseFixtures.databaseCredential("my", ADMIN, mdb.adminPassword());
    }

    /** A new user with every right on {@code databases}, and a credential {@code id} for it; returns the user. */
    private static String userOn(String label, String id, String password, String... databases) throws Exception {
        String user = label + "_" + USERS.incrementAndGet();
        mdb.createUser(user, password);
        for (String db : databases) {
            mdb.exec("mysql", "GRANT ALL PRIVILEGES ON `" + db + "`.* TO '" + user + "'@'%'");
        }
        ExportDatabaseFixtures.databaseCredential(id, user, password);
        return user;
    }

    private static String cipher(Connection c) throws SQLException {
        try (var s = c.createStatement(); var rs = s.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")) {
            return rs.next() ? rs.getString(2) : null;
        }
    }

    private static long count(String db, String sql, Object... args) {
        try {
            return mdb.count(db, sql, args);
        } catch (SQLException e) {
            return -1;
        }
    }

    // ================================================================== modes

    /**
     * T-14-121 (design 11a "Connection"; design 8 TLS modes): premises: the server offers TLS
     * ({@code have_ssl} YES); a plain driver connection with {@code sslMode=verify-full} and the
     * driver's defaults succeeds over TLS (zero-configuration TLS), while the same with
     * {@code deferCertificateValidation=false} is refused, so the certificate is not in the trust
     * store. A user created with {@code REQUIRE SSL} has every right on two databases. Targets:
     * VERIFY_FULL and VERIFY_CA as the administrator, REQUIRE and DISABLE as the TLS-only user,
     * and DISABLE as the administrator, each on a database of its own; a run is made. The VERIFY_FULL
     * and VERIFY_CA targets are NOT_DELIVERED and their databases stay empty; Test connection with
     * either mode answers {@code error}. The REQUIRE target delivers the run (so it encrypted: the
     * server refuses that user without TLS). Guards: the TLS-only user's DISABLE target is
     * NOT_DELIVERED with its database empty; the administrator's DISABLE target delivers the run;
     * Test connection with REQUIRE and the TLS-only user is no {@code error}.
     */
    @Test
    public void t_14_121_verifyModesRefuseAnUntrustedCertificateAtTheHandshake() throws Exception {
        assertEquals("YES", mdb.query("mysql", "SELECT @@have_ssl AS s").get(0).get("s"), "premise: the server offers TLS");
        try (Connection c = mdb.connectAs("mysql", ADMIN, mdb.adminPassword(), props("sslMode", "verify-full"))) {
            String cipher = cipher(c);
            assertTrue(cipher != null && !cipher.isEmpty(), "premise: with the driver's defaults verify-full connects over TLS: " + cipher);
        }
        assertThrows(SQLException.class, () -> {
            try (Connection c = mdb.connectAs("mysql", ADMIN, mdb.adminPassword(), props("sslMode", "verify-full",
                    "deferCertificateValidation", "false"))) {
                c.isValid(5);
            }
        }, "premise: checked at the handshake, the server's certificate is refused (it is not in the trust store)");

        String full = mdb.newDatabase("vfull");
        String ca = mdb.newDatabase("vca");
        String require = mdb.newDatabase("require");
        String requirePlain = mdb.newDatabase("reqplain");
        String plain = mdb.newDatabase("plain");
        String tlsUser = userOn("tlsonly", "tls-only", ExportMysqlFixtures.password("t"), require, requirePlain);
        mdb.exec("mysql", "ALTER USER '" + tlsUser + "'@'%' REQUIRE SSL");

        install(mysql("vfull", "127.0.0.1", mdb.port(), full, "my", TlsMode.VERIFY_FULL),
                mysql("vca", "127.0.0.1", mdb.port(), ca, "my", TlsMode.VERIFY_CA),
                mysql("require", "127.0.0.1", mdb.port(), require, "tls-only", TlsMode.REQUIRE),
                mysql("require-plain", "127.0.0.1", mdb.port(), requirePlain, "tls-only", TlsMode.DISABLE),
                mysql("plain", "127.0.0.1", mdb.port(), plain, "my", TlsMode.DISABLE));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-tls");
        eventually("guard: the administrator's DISABLE target delivers", () -> count(plain, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
        eventually("the REQUIRE target delivers over TLS", () -> count(require, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
        awaitCaughtUp("require");
        assertEquals(ExportStatus.Kind.DELIVERING, status("require").getKind(), describe(status("require")));
        for (String name : new String[] {"vfull", "vca", "require-plain"}) {
            awaitKind(name, ExportStatus.Kind.NOT_DELIVERED);
        }
        assertTrue(mdb.tables(full).isEmpty(), "VERIFY_FULL never writes to a server whose certificate is not trusted");
        assertTrue(mdb.tables(ca).isEmpty(), "VERIFY_CA never writes to a server whose certificate is not trusted");
        assertTrue(mdb.tables(requirePlain).isEmpty(), "guard: the TLS-only user cannot write without TLS");

        for (String mode : new String[] {"VERIFY_FULL", "VERIFY_CA"}) {
            WebResponse r = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), full, mode, "my"));
            assertEquals("error", validationKind(r), mode + ": Test connection refuses the untrusted certificate: " + visible(r.getContentAsString()));
        }
        WebResponse tls = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), require, "REQUIRE", "tls-only"));
        assertNotEquals("error", validationKind(tls), "guard: REQUIRE connects: " + visible(tls.getContentAsString()));
    }

    // ================================================================== authentication methods

    /**
     * T-14-123 (design 11a "Passwords": {@code restrictedAuth} is
     * {@code mysql_native_password,client_ed25519,parsec} in every mode): premise: a new user's
     * authentication method is {@code mysql_native_password}; a plain driver connection as that user
     * with {@code restrictedAuth=client_ed25519} is refused, so the driver enforces the list. Targets
     * as that user with DISABLE and with REQUIRE to the loopback address deliver a run (the method is
     * on the list in both modes). Negative: a target whose credential holds a wrong password for that
     * user is NOT_DELIVERED and its database stays empty.
     */
    @Test
    public void t_14_123_mysqlNativePasswordIsAllowedInEveryMode() throws Exception {
        String disable = mdb.newDatabase("nativeplain");
        String require = mdb.newDatabase("nativetls");
        String wrong = mdb.newDatabase("nativewrong");
        String pw = ExportMysqlFixtures.password("n");
        String user = userOn("native", "native", pw, disable, require, wrong);
        assertEquals("mysql_native_password", mdb.authPlugin(user), "premise: the user logs in with mysql_native_password");
        assertThrows(SQLException.class, () -> {
            try (Connection c = mdb.connectAs(disable, user, pw, props("sslMode", "disable", "restrictedAuth", "client_ed25519"))) {
                c.isValid(5);
            }
        }, "premise: the driver refuses a method that is not on its list");
        ExportDatabaseFixtures.databaseCredential("native-wrong", user, ExportMysqlFixtures.password("wrong"));

        install(mysql("native-plain", "127.0.0.1", mdb.port(), disable, "native", TlsMode.DISABLE),
                mysql("native-tls", "127.0.0.1", mdb.port(), require, "native", TlsMode.REQUIRE),
                mysql("native-wrong", "127.0.0.1", mdb.port(), wrong, "native-wrong", TlsMode.DISABLE));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-native");
        for (Map.Entry<String, String> e : Map.of("native-plain", disable, "native-tls", require).entrySet()) {
            eventually(e.getKey() + " delivers", () -> count(e.getValue(), "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
            awaitCaughtUp(e.getKey());
            assertEquals(ExportStatus.Kind.DELIVERING, status(e.getKey()).getKind(), describe(status(e.getKey())));
        }
        awaitKind("native-wrong", ExportStatus.Kind.NOT_DELIVERED);
        assertTrue(mdb.tables(wrong).isEmpty(), "a wrong password writes nothing");
    }
}
