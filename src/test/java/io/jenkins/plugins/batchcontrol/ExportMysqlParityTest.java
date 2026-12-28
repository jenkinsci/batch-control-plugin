package io.jenkins.plugins.batchcontrol;

import hudson.model.Cause;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.TextParameterDefinition;
import hudson.model.TextParameterValue;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.ExportTarget;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.TABLES;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.approve;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.as;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.changeControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.failingBuild;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.grantRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withDiffs;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.ADMIN;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.KEY_HASH_COLUMN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Both database kinds give the same rows (docs/DESIGN-RECORD-EXPORT.md section 11a: "the same 13
 * tables, with the same names, columns" and "U+0000 as U+FFFD, as for PostgreSQL, so both kinds give
 * the same rows"; section 11 mapping rules; SPEC item 14, D-89 criterion 9). Matrix row T-14-106
 * (note 416).
 *
 * <p>One embedded PostgreSQL and one embedded MariaDB serve the class. A PostgreSQL target and a
 * MySQL / MariaDB target, both with diffs, are added together before any entity exists (so neither
 * sends a snapshot), and one workload fills every table. The rows are then compared column by column,
 * each value read in the form its PostgreSQL column type gives it: {@code timestamptz} as an instant
 * in microseconds (MySQL's {@code DATETIME(6)} read as UTC), {@code jsonb} and arrays as parsed JSON
 * with sorted keys (MySQL's {@code JSON}), booleans as true or false ({@code 0}/{@code 1} on MySQL),
 * numbers as decimals, text as text. Left out are the columns each database fills when it writes
 * ({@code bc_event.written_at}, {@code bc_source.first_seen_at} and {@code last_seen_at}) and
 * MySQL's own key hash column {@value ExportMysqlFixtures#KEY_HASH_COLUMN}.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 11 and 11a, docs/SPEC.md item 14 (D-89) and
 * the frozen D-89 contract (section 12); no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlParityTest {

    static final String SCHEMA = "batch_control";

    /** U+0000, which design 11 rule 6 writes as U+FFFD in both kinds. */
    static final String NUL = "\u0000";

    /** U+FFFD. */
    static final String REPLACEMENT = "�";

    /** U+1F600, a character of four UTF-8 bytes (MySQL's {@code utf8mb3} cannot hold it). */
    static final String FOUR_BYTES = new String(Character.toChars(0x1F600));

    /** The columns each database fills itself when it writes a row. */
    static final Map<String, Set<String>> WRITE_TIME = Map.of("bc_event", Set.of("written_at"), "bc_source",
            Set.of("first_seen_at", "last_seen_at"));

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportMysqlFixtures.Mdb mdb;
    private static ExportDatabaseFixtures.Pg pg;

    private JenkinsRule j;

    @BeforeAll
    public static void startServers() throws Exception {
        CLASS_TUNABLES.fast();
        mdb = ExportMysqlFixtures.Mdb.start(ExportMysqlParityTest.class);
        pg = ExportDatabaseFixtures.Pg.start();
    }

    @AfterAll
    public static void stopServers() throws Exception {
        CLASS_TUNABLES.restore();
        try {
            if (pg != null) {
                pg.close();
            }
        } finally {
            if (mdb != null) {
                mdb.close();
            }
        }
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        ExportFixtures.secure(j);
        ExportDatabaseFixtures.databaseCredential("pg", "postgres", "parity-unused-password");
        ExportDatabaseFixtures.databaseCredential("my", ADMIN, mdb.adminPassword());
    }

    /**
     * T-14-106 (design 11a; design 11 rules 1-6; D-89 criterion 9): with run control on, a
     * PostgreSQL target and a MySQL / MariaDB target, both from everything retained and with diffs,
     * are added together. The workload: an activated job renamed; change control on; an activation
     * by request; a run request approved (its run
     * executes) whose reason holds U+1F600; a run request rejected; a build of a job with a String
     * parameter {@code P = "a<U+0000>b"} and a Text parameter {@code T = "c<U+1F600>d"}; a
     * description change (CONFIGURE with a diff); a permission window requested and approved; a failed
     * build (incident) acknowledged; a barrier build. Premise: every table
     * of PostgreSQL holds a row. Then:
     * <ul>
     *   <li>each MySQL table has the PostgreSQL table's columns, plus at most
     *   {@value ExportMysqlFixtures#KEY_HASH_COLUMN};</li>
     *   <li>each of the 13 tables holds the same rows in both, column by column, apart from the
     *   write-time columns;</li>
     *   <li>MySQL's {@code bc_run} row of the parameterised build has {@code P = "a<U+FFFD>b"} and
     *   {@code T = "c<U+1F600>d"}, and the approved request's {@code bc_run_request.reason} holds
     *   U+1F600 (four-byte characters are kept);</li>
     *   <li>both targets are DELIVERING and caught up, with no failure in a row.</li>
     * </ul>
     */
    @Test
    public void t_14_106_bothDatabaseKindsHoldTheSameRows() throws Exception {
        String pgDb = pg.newDatabase("parity");
        pg.exec(pgDb, "CREATE SCHEMA " + SCHEMA);
        String myDb = mdb.newDatabase("parity");
        runControl(true);
        ExportTarget pgTarget = withDiffs(ExportFixtures.database("pg-side", "127.0.0.1", pg.port(), pgDb, SCHEMA, "pg"));
        ExportTarget myTarget = withDiffs(ExportMysqlFixtures.mysql("my-side", "127.0.0.1", mdb.port(), myDb, "my"));
        install(pgTarget, myTarget);

        FreeStyleProject renamed = controlledJob(j, "par-old-name");
        BatchControlFixtures.activate(renamed, "u1", "a1");
        renamed.renameTo("par-new-name"); // before change control is on, which may hold a rename back
        changeControl(true);
        FreeStyleProject job = controlledJob(j, "par-job");
        BatchControlFixtures.activate(job, "u1", "a1");
        String approved = runRequest(job, "parity approve " + FOUR_BYTES);
        approve(approved);
        j.waitUntilNoActivity();
        reject(runRequest(job, "parity reject"));
        FreeStyleProject parameterised = parameterised("par-param");
        FreeStyleBuild withNul = buildWith(parameterised, "a" + NUL + "b", "c" + FOUR_BYTES + "d");
        String nulRun = "par-param#" + withNul.getNumber();
        FreeStyleProject described = j.createFreeStyleProject("par-desc");
        as("admin", () -> {
            described.setDescription("before the parity change");
            return null;
        });
        as("admin", () -> {
            described.setDescription("after the parity change");
            return null;
        });
        ExportFixtures.approveGrant(grantRequest("par-job"));
        Incident incident = failingBuild(j, "par-fail", "parity console line");
        ExportFixtures.acknowledgeIncident(incident.getId());
        String barrier = build(j, "par-barrier");

        eventually("the barrier reaches PostgreSQL", () -> pgCount(pgDb, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", barrier) == 1);
        eventually("the barrier reaches MariaDB", () -> myCount(myDb, "SELECT count(*) FROM bc_run WHERE run_id = ?", barrier) == 1);
        awaitCaughtUp("pg-side");
        awaitCaughtUp("my-side");

        for (String table : TABLES) {
            assertTrue(pg.count(pgDb, "SELECT count(*) FROM " + SCHEMA + "." + table) > 0, "premise: the workload fills " + table);
        }
        for (String table : TABLES) {
            Map<String, String> types = pgTypes(pgDb, table);
            Set<String> mysqlColumns = new TreeSet<>(mdb.columns(myDb, table));
            mysqlColumns.remove(KEY_HASH_COLUMN);
            assertEquals(new TreeSet<>(types.keySet()), mysqlColumns, table + ": MySQL has PostgreSQL's columns (plus at most "
                    + KEY_HASH_COLUMN + ")");
            Set<String> excluded = WRITE_TIME.getOrDefault(table, Set.of());
            List<String> pgRows = pgRows(pgDb, table, types, excluded);
            List<String> myRows = myRows(myDb, table, types, excluded);
            assertEquals(pgRows, myRows, table + ": both kinds hold the same rows");
        }

        Map<String, Object> parameters = jsonObject(mdb.query(myDb, "SELECT parameters FROM bc_run WHERE run_id = ?", nulRun).get(0).get("parameters"));
        assertEquals("a" + REPLACEMENT + "b", parameters.get("P"), "U+0000 is written as U+FFFD: " + parameters);
        assertEquals("c" + FOUR_BYTES + "d", parameters.get("T"), "a four-byte character is kept: " + parameters);
        String reason = mdb.query(myDb, "SELECT reason FROM bc_run_request WHERE id = ?", approved).get(0).get("reason");
        assertEquals("parity approve " + FOUR_BYTES, reason, "a four-byte character in a reason is kept");
        for (String name : new String[] {"pg-side", "my-side"}) {
            ExportStatus s = status(name);
            assertEquals(ExportStatus.Kind.DELIVERING, s.getKind(), name + ": " + describe(s));
            assertEquals(0, s.getFailuresInARow(), name + ": no batch failed: " + describe(s));
        }
    }

    // ------------------------------------------------------------------ the workload

    private FreeStyleProject parameterised(String name) throws Exception {
        FreeStyleProject job = BatchControlFixtures.uncontrolled(j.createFreeStyleProject(name));
        job.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("P", ""), new TextParameterDefinition("T", "", "")));
        BatchControlFixtures.activateAsAdmin(job); // created under run control: not activated until then (D-45; note 109)
        return job;
    }

    private FreeStyleBuild buildWith(FreeStyleProject job, String p, String t) throws Exception {
        FreeStyleBuild b;
        try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
            b = j.assertBuildStatusSuccess(job.scheduleBuild2(0, new Cause.UserIdCause("admin"),
                    new ParametersAction(new StringParameterValue("P", p), new TextParameterValue("T", t))));
        }
        j.waitUntilNoActivity(); // listeners that store the run record run when the build is finalized
        ParametersAction premise = b.getAction(ParametersAction.class);
        assertNotNull(premise, "premise: the build has its parameters");
        assertEquals(p, premise.getParameter("P").getValue(), "premise: Jenkins kept the String parameter as given");
        return b;
    }

    private static long pgCount(String db, String sql, Object... args) {
        try {
            return pg.count(db, sql, args);
        } catch (SQLException e) {
            return -1;
        }
    }

    private static long myCount(String db, String sql, Object... args) {
        try {
            return mdb.count(db, sql, args);
        } catch (SQLException e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ reading both sides alike

    /** The columns of a PostgreSQL table and their {@code information_schema} data types. */
    private static Map<String, String> pgTypes(String db, String table) throws SQLException {
        Map<String, String> out = new TreeMap<>();
        for (Map<String, String> row : pg.query(db, "SELECT column_name AS c, data_type AS t FROM information_schema.columns"
                + " WHERE table_schema = ? AND table_name = ?", SCHEMA, table)) {
            out.put(row.get("c"), row.get("t"));
        }
        assertFalse(out.isEmpty(), "premise: PostgreSQL has the table " + table);
        return out;
    }

    private static List<String> pgRows(String db, String table, Map<String, String> types, Set<String> excluded) throws SQLException {
        try (Connection c = pg.connect(db); Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT * FROM " + SCHEMA + "." + table)) {
            return rows(rs, types, excluded, true);
        }
    }

    private static List<String> myRows(String db, String table, Map<String, String> types, Set<String> excluded) throws SQLException {
        try (Connection c = mdb.connect(db); Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT * FROM `" + table + "`")) {
            return rows(rs, types, excluded, false);
        }
    }

    private static List<String> rows(ResultSet rs, Map<String, String> types, Set<String> excluded, boolean postgres) throws SQLException {
        List<String> out = new ArrayList<>();
        while (rs.next()) {
            Map<String, String> row = new TreeMap<>();
            for (Map.Entry<String, String> column : types.entrySet()) {
                if (!excluded.contains(column.getKey())) {
                    row.put(column.getKey(), postgres ? pgValue(rs, column.getKey(), column.getValue()) : myValue(rs, column.getKey(), column.getValue()));
                }
            }
            out.add(row.toString());
        }
        Collections.sort(out);
        return out;
    }

    private static String pgValue(ResultSet rs, String column, String type) throws SQLException {
        switch (type) {
            case "timestamp with time zone":
                OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
                return t == null ? "null" : micros(t.toInstant());
            case "jsonb":
            case "json":
                String json = rs.getString(column);
                return json == null ? "null" : canonical(ChannelFixtures.Json.parse(json));
            case "ARRAY":
                java.sql.Array array = rs.getArray(column);
                return array == null ? "null" : canonical(Arrays.asList((Object[]) array.getArray()));
            case "boolean":
                boolean b = rs.getBoolean(column);
                return rs.wasNull() ? "null" : String.valueOf(b);
            case "smallint":
            case "integer":
            case "bigint":
            case "numeric":
                BigDecimal d = rs.getBigDecimal(column);
                return d == null ? "null" : d.stripTrailingZeros().toPlainString();
            default:
                String v = rs.getString(column);
                return v == null ? "null" : quoted(v);
        }
    }

    private static String myValue(ResultSet rs, String column, String pgType) throws SQLException {
        String v = rs.getString(column);
        if (v == null) {
            return "null";
        }
        switch (pgType) {
            case "timestamp with time zone":
                return micros(LocalDateTime.parse(v.replace(' ', 'T')).toInstant(ZoneOffset.UTC));
            case "jsonb":
            case "json":
            case "ARRAY":
                return canonical(ChannelFixtures.Json.parse(v));
            case "boolean":
                if ("1".equals(v) || "true".equalsIgnoreCase(v)) {
                    return "true";
                }
                if ("0".equals(v) || "false".equalsIgnoreCase(v)) {
                    return "false";
                }
                fail(column + ": a boolean column of MySQL holds " + v);
                return v;
            case "smallint":
            case "integer":
            case "bigint":
            case "numeric":
                return new BigDecimal(v).stripTrailingZeros().toPlainString();
            default:
                return quoted(v);
        }
    }

    private static String micros(Instant t) {
        return t.getEpochSecond() + "." + String.format(java.util.Locale.ROOT, "%06d", t.getNano() / 1000) + "Z";
    }

    private static String quoted(String v) {
        return "'" + v + "'";
    }

    /** A JSON value with sorted keys and numbers as plain decimals. */
    @SuppressWarnings("unchecked")
    static String canonical(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            for (Map.Entry<String, Object> e : new TreeMap<>((Map<String, Object>) v).entrySet()) {
                sb.append(quoted(e.getKey())).append(':').append(canonical(e.getValue())).append(',');
            }
            return sb.append('}').toString();
        }
        if (v instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            for (Object o : (List<Object>) v) {
                sb.append(canonical(o)).append(',');
            }
            return sb.append(']').toString();
        }
        if (v instanceof Number) {
            return new BigDecimal(v.toString()).stripTrailingZeros().toPlainString();
        }
        if (v instanceof Boolean) {
            return v.toString();
        }
        return quoted(v.toString());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> jsonObject(String json) {
        assertNotNull(json, "the column holds JSON");
        Object parsed = ChannelFixtures.Json.parse(json);
        assertTrue(parsed instanceof Map, "a JSON object: " + json);
        return new LinkedHashMap<>((Map<String, Object>) parsed);
    }
}
