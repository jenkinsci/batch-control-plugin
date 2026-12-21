package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Grant;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.ops.export.DatabaseExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.COLUMNS;
import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.CURRENT_TABLES;
import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.HISTORY_TABLES;
import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.TABLES;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.approve;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.as;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.cancel;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.changeControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.database;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.failingBuild;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.grantRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.lower;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.pastRun;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.retention;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withDiffs;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The database kind of record export target against a real PostgreSQL (SPEC item 14, D-89 criteria
 * 2, 4, 5, 8 and 9; design sections 7, 8 and 11). Matrix rows T-14-17, T-14-26, T-14-35, T-14-48 and
 * T-14-54 .. T-14-59 (note 408), T-14-80 (a newer table version stops the target,
 * spec-review-d89 SG-D89-06, note 412) and T-14-93 (a job created again keeps both runs in
 * {@code bc_run}, e2e-24 F-2, note 412).
 *
 * <p>One embedded PostgreSQL (zonky embedded-postgres, no Docker) serves the whole class; each row
 * creates its own database, so rows never see each other's tables. The server has no TLS and trusts
 * local connections, so targets connect to {@code 127.0.0.1} with {@code tlsMode: DISABLE} (a
 * loopback address, allowed) as the superuser {@code postgres}, except where a row creates a role of
 * its own. The schema {@code batch_control} is created by the row (Expected API: the plugin creates
 * the tables in an existing schema). A database that is stopped is a TCP proxy that closes its
 * connections ({@link ExportDatabaseFixtures.TcpProxy}).
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 5-11 and the
 * frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportDatabaseTest {

    static final String SCHEMA = "batch_control";
    static final String PASSWORD = "pg-pass-" + UUID.randomUUID().toString().replace("-", "");

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportDatabaseFixtures.Pg pg;

    private JenkinsRule j;
    private final ExportFixtures.Tunables rowTunables = new ExportFixtures.Tunables();
    private ExportDatabaseFixtures.TcpProxy proxy;

    @BeforeAll
    public static void startPostgres() throws Exception {
        CLASS_TUNABLES.fast();
        pg = ExportDatabaseFixtures.Pg.start();
    }

    @AfterAll
    public static void stopPostgres() throws Exception {
        CLASS_TUNABLES.restore();
        if (pg != null) {
            pg.close();
        }
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        ExportFixtures.secure(j);
        ExportDatabaseFixtures.databaseCredential("db", "postgres", PASSWORD);
    }

    @AfterEach
    public void tearDown() throws Exception {
        rowTunables.restore();
        if (proxy != null) {
            proxy.close();
        }
    }

    /** A new database with an empty {@code batch_control} schema. */
    private static String freshDatabase(String prefix) throws Exception {
        String db = pg.newDatabase(prefix);
        pg.exec(db, "CREATE SCHEMA " + SCHEMA);
        return db;
    }

    private static DatabaseExportTarget target(String name, String db) {
        return database(name, "127.0.0.1", pg.port(), db, SCHEMA, "db");
    }

    /** Waits until {@code sql} (a count) reaches at least {@code min}. */
    private static void awaitCount(String what, String db, long min, String sql, Object... args) throws InterruptedException {
        eventually(what, () -> {
            try {
                return pg.count(db, sql, args) >= min;
            } catch (java.sql.SQLException e) {
                return false;
            }
        });
    }

    // ================================================================== tables (criterion 9)

    /**
     * T-14-54 (criterion 9, "creates the tables of the shipped DDL when they are missing and its role
     * may"): the schema is empty (premise); after a target is added and a run is made, the schema
     * holds exactly the 13 tables of design section 11, each with {@code instance_id} and the columns
     * of section 11 (current tables also {@code last_event_id}, {@code last_event_at},
     * {@code deleted_at}); {@code bc_schema_version} holds 1; {@code bc_source} holds the
     * controller's legacy instance id and root URL; {@code bc_run} holds the run with its job, build
     * number and the eventId that {@code bc_event} holds. Guard: the status is DELIVERING.
     */
    @Test
    public void t_14_54_missingTablesAreCreated() throws Exception {
        String db = freshDatabase("created");
        assertTrue(pg.tables(db, SCHEMA).isEmpty(), "premise: the schema is empty");
        install(target("tables", db));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "db-created");
        awaitCount("the run reaches bc_run", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId);

        assertEquals(new TreeSet<>(TABLES), pg.tables(db, SCHEMA), "the shipped DDL creates exactly the tables of design section 11");
        for (String table : TABLES) {
            Set<String> columns = pg.columns(db, SCHEMA, table);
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
        assertEquals(List.of("1"), pg.query(db, "SELECT version FROM " + SCHEMA + ".bc_schema_version").stream()
                .map(r -> r.get("version")).toList(), "bc_schema_version holds 1");
        String instanceId = j.jenkins.getLegacyInstanceId();
        List<Map<String, String>> source = pg.query(db, "SELECT instance_id, root_url FROM " + SCHEMA + ".bc_source");
        assertEquals(1, source.size(), "one bc_source row per controller");
        assertEquals(instanceId, source.get(0).get("instance_id"), "bc_source names the legacy instance id");
        assertEquals(j.jenkins.getRootUrl(), source.get(0).get("root_url"), "bc_source names the root URL");
        Map<String, String> row = pg.query(db, "SELECT * FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId).get(0);
        assertEquals(instanceId, row.get("instance_id"), "every row names the controller");
        assertEquals("db-created", row.get("job_full_name"));
        assertEquals("1", row.get("build_number"));
        assertNotNull(row.get("event_id"), "bc_run names its event");
        assertEquals(1, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_event WHERE event_id = ? AND instance_id = ?",
                row.get("event_id"), instanceId), "bc_event holds the run's event");
        awaitCaughtUp("tables");
        assertEquals(ExportStatus.Kind.DELIVERING, status("tables").getKind(), "guard: " + describe(status("tables")));
    }

    /**
     * T-14-55 (criterion 9, "and its role may"; design section 11 "Privileges"): a role with USAGE
     * but no CREATE on an empty schema. Test connection with its credential is not {@code ok} and
     * mentions "create"; a target with it is NOT_DELIVERED and the schema stays empty while a run is
     * made. After {@code GRANT CREATE} the tables appear and the run made earlier reaches
     * {@code bc_run} (nothing lost). Guard: after the grant the same Test connection no longer fails;
     * since the role created the tables it owns them and may delete their rows, so it is the
     * security-42 S-42-05 {@code warning} naming DELETE (T-14-70; matrix note 410 changed this guard
     * from {@code ok}).
     */
    @Test
    public void t_14_55_roleWithoutCreateIsReportedAndLosesNothing() throws Exception {
        String db = pg.newDatabase("nocreate");
        String role = "bc_writer_" + db.replaceAll("[^a-z0-9_]", "");
        pg.exec(db, "CREATE ROLE " + role + " LOGIN", "CREATE SCHEMA nocreate", "GRANT USAGE ON SCHEMA nocreate TO " + role);
        ExportDatabaseFixtures.databaseCredential("limited", role, PASSWORD);
        String query = "host=127.0.0.1&port=" + pg.port() + "&database=" + db + "&schema=nocreate&tlsMode=DISABLE&credentialsId=limited";
        WebResponse before = ChannelFixtures.postQuery(j, "admin", testConnection(), query);
        assertNotEquals("ok", validationKind(before), "Test connection must say the role may not create the tables: "
                + visible(before.getContentAsString()));
        assertTrue(lower(visible(before.getContentAsString())).contains("create"), "the result names the missing right: "
                + visible(before.getContentAsString()));

        install(database("limited", "127.0.0.1", pg.port(), db, "nocreate", "limited"));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "db-limited");
        awaitKind("limited", ExportStatus.Kind.NOT_DELIVERED);
        assertTrue(pg.tables(db, "nocreate").isEmpty(), "nothing is created without the right: " + pg.tables(db, "nocreate"));

        pg.exec(db, "GRANT CREATE ON SCHEMA nocreate TO " + role);
        awaitCount("the run made before the grant reaches bc_run", db, 1, "SELECT count(*) FROM nocreate.bc_run WHERE run_id = ?", runId);
        awaitCaughtUp("limited");
        WebResponse after = ChannelFixtures.postQuery(j, "admin", testConnection(), query);
        // S-42-05 (T-14-70, note 410): a role that created the tables owns them, so it may DELETE; Test connection says so
        assertEquals("warning", validationKind(after), "guard: after the grant Test connection no longer fails, and warns that the role"
                + " owning the tables may delete rows: " + visible(after.getContentAsString()));
        assertTrue(lower(visible(after.getContentAsString())).contains("delete"), "the warning names DELETE: "
                + visible(after.getContentAsString()));
    }

    /**
     * T-14-56 (criterion 9, "refuses tables of a newer version"; design section 7): the schema holds
     * {@code bc_schema_version} with version 2 only. A target on it stops: its last failure is
     * "tables are version 2; this plugin knows 1", no other table is created and no row is written
     * while a run is made. Guard: a target on an empty schema of another database delivers the run.
     */
    @Test
    public void t_14_56_newerTablesAreRefused() throws Exception {
        String db = freshDatabase("newer");
        pg.exec(db, "CREATE TABLE " + SCHEMA + ".bc_schema_version (version integer PRIMARY KEY)",
                "INSERT INTO " + SCHEMA + ".bc_schema_version (version) VALUES (2)");
        String guardDb = freshDatabase("newerguard");
        install(target("newer", db), target("current", guardDb));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "db-newer");
        awaitCount("guard: the other target delivers", guardDb, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId);
        eventually("the target names both versions", () -> {
            String failure = status("newer").getLastFailure();
            return failure != null && failure.contains("tables are version 2; this plugin knows 1");
        });
        assertNotEquals(ExportStatus.Kind.DELIVERING, status("newer").getKind(), describe(status("newer")));
        assertEquals(Set.of("bc_schema_version"), pg.tables(db, SCHEMA), "nothing is created next to newer tables");
        assertEquals(List.of("2"), pg.query(db, "SELECT version FROM " + SCHEMA + ".bc_schema_version").stream()
                .map(r -> r.get("version")).toList(), "the writer never migrates down");
    }

    /** A quiet period of at least five backoff periods of this class (100, 200, 400 ms, the last repeating). */
    private static final long STOPPED_QUIET_MS = 2_000;

    /**
     * T-14-80 (design section 7 as amended in 2d09e8f7: a newer version "stops the target ... It
     * stays stopped, without retrying, until Retry now, a configuration save or a restart";
     * spec-review-d89 SG-D89-06; contract section 11): a database target reaches a database whose
     * {@code bc_schema_version} holds 2 through a TCP proxy that counts the connections it accepts.
     * Once its last failure names both versions (premise: at least one connection was made), the
     * proxy accepts no further connection for {@value #STOPPED_QUIET_MS} ms, at least five backoff
     * periods; the target stays NOT_DELIVERED with that failure. The administrator's Retry now makes
     * exactly one new connection, and then none for another quiet period; no table is created and
     * the version row stays 2. Guard: a twin on an empty schema delivers the run, and the count rose
     * with Retry now, so the proxy sees the writer's attempts.
     */
    @Test
    public void t_14_80_newerTablesStopTheTargetUntilRetryNow() throws Exception {
        String db = freshDatabase("stopped");
        pg.exec(db, "CREATE TABLE " + SCHEMA + ".bc_schema_version (version integer PRIMARY KEY)",
                "INSERT INTO " + SCHEMA + ".bc_schema_version (version) VALUES (2)");
        String guardDb = freshDatabase("stoppedguard");
        proxy = new ExportDatabaseFixtures.TcpProxy(pg.port(), ExportDatabaseFixtures.TcpProxy.Mode.UP);
        install(database("stopped", "127.0.0.1", proxy.port(), db, SCHEMA, "db"), target("running", guardDb));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "db-stopped");
        awaitCount("guard: the twin delivers", guardDb, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId);
        eventually("the target names both versions", () -> namesBothVersions(status("stopped")));
        assertEquals(ExportStatus.Kind.NOT_DELIVERED, status("stopped").getKind(), describe(status("stopped")));

        int attempts = proxy.accepted.get();
        assertTrue(attempts >= 1, "premise: the writer connected through the proxy");
        Thread.sleep(STOPPED_QUIET_MS); // bounded quiet period: proves an absence, no event can serve as a barrier
        assertEquals(attempts, proxy.accepted.get(), "a newer table version stops the target: no further connection attempt over "
                + STOPPED_QUIET_MS + " ms: " + describe(status("stopped")));
        assertTrue(namesBothVersions(status("stopped")), "the stopped target still names both versions: " + describe(status("stopped")));

        WebResponse retry = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportRetry", "target=stopped");
        assertTrue(retry.getStatusCode() < 400, "the administrator's Retry now is accepted, got " + retry.getStatusCode());
        eventually("Retry now makes a new attempt", () -> proxy.accepted.get() > attempts);
        Thread.sleep(STOPPED_QUIET_MS); // bounded quiet period, as above
        assertEquals(attempts + 1, proxy.accepted.get(), "Retry now makes exactly one new attempt, then the target is stopped again: "
                + describe(status("stopped")));
        assertTrue(namesBothVersions(status("stopped")), "after Retry now the target names both versions again: " + describe(status("stopped")));
        assertEquals(Set.of("bc_schema_version"), pg.tables(db, SCHEMA), "nothing is created next to newer tables");
        assertEquals(List.of("2"), pg.query(db, "SELECT version FROM " + SCHEMA + ".bc_schema_version").stream()
                .map(r -> r.get("version")).toList(), "the version row stays 2");
    }

    private static boolean namesBothVersions(ExportStatus s) {
        String failure = s.getLastFailure();
        return failure != null && failure.contains("tables are version 2; this plugin knows 1");
    }

    /**
     * T-14-93 (design section 11 as amended in c2ac833c: {@code bc_run} is keyed by
     * {@code (instance_id, event_id)}; "(instance_id, run_id) is indexed but not unique, since a job
     * created again reuses its run ids"; e2e-24 F-2; D-89 criterion 4 "loses nothing"): run control
     * on; a database target. A job is built, deleted, created again under the same name and built
     * again; both runs have the run id {@code reborn#1} and two lines in the run file (premise).
     * {@code bc_run} holds two rows with that run id, with two different event ids, each of which
     * {@code bc_event} holds once; the target is caught up and DELIVERING. Guard: the
     * administrator's resend of this month (which writes every event of the month again) adds no
     * row to {@code bc_run}: the same event ids are the same rows.
     */
    @Test
    public void t_14_93_aJobCreatedAgainKeepsBothRunsWithTheSameRunId() throws Exception {
        String db = freshDatabase("reborn");
        install(target("reborn-target", db));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String first = build(j, "reborn");
        awaitCount("the first run reaches bc_run", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", first);
        j.jenkins.getItemByFullName("reborn", FreeStyleProject.class).delete();
        assertNull(j.jenkins.getItemByFullName("reborn"), "premise: the job is deleted");
        String second = build(j, "reborn");
        assertEquals(first, second, "premise: the job created again reuses the run id");
        long lines = java.nio.file.Files.readAllLines(ExportFixtures.runs(thisMonth())).stream()
                .filter(l -> l.contains("\"" + first + "\"")).count();
        assertEquals(2, lines, "premise: the run file holds both runs of " + first);

        awaitCount("both runs reach bc_run", db, 2, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", first);
        awaitCaughtUp("reborn-target");
        List<Map<String, String>> rows = pg.query(db, "SELECT event_id FROM " + SCHEMA + ".bc_run WHERE run_id = ?", first);
        assertEquals(2, rows.size(), "bc_run holds both runs of " + first + ": " + rows);
        Set<String> events = new TreeSet<>();
        for (Map<String, String> row : rows) {
            assertNotNull(row.get("event_id"), "each bc_run row names its event: " + rows);
            events.add(row.get("event_id"));
            assertEquals(1, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_event WHERE event_id = ?", row.get("event_id")),
                    "bc_event holds the event of each run once: " + row);
        }
        assertEquals(2, events.size(), "the two runs are two events: " + rows);
        assertEquals(ExportStatus.Kind.DELIVERING, status("reborn-target").getKind(), describe(status("reborn-target")));

        long runRows = pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run");
        String month = StoreDataFixtures.monthName(thisMonth());
        WebResponse resend = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportResend",
                "target=reborn-target&month=" + month);
        assertTrue(resend.getStatusCode() < 400, "premise: the resend is accepted, got " + resend.getStatusCode());
        List<ChangeRecord> resendRecords = ExportFixtures.configChanges().stream()
                .filter(r -> ExportFixtures.recordText(r).contains("Record export target reborn-target: resend from " + month))
                .collect(java.util.stream.Collectors.toList());
        assertEquals(1, resendRecords.size(), "premise (design section 9, T-14-46): the resend is recorded as one CONFIG_CHANGE");
        awaitCount("guard: the resend's CONFIG_CHANGE reaches bc_change", db, 1,
                "SELECT count(*) FROM " + SCHEMA + ".bc_change WHERE change_id = ?", resendRecords.get(0).getId());
        eventually("the resend is finished", () -> {
            ExportStatus s = status("reborn-target");
            return s.isCaughtUp() && s.getKind() == ExportStatus.Kind.DELIVERING;
        });
        assertEquals(runRows, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run"), "guard: the same events again add no bc_run row");
        assertEquals(2, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", first),
                "guard: still exactly the two runs of " + first);
    }

    // ================================================================== delivery (criteria 2 and 4)

    /**
     * T-14-17 (criterion 2, design section 8 TLS modes): targets with VERIFY_FULL, VERIFY_CA and
     * REQUIRE to the embedded server, which has no TLS, never fall back to a connection without
     * TLS: each is NOT_DELIVERED and its database gets no table. Guard: a DISABLE target to the same
     * server delivers the same run.
     */
    @Test
    public void t_14_17_tlsModesNeverFallBackToPlainConnections() throws Exception {
        Map<TlsMode, String> dbs = new LinkedHashMap<>();
        List<DatabaseExportTarget> targets = new ArrayList<>();
        for (TlsMode mode : new TlsMode[] {TlsMode.VERIFY_FULL, TlsMode.VERIFY_CA, TlsMode.REQUIRE}) {
            String db = freshDatabase("tls");
            dbs.put(mode, db);
            DatabaseExportTarget t = target("tls-" + mode.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'), db);
            t.setTlsMode(mode);
            targets.add(t);
        }
        String plain = freshDatabase("plain");
        targets.add(target("plain", plain));
        install(targets.toArray(new DatabaseExportTarget[0]));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "db-tls");
        awaitCount("guard: the DISABLE target delivers", plain, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId);
        for (DatabaseExportTarget t : targets.subList(0, 3)) {
            awaitKind(t.getName(), ExportStatus.Kind.NOT_DELIVERED);
            assertTrue(pg.tables(dbs.get(t.getTlsMode()), SCHEMA).isEmpty(), t.getTlsMode() + " must never write without TLS");
        }
    }

    /**
     * T-14-26 (criterion 4, "a batch the database does not commit ... is sent again"): a target
     * reaches the database through a proxy. A first run reaches {@code bc_run}. The proxy then closes
     * every connection (the database is stopped) and a second run is made: the status is
     * NOT_DELIVERED with a last failure and a failure count, and the second run is not in
     * {@code bc_run}. The proxy forwards again: the second run arrives, the status is DELIVERING with
     * no failure in a row, and {@code bc_run} and {@code bc_event} hold each event once.
     */
    @Test
    public void t_14_26_uncommittedBatchIsSentAgainAfterTheDatabaseReturns() throws Exception {
        String db = freshDatabase("outage");
        proxy = new ExportDatabaseFixtures.TcpProxy(pg.port(), ExportDatabaseFixtures.TcpProxy.Mode.UP);
        install(database("outage", "127.0.0.1", proxy.port(), db, SCHEMA, "db"));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String first = build(j, "db-outage");
        awaitCount("the first run", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", first);
        awaitCaughtUp("outage");

        proxy.mode(ExportDatabaseFixtures.TcpProxy.Mode.DOWN);
        String second = build(j, "db-outage");
        awaitKind("outage", ExportStatus.Kind.NOT_DELIVERED);
        ExportStatus down = status("outage");
        assertNotNull(down.getLastFailure(), "the status names the failure: " + describe(down));
        assertTrue(down.getFailuresInARow() >= 1, describe(down));
        assertEquals(0, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", second), "premise: not delivered");

        proxy.mode(ExportDatabaseFixtures.TcpProxy.Mode.UP);
        awaitCount("the second run after the database returns", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", second);
        awaitCaughtUp("outage");
        assertEquals(ExportStatus.Kind.DELIVERING, status("outage").getKind(), describe(status("outage")));
        assertEquals(0, status("outage").getFailuresInARow(), describe(status("outage")));
        assertEquals(pg.count(db, "SELECT count(DISTINCT event_id) FROM " + SCHEMA + ".bc_event"),
                pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_event"), "each event is stored once");
        assertEquals(2, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run"), "each run is stored once");
    }

    // ================================================================== masking (criterion 5)

    /**
     * T-14-35 (criterion 5 for the database kind; design section 11: {@code diff} "only if the target
     * includes diffs", {@code log_tail} "only if the target includes console tails"): a description
     * change (CONFIGURE with a diff) and a failed build (incident with a log tail) reach two
     * databases. Without diffs: the {@code bc_change} row has {@code has_diff} true and no
     * {@code diff}, the {@code bc_incident} row no {@code log_tail}, and no {@code bc_event} payload
     * holds either marker. With diffs: the {@code diff} holds the description marker and
     * {@code log_tail} the console marker (guard).
     */
    @Test
    public void t_14_35_diffAndLogTailColumnsOnlyWhenEnabled() throws Exception {
        String masked = freshDatabase("masked");
        String full = freshDatabase("full");
        install(target("masked", masked), withDiffs(target("full", full)));
        String token = UUID.randomUUID().toString().replace("-", "");
        String diffMark = "DIFFMARK" + token;
        String logMark = "LOGMARK" + token;
        runControl(true);
        changeControl(true);
        FreeStyleProject job = j.createFreeStyleProject("db-diff");
        as("admin", () -> {
            job.setDescription("before the change");
            return null;
        });
        as("admin", () -> {
            job.setDescription(diffMark);
            return null;
        });
        ChangeRecord configure = FileStore.get().listChangeRecords(thisMonth()).stream()
                .filter(r -> "CONFIGURE".equals(r.getType().name()) && r.getDiff() != null && r.getDiff().contains(diffMark))
                .findFirst().orElse(null);
        assertNotNull(configure, "premise (SPEC 9): the description change is a CONFIGURE record with a diff");
        Incident incident = failingBuild(j, "db-tail", logMark);
        for (String db : new String[] {masked, full}) {
            awaitCount("the change in " + db, db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_change WHERE change_id = ?", configure.getId());
            awaitCount("the incident in " + db, db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_incident WHERE id = ?", incident.getId());
        }
        Map<String, String> change = pg.query(masked, "SELECT * FROM " + SCHEMA + ".bc_change WHERE change_id = ?", configure.getId()).get(0);
        assertEquals("t", change.get("has_diff"), "has_diff is true");
        assertNull(change.get("diff"), "without diffs the diff column stays empty");
        assertNull(pg.query(masked, "SELECT log_tail FROM " + SCHEMA + ".bc_incident WHERE id = ?", incident.getId()).get(0).get("log_tail"),
                "without console tails log_tail stays empty");
        assertEquals(0, pg.count(masked, "SELECT count(*) FROM " + SCHEMA + ".bc_event WHERE payload::text LIKE ? OR payload::text LIKE ?",
                "%" + diffMark + "%", "%" + logMark + "%"), "no stored event holds the diff or the console tail");

        String diff = pg.query(full, "SELECT diff FROM " + SCHEMA + ".bc_change WHERE change_id = ?", configure.getId()).get(0).get("diff");
        assertTrue(diff != null && diff.contains(diffMark), "guard: with diffs the diff column holds the recorded diff: " + diff);
        String tail = pg.query(full, "SELECT log_tail FROM " + SCHEMA + ".bc_incident WHERE id = ?", incident.getId()).get(0).get("log_tail");
        assertTrue(tail != null && tail.contains(logMark), "guard: with console tails log_tail holds the stored tail: " + tail);
    }

    // ================================================================== Test connection (criterion 8)

    /**
     * T-14-48 (criterion 8, "tests"; contract section 3): a GET of {@code testConnection} answers
     * 405; the Manage holder's and the reader's POSTs answer 403. The administrator's POST answers
     * {@code ok} naming the TLS mode and that there are no tables yet ("none yet"); the schema stays
     * empty and no target is saved; the answer never shows the password. Negative: with REQUIRE the
     * embedded server (no TLS) gives an {@code error}.
     */
    @Test
    public void t_14_48_testConnectionNeedsPostAndAdministerAndWritesNothing() throws Exception {
        String db = freshDatabase("probe");
        String query = "host=127.0.0.1&port=" + pg.port() + "&database=" + db + "&schema=" + SCHEMA + "&tlsMode=DISABLE&credentialsId=db";
        assertEquals(405, ChannelFixtures.getQuery(j, "admin", testConnection(), query).getStatusCode(), "Test connection requires POST");
        for (String user : new String[] {"manager", "reader"}) {
            assertEquals(403, ChannelFixtures.postQuery(j, user, testConnection(), query).getStatusCode(), user + " may not test a target");
        }
        WebResponse ok = ChannelFixtures.postQuery(j, "admin", testConnection(), query);
        String text = visible(ok.getContentAsString());
        assertEquals("ok", validationKind(ok), "the administrator's test of a reachable database is ok: " + text);
        assertTrue(lower(text).contains("disable"), "the result names the TLS mode: " + text);
        assertTrue(lower(text).contains("none yet"), "the result says there are no tables yet: " + text);
        assertFalse(ok.getContentAsString().contains(PASSWORD), "the result never shows the password");
        assertTrue(pg.tables(db, SCHEMA).isEmpty(), "Test connection writes nothing");
        assertTrue(BatchControlGlobalConfiguration.get().getExportTargets().isEmpty(), "Test connection saves no target");

        WebResponse tls = ChannelFixtures.postQuery(j, "admin", testConnection(), query.replace("tlsMode=DISABLE", "tlsMode=REQUIRE"));
        assertEquals("error", validationKind(tls), "REQUIRE against a server without TLS is an error: " + visible(tls.getContentAsString()));
    }

    // ================================================================== mapping rules (criterion 9)

    /**
     * T-14-57 (design section 11, rule 3; criterion 1 "request decisions carry the status
     * transition"): a run request created by u1 and approved by a1, one rejected by a1, one
     * cancelled by u1, a window request approved by a1, and an incident acknowledged and resolved by
     * the administrator. {@code bc_request_transition} holds, with {@code request_kind} RUN or GRANT,
     * the creation (to PENDING, actor u1) and each decision (from PENDING, actor a1 for approve and
     * reject, u1 for cancel); {@code bc_run_request} holds the approved request as EXECUTED with
     * {@code decided_by} a1 and a {@code last_event_id}; {@code bc_incident_transition} holds
     * ACKNOWLEDGED and RESOLVED by the administrator and {@code bc_incident} the status RESOLVED;
     * {@code bc_grant} names u1 as holder. Every row names the instance id.
     */
    @Test
    public void t_14_57_mappingWritesTransitionsWithTheirActors() throws Exception {
        String db = freshDatabase("mapping");
        install(target("mapping", db));
        runControl(true);
        changeControl(true);
        FreeStyleProject job = controlledJob(j, "db-map");
        String approved = runRequest(job, "to approve");
        String rejected = runRequest(job, "to reject");
        String cancelled = runRequest(job, "to cancel");
        approve(approved);
        reject(rejected);
        cancel(cancelled);
        j.waitUntilNoActivity();
        String window = grantRequest("db-map");
        Grant grant = ExportFixtures.approveGrant(window);
        Incident incident = failingBuild(j, "db-map-failing", "mapping");
        ExportFixtures.acknowledgeIncident(incident.getId());
        ExportFixtures.resolveIncident(incident.getId());
        String barrier = build(j, "db-map-barrier");
        awaitCount("the barrier", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", barrier);
        awaitCaughtUp("mapping");

        assertTransition(db, "RUN", approved, null, "PENDING", "u1");
        assertTransition(db, "RUN", approved, "PENDING", "APPROVED", "a1");
        assertTransition(db, "RUN", rejected, "PENDING", "REJECTED", "a1");
        assertTransition(db, "RUN", cancelled, "PENDING", "CANCELLED", "u1");
        assertTransition(db, "GRANT", window, "PENDING", "APPROVED", "a1");
        Map<String, String> request = pg.query(db, "SELECT * FROM " + SCHEMA + ".bc_run_request WHERE id = ?", approved).get(0);
        assertEquals(RunRequestService.get().load(approved).getStatus().name(), request.get("status"), "the current row is the stored status");
        assertEquals("EXECUTED", request.get("status"), "premise: the approved request ran");
        assertEquals("a1", request.get("decided_by"));
        assertEquals("u1", request.get("requester"));
        assertNotNull(request.get("last_event_id"), "a current row names its last event");
        assertNull(request.get("deleted_at"), "a live entity has no deleted_at");
        for (String status : new String[] {"ACKNOWLEDGED", "RESOLVED"}) {
            List<Map<String, String>> rows = pg.query(db, "SELECT actor FROM " + SCHEMA
                    + ".bc_incident_transition WHERE incident_id = ? AND status = ?", incident.getId(), status);
            assertEquals(1, rows.size(), "one " + status + " transition of the incident");
            assertEquals("admin", rows.get(0).get("actor"), status + " names the administrator");
        }
        assertEquals("RESOLVED", pg.query(db, "SELECT status FROM " + SCHEMA + ".bc_incident WHERE id = ?", incident.getId()).get(0)
                .get("status"));
        assertEquals("u1", pg.query(db, "SELECT holder FROM " + SCHEMA + ".bc_grant WHERE id = ?", grant.getId()).get(0).get("holder"));
        String instanceId = j.jenkins.getLegacyInstanceId();
        for (String table : TABLES) {
            if (!"bc_schema_version".equals(table)) {
                assertEquals(0, pg.count(db, "SELECT count(*) FROM " + SCHEMA + "." + table + " WHERE instance_id IS DISTINCT FROM ?",
                        instanceId), table + ": every row names the controller");
            }
        }
    }

    /**
     * T-14-58 (design section 11, rules 4 and 5; section 5 "Deletions that are domain changes"):
     * an activated job is deleted: its {@code bc_activation_state} row is kept with
     * {@code deleted_at} set. Another activated job is renamed: the old key's row gets
     * {@code deleted_at}, and the new key's row has {@code previous_key} = the old name. A run record
     * of M-3, exported, is then removed from Jenkins by retention (one-month period): every row of
     * every table is still there, and {@code bc_change} holds the RETENTION record. Guard: the
     * retention run did delete M-3 in Jenkins.
     */
    @Test
    public void t_14_58_deleteKeepsTheRowRenameNamesThePreviousKeyAndNothingIsDeleted() throws Exception {
        String db = freshDatabase("deletes");
        YearMonth m3 = thisMonth().minusMonths(3);
        String oldRun = pastRun("db-old", m3);
        install(target("deletes", db));
        runControl(true); // jobs created under run control start not activated, so the activations below are real (D-45)
        FreeStyleProject gone = controlledJob(j, "db-gone");
        BatchControlFixtures.activate(gone, "u1", "a1");
        FreeStyleProject moved = controlledJob(j, "db-old-name");
        BatchControlFixtures.activate(moved, "u1", "a1");
        awaitCount("the activation of db-gone", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_activation_state WHERE job_full_name = ?",
                "db-gone");
        gone.delete();
        moved.renameTo("db-new-name");
        String barrier = build(j, "db-del-barrier");
        awaitCount("the barrier", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", barrier);
        awaitCaughtUp("deletes");

        Map<String, String> deleted = pg.query(db, "SELECT * FROM " + SCHEMA + ".bc_activation_state WHERE job_full_name = ?", "db-gone")
                .get(0);
        assertNotNull(deleted.get("deleted_at"), "DELETE sets deleted_at and keeps the row");
        assertNotNull(pg.query(db, "SELECT deleted_at FROM " + SCHEMA + ".bc_activation_state WHERE job_full_name = ?", "db-old-name")
                .get(0).get("deleted_at"), "a rename deletes the old key");
        List<Map<String, String>> renamed = pg.query(db, "SELECT * FROM " + SCHEMA + ".bc_activation_state WHERE job_full_name = ?",
                "db-new-name");
        assertEquals(1, renamed.size(), "a rename writes the new key");
        assertEquals("db-old-name", renamed.get(0).get("previous_key"), "the new key names the previous one");
        assertNull(renamed.get(0).get("deleted_at"), "the new key is live");
        assertEquals(1, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", oldRun), "premise: the old run was exported");

        Map<String, List<String>> before = new LinkedHashMap<>();
        for (String table : TABLES) {
            before.put(table, pg.rows(db, SCHEMA, table, Set.of()));
        }
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRetentionMonths(1);
        cfg.save();
        retention();
        assertTrue(FileStore.get().listRunRecords(m3).isEmpty(), "guard: retention deleted M-3 in Jenkins");
        awaitCount("the RETENTION record", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_change WHERE change_type = 'RETENTION'");
        awaitCaughtUp("deletes");
        for (String table : HISTORY_TABLES) {
            List<String> after = pg.rows(db, SCHEMA, table, Set.of());
            assertTrue(after.containsAll(before.get(table)), table + ": nothing is ever deleted");
        }
        assertTrue(pg.rows(db, SCHEMA, "bc_event", Set.of()).containsAll(before.get("bc_event")), "bc_event: nothing is ever deleted");
        for (String table : CURRENT_TABLES) {
            assertTrue(pg.rows(db, SCHEMA, table, Set.of()).size() >= before.get(table).size(), table + ": no row is removed");
        }
        assertEquals(1, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", oldRun),
                "the old run stays in bc_run after Jenkins deleted it");
    }

    /**
     * T-14-59 (criterion 9, "given the same events again in any batch order and with duplicates,
     * leaves the same rows"): a workload of runs, request decisions, a grant and an incident is
     * delivered with batches of 100. The tables are read; then, with batches of 3, the
     * administrator resends from this month, which writes every event again (duplicates) in other
     * batches, plus a snapshot of each entity. Afterwards: {@code bc_run}, {@code bc_change} and
     * {@code bc_incident_transition} are identical; {@code bc_request_transition} and
     * {@code bc_event} are identical outside the snapshot events; every current table is identical
     * apart from {@code last_event_id} and {@code last_event_at}; {@code bc_source} apart from
     * {@code last_seen_at}. The resend itself is recorded as one CONFIG_CHANGE (design section 9;
     * T-14-46), a new change record that is exported like any other: its {@code bc_change} row and
     * its {@code bc_event} row are the only rows the comparison leaves out, and they are the only
     * difference (matrix note 409). Guard: the resend did write: {@code bc_event} gained snapshot
     * events, and the resend's record arrived once.
     */
    @Test
    public void t_14_59_sameEventsAgainInOtherBatchesLeaveTheSameRows() throws Exception {
        String db = freshDatabase("replay");
        install(target("replay", db));
        runControl(true);
        changeControl(true);
        FreeStyleProject job = controlledJob(j, "db-replay");
        for (int i = 0; i < 3; i++) {
            build(j, "db-replay-run");
        }
        String approved = runRequest(job, "replay approve");
        approve(approved);
        reject(runRequest(job, "replay reject"));
        j.waitUntilNoActivity();
        ExportFixtures.approveGrant(grantRequest("db-replay"));
        Incident incident = failingBuild(j, "db-replay-failing", "replay");
        ExportFixtures.acknowledgeIncident(incident.getId());
        String barrier = build(j, "db-replay-barrier");
        awaitCount("the barrier", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", barrier);
        awaitCaughtUp("replay");

        Map<String, List<String>> first = snapshotOfTables(db);
        long snapshots = pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_event WHERE event_id LIKE 'snapshot/%'");
        rowTunables.exporter("batchSize", "3");
        String month = StoreDataFixtures.monthName(thisMonth());
        WebResponse resend = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportResend",
                "target=replay&month=" + month);
        assertTrue(resend.getStatusCode() < 400, "premise: the resend is accepted, got " + resend.getStatusCode());
        awaitCount("guard: the resend writes snapshot events", db, snapshots + 1,
                "SELECT count(*) FROM " + SCHEMA + ".bc_event WHERE event_id LIKE 'snapshot/%'");
        List<ChangeRecord> resendRecords = ExportFixtures.configChanges().stream()
                .filter(r -> ExportFixtures.recordText(r).contains("Record export target replay: resend from " + month))
                .collect(java.util.stream.Collectors.toList());
        assertEquals(1, resendRecords.size(), "premise (design section 9, T-14-46): the resend is recorded as one CONFIG_CHANGE: "
                + resendRecords.stream().map(ExportFixtures::recordText).toList());
        String resendId = resendRecords.get(0).getId();
        awaitCount("the resend's CONFIG_CHANGE reaches bc_change", db, 1,
                "SELECT count(*) FROM " + SCHEMA + ".bc_change WHERE change_id = ?", resendId);
        eventually("the resend is finished", () -> {
            ExportStatus s = status("replay");
            return s.isCaughtUp() && s.getKind() == ExportStatus.Kind.DELIVERING;
        });
        List<Map<String, String>> resendRows = pg.query(db, "SELECT event_id FROM " + SCHEMA + ".bc_change WHERE change_id = ?", resendId);
        assertEquals(1, resendRows.size(), "the resend's record is stored once: " + resendRows);
        String resendEvent = resendRows.get(0).get("event_id");
        assertNotNull(resendEvent, "the resend's bc_change row names its event");

        Map<String, List<String>> second = snapshotOfTables(db);
        second.put("bc_change", withoutTheOneRowHolding(second.get("bc_change"), "change_id=" + resendId + "|",
                "bc_change: the resend's CONFIG_CHANGE"));
        second.put("bc_event", withoutTheOneRowHolding(second.get("bc_event"), "event_id=" + resendEvent + "|",
                "bc_event: the event of the resend's CONFIG_CHANGE"));
        for (Map.Entry<String, List<String>> e : first.entrySet()) {
            assertEquals(e.getValue(), second.get(e.getKey()), e.getKey() + " must hold the same rows after the same events again"
                    + " (the resend's own CONFIG_CHANGE left out)");
        }
    }

    // ------------------------------------------------------------------ helpers

    private static String testConnection() {
        return "descriptorByName/" + ExportFixtures.DATABASE_TYPE + "/testConnection";
    }

    private static void assertTransition(String db, String kind, String id, String from, String to, String actor) throws Exception {
        List<Map<String, String>> rows = pg.query(db, "SELECT * FROM " + SCHEMA + ".bc_request_transition WHERE request_id = ? AND to_status = ?"
                + (from == null ? " AND from_status IS NULL" : " AND from_status = '" + from + "'"), id, to);
        assertEquals(1, rows.size(), "one transition of " + id + " " + from + " -> " + to + " in bc_request_transition; all of it: "
                + pg.query(db, "SELECT * FROM " + SCHEMA + ".bc_request_transition WHERE request_id = ?", id));
        assertEquals(kind, rows.get(0).get("request_kind"), "request_kind");
        assertEquals(actor, rows.get(0).get("actor"), "the actor of " + id + " " + from + " -> " + to);
        assertNotNull(rows.get(0).get("event_id"), "a transition row names its event");
    }

    /**
     * {@code rows} without the one row that holds {@code needle} (a {@code column=value|} cell of
     * {@link ExportDatabaseFixtures.Pg#rows}); fails unless exactly one row holds it.
     */
    private static List<String> withoutTheOneRowHolding(List<String> rows, String needle, String what) {
        List<String> holding = rows.stream().filter(r -> r.contains(needle)).toList();
        assertEquals(1, holding.size(), what + " is exactly one row: " + holding);
        List<String> rest = new ArrayList<>(rows);
        rest.remove(holding.get(0));
        return rest;
    }

    /** The rows that the same events again must leave unchanged (see T-14-59). */
    private static Map<String, List<String>> snapshotOfTables(String db) throws Exception {
        Map<String, List<String>> out = new LinkedHashMap<>();
        Set<String> none = Set.of();
        Set<String> lastEvent = Set.of("last_event_id", "last_event_at");
        out.put("bc_run", pg.rows(db, SCHEMA, "bc_run", none));
        out.put("bc_change", pg.rows(db, SCHEMA, "bc_change", none));
        out.put("bc_incident_transition", pg.rows(db, SCHEMA, "bc_incident_transition", none));
        out.put("bc_request_transition", pg.rows(db, SCHEMA, "bc_request_transition", none, "event_id NOT LIKE 'snapshot/%'"));
        out.put("bc_event", pg.rows(db, SCHEMA, "bc_event", none, "event_id NOT LIKE 'snapshot/%'"));
        for (String table : CURRENT_TABLES) {
            out.put(table, pg.rows(db, SCHEMA, table, lastEvent));
        }
        out.put("bc_source", pg.rows(db, SCHEMA, "bc_source", Set.of("last_seen_at")));
        out.put("bc_schema_version", pg.rows(db, SCHEMA, "bc_schema_version", none));
        return out;
    }
}
