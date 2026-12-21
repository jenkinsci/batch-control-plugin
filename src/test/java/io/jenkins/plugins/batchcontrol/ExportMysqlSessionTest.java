package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.midMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.pastRun;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.ADMIN;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.MARIADB_COLLATION;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.mysql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The writer's session on MySQL / MariaDB (docs/DESIGN-RECORD-EXPORT.md section 11a "the session:
 * strict SQL mode, time zone UTC, a 30 s statement limit"; "{@code DATETIME(6)} in UTC for
 * {@code timestamptz}"). Matrix rows T-14-119 and T-14-120 (note 416).
 *
 * <p>So that a time written in any zone but UTC shows, the server's global time zone is
 * {@code +09:00} (new sessions inherit it) and the JVM's default zone is {@code America/St_Johns}
 * (UTC-3:30, or -2:30 in summer: a driver that converts an instant to the JVM's local time is off
 * by hours) for the whole class; both are restored afterwards.
 *
 * <p>The statement limit is not covered here (note 416): a statement that runs for 30 s cannot be
 * made from the plugin's own writes without a server-side hook.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 11 and 11a and the frozen D-89 contract;
 * no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlSessionTest {

    static final String SERVER_ZONE = "+09:00";
    static final String JVM_ZONE = "America/St_Johns";

    /** How far a time written now may be from the test's own clock (far less than any zone offset used here). */
    static final Duration NOW_SLACK = Duration.ofMinutes(10);

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportMysqlFixtures.Mdb mdb;
    private static TimeZone previousZone;

    private JenkinsRule j;

    @BeforeAll
    public static void startMariadb() throws Exception {
        CLASS_TUNABLES.fast();
        previousZone = TimeZone.getDefault();
        mdb = ExportMysqlFixtures.Mdb.start(ExportMysqlSessionTest.class);
        mdb.exec("mysql", "SET GLOBAL time_zone = '" + SERVER_ZONE + "'");
        TimeZone.setDefault(TimeZone.getTimeZone(JVM_ZONE));
    }

    @AfterAll
    public static void stopMariadb() throws Exception {
        CLASS_TUNABLES.restore();
        if (previousZone != null) {
            TimeZone.setDefault(previousZone);
        }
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

    // ================================================================== time zone

    /**
     * T-14-119 (design 11a "{@code DATETIME(6)} in UTC", "the session: ... time zone UTC"): premise:
     * the server's global time zone is {@code +09:00} and a new session of the fixture has it; the
     * JVM's default zone is {@code America/St_Johns}. A run record dated noon UTC on the 15th of last
     * month (appended on the plugin clock fixed at that instant) exists before a target from
     * everything retained is added; then a run request is made and a run is built. Then
     * {@code bc_run.started_at} and {@code appended_at} of the past run and the {@code at} of its
     * {@code bc_event} row read {@code YYYY-MM-15 12:00:00}; the request's {@code created_at}, the
     * run's event's {@code written_at} and {@code bc_source.last_seen_at} lie within
     * ten minutes of the UTC time of the test's own clock.
     */
    @Test
    public void t_14_119_timesAreWrittenInUtc() throws Exception {
        assertEquals(SERVER_ZONE, mdb.query("mysql", "SELECT @@GLOBAL.time_zone AS z").get(0).get("z"), "premise: the server's zone");
        assertEquals(SERVER_ZONE, mdb.query("mysql", "SELECT @@SESSION.time_zone AS z").get(0).get("z"), "premise: a new session inherits it");
        assertEquals(ZoneId.of(JVM_ZONE), ZoneId.systemDefault(), "premise: the JVM's default zone");

        YearMonth last = thisMonth().minusMonths(1);
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String past = pastRun("my-utc-past", last);
        String db = mdb.newDatabase("utc");
        install(mysql("utc", "127.0.0.1", mdb.port(), db, "my"));
        FreeStyleProject job = controlledJob(j, "my-utc-job");
        String request = runRequest(job, "a request made now");
        String now = build(j, "my-utc-now");
        eventually("the run built now arrives", () -> count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", now) == 1);
        eventually("the past run arrives", () -> count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", past) == 1);
        eventually("the request arrives", () -> count(db, "SELECT count(*) FROM bc_run_request WHERE id = ?", request) == 1);
        awaitCaughtUp("utc");

        assertEquals(last.atDay(15).atTime(12, 0).toInstant(ZoneOffset.UTC), midMonth(last), "premise: the past run is dated noon UTC on the 15th");
        Map<String, String> pastRow = mdb.query(db, "SELECT started_at, appended_at, event_id FROM bc_run WHERE run_id = ?", past).get(0);
        assertTrue(pastRow.get("started_at").startsWith(last.atDay(15) + " 12:00:00"), "started_at is written in UTC: " + pastRow);
        assertTrue(pastRow.get("appended_at").startsWith(last.atDay(15) + " 12:00:00"), "appended_at is written in UTC: " + pastRow);
        String at = mdb.query(db, "SELECT at FROM bc_event WHERE event_id = ?", pastRow.get("event_id")).get(0).get("at");
        assertTrue(at.startsWith(last.atDay(15) + " 12:00:00"), "bc_event.at is written in UTC: " + at);

        Instant testNow = Instant.now();
        String nowEvent = mdb.query(db, "SELECT event_id FROM bc_run WHERE run_id = ?", now).get(0).get("event_id");
        assertNear("bc_event.written_at", mdb.query(db, "SELECT written_at AS t FROM bc_event WHERE event_id = ?", nowEvent), testNow);
        assertNear("bc_source.last_seen_at", mdb.query(db, "SELECT last_seen_at AS t FROM bc_source"), testNow);
        assertNear("bc_run_request.created_at", mdb.query(db, "SELECT created_at AS t FROM bc_run_request WHERE id = ?", request), testNow);
    }

    private static void assertNear(String what, List<Map<String, String>> rows, Instant testNow) {
        assertEquals(1, rows.size(), what + ": one row");
        String text = rows.get(0).get("t");
        assertNotNull(text, what + " is set");
        Instant written = LocalDateTime.parse(text.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
        Duration off = Duration.between(written, testNow).abs();
        assertTrue(off.compareTo(NOW_SLACK) <= 0, what + " is written in UTC: " + text + " is " + off + " away from " + testNow);
    }

    // ================================================================== strict mode

    /**
     * T-14-120 (design 11a "the session: strict SQL mode"; "never {@code INSERT IGNORE} (which hides
     * errors)"; D-89 criterion 4 "loses nothing"): the tables exist (the shipped script) and
     * {@code bc_run.result} has been narrowed to {@code VARCHAR(4)}; the server's global SQL mode is
     * empty (not strict). Guard: a session of the fixture that asks for no strictness
     * ({@code jdbcCompliantTruncation=false}) stores {@code SUCCESS} in a scratch {@code VARCHAR(4)}
     * column as {@code SUCC}, with no error, so a writer that is not strict would cut the value. A
     * target is added and a successful run is built: the target is NOT_DELIVERED with a last
     * failure; {@code bc_run} holds no row of that run and no row with the result {@code SUCC}, and
     * {@code bc_event} holds no row of the run. Then the column's type is restored: the run arrives
     * with the result {@code SUCCESS}, DELIVERING, caught up.
     */
    @Test
    public void t_14_120_aValueTooLongFailsTheBatchInsteadOfBeingCut() throws Exception {
        String db = mdb.newDatabase("strict");
        mdb.runScript(db, ExportMysqlFixtures.ddl(MARIADB_COLLATION));
        Map<String, String> original = mdb.query("information_schema", "SELECT COLUMN_TYPE AS t, IS_NULLABLE AS n, COLLATION_NAME AS c"
                + " FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = 'bc_run' AND COLUMN_NAME = 'result'", db).get(0);
        assertNotNull(original.get("t"), "premise: bc_run.result exists: " + original);
        String restore = "ALTER TABLE bc_run MODIFY result " + original.get("t")
                + (original.get("c") == null ? "" : " CHARACTER SET utf8mb4 COLLATE " + original.get("c"))
                + ("NO".equals(original.get("n")) ? " NOT NULL" : " NULL");
        mdb.exec(db, "ALTER TABLE bc_run MODIFY result VARCHAR(4) NULL");
        String globalMode = mdb.query("mysql", "SELECT @@GLOBAL.sql_mode AS m").get(0).get("m");
        mdb.exec("mysql", "SET GLOBAL sql_mode = ''");
        try {
            String scratch = mdb.newDatabase("scratch");
            try (Connection c = mdb.connectAs(scratch, ADMIN, mdb.adminPassword(), ExportMysqlFixtures.props("sslMode", "disable",
                    "jdbcCompliantTruncation", "false")); Statement s = c.createStatement()) {
                s.execute("CREATE TABLE cut (v VARCHAR(4))");
                s.execute("INSERT INTO cut (v) VALUES ('SUCCESS')");
                try (ResultSet rs = s.executeQuery("SELECT v FROM cut")) {
                    assertTrue(rs.next(), "guard: the row is stored");
                    assertEquals("SUCC", rs.getString(1), "guard: a session that is not strict cuts the value without an error");
                }
            }

            install(mysql("strict", "127.0.0.1", mdb.port(), db, "my"));
            runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            String runId = build(j, "my-strict");
            awaitKind("strict", ExportStatus.Kind.NOT_DELIVERED);
            assertNotNull(status("strict").getLastFailure(), "the status names the failure: " + describe(status("strict")));
            assertEquals(0, mdb.count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId), "the run is not written");
            assertEquals(0, mdb.count(db, "SELECT count(*) FROM bc_run WHERE result = 'SUCC'"), "no cut value is written");
            assertEquals(0, mdb.count(db, "SELECT count(*) FROM bc_event WHERE entity_key = ?", runId), "the run's event is not written");

            mdb.exec(db, restore);
            eventually("the run arrives once the column is wide again", () -> count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
            assertEquals("SUCCESS", mdb.query(db, "SELECT result FROM bc_run WHERE run_id = ?", runId).get(0).get("result"),
                    "the whole value is written");
            awaitCaughtUp("strict");
            assertEquals(ExportStatus.Kind.DELIVERING, status("strict").getKind(), describe(status("strict")));
        } finally {
            mdb.exec("mysql", "SET GLOBAL sql_mode = '" + globalMode.replace("'", "''") + "'");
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
