package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.ops.export.ExportPositionLostMonitor;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.CURRENT_TABLES;
import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.TABLES;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.adminFormTargets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.configChanges;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.copies;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.crafted;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.database;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.lineHash;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.linesWithOffsets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.recordText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.stored;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withExportTargets;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A database target whose connection and credential change keeps its cursors (SPEC item 14, D-89
 * criteria 3 and 7; docs/DESIGN-RECORD-EXPORT.md section 8 "Changing an existing target: Changing
 * the connection, the URL, a credential or the categories keeps the cursors" and "Recording", section
 * 9 "Applied once" and "A new target starts at its start point"). Matrix row T-14-96 (note 415), the
 * database twin of the webhook row T-14-90, for the gap note 414 found: e2e-32 never compares a
 * database target's cursor across a change.
 *
 * <p>The class's embedded PostgreSQL runs with TLS ({@link ExportDatabaseFixtures.Pg#startWithTls()}),
 * so the TLS mode can change from {@code DISABLE} to {@code REQUIRE} and the target still delivers.
 * The two {@code verify} modes cannot be used here (the self-signed certificate is not in the
 * controller's trust store); e2e-32 covers them against a real server. The target reaches the
 * server through a {@link ExportDatabaseFixtures.SniffingProxy}, which keeps what the client sent,
 * so a connection without TLS is told apart from one with TLS by what crossed the wire in clear.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 6, 8, 9 and 11
 * (the writer's rights as amended in c2ac833c) and matrix notes 412 and 414; no src/main knowledge.
 */
@WithJenkins
public class ExportTargetChangeTest {

    static final String PASSWORD = "pg-pass-" + UUID.randomUUID().toString().replace("-", "");

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportDatabaseFixtures.Pg pg;

    private JenkinsRule j;
    private ExportDatabaseFixtures.SniffingProxy sniffer;

    @BeforeAll
    public static void startPostgres() throws Exception {
        CLASS_TUNABLES.fast();
        pg = ExportDatabaseFixtures.Pg.startWithTls();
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
        ExportDatabaseFixtures.databaseCredential("db-owner", "postgres", PASSWORD);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (sniffer != null) {
            sniffer.close();
        }
    }

    /**
     * T-14-96 (design section 8 "Changing the connection ... a credential ... keeps the cursors",
     * "A save that changes a target writes CONFIG_CHANGE (D-52) with field names only"; section 9
     * "Applied once", "A new target starts at its start point"; D-89 criteria 3 and 7; note 414's
     * gap). One database, two schemas whose tables a superuser target made and that are then
     * emptied (premise: the 13 tables, no row but the table version, no sequence), and two roles
     * with design section 11's writer rights, the first on the old schema only and the second on
     * the new one only (premise: the same list of rights). A target with the default start point
     * (everything retained), {@code DISABLE} and the first role delivers a rejected request and a
     * run to the old schema (caught up), through the sniffing proxy (guard: the run's job name and
     * the role crossed the wire in clear).
     *
     * <p>The administrator's page save changes the schema to the new one, the TLS mode to
     * {@code REQUIRE} and the credential to the second role's, and nothing else (premise: the stored
     * target differs in exactly these three values). It writes one CONFIG_CHANGE by {@code admin}
     * that names the target and the fields {@code schema}, {@code tlsMode} and
     * {@code credentialsId}, no other field ({@code host}, {@code port}, {@code database},
     * categories, diffs, start point, {@code enabled}; the kind in "database target" is no field)
     * and no value. Then a run.
     *
     * <p>The new schema receives exactly the run and change records appended after the save, and
     * every event it holds is a line at or after the position each stream file had at the save: no
     * event the old schema has, no snapshot (the start point is not applied again), and in
     * {@code bc_run} only the new run. The old schema receives nothing after the save. The target is
     * DELIVERING, caught up, with no failure in a row and no lost position. The new rows prove the
     * new credential (the first role has no right on the new schema), and the new run's job name, the
     * new schema and the new role never crossed the wire in clear, which proves TLS (premise:
     * the target's traffic went through the proxy after the save).
     *
     * <p>Guard: renaming the target, in a separate save, makes a new target, which starts at its
     * start point (design section 9's table: the {@code runs} and {@code changes} cursors at the
     * beginning of the oldest retained month, a snapshot pass of every stored entity; the outbox
     * cursor where the outbox stood, so older entity lines come as snapshots): the new schema then
     * receives every run and change record the old schema had, the first run among them, and a
     * snapshot of the rejected request.
     */
    @Test
    public void t_14_96_changedDatabaseConnectionAndCredentialKeepTheCursors() throws Exception {
        String tok = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String oldSchema = "bc_old_" + tok;
        String newSchema = "bc_new_" + tok;
        String oldRole = "bc_keep_old_" + tok;
        String newRole = "bc_keep_new_" + tok;
        String oldCredential = "keep-old-" + tok;
        String newCredential = "keep-new-" + tok;
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String db = pg.newDatabase("moved");
        pg.exec(db, "CREATE SCHEMA " + oldSchema, "CREATE SCHEMA " + newSchema);
        emptyTables(db, oldSchema, newSchema);
        writerRole(db, oldSchema, oldRole, oldCredential);
        writerRole(db, newSchema, newRole, newCredential);
        assertEquals(grants(db, oldSchema, oldRole), grants(db, newSchema, newRole),
                "premise: both roles hold the same rights, each on its own schema");
        assertFalse(usage(db, oldRole, newSchema), "premise: the first role has no right on the new schema");
        assertFalse(usage(db, newRole, oldSchema), "premise: the second role has no right on the old schema");
        sniffer = new ExportDatabaseFixtures.SniffingProxy(pg.port());

        install(database("keeper", "127.0.0.1", sniffer.port(), db, oldSchema, oldCredential));
        String request = rejectedRequest("keeper-batch");
        String first = build(j, "keeper-first");
        awaitCount("the first run reaches the old schema", db, 1, "SELECT count(*) FROM " + oldSchema + ".bc_run WHERE run_id = ?", first);
        awaitCount("the request's two transitions reach the old schema", db, 2,
                "SELECT count(*) FROM " + oldSchema + ".bc_request_transition WHERE request_id = ?", request);
        awaitCaughtUp("keeper");
        assertTrue(sniffer.clientsSent("keeper-first") && sniffer.clientsSent(oldRole),
                "guard: with DISABLE the target's statements and login cross the wire in clear text");

        List<JSONObject> items = adminFormTargets(j); // an unchanged save writes nothing (D-52)
        awaitCaughtUp("keeper");
        assertEquals(0, pg.count(db, "SELECT count(*) FROM " + newSchema + ".bc_event"), "premise: the new schema is empty before the save");
        Set<String> oldIds = eventIds(db, oldSchema);
        String month = StoreDataFixtures.monthName(thisMonth());
        Map<String, Path> files = new LinkedHashMap<>();
        files.put("runs", ExportFixtures.runs(thisMonth()));
        files.put("changes", ExportFixtures.changes(thisMonth()));
        files.put("entities", ExportFixtures.outbox(thisMonth()));
        Map<String, Long> ends = new LinkedHashMap<>();
        for (Map.Entry<String, Path> f : files.entrySet()) {
            ends.put(f.getKey(), Files.isRegularFile(f.getValue()) ? Files.size(f.getValue()) : 0L);
        }
        List<String> storedBefore = stored();
        assertEquals(1, storedBefore.size(), "premise: one stored target: " + storedBefore);
        String expected = storedBefore.get(0).replace("|schema=" + oldSchema + "|", "|schema=" + newSchema + "|")
                .replace("|tlsMode=DISABLE|", "|tlsMode=REQUIRE|").replace("|credentialsId=" + oldCredential, "|credentialsId=" + newCredential);
        int before = configChanges().size();
        sniffer.clear();
        ExportFixtures.Saved changed = crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(items);
            for (JSONObject item : copy) {
                if ("keeper".equals(item.optString("name"))) {
                    item.put("schema", newSchema);
                    item.put("tlsMode", "REQUIRE");
                    item.put("credentialsId", newCredential);
                }
            }
            return withExportTargets(f, copy);
        });
        ChannelFixtures.assertSaved(changed.answer, "premise: the administrator's save goes through");
        assertEquals(List.of(expected), stored(), "premise: the save changed the schema, the TLS mode and the credential, and nothing else");

        List<ChangeRecord> all = configChanges();
        List<ChangeRecord> fresh = new ArrayList<>(all.subList(before, all.size()));
        String texts = fresh.stream().map(ExportFixtures::recordText).collect(Collectors.joining("\n"));
        assertEquals(1, fresh.size(), "the save writes one CONFIG_CHANGE (D-52): " + texts);
        assertEquals("admin", fresh.get(0).getUser(), "the record names the administrator: " + texts);
        String text = recordText(fresh.get(0));
        assertTrue(text.contains("keeper"), "the record names the target: " + text);
        for (String field : List.of("schema", "tlsMode", "credentialsId")) {
            assertTrue(word(field).matcher(text).find(), "the record names the changed field " + field + ": " + text);
        }
        String fieldsOnly = Pattern.compile("(?i)database target").matcher(text).replaceAll("target"); // the kind, no field
        for (String field : List.of("host", "port", "database", "categories", "includeDiffs", "include diffs", "startPoint", "start point",
                "startMonth", "enabled", "signingCredentialsId")) {
            assertFalse(word(field).matcher(fieldsOnly).find(), "the record names only the changed fields, not " + field + ": " + text);
        }
        for (String value : List.of(oldSchema, newSchema, oldCredential, newCredential, oldRole, newRole, db, "127.0.0.1",
                String.valueOf(sniffer.port()), "DISABLE", "REQUIRE", "ALL_RETAINED")) {
            assertFalse(word(value).matcher(text).find(), "a CONFIG_CHANGE holds field names only, never the value " + value + ": " + text);
        }

        String second = build(j, "keeper-second");
        awaitCount("the second run reaches the new schema", db, 1, "SELECT count(*) FROM " + newSchema + ".bc_run WHERE run_id = ?", second);
        awaitCaughtUp("keeper");
        ExportStatus s = status("keeper");
        assertEquals(ExportStatus.Kind.DELIVERING, s.getKind(), "the target delivers again after the save: " + describe(s));
        assertEquals(0, s.getFailuresInARow(), "no batch is failing: " + describe(s));
        assertNull(s.getPositionLostFrom(), "a changed connection is no lost position: " + describe(s));
        assertFalse(ExtensionList.lookupSingleton(ExportPositionLostMonitor.class).isActivated(), "the position-lost monitor stays off");

        Set<String> newIds = eventIds(db, newSchema);
        for (String id : newIds) {
            assertFalse(id.startsWith("snapshot/"), "no snapshot pass: the start point is not applied again: " + id + " in " + newIds);
            assertFalse(oldIds.contains(id), "nothing the old schema has is sent again: " + id + " in " + newIds);
            Matcher position = ExportFixtures.STREAM_EVENT_ID.matcher(id);
            assertTrue(position.matches(), "every event of the new schema is a stream line: " + id);
            assertEquals(month, position.group(2), "every event of the new schema is a line of this month: " + id);
            assertTrue(Long.parseLong(position.group(3)) >= ends.get(position.group(1)), "every event of the new schema is a line appended after"
                    + " the save: " + id + " (the " + position.group(1) + " file ended at " + ends.get(position.group(1)) + ")");
        }
        Set<String> appended = new TreeSet<>();
        for (String stream : List.of("runs", "changes")) {
            for (Map.Entry<Long, String> line : linesWithOffsets(files.get(stream)).entrySet()) {
                if (line.getKey() >= ends.get(stream)) {
                    appended.add(stream + "/" + month + "/" + String.format(java.util.Locale.ROOT, "%012d", line.getKey()) + "-"
                            + lineHash(line.getValue()));
                }
            }
        }
        assertEquals(appended, newIds.stream().filter(id -> id.startsWith("runs/") || id.startsWith("changes/"))
                .collect(Collectors.toCollection(TreeSet::new)), "the new schema holds every run and change record appended after the save");
        assertEquals(List.of(second), runIds(db, newSchema), "bc_run of the new schema holds the new run only, no earlier run");
        assertEquals(oldIds, eventIds(db, oldSchema), "the old schema receives nothing after the save");
        assertTrue(sniffer.clientBytes() > 0, "premise: after the save the target still connects through the same host and port");
        for (String clear : List.of("keeper-second", newSchema, newRole)) {
            assertFalse(sniffer.clientsSent(clear), "with REQUIRE nothing crosses the wire in clear text, not " + clear);
        }

        // Guard: a rename is a new target, which starts at its start point (everything retained).
        List<JSONObject> current = adminFormTargets(j);
        ExportFixtures.Saved renamed = crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(current);
            for (JSONObject item : copy) {
                if ("keeper".equals(item.optString("name"))) {
                    item.put("name", "keeper-renamed");
                }
            }
            return withExportTargets(f, copy);
        });
        ChannelFixtures.assertSaved(renamed.answer, "premise: the administrator's rename goes through");
        assertEquals(List.of(expected.replace("|name=keeper|", "|name=keeper-renamed|")), stored(), "premise: the save changed the name only");
        awaitCount("guard: the renamed target sends the first run to the new schema", db, 1,
                "SELECT count(*) FROM " + newSchema + ".bc_run WHERE run_id = ?", first);
        awaitCaughtUp("keeper-renamed");
        Set<String> afterRename = eventIds(db, newSchema);
        Set<String> missing = oldIds.stream().filter(id -> (id.startsWith("runs/") || id.startsWith("changes/")) && !afterRename.contains(id))
                .collect(Collectors.toCollection(TreeSet::new));
        assertTrue(missing.isEmpty(), "guard: the renamed target sends every run and change record the old schema had: missing " + missing);
        assertTrue(afterRename.stream().anyMatch(id -> id.startsWith("snapshot/") && id.contains("/" + request + "/")),
                "guard: the renamed target's snapshot pass sends the stored request " + request + ": " + afterRename);
        assertEquals(ExportStatus.Kind.DELIVERING, status("keeper-renamed").getKind(), describe(status("keeper-renamed")));
    }

    // ------------------------------------------------------------------ helpers

    /**
     * A superuser target per schema creates the tables and delivers a run there; both are removed;
     * then every row is deleted but the table version (premise: the 13 tables of design section 11,
     * no sequence, the version row kept).
     */
    private void emptyTables(String db, String... schemas) throws Exception {
        List<io.jenkins.plugins.batchcontrol.ops.export.ExportTarget> makers = new ArrayList<>();
        for (int k = 0; k < schemas.length; k++) {
            makers.add(database("maker-" + k, "127.0.0.1", pg.port(), db, schemas[k], "db-owner"));
        }
        install(makers.toArray(new io.jenkins.plugins.batchcontrol.ops.export.ExportTarget[0]));
        String made = build(j, "maker-run");
        for (int k = 0; k < schemas.length; k++) {
            awaitCount("premise: the tables of " + schemas[k] + " exist and hold a run", db, 1,
                    "SELECT count(*) FROM " + schemas[k] + ".bc_run WHERE run_id = ?", made);
            awaitCaughtUp("maker-" + k);
        }
        install();
        for (String schema : schemas) {
            assertEquals(new TreeSet<>(TABLES), pg.tables(db, schema), "premise: the 13 tables of design section 11 in " + schema);
            assertEquals(0, pg.count(db, "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                    + " WHERE n.nspname = ? AND c.relkind = 'S'", schema), "premise: no sequence, so design 11's list of rights is complete");
            String rows = TABLES.stream().filter(t -> !"bc_schema_version".equals(t)).map(t -> schema + "." + t).collect(Collectors.joining(", "));
            pg.exec(db, "SET lock_timeout = '20s'", "TRUNCATE " + rows);
            assertEquals(0, pg.count(db, "SELECT count(*) FROM " + schema + ".bc_event"), "premise: " + schema + " holds no event");
            assertTrue(pg.count(db, "SELECT count(*) FROM " + schema + ".bc_schema_version") > 0, "premise: " + schema + " keeps its version");
        }
    }

    /**
     * A login role with exactly design section 11's writer rights (as amended in c2ac833c, the list
     * of T-14-94) on {@code schema}, and a credential {@code credentialsId} for it.
     */
    private static void writerRole(String db, String schema, String role, String credentialsId) throws Exception {
        List<String> grants = new ArrayList<>();
        grants.add("CREATE ROLE " + role + " LOGIN");
        grants.add("GRANT USAGE ON SCHEMA " + schema + " TO " + role);
        for (String table : TABLES) {
            grants.add("GRANT SELECT ON " + schema + "." + table + " TO " + role);
            if (!"bc_schema_version".equals(table)) {
                grants.add("GRANT INSERT ON " + schema + "." + table + " TO " + role);
            }
        }
        List<String> current = new ArrayList<>(CURRENT_TABLES);
        current.add("bc_source"); // design 11: bc_source is a current table
        grants.add("GRANT UPDATE ON " + current.stream().map(t -> schema + "." + t).collect(Collectors.joining(", ")) + " TO " + role);
        pg.exec(db, grants.toArray(new String[0]));
        ExportDatabaseFixtures.databaseCredential(credentialsId, role, PASSWORD);
    }

    /** The table rights of {@code role} on {@code schema}, as {@code table:PRIVILEGE}. */
    private static Set<String> grants(String db, String schema, String role) throws SQLException {
        Set<String> out = pg.query(db, "SELECT table_name, privilege_type FROM information_schema.role_table_grants"
                + " WHERE grantee = ? AND table_schema = ?", role, schema).stream()
                .map(row -> row.get("table_name") + ":" + row.get("privilege_type")).collect(Collectors.toCollection(TreeSet::new));
        assertFalse(out.isEmpty(), "premise: " + role + " holds rights on " + schema);
        assertTrue(usage(db, role, schema), "premise: " + role + " may use " + schema);
        return out;
    }

    private static boolean usage(String db, String role, String schema) throws SQLException {
        return "t".equals(pg.query(db, "SELECT has_schema_privilege(?, ?, 'USAGE') AS u", role, schema).get(0).get("u"));
    }

    /** A run request of u1 for a new approval-required job, rejected by a1; returns its id. */
    private String rejectedRequest(String jobName) throws Exception {
        FreeStyleProject job = ExportFixtures.controlledJob(j, jobName);
        String request = ExportFixtures.runRequest(job, "target change row");
        ExportFixtures.reject(request);
        return request;
    }

    private static Set<String> eventIds(String db, String schema) throws SQLException {
        return pg.query(db, "SELECT event_id FROM " + schema + ".bc_event").stream().map(row -> row.get("event_id"))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static List<String> runIds(String db, String schema) throws SQLException {
        return pg.query(db, "SELECT run_id FROM " + schema + ".bc_run ORDER BY run_id").stream().map(row -> row.get("run_id"))
                .collect(Collectors.toList());
    }

    /** {@code text} as a whole word or name, in any letter case. */
    private static Pattern word(String text) {
        return Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(text) + "(?![A-Za-z0-9_])");
    }

    private static void awaitCount(String what, String db, long min, String sql, Object... args) throws InterruptedException {
        eventually(what, () -> {
            try {
                return pg.count(db, sql, args) >= min;
            } catch (SQLException e) {
                return false;
            }
        });
    }
}
