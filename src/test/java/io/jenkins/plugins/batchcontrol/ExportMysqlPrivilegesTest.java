package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.CURRENT_TABLES;
import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.TABLES;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The writing role's rights on MySQL / MariaDB (docs/DESIGN-RECORD-EXPORT.md section 11a
 * "Privileges": "The same rights as section 11 ({@code SELECT} on every table, {@code INSERT} on
 * every table but {@code bc_schema_version}, {@code UPDATE} on the current tables, never
 * {@code DELETE} or {@code UPDATE} on the history tables), granted per table or on the database. Test
 * connection checks them with {@code EXPLAIN} probes, which honour roles and write nothing, and warns
 * about the rights the role should not have"; contract section 12 "Test connection texts: like
 * PostgreSQL (missing rights named with table, excess-rights warning)"). Matrix rows T-14-116 and
 * T-14-117 (note 416), the MySQL twins of T-14-70, T-14-94 and T-14-95, and T-14-129 (note 418, the
 * security-43 S-43-01 regression: a crafted database pattern in the account's grants).
 *
 * <p>Each row creates a database whose 13 tables the fixture's administrator made from the shipped
 * script (as the USER-GUIDE recommends), and users of the row's own with chosen rights. The current
 * tables are design 11's: the six of {@link ExportDatabaseFixtures#CURRENT_TABLES} and
 * {@code bc_source}.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 8, 11 and 11a and the frozen D-89 contract
 * (section 12); no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlPrivilegesTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportMysqlFixtures.Mdb mdb;

    private JenkinsRule j;

    @BeforeAll
    public static void startMariadb() throws Exception {
        CLASS_TUNABLES.fast();
        mdb = ExportMysqlFixtures.Mdb.start(ExportMysqlPrivilegesTest.class);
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
    }

    /** The current tables of design section 11 ({@code bc_source} is one). */
    static List<String> currentTables() {
        List<String> out = new ArrayList<>(CURRENT_TABLES);
        out.add("bc_source");
        return out;
    }

    /** A database holding the 13 tables of the shipped script (the administrator ran it). */
    private static String tablesMadeByTheDba(String prefix) throws Exception {
        String db = mdb.newDatabase(prefix);
        mdb.runScript(db, ExportMysqlFixtures.ddl(MARIADB_COLLATION));
        assertEquals(new java.util.TreeSet<>(TABLES), mdb.tables(db), "premise: the shipped script made the 13 tables");
        return db;
    }

    /** The statements that give {@code grantee} exactly design 11's rights on {@code db}, table by table. */
    private static String[] exactRights(String db, String grantee) {
        List<String> grants = new ArrayList<>();
        for (String table : TABLES) {
            grants.add("GRANT SELECT ON `" + db + "`.`" + table + "` TO " + grantee);
            if (!"bc_schema_version".equals(table)) {
                grants.add("GRANT INSERT ON `" + db + "`.`" + table + "` TO " + grantee);
            }
        }
        for (String table : currentTables()) {
            grants.add("GRANT UPDATE ON `" + db + "`.`" + table + "` TO " + grantee);
        }
        return grants.toArray(new String[0]);
    }

    private static String account(String user) {
        return "'" + user + "'@'%'";
    }

    /** A new user with a password of its own and a credential {@code id} for it; returns the user name. */
    private static String user(String db, String label, String id) throws Exception {
        String user = label + "_" + db.substring(3);
        String pw = ExportMysqlFixtures.password(label);
        mdb.createUser(user, pw);
        ExportDatabaseFixtures.databaseCredential(id, user, pw);
        return user;
    }

    private WebResponse test(String db, String credentialsId) throws Exception {
        return ChannelFixtures.postQuery(j, "admin", testConnection(), probe(mdb.port(), db, "DISABLE", credentialsId));
    }

    private static String text(WebResponse r) {
        return visible(r.getContentAsString());
    }

    // ================================================================== rights per table and on the database

    /**
     * T-14-116 (design 11a "Privileges"; design 11 "names each one missing", "warns when the role has
     * any of these"; contract section 12): the tables exist.
     * <ol>
     *   <li>A user with exactly design 11's rights, table by table: Test connection is {@code ok}, and
     *   a target with that user delivers a run (caught up, DELIVERING).</li>
     *   <li>Without SELECT on {@code bc_event}, without INSERT on {@code bc_run}, without UPDATE on
     *   {@code bc_grant} (one at a time, granted back after): Test connection is not {@code ok}, names
     *   the right and the table, and shows neither the server's error number 1142 nor the SQL state
     *   42000. Without INSERT on {@code bc_run}, a target with that user is NOT_DELIVERED and its run
     *   is not in {@code bc_run}; after {@code GRANT INSERT} the run arrives and the target is
     *   DELIVERING (nothing lost).</li>
     *   <li>With DELETE on {@code bc_run}, UPDATE on {@code bc_change}, UPDATE on {@code bc_event},
     *   DELETE on {@code bc_grant} added (one at a time, revoked after): Test connection is a
     *   {@code warning} that names the right; after each revoke it is {@code ok} again.</li>
     *   <li>A user with {@code SELECT, INSERT} on the database and UPDATE on the current tables
     *   (rights granted on the database, design 11a): Test connection is {@code ok}.</li>
     * </ol>
     */
    @Test
    public void t_14_116_testConnectionChecksTheWritersRights() throws Exception {
        String db = tablesMadeByTheDba("rights");
        String writer = user(db, "wr", "writer");
        mdb.exec("mysql", exactRights(db, account(writer)));
        WebResponse exact = test(db, "writer");
        assertEquals("ok", validationKind(exact), "design 11's rights are exactly what the writer needs: " + text(exact));

        String noInsertDb = tablesMadeByTheDba("noinsert");
        String noInsert = user(noInsertDb, "ni", "no-insert");
        mdb.exec("mysql", exactRights(noInsertDb, account(noInsert)));
        mdb.exec("mysql", "REVOKE INSERT ON `" + noInsertDb + "`.`bc_run` FROM " + account(noInsert));

        install(mysql("exact-rights", "127.0.0.1", mdb.port(), db, "writer"), mysql("no-insert", "127.0.0.1", mdb.port(), noInsertDb, "no-insert"));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-rights");
        eventually("the writer with exact rights delivers the run", () -> count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
        awaitCaughtUp("exact-rights");
        assertEquals(ExportStatus.Kind.DELIVERING, status("exact-rights").getKind(), describe(status("exact-rights")));
        awaitKind("no-insert", ExportStatus.Kind.NOT_DELIVERED);
        assertEquals(0, mdb.count(noInsertDb, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId), "without INSERT on bc_run the run is not written");

        String[][] missing = {{"SELECT", "bc_event"}, {"INSERT", "bc_run"}, {"UPDATE", "bc_grant"}};
        for (String[] m : missing) {
            mdb.exec("mysql", "REVOKE " + m[0] + " ON `" + db + "`.`" + m[1] + "` FROM " + account(writer));
            WebResponse r = test(db, "writer");
            String shown = text(r);
            assertNotEquals("ok", validationKind(r), "without " + m[0] + " on " + m[1] + " Test connection is not ok: " + shown);
            assertTrue(shown.contains(m[0]) && shown.contains(m[1]), "the answer names " + m[0] + " and " + m[1] + ": " + shown);
            assertFalse(shown.contains("1142") || shown.contains("42000"), "the answer names the right, not the server's error code: " + shown);
            mdb.exec("mysql", "GRANT " + m[0] + " ON `" + db + "`.`" + m[1] + "` TO " + account(writer));
            assertEquals("ok", validationKind(test(db, "writer")), "guard: with " + m[0] + " on " + m[1] + " granted back it is ok again");
        }

        mdb.exec("mysql", "GRANT INSERT ON `" + noInsertDb + "`.`bc_run` TO " + account(noInsert));
        eventually("the run arrives once INSERT is granted", () -> count(noInsertDb, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
        awaitCaughtUp("no-insert");
        assertEquals(ExportStatus.Kind.DELIVERING, status("no-insert").getKind(), describe(status("no-insert")));

        String[][] excess = {{"DELETE", "bc_run"}, {"UPDATE", "bc_change"}, {"UPDATE", "bc_event"}, {"DELETE", "bc_grant"}};
        for (String[] x : excess) {
            mdb.exec("mysql", "GRANT " + x[0] + " ON `" + db + "`.`" + x[1] + "` TO " + account(writer));
            WebResponse r = test(db, "writer");
            assertEquals("warning", validationKind(r), x[0] + " on " + x[1] + " is a right the writer should not have: " + text(r));
            assertTrue(text(r).contains(x[0]), "the warning names " + x[0] + ": " + text(r));
            mdb.exec("mysql", "REVOKE " + x[0] + " ON `" + db + "`.`" + x[1] + "` FROM " + account(writer));
            WebResponse back = test(db, "writer");
            assertEquals("ok", validationKind(back), "after revoking " + x[0] + " on " + x[1] + " it is ok again: " + text(back));
        }

        String dbLevel = user(db, "dl", "database-level");
        List<String> grants = new ArrayList<>();
        grants.add("GRANT SELECT, INSERT ON `" + db + "`.* TO " + account(dbLevel));
        for (String table : currentTables()) {
            grants.add("GRANT UPDATE ON `" + db + "`.`" + table + "` TO " + account(dbLevel));
        }
        mdb.exec("mysql", grants.toArray(new String[0]));
        WebResponse onDatabase = test(db, "database-level");
        assertEquals("ok", validationKind(onDatabase), "rights granted on the database are enough (design 11a): " + text(onDatabase));
    }

    // ================================================================== roles

    /**
     * T-14-117 (design 11a "EXPLAIN probes, which honour roles"): the tables exist; a MariaDB role
     * holds exactly design 11's rights. A user granted the role with {@code SET DEFAULT ROLE}: Test
     * connection is {@code ok}, and a target with that user delivers a run (caught up, DELIVERING).
     * Guard: a second user granted the same role without a default role (so it holds no right when
     * it logs in) gets a Test connection that is not {@code ok}, and a target with it is
     * NOT_DELIVERED with its run not written.
     */
    @Test
    public void t_14_117_rightsThroughADefaultRoleAreHonoured() throws Exception {
        String db = tablesMadeByTheDba("roles");
        String role = "bc_writer_role_" + db.substring(3);
        mdb.exec("mysql", "CREATE ROLE " + role);
        mdb.exec("mysql", exactRights(db, role));
        String withDefault = user(db, "rd", "role-default");
        mdb.exec("mysql", "GRANT " + role + " TO " + account(withDefault), "SET DEFAULT ROLE " + role + " FOR " + account(withDefault));
        String withoutDefault = user(db, "rn", "role-none");
        mdb.exec("mysql", "GRANT " + role + " TO " + account(withoutDefault));

        WebResponse ok = test(db, "role-default");
        assertEquals("ok", validationKind(ok), "rights held through the default role are the writer's rights: " + text(ok));
        WebResponse inactive = test(db, "role-none");
        assertNotEquals("ok", validationKind(inactive), "guard: a role that is not active at login gives no right: " + text(inactive));

        String guardDb = tablesMadeByTheDba("rolesguard");
        mdb.exec("mysql", exactRights(guardDb, role)); // so only the inactive role, not a missing right, can stop it
        install(mysql("by-role", "127.0.0.1", mdb.port(), db, "role-default"),
                mysql("role-inactive", "127.0.0.1", mdb.port(), guardDb, "role-none"));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "my-role");
        eventually("the target delivers through the role", () -> count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId) == 1);
        awaitCaughtUp("by-role");
        assertEquals(ExportStatus.Kind.DELIVERING, status("by-role").getKind(), describe(status("by-role")));
        awaitKind("role-inactive", ExportStatus.Kind.NOT_DELIVERED);
        assertEquals(0, mdb.count(guardDb, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId), "guard: nothing is written without an active role");
        assertNotNull(status("role-inactive").getLastFailure(), "guard: the status names a failure: " + describe(status("role-inactive")));
    }

    // ================================================================== a crafted grant pattern (security-43 S-43-01)

    /** How long Test connection may take to answer in T-14-129 (generous for CI; a normal answer takes well under 1 s). */
    private static final Duration ANSWER_BOUND = Duration.ofSeconds(10);

    /**
     * T-14-129 (security-43 S-43-01; design 12 "Test connection" is a read-only check; HOSTING-CHECKLIST B,
     * input from another system is validated before use): the account also holds a grant on the database
     * pattern {@code `%%%%%%%%%%%%%%%%x`.*} (16 {@code %}, a valid MySQL pattern), which matches no name
     * without an {@code x}; the real database has a name of 57 or more characters without one.
     * <ol>
     *   <li>The tables are missing; the account has {@code SELECT, INSERT} on the database. Without the
     *   crafted grant, Test connection is not {@code ok} and mentions "create" (as T-14-113). With it,
     *   Test connection answers within {@link #ANSWER_BOUND} with the same kind and the same text.</li>
     *   <li>The fixture's administrator runs the shipped script and grants UPDATE on the current tables
     *   (design 11's rights, granted on the database). With the crafted grant, Test connection answers
     *   within the bound; after the crafted grant is revoked it is {@code ok} (guard), and the two
     *   answers have the same kind and the same text.</li>
     * </ol>
     * Premises: {@code SHOW GRANTS} lists the crafted pattern while it is granted and not after the
     * revoke. The crafted grant names the rights Test connection asks about (SELECT, INSERT, UPDATE,
     * DELETE, CREATE, DROP), so the pattern is looked at whichever right is checked.
     */
    @Test
    public void t_14_129_aCraftedGrantPatternDoesNotHoldTestConnection() throws Exception {
        String db = mdb.newDatabase("a".repeat(52));
        assertTrue(db.length() >= 57 && !db.contains("x"), "premise: a long database name the crafted pattern does not match: " + db);
        String pattern = "%".repeat(16) + "x";
        String writer = "bc_pattern_writer";
        String pw = ExportMysqlFixtures.password("pattern");
        mdb.createUser(writer, pw);
        ExportDatabaseFixtures.databaseCredential("pattern", writer, pw);
        mdb.exec("mysql", "GRANT SELECT, INSERT ON `" + db + "`.* TO " + account(writer));
        String crafted = "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP ON `" + pattern + "`.* TO " + account(writer);

        WebResponse missingPlain = test(db, "pattern");
        assertNotEquals("ok", validationKind(missingPlain), "guard: the account may not create the tables: " + text(missingPlain));
        assertTrue(text(missingPlain).toLowerCase(Locale.ROOT).contains("create"), "guard: the answer names the missing right: " + text(missingPlain));
        mdb.exec("mysql", crafted);
        assertTrue(grantsOf(writer).stream().anyMatch(g -> g.contains("`" + pattern + "`")), "premise: SHOW GRANTS lists the crafted pattern: " + grantsOf(writer));
        WebResponse missingCrafted = answeredInTime(db, "pattern", "tables missing");
        assertEquals(validationKind(missingPlain), validationKind(missingCrafted), "the crafted grant does not change the answer: " + text(missingCrafted));
        assertEquals(text(missingPlain), text(missingCrafted), "the crafted grant does not change the answer");

        mdb.runScript(db, ExportMysqlFixtures.ddl(MARIADB_COLLATION));
        List<String> update = new ArrayList<>();
        for (String table : currentTables()) {
            update.add("GRANT UPDATE ON `" + db + "`.`" + table + "` TO " + account(writer));
        }
        mdb.exec("mysql", update.toArray(new String[0]));
        WebResponse tablesCrafted = answeredInTime(db, "pattern", "tables exist");
        mdb.exec("mysql", crafted.replace("GRANT ", "REVOKE ").replace(" TO ", " FROM "));
        assertFalse(grantsOf(writer).stream().anyMatch(g -> g.contains(pattern)), "premise: the crafted grant is revoked: " + grantsOf(writer));
        WebResponse tablesPlain = test(db, "pattern");
        assertEquals("ok", validationKind(tablesPlain), "guard: design 11's rights on the database are ok: " + text(tablesPlain));
        assertEquals(validationKind(tablesPlain), validationKind(tablesCrafted), "the crafted grant does not change the answer: " + text(tablesCrafted));
        assertEquals(text(tablesPlain), text(tablesCrafted), "the crafted grant does not change the answer");
    }

    /** Test connection, which must answer within {@link #ANSWER_BOUND}; the time taken goes to stderr. */
    private WebResponse answeredInTime(String db, String credentialsId, String phase) {
        long start = System.nanoTime();
        WebResponse r = assertTimeoutPreemptively(ANSWER_BOUND, () -> test(db, credentialsId),
                "Test connection with a crafted grant pattern answers within " + ANSWER_BOUND.toSeconds() + " s (" + phase + ")");
        System.err.println("[T-14-129] " + phase + ": Test connection answered in " + (System.nanoTime() - start) / 1_000_000 + " ms");
        return r;
    }

    /** The lines of {@code SHOW GRANTS} for {@code user}@%, read as the fixture's administrator. */
    private static List<String> grantsOf(String user) throws Exception {
        List<String> out = new ArrayList<>();
        for (Map<String, String> row : mdb.query("mysql", "SHOW GRANTS FOR " + account(user))) {
            out.addAll(row.values());
        }
        return out;
    }

    private static long count(String db, String sql, Object... args) {
        try {
            return mdb.count(db, sql, args);
        } catch (java.sql.SQLException e) {
            return -1;
        }
    }
}
