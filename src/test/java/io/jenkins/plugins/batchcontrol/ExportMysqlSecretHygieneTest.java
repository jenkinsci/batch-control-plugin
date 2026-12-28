package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import net.sf.json.JSONObject;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.CONFIG_PAGE;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.configChanges;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.copies;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.crafted;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.recordText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withExportTargets;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.mysql;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.probe;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.testConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 14, eighth D-89 criterion, second half, for the MySQL / MariaDB kind: "passwords ...
 * never appear in logs, records or screens" (docs/DESIGN-RECORD-EXPORT.md sections 8 and 12;
 * contract section 7 "Never log a password"). Matrix row T-14-105 (note 416), the twin of T-14-50 and
 * T-14-51.
 *
 * <p>Every path that handles the password runs while the plugin's loggers and the driver's
 * ({@code org.mariadb}) are recorded at every level: a target that delivers, a target whose
 * credential holds a wrong password, a target whose database does not exist, Test connection with
 * the right and the wrong password, a resend, and the administrator's page saves that add and
 * remove a target. The needles are the two passwords. The users are created before the recording
 * starts, since the fixture's own {@code CREATE USER ... IDENTIFIED BY} would otherwise put a needle
 * into the driver's log.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 8 and 12 and the
 * frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlSecretHygieneTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportMysqlFixtures.Mdb mdb;

    private JenkinsRule j;
    private String password;
    private String wrongPassword;
    private String db;

    @BeforeAll
    public static void startMariadb() throws Exception {
        CLASS_TUNABLES.fast();
        mdb = ExportMysqlFixtures.Mdb.start(ExportMysqlSecretHygieneTest.class);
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
        String token = UUID.randomUUID().toString().replace("-", "");
        password = "MYPASSMARK" + token;
        wrongPassword = "MYWRONGMARK" + token;
        db = mdb.newDatabase("hygiene");
        String user = "hy_" + db.substring(3);
        mdb.createUser(user, password);
        mdb.exec("mysql", "GRANT ALL PRIVILEGES ON `" + db + "`.* TO '" + user + "'@'%'");
        ExportDatabaseFixtures.databaseCredential("export-my-cred", user, password);
        ExportDatabaseFixtures.databaseCredential("export-my-wrong", user, wrongPassword);
    }

    /**
     * T-14-105: after every path, no log record of {@code io.jenkins.plugins.batchcontrol} or
     * {@code org.mariadb}, at any level, holds either password (message, parameters and the thrown
     * chain included); no file under JENKINS_HOME does; no CONFIG_CHANGE record does; the
     * administrator's Batch Control page (which shows the two failing targets), Manage Jenkins and
     * the Manage holder's Batch Control page do not; no {@code bc_event} payload does. Premises: the
     * delivering target delivered a run with the password (so the needle is the one in use), the two
     * failing targets are NOT_DELIVERED, the saved configuration names the credential id
     * {@code export-my-cred}, and the page names the failing targets.
     */
    @Test
    public void t_14_105_noLogFileRecordOrScreenCarriesTheDatabasePassword() throws Exception {
        List<LogRecord> records;
        try (LogRecorder log = new LogRecorder().record("io.jenkins.plugins.batchcontrol", Level.ALL).record("org.mariadb", Level.ALL)
                .capture(100000).quiet()) {
            everyPath();
            records = new ArrayList<>(log.getRecords());
        }
        for (LogRecord r : records) {
            assertNoSecret(ChannelFixtures.flatten(r), "log record " + r.getLoggerName() + " " + r.getLevel());
        }
        assertEquals(List.of(), ChannelFixtures.filesContaining(j.jenkins.getRootDir(), password, wrongPassword),
                "no JENKINS_HOME file may hold a password in clear");
        assertFalse(ChannelFixtures.filesContaining(j.jenkins.getRootDir(), "export-my-cred").isEmpty(),
                "premise: the saved target list names its credential id");
        for (ChangeRecord r : configChanges()) {
            assertNoSecret(recordText(r), "CONFIG_CHANGE " + r.getId());
        }
        WebResponse page = ExportFixtures.get(j, "admin", CONFIG_PAGE);
        assertTrue(page.getContentAsString().contains("wrong-my") && page.getContentAsString().contains("missing-my"),
                "premise: the page shows the failing targets");
        assertNoSecret(page.getContentAsString(), "the administrator's Batch Control page");
        assertNoSecret(ExportFixtures.get(j, "admin", "manage/").getContentAsString(), "Manage Jenkins");
        assertNoSecret(ExportFixtures.get(j, "manager", CONFIG_PAGE).getContentAsString(), "the Manage holder's Batch Control page");
        for (String needle : new String[] {password, wrongPassword}) {
            assertEquals(0, mdb.count(db, "SELECT count(*) FROM bc_event WHERE payload LIKE ?", "%" + needle + "%"),
                    "no exported event holds a password");
        }
    }

    /** Runs every path that handles the password and waits until each target has reached its state. */
    private void everyPath() throws Exception {
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        install(mysql("ok-my", "127.0.0.1", mdb.port(), db, "export-my-cred"),
                mysql("wrong-my", "127.0.0.1", mdb.port(), db, "export-my-wrong"),
                mysql("missing-my", "127.0.0.1", mdb.port(), "bc_no_such_database", "export-my-cred"));
        String runId = build(j, "hy-my-run");
        eventually("premise: the run reaches the database with the password", () -> count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
        awaitCaughtUp("ok-my");
        awaitKind("wrong-my", ExportStatus.Kind.NOT_DELIVERED);
        awaitKind("missing-my", ExportStatus.Kind.NOT_DELIVERED);

        for (String credential : new String[] {"export-my-cred", "export-my-wrong"}) {
            WebResponse r = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), db, "DISABLE", credential));
            assertEquals(200, r.getStatusCode(), "premise: Test connection answers");
            assertNoSecret(r.getContentAsString(), "the Test connection answer (" + credential + ")");
        }
        WebResponse resend = ChannelFixtures.postQuery(j, "admin", CONFIG_PAGE + "exportResend",
                "target=ok-my&month=" + StoreDataFixtures.monthName(thisMonth()));
        assertTrue(resend.getStatusCode() < 400, "premise: the resend is accepted");
        awaitCaughtUp("ok-my");

        List<JSONObject> items = ExportFixtures.adminFormTargets(j);
        ChannelFixtures.assertSaved(crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(items);
            JSONObject extra = JSONObject.fromObject(items.get(0).toString());
            extra.put("name", "page-added");
            extra.put("enabled", false);
            copy.add(extra);
            return withExportTargets(f, copy);
        }).answer, "premise: the administrator adds a target on the page");
        ChannelFixtures.assertSaved(crafted(j, "admin", f -> withExportTargets(f, copies(items))).answer,
                "premise: the administrator removes it");
    }

    private void assertNoSecret(String text, String where) {
        for (String needle : new String[] {password, wrongPassword}) {
            assertFalse(text.contains(needle), where + " must never hold a password");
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
