package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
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
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.testConnection;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A MySQL / MariaDB target that asks for TLS never falls back to a plain connection
 * (docs/DESIGN-RECORD-EXPORT.md sections 8 and 11a: {@code sslMode} {@code trust} for our
 * {@code require}, {@code verify-ca}, {@code verify-full}; contract section 7: the last failure is a
 * fixed text). Matrix row T-14-122 (note 416), the MySQL twin of T-14-17.
 *
 * <p>The embedded MariaDB of this class starts with {@code --skip-ssl}, so it offers no TLS.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 7, 8 and 11a and the frozen D-89 contract;
 * no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlNoTlsTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportMysqlFixtures.Mdb mdb;

    private JenkinsRule j;

    @BeforeAll
    public static void startMariadb() throws Exception {
        CLASS_TUNABLES.fast();
        mdb = ExportMysqlFixtures.Mdb.start(ExportMysqlNoTlsTest.class, "--skip-ssl");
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

    /**
     * T-14-122 (design 8 "require encrypts", 11a "Connection"; contract section 7 fixed failure
     * texts): premise: the server offers no TLS ({@code have_ssl} is not YES). Targets with REQUIRE,
     * VERIFY_CA and VERIFY_FULL, each on a database of its own, and a DISABLE twin; a run is made.
     * The three TLS targets are NOT_DELIVERED, each with a last failure that is a fixed text: not
     * empty, without the driver's connection tag {@code (conn=}, without {@code Exception}, without
     * {@code jdbc:} and without the password; their databases stay empty. Test connection with each
     * of the three modes answers {@code error} without the password. Guard: the DISABLE twin
     * delivers the run (the server is up and the credential works).
     */
    @Test
    public void t_14_122_aTargetThatAsksForTlsNeverConnectsWithoutIt() throws Exception {
        String haveSsl = mdb.query("mysql", "SELECT @@have_ssl AS s").get(0).get("s");
        assertNotEquals("YES", haveSsl, "premise: the server offers no TLS (have_ssl " + haveSsl + ")");
        Map<TlsMode, String> dbs = new LinkedHashMap<>();
        for (TlsMode mode : new TlsMode[] {TlsMode.REQUIRE, TlsMode.VERIFY_CA, TlsMode.VERIFY_FULL}) {
            dbs.put(mode, mdb.newDatabase("notls" + mode.name().toLowerCase(java.util.Locale.ROOT).replace("_", "")));
        }
        String plain = mdb.newDatabase("notlsplain");
        install(mysql("asks-require", "127.0.0.1", mdb.port(), dbs.get(TlsMode.REQUIRE), "my", TlsMode.REQUIRE),
                mysql("asks-verify-ca", "127.0.0.1", mdb.port(), dbs.get(TlsMode.VERIFY_CA), "my", TlsMode.VERIFY_CA),
                mysql("asks-verify-full", "127.0.0.1", mdb.port(), dbs.get(TlsMode.VERIFY_FULL), "my", TlsMode.VERIFY_FULL),
                mysql("plain", "127.0.0.1", mdb.port(), plain, "my", TlsMode.DISABLE));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-notls");
        eventually("guard: the DISABLE twin delivers", () -> count(plain, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
        awaitCaughtUp("plain");

        for (String name : new String[] {"asks-require", "asks-verify-ca", "asks-verify-full"}) {
            awaitKind(name, ExportStatus.Kind.NOT_DELIVERED);
            String failure = status(name).getLastFailure();
            assertNotNull(failure, name + ": the status names the failure: " + describe(status(name)));
            assertFalse(failure.isBlank(), name + ": the failure is not empty");
            for (String raw : new String[] {"(conn=", "Exception", "jdbc:", mdb.adminPassword()}) {
                assertFalse(failure.contains(raw), name + ": the failure is a fixed text, not the driver's message: " + failure);
            }
        }
        for (Map.Entry<TlsMode, String> e : dbs.entrySet()) {
            assertTrue(mdb.tables(e.getValue()).isEmpty(), e.getKey() + " must never write without TLS");
            WebResponse r = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), e.getValue(), e.getKey().name(), "my"));
            assertEquals("error", validationKind(r), e.getKey() + ": Test connection is an error without TLS: " + visible(r.getContentAsString()));
            assertFalse(r.getContentAsString().contains(mdb.adminPassword()), "the answer never shows the password");
        }
    }

    private static long count(String db, String sql, Object... args) {
        try {
            return mdb.count(db, sql, args);
        } catch (SQLException e) {
            return -1;
        }
    }
}
