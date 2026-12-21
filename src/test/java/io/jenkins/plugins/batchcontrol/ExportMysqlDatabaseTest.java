package io.jenkins.plugins.batchcontrol;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.CauseType;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.MysqlExportTarget;
import io.jenkins.plugins.batchcontrol.store.Store;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.COLUMNS;
import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.CURRENT_TABLES;
import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.TABLES;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.approve;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.changeControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.failingBuild;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.grantRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.lower;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.ADMIN;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.MARIADB_COLLATION;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.mysql;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.probe;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.testConnection;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MySQL / MariaDB kind of record export target against a real MariaDB (SPEC item 14, D-89
 * criteria 1, 4, 8 and 9 for the third kind; docs/DESIGN-RECORD-EXPORT.md sections 7, 11 and 11a):
 * the tables and their text column collation, a role that may not create them and the shipped DDL, a
 * half-created set of tables, a newer table version, Test connection, and the mapping rules as the
 * dialect writes them (the same events again, the newer-event rule, deletions and renames, keys that
 * differ only by letter case or a trailing space, and keys longer than MySQL's key limit). Matrix rows
 * T-14-107 .. T-14-115 and T-14-118 (note 416).
 *
 * <p>One embedded MariaDB serves the class ({@link ExportMysqlFixtures.Mdb}); each row creates its
 * own database, so rows never see each other's tables. Targets connect to {@code 127.0.0.1} with
 * {@code tlsMode: DISABLE} (a loopback address, allowed) as the fixture's administrator, except where
 * a row creates a user of its own. A database whose answers are counted goes through
 * {@link ExportDatabaseFixtures.TcpProxy}.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 5-11a and the
 * frozen D-89 contract (section 12 for the kind); no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlDatabaseTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportMysqlFixtures.Mdb mdb;

    private JenkinsRule j;
    private final ExportFixtures.Tunables rowTunables = new ExportFixtures.Tunables();
    private ExportDatabaseFixtures.TcpProxy proxy;

    @BeforeAll
    public static void startMariadb() throws Exception {
        CLASS_TUNABLES.fast();
        mdb = ExportMysqlFixtures.Mdb.start(ExportMysqlDatabaseTest.class);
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

    @AfterEach
    public void tearDown() throws Exception {
        rowTunables.restore();
        if (proxy != null) {
            proxy.close();
        }
    }

    private static MysqlExportTarget target(String name, String db) {
        return mysql(name, "127.0.0.1", mdb.port(), db, "my");
    }

    private static void awaitCount(String what, String db, long min, String sql, Object... args) throws InterruptedException {
        eventually(what, () -> {
            try {
                return mdb.count(db, sql, args) >= min;
            } catch (java.sql.SQLException e) {
                return false;
            }
        });
    }

    private static List<String> versions(String db) throws Exception {
        return mdb.query(db, "SELECT version FROM bc_schema_version ORDER BY version").stream().map(r -> r.get("version")).toList();
    }

    /**
     * Every text column of {@code db} (design 11a as amended in c609f137: "text columns in a binary
     * NO PAD collation"; the {@code JSON} columns aside) uses {@code collation}. Guard: the text
     * columns include three that design section 11 makes text, so the check is never empty.
     */
    private static void assertTextColumnsUse(String collation, String db, String what) throws Exception {
        Map<String, String> text = mdb.textColumnCollations(db);
        for (String column : List.of("bc_run.job_full_name", "bc_run_request.reason", "bc_incident_transition.comment")) {
            assertTrue(text.containsKey(column), "guard: " + column + " is a text column: " + text);
        }
        for (Map.Entry<String, String> column : text.entrySet()) {
            assertEquals(collation, column.getValue(), what + " " + column.getKey() + " must use the binary NO PAD collation: " + text);
        }
    }

    // ================================================================== tables (criterion 9; design 11a)

    /**
     * T-14-112 (D-89 criterion 9 "creates the tables of the shipped DDL when they are missing and its
     * role may"; design 11a: "the same 13 tables, with the same names, columns", as amended in
     * c609f137 "text columns in a binary NO PAD collation ({@code utf8mb4_nopad_bin} on MariaDB)"):
     * the database is empty (premise); after a target is added and a run is made, it holds exactly
     * the 13 tables of design section 11, each with {@code instance_id} and the columns of section 11
     * (current tables also {@code last_event_id}, {@code last_event_at}, {@code deleted_at});
     * {@code bc_schema_version} holds 1; every character column of a primary or unique key uses
     * {@code utf8mb4_nopad_bin}, and every table but {@code bc_schema_version} has
     * {@code instance_id} in such a key; every other text column (every column with a collation but
     * the {@code JSON} ones, {@link ExportMysqlFixtures#JSON_COLUMNS}) uses it too (guard: the text
     * columns include {@code bc_run.job_full_name}, {@code bc_run_request.reason} and
     * {@code bc_incident_transition.comment}, so the check is not empty; matrix note 417);
     * {@code bc_source} holds the controller's legacy instance id and root URL; {@code bc_run} holds
     * the run with its job, build number and the event id that {@code bc_event} holds. Guard: the
     * target is DELIVERING and caught up.
     */
    @Test
    public void t_14_112_missingTablesAreCreatedWithBinaryKeys() throws Exception {
        String db = mdb.newDatabase("created");
        assertTrue(mdb.tables(db).isEmpty(), "premise: the database is empty");
        install(target("tables", db));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-created");
        awaitCount("the run reaches bc_run", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId);

        assertEquals(new TreeSet<>(TABLES), mdb.tables(db), "the writer creates exactly the tables of design section 11");
        for (String table : TABLES) {
            Set<String> columns = mdb.columns(db, table);
            List<String> expected = new ArrayList<>(COLUMNS.get(table));
            if (!"bc_schema_version".equals(table)) {
                expected.add("instance_id");
            }
            if (CURRENT_TABLES.contains(table)) {
                expected.addAll(List.of("last_event_id", "last_event_at", "deleted_at"));
            }
            assertTrue(columns.containsAll(expected), table + " must have the columns of design section 11; missing "
                    + new TreeSet<>(expected).stream().filter(c -> !columns.contains(c)).toList());
        }
        assertEquals(List.of("1"), versions(db), "bc_schema_version holds 1");
        Map<String, String> keys = mdb.uniqueKeyCollations(db);
        for (String table : TABLES) {
            if (!"bc_schema_version".equals(table)) {
                assertTrue(keys.containsKey(table + ".instance_id"), table + ": instance_id is part of a key: " + keys);
            }
        }
        for (Map.Entry<String, String> key : keys.entrySet()) {
            assertEquals(MARIADB_COLLATION, key.getValue(), "the key column " + key.getKey() + " must use the binary NO PAD collation: " + keys);
        }
        assertTextColumnsUse(MARIADB_COLLATION, db, "the text column");
        String instanceId = j.jenkins.getLegacyInstanceId();
        List<Map<String, String>> source = mdb.query(db, "SELECT instance_id, root_url FROM bc_source");
        assertEquals(1, source.size(), "one bc_source row per controller");
        assertEquals(instanceId, source.get(0).get("instance_id"), "bc_source names the legacy instance id");
        assertEquals(j.jenkins.getRootUrl(), source.get(0).get("root_url"), "bc_source names the root URL");
        Map<String, String> row = mdb.query(db, "SELECT * FROM bc_run WHERE run_id = ?", runId).get(0);
        assertEquals(instanceId, row.get("instance_id"), "every row names the controller");
        assertEquals("my-created", row.get("job_full_name"));
        assertEquals("1", row.get("build_number"));
        assertNotNull(row.get("event_id"), "bc_run names its event");
        assertEquals(1, mdb.count(db, "SELECT count(*) FROM bc_event WHERE event_id = ? AND instance_id = ?", row.get("event_id"), instanceId),
                "bc_event holds the run's event");
        awaitCaughtUp("tables");
        assertEquals(ExportStatus.Kind.DELIVERING, status("tables").getKind(), "guard: " + describe(status("tables")));
    }

    /**
     * T-14-113 (D-89 criterion 9 "and its role may"; design 11 "USER-GUIDE recommends that a
     * database administrator does that", 11a "The scripts are {@code ops/sql/mysql/V1__tables.sql},
     * with the flavour's collation filled in"; criterion 4 "loses nothing"): a user with SELECT on an
     * empty database and no CREATE. Test connection with its credential is not {@code ok} and
     * mentions "create"; a target with it is NOT_DELIVERED and the database stays empty while a run
     * is made. The fixture's administrator then runs the shipped script with {@code ${collation}}
     * filled with {@code utf8mb4_nopad_bin}: the 13 tables exist, {@code bc_schema_version} holds 1,
     * and every key column and every other text column (design 11a as amended in c609f137; the
     * {@code JSON} columns aside) uses that collation. With INSERT on every table but
     * {@code bc_schema_version} and UPDATE on the current tables granted, the run made earlier reaches
     * {@code bc_run} (nothing lost) and the target is DELIVERING. Guard: Test connection with the same
     * credential is now {@code ok} (the rights are exactly design 11's).
     */
    @Test
    public void t_14_113_withoutCreateTheShippedScriptLetsDeliveryCatchUp() throws Exception {
        String db = mdb.newDatabase("nocreate");
        String user = "w_" + db;
        String pw = ExportMysqlFixtures.password("nc");
        mdb.createUser(user, pw);
        mdb.exec("mysql", "GRANT SELECT ON `" + db + "`.* TO '" + user + "'@'%'");
        ExportDatabaseFixtures.databaseCredential("limited", user, pw);
        String query = probe(mdb.port(), db, "DISABLE", "limited");
        WebResponse before = ChannelFixtures.postQuery(j, "admin", testConnection(), query);
        assertNotEquals("ok", validationKind(before), "Test connection must say the user may not create the tables: "
                + visible(before.getContentAsString()));
        assertTrue(lower(visible(before.getContentAsString())).contains("create"), "the result names the missing right: "
                + visible(before.getContentAsString()));

        install(mysql("limited", "127.0.0.1", mdb.port(), db, "limited"));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-limited");
        awaitKind("limited", ExportStatus.Kind.NOT_DELIVERED);
        assertTrue(mdb.tables(db).isEmpty(), "nothing is created without the right: " + mdb.tables(db));

        mdb.runScript(db, ExportMysqlFixtures.ddl(MARIADB_COLLATION));
        assertEquals(new TreeSet<>(TABLES), mdb.tables(db), "premise: the shipped script creates the 13 tables");
        assertEquals(List.of("1"), versions(db), "the shipped script writes the version row");
        for (Map.Entry<String, String> key : mdb.uniqueKeyCollations(db).entrySet()) {
            assertEquals(MARIADB_COLLATION, key.getValue(), "the script's key column " + key.getKey() + " has the filled-in collation");
        }
        assertTextColumnsUse(MARIADB_COLLATION, db, "the script's text column");
        List<String> grants = new ArrayList<>();
        for (String table : TABLES) {
            if (!"bc_schema_version".equals(table)) {
                grants.add("GRANT INSERT ON `" + db + "`.`" + table + "` TO '" + user + "'@'%'");
            }
        }
        List<String> current = new ArrayList<>(CURRENT_TABLES);
        current.add("bc_source"); // design 11: bc_source is a current table
        for (String table : current) {
            grants.add("GRANT UPDATE ON `" + db + "`.`" + table + "` TO '" + user + "'@'%'");
        }
        mdb.exec("mysql", grants.toArray(new String[0]));

        awaitCount("the run made before the tables existed reaches bc_run", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId);
        awaitCaughtUp("limited");
        assertEquals(ExportStatus.Kind.DELIVERING, status("limited").getKind(), describe(status("limited")));
        WebResponse after = ChannelFixtures.postQuery(j, "admin", testConnection(), query);
        assertEquals("ok", validationKind(after), "guard: with the tables and design 11's rights Test connection is ok: "
                + visible(after.getContentAsString()));
    }

    /**
     * T-14-114 (design 11a: "creating or migrating the tables ... creates each missing table, and
     * writes the version row last; a crash in between is completed by the next connection"): the
     * database holds {@code bc_schema_version} (empty), {@code bc_event} and {@code bc_run}, created
     * from the shipped script's own statements, as a crash after them leaves it (premise). A target
     * is added and a run is made: the database then holds the 13 tables, {@code bc_schema_version}
     * holds exactly one row, 1, and the run is in {@code bc_run}. Guard: DELIVERING and caught up.
     */
    @Test
    public void t_14_114_halfCreatedTablesAreCompletedByTheNextConnection() throws Exception {
        String db = mdb.newDatabase("half");
        List<String> statements = ExportMysqlFixtures.statements(ExportMysqlFixtures.ddl(MARIADB_COLLATION));
        mdb.exec(db, ExportMysqlFixtures.createTable(statements, "bc_schema_version"), ExportMysqlFixtures.createTable(statements, "bc_event"),
                ExportMysqlFixtures.createTable(statements, "bc_run"));
        assertEquals(new TreeSet<>(List.of("bc_schema_version", "bc_event", "bc_run")), mdb.tables(db), "premise: three tables, as a crash leaves them");
        assertEquals(0, mdb.count(db, "SELECT count(*) FROM bc_schema_version"), "premise: the version row was never written");

        install(target("half", db));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-half");
        awaitCount("the run reaches bc_run", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId);
        assertEquals(new TreeSet<>(TABLES), mdb.tables(db), "the missing tables are created");
        assertEquals(List.of("1"), versions(db), "the version row is written, once");
        awaitCaughtUp("half");
        assertEquals(ExportStatus.Kind.DELIVERING, status("half").getKind(), "guard: " + describe(status("half")));
    }

    /** A quiet period of at least five backoff periods of this class (100, 200, 400 ms, the last repeating). */
    private static final long STOPPED_QUIET_MS = 2_000;

    /**
     * T-14-115 (D-89 criterion 9 "refuses tables of a newer version"; design 7 as amended: the target
     * "stays stopped, without retrying, until Retry now, a configuration save or a restart"; contract
     * section 11; the MySQL twin of T-14-56 and T-14-80): a database holds {@code bc_schema_version}
     * with 2 only, reached through a TCP proxy that counts connections. The target's last failure is
     * "tables are version 2; this plugin knows 1" and it is NOT_DELIVERED; the proxy accepts no
     * further connection for {@value #STOPPED_QUIET_MS} ms; the administrator's Retry now makes
     * exactly one new connection and then none for another quiet period. No table is created and the
     * version row stays 2. Guard: a twin on an empty database delivers the run.
     */
    @Test
    public void t_14_115_newerTablesStopTheTargetUntilRetryNow() throws Exception {
        String db = mdb.newDatabase("newer");
        mdb.exec(db, "CREATE TABLE bc_schema_version (version INT PRIMARY KEY)", "INSERT INTO bc_schema_version (version) VALUES (2)");
        String guardDb = mdb.newDatabase("newerguard");
        proxy = new ExportDatabaseFixtures.TcpProxy(mdb.port(), ExportDatabaseFixtures.TcpProxy.Mode.UP);
        install(mysql("stopped", "127.0.0.1", proxy.port(), db, "my"), target("running", guardDb));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-stopped");
        awaitCount("guard: the twin delivers", guardDb, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId);
        eventually("the target names both versions", () -> namesBothVersions(status("stopped")));
        assertEquals(ExportStatus.Kind.NOT_DELIVERED, status("stopped").getKind(), describe(status("stopped")));

        int attempts = proxy.accepted.get();
        assertTrue(attempts >= 1, "premise: the writer connected through the proxy");
        Thread.sleep(STOPPED_QUIET_MS); // bounded quiet period: proves an absence, no event can serve as a barrier
        assertEquals(attempts, proxy.accepted.get(), "a newer table version stops the target: no further connection over "
                + STOPPED_QUIET_MS + " ms: " + describe(status("stopped")));

        WebResponse retry = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportRetry", "target=stopped");
        assertTrue(retry.getStatusCode() < 400, "the administrator's Retry now is accepted, got " + retry.getStatusCode());
        eventually("Retry now makes a new attempt", () -> proxy.accepted.get() > attempts);
        Thread.sleep(STOPPED_QUIET_MS); // bounded quiet period, as above
        assertEquals(attempts + 1, proxy.accepted.get(), "Retry now makes exactly one new attempt: " + describe(status("stopped")));
        assertTrue(namesBothVersions(status("stopped")), "the target names both versions again: " + describe(status("stopped")));
        assertEquals(Set.of("bc_schema_version"), mdb.tables(db), "nothing is created next to newer tables");
        assertEquals(List.of("2"), versions(db), "the writer never migrates down");
    }

    private static boolean namesBothVersions(ExportStatus s) {
        String failure = s.getLastFailure();
        return failure != null && failure.contains("tables are version 2; this plugin knows 1");
    }

    // ================================================================== Test connection (criterion 8)

    /**
     * T-14-118 (D-89 criterion 8 "tests"; design 8 "Test connection ... reports the TLS mode, the
     * table version ... It writes nothing"; contract section 12 "Test connection texts: like
     * PostgreSQL"): the administrator's POST for an empty database answers {@code ok}, naming the TLS
     * mode ({@code disable}) and that there are no tables yet ("none yet"); the database stays empty,
     * no target is saved, and the answer never shows the password. Negatives: a credential with a
     * wrong password and a database that does not exist each answer {@code error}, without the
     * password. Guard: once a target has created the tables, the answer no longer says "none yet" and
     * is no error.
     */
    @Test
    public void t_14_118_testConnectionReportsAndWritesNothing() throws Exception {
        String db = mdb.newDatabase("probe");
        WebResponse ok = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), db, "DISABLE", "my"));
        String text = visible(ok.getContentAsString());
        assertEquals("ok", validationKind(ok), "the administrator's test of a reachable database is ok: " + text);
        assertTrue(lower(text).contains("disable"), "the result names the TLS mode: " + text);
        assertTrue(lower(text).contains("none yet"), "the result says there are no tables yet: " + text);
        assertFalse(ok.getContentAsString().contains(mdb.adminPassword()), "the result never shows the password");
        assertTrue(mdb.tables(db).isEmpty(), "Test connection writes nothing");
        assertTrue(BatchControlGlobalConfiguration.get().getExportTargets().isEmpty(), "Test connection saves no target");

        String wrong = ExportMysqlFixtures.password("wrong");
        ExportDatabaseFixtures.databaseCredential("wrong-pw", ADMIN, wrong);
        WebResponse refused = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), db, "DISABLE", "wrong-pw"));
        assertEquals("error", validationKind(refused), "a wrong password is an error: " + visible(refused.getContentAsString()));
        assertFalse(refused.getContentAsString().contains(wrong), "the answer never shows the password");
        WebResponse missing = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), "bc_no_such_database", "DISABLE", "my"));
        assertEquals("error", validationKind(missing), "a missing database is an error: " + visible(missing.getContentAsString()));
        assertFalse(missing.getContentAsString().contains(mdb.adminPassword()), "the answer never shows the password");

        install(target("probe-writer", db));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-probe");
        awaitCount("the tables exist", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId);
        WebResponse after = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), db, "DISABLE", "my"));
        assertNotEquals("error", validationKind(after), "guard: the tables exist: " + visible(after.getContentAsString()));
        assertFalse(lower(visible(after.getContentAsString())).contains("none yet"), "guard: the result names the existing tables: "
                + visible(after.getContentAsString()));
    }

    // ================================================================== mapping rules (design 11, 11a)

    /**
     * T-14-107 (D-89 criterion 9 "given the same events again in any batch order and with duplicates,
     * leaves the same rows"; design 11a as amended in c609f137 "'a duplicate changes nothing' as a
     * plain INSERT whose duplicate-key error (1062) means the row is already there: InnoDB undoes
     * only that statement and the batch goes on", not {@code INSERT ... ON DUPLICATE KEY UPDATE},
     * {@code useAffectedRows} "a duplicate then counts 0 rows"; the MySQL twin of T-14-59): a
     * workload of runs, request decisions, a grant and an incident is delivered in batches of 100 and
     * the tables are read; then, with batches of 3, the administrator resends from this month, which
     * writes every event again (duplicates) in other batches, plus a snapshot of each entity.
     * Afterwards {@code bc_run}, {@code bc_change} and {@code bc_incident_transition} hold the same
     * rows (no duplicate counted as a new row); {@code bc_request_transition} and {@code bc_event} the
     * same rows outside the snapshot events; every current table the same rows apart from
     * {@code last_event_id} and {@code last_event_at}; {@code bc_source} apart from
     * {@code last_seen_at}. The resend's own CONFIG_CHANGE (one {@code bc_change} row and its
     * {@code bc_event} row) is the only difference (matrix note 409). Guard: the resend did write
     * snapshot events, and its record arrived once.
     */
    @Test
    public void t_14_107_sameEventsAgainInOtherBatchesLeaveTheSameRows() throws Exception {
        String db = mdb.newDatabase("replay");
        install(target("replay", db));
        runControl(true);
        changeControl(true);
        FreeStyleProject job = controlledJob(j, "my-replay");
        for (int i = 0; i < 3; i++) {
            build(j, "my-replay-run");
        }
        String approved = runRequest(job, "replay approve");
        approve(approved);
        reject(runRequest(job, "replay reject"));
        j.waitUntilNoActivity();
        ExportFixtures.approveGrant(grantRequest("my-replay"));
        Incident incident = failingBuild(j, "my-replay-failing", "replay");
        ExportFixtures.acknowledgeIncident(incident.getId());
        String barrier = build(j, "my-replay-barrier");
        awaitCount("the barrier", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", barrier);
        awaitCaughtUp("replay");

        Map<String, List<String>> first = snapshotOfTables(db);
        long snapshots = mdb.count(db, "SELECT count(*) FROM bc_event WHERE event_id LIKE 'snapshot/%'");
        rowTunables.exporter("batchSize", "3");
        String month = StoreDataFixtures.monthName(thisMonth());
        WebResponse resend = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportResend", "target=replay&month=" + month);
        assertTrue(resend.getStatusCode() < 400, "premise: the resend is accepted, got " + resend.getStatusCode());
        awaitCount("guard: the resend writes snapshot events", db, snapshots + 1, "SELECT count(*) FROM bc_event WHERE event_id LIKE 'snapshot/%'");
        List<ChangeRecord> resendRecords = ExportFixtures.configChanges().stream()
                .filter(r -> ExportFixtures.recordText(r).contains("Record export target replay: resend from " + month))
                .collect(Collectors.toList());
        assertEquals(1, resendRecords.size(), "premise (design section 9, T-14-46): the resend is recorded as one CONFIG_CHANGE");
        String resendId = resendRecords.get(0).getId();
        awaitCount("the resend's CONFIG_CHANGE reaches bc_change", db, 1, "SELECT count(*) FROM bc_change WHERE change_id = ?", resendId);
        eventually("the resend is finished", () -> {
            ExportStatus s = status("replay");
            return s.isCaughtUp() && s.getKind() == ExportStatus.Kind.DELIVERING;
        });
        List<Map<String, String>> resendRows = mdb.query(db, "SELECT event_id FROM bc_change WHERE change_id = ?", resendId);
        assertEquals(1, resendRows.size(), "the resend's record is stored once: " + resendRows);
        String resendEvent = resendRows.get(0).get("event_id");
        assertNotNull(resendEvent, "the resend's bc_change row names its event");

        Map<String, List<String>> second = snapshotOfTables(db);
        second.put("bc_change", withoutTheOneRowHolding(second.get("bc_change"), "change_id=" + resendId + "|", "bc_change: the resend's record"));
        second.put("bc_event", withoutTheOneRowHolding(second.get("bc_event"), "event_id=" + resendEvent + "|", "bc_event: the resend's record"));
        for (Map.Entry<String, List<String>> e : first.entrySet()) {
            assertEquals(e.getValue(), second.get(e.getKey()), e.getKey() + " must hold the same rows after the same events again"
                    + " (the resend's own CONFIG_CHANGE left out)");
        }
    }

    /**
     * T-14-108 (design 11 rule 3 "UPSERT and SNAPSHOT write the current row only when the event is
     * newer than the row's last event"; design 11a "an insert of a missing row, then an UPDATE ...
     * WHERE the stored event is older"): two run requests of u1 are delivered as PENDING. The
     * fixture's administrator then marks one current row as holding a newer event: its
     * {@code last_event_at} is set to 2999-01-01 and its {@code reason} to {@code TAMPERED-NEWER}.
     * a1 rejects both requests and a barrier run is delivered. The marked row is unchanged: status
     * PENDING, reason {@code TAMPERED-NEWER}, the same {@code last_event_id}, {@code last_event_at}
     * 2999-01-01; while {@code bc_event} holds that request's REJECTED event (delivered, not lost).
     * Guard: the other request's row is REJECTED, keeps its reason, and its {@code last_event_id} is
     * its REJECTED event.
     */
    @Test
    public void t_14_108_anOlderEventNeverOverwritesANewerRow() throws Exception {
        String db = mdb.newDatabase("newerrow");
        install(target("newer-row", db));
        runControl(true);
        FreeStyleProject job = controlledJob(j, "my-newer-row");
        String marked = runRequest(job, "to be marked");
        String twin = runRequest(job, "the twin");
        String barrier = build(j, "my-newer-row-barrier");
        awaitCount("the first barrier", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", barrier);
        awaitCaughtUp("newer-row");
        Map<String, String> before = request(db, marked);
        assertEquals("PENDING", before.get("status"), "premise: the request was delivered as PENDING");
        assertNotNull(before.get("last_event_id"), "premise: the row names its last event");
        assertTrue(marked.matches("[0-9a-f-]+"), "premise: a request id is a UUID: " + marked);
        mdb.exec(db, "UPDATE bc_run_request SET reason = 'TAMPERED-NEWER', last_event_at = '2999-01-01 00:00:00' WHERE id = '" + marked + "'");

        reject(marked);
        reject(twin);
        String later = build(j, "my-newer-row-barrier");
        awaitCount("the second barrier", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", later);
        awaitCaughtUp("newer-row");

        assertEquals(1, mdb.count(db, "SELECT count(*) FROM bc_event WHERE entity_key = ? AND transition_to = 'REJECTED'", marked),
                "the marked request's REJECTED event is delivered and stored in bc_event");
        Map<String, String> after = request(db, marked);
        assertEquals("PENDING", after.get("status"), "an older event does not overwrite a row holding a newer one: " + after);
        assertEquals("TAMPERED-NEWER", after.get("reason"), "the row is untouched: " + after);
        assertEquals(before.get("last_event_id"), after.get("last_event_id"), "the row still names its own last event: " + after);
        assertTrue(after.get("last_event_at").startsWith("2999-01-01 00:00:00"), "last_event_at is untouched: " + after);

        Map<String, String> guard = request(db, twin);
        String twinRejected = mdb.query(db, "SELECT event_id FROM bc_event WHERE entity_key = ? AND transition_to = 'REJECTED'", twin)
                .get(0).get("event_id");
        assertEquals("REJECTED", guard.get("status"), "guard: a newer event updates the row: " + guard);
        assertEquals("the twin", guard.get("reason"), "guard: the reason is the request's: " + guard);
        assertEquals(twinRejected, guard.get("last_event_id"), "guard: the row names the REJECTED event: " + guard);
    }

    private static Map<String, String> request(String db, String id) throws Exception {
        List<Map<String, String>> rows = mdb.query(db, "SELECT * FROM bc_run_request WHERE id = ?", id);
        assertEquals(1, rows.size(), "one bc_run_request row for " + id + ": " + rows);
        return rows.get(0);
    }

    /**
     * T-14-109 (design 11 rule 4 "DELETE sets deleted_at and keeps the row. A rename or move also
     * writes the new key, with previous_key"; design 5 "Deletions that are domain changes"; the MySQL
     * twin of T-14-58's first half): an activated job is deleted: its {@code bc_activation_state} row
     * is kept with {@code deleted_at} set. Another activated job is renamed: the old key's row gets
     * {@code deleted_at}, and the new key's row has {@code previous_key} = the old name and no
     * {@code deleted_at}. Guard: before the deletion the first job's row had no {@code deleted_at}.
     */
    @Test
    public void t_14_109_deleteKeepsTheRowAndRenameNamesThePreviousKey() throws Exception {
        String db = mdb.newDatabase("deletes");
        install(target("deletes", db));
        runControl(true); // jobs created under run control start not activated, so the activations below are real (D-45)
        FreeStyleProject gone = controlledJob(j, "my-gone");
        BatchControlFixtures.activate(gone, "u1", "a1");
        FreeStyleProject moved = controlledJob(j, "my-old-name");
        BatchControlFixtures.activate(moved, "u1", "a1");
        awaitCount("the activation of my-gone", db, 1, "SELECT count(*) FROM bc_activation_state WHERE job_full_name = ?", "my-gone");
        awaitCaughtUp("deletes");
        assertNull(mdb.query(db, "SELECT deleted_at FROM bc_activation_state WHERE job_full_name = ?", "my-gone").get(0).get("deleted_at"),
                "guard: a live job's row has no deleted_at");
        gone.delete();
        moved.renameTo("my-new-name");
        String barrier = build(j, "my-del-barrier");
        awaitCount("the barrier", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", barrier);
        awaitCaughtUp("deletes");

        Map<String, Map<String, String>> rows = activationRows(db);
        assertNotNull(rows.get("my-gone"), "DELETE keeps the row: " + rows.keySet());
        assertNotNull(rows.get("my-gone").get("deleted_at"), "DELETE sets deleted_at");
        assertNotNull(rows.get("my-old-name"), "a rename keeps the old key's row: " + rows.keySet());
        assertNotNull(rows.get("my-old-name").get("deleted_at"), "a rename deletes the old key");
        assertNotNull(rows.get("my-new-name"), "a rename writes the new key: " + rows.keySet());
        assertEquals("my-old-name", rows.get("my-new-name").get("previous_key"), "the new key names the previous one");
        assertNull(rows.get("my-new-name").get("deleted_at"), "the new key is live");
    }

    /**
     * Every {@code bc_activation_state} row by its exact {@code job_full_name} (compared in Java, so
     * the server's collation plays no part); fails on two rows with the same name.
     */
    private static Map<String, Map<String, String>> activationRows(String db) throws Exception {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        for (Map<String, String> row : mdb.query(db, "SELECT * FROM bc_activation_state")) {
            Map<String, String> previous = out.put(row.get("job_full_name"), row);
            assertNull(previous, "two bc_activation_state rows for '" + row.get("job_full_name") + "'");
        }
        return out;
    }

    /**
     * T-14-110 (design 11a "text columns in a binary NO PAD collation ..., since the server defaults
     * ignore case and trailing spaces", as amended in c609f137; this row shows it on a key, where
     * it decides which rows are one; T-14-112 and T-14-113 read the collation of every text
     * column): run control on; an activated job {@code casekey} is renamed
     * to {@code CaseKey} (only the letter case changes; Jenkins allows that on every file system).
     * Off Windows, two activated jobs {@code trailkey} and {@code trailkey } (a trailing space; Java
     * cannot name such a directory on Windows) exist as well (premise: their full names differ only
     * by the space). {@code bc_activation_state} then holds, by exact name, {@code casekey} with
     * {@code deleted_at} and {@code CaseKey} with {@code previous_key} {@code casekey} and no
     * {@code deleted_at}: two rows; off Windows also {@code trailkey} and {@code trailkey }, both
     * live: two more rows. Guard: {@code casekey} had two events (its activation and its deletion)
     * and still has exactly one row, so equal keys are still one row.
     */
    @Test
    public void t_14_110_keysThatDifferOnlyByCaseOrATrailingSpaceAreDistinct() throws Exception {
        String db = mdb.newDatabase("binkeys");
        install(target("binary-keys", db));
        runControl(true); // jobs created under run control start not activated, so the activations below are real (D-45)
        FreeStyleProject lowerCase = controlledJob(j, "casekey");
        BatchControlFixtures.activate(lowerCase, "u1", "a1");
        awaitCount("the activation of casekey", db, 1, "SELECT count(*) FROM bc_activation_state WHERE job_full_name = ?", "casekey");
        lowerCase.renameTo("CaseKey");
        assertEquals("CaseKey", lowerCase.getFullName(), "premise: only the letter case changed");
        boolean windows = ExportMysqlFixtures.windows();
        if (!windows) {
            FreeStyleProject plain = controlledJob(j, "trailkey");
            BatchControlFixtures.activate(plain, "u1", "a1");
            FreeStyleProject padded = controlledJob(j, "trailkey ");
            BatchControlFixtures.activate(padded, "u1", "a1");
            assertEquals("trailkey ", padded.getFullName(), "premise: the second job's name ends with a space");
        }
        String barrier = build(j, "my-keys-barrier");
        awaitCount("the barrier", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", barrier);
        awaitCaughtUp("binary-keys");

        Map<String, Map<String, String>> rows = activationRows(db);
        assertNotNull(rows.get("casekey"), "the old key keeps its own row: " + rows.keySet());
        assertNotNull(rows.get("casekey").get("deleted_at"), "the old key is deleted by the rename: " + rows.get("casekey"));
        assertNotNull(rows.get("CaseKey"), "a key that differs only by letter case is a row of its own: " + rows.keySet());
        assertEquals("casekey", rows.get("CaseKey").get("previous_key"), "the new key names the previous one");
        assertNull(rows.get("CaseKey").get("deleted_at"), "the new key is live: " + rows.get("CaseKey"));
        assertEquals(1, rows.keySet().stream().filter("casekey"::equals).count(), "guard: two events for one key are one row");
        if (!windows) {
            assertNotNull(rows.get("trailkey"), "trailkey has its row: " + rows.keySet());
            assertNotNull(rows.get("trailkey "), "a key that differs only by a trailing space is a row of its own: " + rows.keySet());
            assertNull(rows.get("trailkey").get("deleted_at"), "both are live");
            assertNull(rows.get("trailkey ").get("deleted_at"), "both are live");
        }
    }

    /**
     * T-14-111 (design 11a "a key value that may exceed MySQL's key length (an event id or job name
     * of a very long job path) keys on a SHA-256 column of that value, and the value keeps its own
     * column, so no event is refused for its length"): off Windows (MAX_PATH), run control on; a job
     * in three nested folders whose full name is longer than 768 characters (premise) is activated,
     * and a run record of that job is appended, before a target from everything retained is added,
     * so its snapshot pass sends the activation state with an event id longer than 768 characters
     * (premise). Then {@code bc_activation_state} holds exactly one row whose {@code job_full_name}
     * is the whole name; {@code bc_event} holds the SNAPSHOT event of that key with its whole event
     * id ({@code snapshot/activationState/<name>/...}, longer than 768 characters); {@code bc_run}
     * holds the run with the whole job name and run id; the target is DELIVERING and caught up, with
     * no failure in a row and no skipped line.
     */
    @Test
    public void t_14_111_keysLongerThanTheKeyLimitAreDeliveredWhole() throws Exception {
        Assumptions.assumeFalse(ExportMysqlFixtures.windows(), "a job path longer than 768 characters cannot be created under Windows' MAX_PATH");
        runControl(true); // jobs created under run control start not activated, so the activation below is real (D-45)
        Folder a = j.jenkins.createProject(Folder.class, "a".repeat(255));
        Folder b = a.createProject(Folder.class, "b".repeat(255));
        Folder c = b.createProject(Folder.class, "c".repeat(255));
        FreeStyleProject job = c.createProject(FreeStyleProject.class, "long-key-job");
        String longName = job.getFullName();
        assertTrue(longName.length() > 768, "premise: the full name is longer than 768 characters: " + longName.length());
        BatchControlFixtures.activate(job, "u1", "a1");
        Store.get().appendRunRecord(new RunRecord(longName + "#1", longName, 1, CauseType.USER, "SUCCESS", Instant.now(), 5L));

        String db = mdb.newDatabase("longkeys");
        install(target("long-keys", db));
        String barrier = build(j, "my-long-barrier");
        awaitCount("the barrier", db, 1, "SELECT count(*) FROM bc_run WHERE run_id = ?", barrier);
        awaitCaughtUp("long-keys");

        List<Map<String, String>> states = mdb.query(db, "SELECT job_full_name FROM bc_activation_state").stream()
                .filter(r -> longName.equals(r.get("job_full_name"))).toList();
        assertEquals(1, states.size(), "one bc_activation_state row holds the whole name");
        String prefix = "snapshot/activationState/" + longName + "/";
        List<Map<String, String>> snapshots = mdb.query(db, "SELECT event_id, entity_key FROM bc_event WHERE op = 'SNAPSHOT'").stream()
                .filter(r -> r.get("event_id") != null && r.get("event_id").startsWith(prefix)).toList();
        assertEquals(1, snapshots.size(), "bc_event holds the long key's snapshot with its whole event id");
        assertTrue(snapshots.get(0).get("event_id").length() > 768, "premise: the event id is longer than 768 characters");
        assertEquals(longName, snapshots.get(0).get("entity_key"), "the event names the whole key");
        List<Map<String, String>> runs = mdb.query(db, "SELECT run_id, job_full_name FROM bc_run").stream()
                .filter(r -> (longName + "#1").equals(r.get("run_id"))).toList();
        assertEquals(1, runs.size(), "bc_run holds the run with its whole run id");
        assertEquals(longName, runs.get(0).get("job_full_name"), "bc_run holds the whole job name");
        ExportStatus s = status("long-keys");
        assertEquals(ExportStatus.Kind.DELIVERING, s.getKind(), describe(s));
        assertEquals(0, s.getFailuresInARow(), "no batch failed: " + describe(s));
        assertEquals(0, ExportFixtures.skippedLines(s), "no line was skipped: " + describe(s));
    }

    // ------------------------------------------------------------------ helpers

    /**
     * {@code rows} without the one row that holds {@code needle} (a {@code column=value|} cell of
     * {@link ExportMysqlFixtures.Mdb#rows}); fails unless exactly one row holds it.
     */
    private static List<String> withoutTheOneRowHolding(List<String> rows, String needle, String what) {
        List<String> holding = rows.stream().filter(r -> r.contains(needle)).toList();
        assertEquals(1, holding.size(), what + " is exactly one row: " + holding);
        List<String> rest = new ArrayList<>(rows);
        rest.remove(holding.get(0));
        return rest;
    }

    /** The rows that the same events again must leave unchanged (see T-14-107 and T-14-59). */
    private static Map<String, List<String>> snapshotOfTables(String db) throws Exception {
        Map<String, List<String>> out = new LinkedHashMap<>();
        Set<String> none = Set.of();
        Set<String> lastEvent = Set.of("last_event_id", "last_event_at");
        out.put("bc_run", mdb.rows(db, "bc_run", none, null));
        out.put("bc_change", mdb.rows(db, "bc_change", none, null));
        out.put("bc_incident_transition", mdb.rows(db, "bc_incident_transition", none, null));
        out.put("bc_request_transition", mdb.rows(db, "bc_request_transition", none, "event_id NOT LIKE 'snapshot/%'"));
        out.put("bc_event", mdb.rows(db, "bc_event", none, "event_id NOT LIKE 'snapshot/%'"));
        for (String table : CURRENT_TABLES) {
            out.put(table, mdb.rows(db, table, lastEvent, null));
        }
        out.put("bc_source", mdb.rows(db, "bc_source", Set.of("last_seen_at"), null));
        out.put("bc_schema_version", mdb.rows(db, "bc_schema_version", none, null));
        return out;
    }
}
