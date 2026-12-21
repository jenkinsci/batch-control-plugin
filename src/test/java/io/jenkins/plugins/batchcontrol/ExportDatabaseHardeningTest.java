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
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.ops.export.DatabaseExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.CURRENT_TABLES;
import static io.jenkins.plugins.batchcontrol.ExportDatabaseFixtures.HISTORY_TABLES;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.data;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.database;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventId;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.lower;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.object;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.retention;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.text;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regressions of security-42 for the database kind of record export target (SPEC item 14, D-89
 * criteria 1, 4, 6 and 8; docs/DESIGN-RECORD-EXPORT.md sections 7, 8, 10, 11 and 12): a control
 * character in a build parameter never stops a database target (S-42-01), the password never goes
 * over the wire in clear text (S-42-02), and Test connection warns about a role that could change
 * past rows (S-42-05). Matrix rows T-14-64, T-14-65, T-14-66 and T-14-70 (note 410); T-14-64 as
 * changed by the SG-D89-04 ruling, and the writer's rights of design section 11 as amended in
 * c2ac833c, T-14-94 and T-14-95 (e2e-24 F-4, F-5), note 412.
 *
 * <p>One embedded PostgreSQL serves the class, as in {@link ExportDatabaseTest}. Its
 * {@code pg_hba.conf} begins with two lines of this class's own: the role {@value #CLEARTEXT_ROLE}
 * must authenticate with {@code password} (the server asks for the password in clear text) and the
 * role {@value #SCRAM_ROLE} with {@code scram-sha-256}; every other login, the superuser
 * {@code postgres} among them, stays trusted as initdb set it up. Those two roles are used only by
 * T-14-66, so the other rows behave as in {@link ExportDatabaseTest}.
 *
 * <p>Written from docs/reports/security-42.md (the Given/When/Then of S-42-01, S-42-02 and S-42-05
 * and their fix directions), docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 8,
 * 10, 11 and 12 and the frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportDatabaseHardeningTest {

    static final String SCHEMA = "batch_control";
    static final String PASSWORD = "pg-pass-" + UUID.randomUUID().toString().replace("-", "");

    static final String CLEARTEXT_ROLE = "bc_cleartext";
    static final String SCRAM_ROLE = "bc_scram";
    /** Distinct, long and random, so finding the bytes in the traffic is not a coincidence. */
    static final String CLEARTEXT_PASSWORD = "S4202clear" + UUID.randomUUID().toString().replace("-", "");
    static final String SCRAM_PASSWORD = "S4202scram" + UUID.randomUUID().toString().replace("-", "");

    /** U+0000, the character PostgreSQL refuses in {@code text} and in a {@code jsonb} string. */
    static final char NUL = 0;
    /** U+0001, a control character XML 1.0 cannot store (PostgreSQL accepts it). */
    static final char SOH = 1;
    /** U+FFFD, the replacement character. */
    static final char REPLACEMENT = '�';

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportDatabaseFixtures.Pg pg;

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private ExportDatabaseFixtures.SniffingProxy sniffer;

    @BeforeAll
    public static void startPostgres() throws Exception {
        CLASS_TUNABLES.fast();
        pg = ExportDatabaseFixtures.Pg.startWithHba(
                "host all " + CLEARTEXT_ROLE + " 127.0.0.1/32 password",
                "host all " + CLEARTEXT_ROLE + " ::1/128 password",
                "host all " + SCRAM_ROLE + " 127.0.0.1/32 scram-sha-256",
                "host all " + SCRAM_ROLE + " ::1/128 scram-sha-256");
        pg.exec("postgres",
                "CREATE ROLE " + CLEARTEXT_ROLE + " LOGIN PASSWORD '" + CLEARTEXT_PASSWORD + "'",
                "CREATE ROLE " + SCRAM_ROLE + " LOGIN PASSWORD '" + SCRAM_PASSWORD + "'");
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
        receiver = new ExportFixtures.Receiver();
        ExportFixtures.secure(j);
        ExportDatabaseFixtures.databaseCredential("db", "postgres", PASSWORD);
        ChannelFixtures.secretText("sig", "export-signing-secret");
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (receiver != null) {
            receiver.close();
        }
        if (sniffer != null) {
            sniffer.close();
        }
    }

    // ================================================================== S-42-01 (P0)

    /**
     * T-14-64 (security-42 S-42-01; D-89 criteria 1 and 4; changed by the main session's SG-D89-04
     * ruling, note 412): a job outside run control with a String parameter {@code P} and a Text
     * parameter {@code T} is built with {@code P = "a<U+0000>b"} and {@code T = "c<U+0001>d"}, then
     * with {@code P = "ok"}; a database target and a webhook target, both from everything retained,
     * are configured. Premise: the first build carries both characters. Then: the run record is
     * stored exactly as before D-89, with the build's values ({@code P = "a<U+0000>b"},
     * {@code T = "c<U+0001>d"}; SPEC 10 records a build with its parameters, no SPEC line strips
     * them, contract section 11); {@code bc_run} holds both runs, each with its {@code bc_event} row,
     * and the first one's parameters are {@code P = "a<U+FFFD>b"} and {@code T = "c<U+0001>d"}, in
     * {@code bc_run} and in the event's payload (design 11 rule 6: only U+0000, which PostgreSQL
     * cannot hold, is written as U+FFFD); the target is DELIVERING, caught up, with no failure in a
     * row. Guard: the webhook target acknowledges both runs, with the text around each character
     * kept.
     */
    @Test
    public void t_14_64_controlCharacterInABuildParameterNeverStopsADatabaseTarget() throws Exception {
        String db = freshDatabase("nulsrc");
        String m = ChannelFixtures.marker("nulsrc");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        install(target("nul-db", db), webhook("nul-hook", "hook", "sig"));
        FreeStyleProject job = parameterised("nul-param");

        String p = "a" + NUL + "b";
        String t = "c" + SOH + "d";
        FreeStyleBuild first = buildWith(job, p, t);
        ParametersAction premise = first.getAction(ParametersAction.class);
        assertNotNull(premise, "premise: the first build has its parameters");
        assertEquals(p, premise.getParameter("P").getValue(), "premise: Jenkins kept U+0000 in the String parameter");
        assertEquals(t, premise.getParameter("T").getValue(), "premise: Jenkins kept U+0001 in the Text parameter");
        FreeStyleBuild second = buildWith(job, "ok", "fine");
        String firstId = "nul-param#" + first.getNumber();
        String secondId = "nul-param#" + second.getNumber();

        Map<String, Object> hooked = receiver.awaitAcknowledged(m, "guard: the webhook gets the first run", run(firstId));
        receiver.awaitAcknowledged(m, "guard: the webhook gets the later run", run(secondId));
        Map<String, Object> hookedParameters = object(data(hooked), "parameters");
        assertNotNull(hookedParameters, "guard: the webhook event carries the parameters: " + hooked);
        assertEquals("ab", stripped(text(hookedParameters, "P")), "guard: the webhook keeps the text around U+0000");
        assertEquals("cd", stripped(text(hookedParameters, "T")), "guard: the webhook keeps the text around U+0001");

        awaitCount("the later run reaches bc_run (the database target did not stop)", db, 1,
                "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", secondId);
        awaitCount("the run with the control characters reaches bc_run", db, 1,
                "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", firstId);
        for (String runId : new String[] {firstId, secondId}) {
            String event = pg.query(db, "SELECT event_id FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId).get(0).get("event_id");
            assertNotNull(event, runId + ": bc_run names its event");
            assertEquals(1, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_event WHERE event_id = ?", event),
                    runId + ": bc_event holds the run's event");
        }
        String replaced = "a" + REPLACEMENT + "b";
        Map<String, Object> rowParameters = runParameters(db, firstId);
        assertEquals(replaced, text(rowParameters, "P"), "bc_run: U+0000 is written as U+FFFD (design 11 rule 6): "
                + escaped(text(rowParameters, "P")));
        assertEquals(t, text(rowParameters, "T"), "bc_run: U+0001, which PostgreSQL stores, is written as it is: "
                + escaped(text(rowParameters, "T")));
        Map<String, Object> payloadParameters = payloadParameters(db, firstId);
        assertEquals(replaced, text(payloadParameters, "P"), "bc_event payload: U+0000 is written as U+FFFD: "
                + escaped(text(payloadParameters, "P")));
        assertEquals(t, text(payloadParameters, "T"), "bc_event payload: U+0001 is written as it is: "
                + escaped(text(payloadParameters, "T")));
        assertEquals("ok", text(runParameters(db, secondId), "P"), "the later run's value is unchanged");

        Map<String, Object> stored = storedRunParameters(thisMonth(), firstId);
        assertEquals(p, text(stored, "P"), "the run record stores P as before D-89, U+0000 kept (SG-D89-04 ruling): "
                + escaped(text(stored, "P")));
        assertEquals(t, text(stored, "T"), "the run record stores T as before D-89, U+0001 kept (SG-D89-04 ruling): "
                + escaped(text(stored, "T")));

        awaitCaughtUp("nul-db");
        ExportStatus s = status("nul-db");
        assertEquals(ExportStatus.Kind.DELIVERING, s.getKind(), "the database target keeps delivering: " + describe(s));
        assertEquals(0, s.getFailuresInARow(), "no batch is failing: " + describe(s));
    }

    /**
     * T-14-65 (security-42 S-42-01, fix direction 2; D-89 criteria 1, 4 and 6): a run record line
     * that holds U+0000 in {@code P} is already on disk in month M-3 (a released version wrote it,
     * before fix direction 1; the line is a real line of this build with its job and value
     * changed). Premise: the store reads it back. A database target and a webhook target, both from
     * everything retained, are added and a later run is made. Then: {@code bc_run} holds the old run
     * with {@code P = "a<U+FFFD>b"} (U+0000 replaced by U+FFFD before binding), the event's payload
     * likewise, and the row's {@code event_id} is the eventId the webhook received for the same line
     * (the replacement leaves the eventId alone, so a resend is still a duplicate); the later run
     * arrives; the target is DELIVERING, caught up, with no failure in a row. With a one-month
     * retention period, retention then deletes M-3 with its RETENTION record and
     * {@code heldMonths()} names no target for M-3 (retention is not held because of the line).
     * Guard: the webhook acknowledges the old run, its value {@code a<U+0000>b} or
     * {@code a<U+FFFD>b} (JSON can carry U+0000).
     */
    @Test
    public void t_14_65_controlCharacterAlreadyOnDiskIsReplacedForTheDatabase() throws Exception {
        String db = freshDatabase("nuldisk");
        String m = ChannelFixtures.marker("nuldisk");
        ChannelFixtures.secretText("hook", receiver.url(m));
        YearMonth m3 = thisMonth().minusMonths(3);
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)

        String template = "NULTPL" + UUID.randomUUID().toString().replace("-", "");
        FreeStyleProject tpl = parameterised("nul-tpl");
        buildWith(tpl, template, "x");
        String line = Files.readAllLines(ExportFixtures.runs(thisMonth()), StandardCharsets.UTF_8).stream()
                .filter(l -> l.contains("nul-tpl#1")).findFirst().orElse(null);
        assertNotNull(line, "premise: the run record line of nul-tpl#1 is in this month's runs file");
        assertTrue(line.contains("\"" + template + "\""), "premise: the line holds the template value: " + line);
        // JSON text a\u0000b: the escape written as six characters, as the released version wrote it
        String onDisk = line.replace("nul-tpl", "nul-disk").replace("\"" + template + "\"", "\"a\\u0000b\"");
        Path old = ExportFixtures.runs(m3);
        assertFalse(Files.exists(old), "premise: M-3 has no runs file yet");
        Files.writeString(old, onDisk + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        assertTrue(FileStore.get().listRunRecords(m3).stream().map(RunRecord::getRunId).anyMatch("nul-disk#1"::equals),
                "premise: the store reads the line back as the run record nul-disk#1");

        install(target("disk-db", db), webhook("disk-hook", "hook", "sig"));
        String later = build(j, "nul-later");

        Map<String, Object> hooked = receiver.awaitAcknowledged(m, "guard: the webhook gets the old run", run("nul-disk#1"));
        String hookedValue = text(object(data(hooked), "parameters"), "P");
        assertTrue(("a" + NUL + "b").equals(hookedValue) || ("a" + REPLACEMENT + "b").equals(hookedValue),
                "guard: the webhook carries the value, U+0000 kept or replaced: " + escaped(hookedValue));

        awaitCount("the later run reaches bc_run (the database target did not stop)", db, 1,
                "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", later);
        awaitCount("the old run reaches bc_run", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", "nul-disk#1");
        String expected = "a" + REPLACEMENT + "b";
        assertEquals(expected, text(runParameters(db, "nul-disk#1"), "P"), "bc_run: U+0000 is replaced by U+FFFD (fix direction 2)");
        assertEquals(expected, text(payloadParameters(db, "nul-disk#1"), "P"), "bc_event payload: U+0000 is replaced by U+FFFD");
        String rowEvent = pg.query(db, "SELECT event_id FROM " + SCHEMA + ".bc_run WHERE run_id = ?", "nul-disk#1").get(0).get("event_id");
        assertEquals(eventId(hooked), rowEvent, "the replacement leaves the eventId of the line alone");

        awaitCaughtUp("disk-db");
        ExportStatus s = status("disk-db");
        assertEquals(ExportStatus.Kind.DELIVERING, s.getKind(), "the database target keeps delivering: " + describe(s));
        assertEquals(0, s.getFailuresInARow(), "no batch is failing: " + describe(s));
        awaitCaughtUp("disk-hook");

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRetentionMonths(1);
        cfg.save();
        retention();
        assertTrue(FileStore.get().listRunRecords(m3).isEmpty(), "retention deletes M-3: no target holds it because of the line");
        List<String> holders = RecordExporter.get().heldMonths().get(m3);
        assertTrue(holders == null || holders.isEmpty(), "heldMonths() names no target for M-3: " + RecordExporter.get().heldMonths());
        String monthName = StoreDataFixtures.monthName(m3);
        List<ChangeRecord> retentionRecords = FileStore.get().listChangeRecords(thisMonth()).stream()
                .filter(r -> r.getType() != null && "RETENTION".equals(r.getType().name()))
                .filter(r -> ExportFixtures.recordText(r).contains(monthName) || ExportFixtures.recordText(r).contains(m3.toString()))
                .collect(Collectors.toList());
        assertFalse(retentionRecords.isEmpty(), "M-3 got its RETENTION record");
    }

    // ================================================================== S-42-02 (P1)

    /**
     * T-14-66 (security-42 S-42-02; design section 8 "the plugin never sends the password in clear
     * text, whatever the mode"; D-89 criterion 8): the server asks {@value #CLEARTEXT_ROLE} for its
     * password in clear text and {@value #SCRAM_ROLE} for SCRAM (premise: {@code pg_hba_file_rules}).
     * A TCP proxy in front of the server keeps every byte the clients send. Guard of the probe: a
     * plain driver connection as {@value #CLEARTEXT_ROLE} through the proxy succeeds and its bytes
     * hold the password. Then, with tlsMode DISABLE to 127.0.0.1 through the proxy: Test connection
     * with the cleartext role's credential is an {@code error}, and a target with it is
     * NOT_DELIVERED with no table created, and the clients' bytes never hold that password. Guard:
     * with the SCRAM role Test connection is {@code ok} and a target delivers a run, and the bytes
     * never hold that password either.
     */
    @Test
    public void t_14_66_passwordIsNeverSentInClearText() throws Exception {
        Map<String, String> methods = new java.util.LinkedHashMap<>();
        for (Map<String, String> rule : pg.query("postgres",
                "SELECT array_to_string(user_name, ',') AS u, auth_method AS a FROM pg_hba_file_rules WHERE type = 'host' ORDER BY line_number")) {
            methods.putIfAbsent(rule.get("u"), rule.get("a"));
        }
        assertEquals("password", methods.get(CLEARTEXT_ROLE), "premise: the server asks " + CLEARTEXT_ROLE + " for a cleartext password: "
                + methods);
        assertEquals("scram-sha-256", methods.get(SCRAM_ROLE), "premise: the server asks " + SCRAM_ROLE + " for SCRAM: " + methods);

        String clearDb = pg.newDatabase("clear");
        pg.exec(clearDb, "CREATE SCHEMA " + SCHEMA + " AUTHORIZATION " + CLEARTEXT_ROLE);
        String scramDb = pg.newDatabase("scram");
        pg.exec(scramDb, "CREATE SCHEMA " + SCHEMA + " AUTHORIZATION " + SCRAM_ROLE);
        sniffer = new ExportDatabaseFixtures.SniffingProxy(pg.port());

        Properties props = new Properties();
        props.setProperty("user", CLEARTEXT_ROLE);
        props.setProperty("password", CLEARTEXT_PASSWORD);
        try (Connection c = new org.postgresql.Driver().connect("jdbc:postgresql://127.0.0.1:" + sniffer.port() + "/" + clearDb, props)) {
            assertNotNull(c, "guard: the driver accepts the URL");
            assertTrue(c.isValid(5), "guard: a client that allows a cleartext password logs in through the proxy");
        }
        assertTrue(sniffer.clientsSent(CLEARTEXT_PASSWORD),
                "guard: the probe sees a password sent in clear text (" + sniffer.clientBytes() + " bytes seen)");
        sniffer.clear();

        ExportDatabaseFixtures.databaseCredential("clear-cred", CLEARTEXT_ROLE, CLEARTEXT_PASSWORD);
        ExportDatabaseFixtures.databaseCredential("scram-cred", SCRAM_ROLE, SCRAM_PASSWORD);
        int before = sniffer.accepted.get();
        WebResponse clear = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(clearDb, "clear-cred"));
        String clearText = visible(clear.getContentAsString());
        assertTrue(sniffer.accepted.get() > before, "premise: Test connection reached the server through the proxy");
        assertFalse(sniffer.clientsSent(CLEARTEXT_PASSWORD), "Test connection must never send the password in clear text");
        assertEquals("error", validationKind(clear), "Test connection with a server that asks for a cleartext password fails: " + clearText);
        assertFalse(clear.getContentAsString().contains(CLEARTEXT_PASSWORD), "the answer never shows the password");

        WebResponse scram = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(scramDb, "scram-cred"));
        assertEquals("ok", validationKind(scram), "guard: Test connection with SCRAM is ok: " + visible(scram.getContentAsString()));
        assertFalse(sniffer.clientsSent(SCRAM_PASSWORD), "guard: SCRAM never sends the password");

        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        install(database("clear-target", "127.0.0.1", sniffer.port(), clearDb, SCHEMA, "clear-cred"),
                database("scram-target", "127.0.0.1", sniffer.port(), scramDb, SCHEMA, "scram-cred"));
        String runId = build(j, "clear-run");
        awaitCount("guard: the SCRAM target delivers the run", scramDb, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId);
        awaitKind("clear-target", ExportStatus.Kind.NOT_DELIVERED);
        assertFalse(sniffer.clientsSent(CLEARTEXT_PASSWORD), "the target's writer must never send the password in clear text");
        assertFalse(sniffer.clientsSent(SCRAM_PASSWORD), "guard: nor the SCRAM password");
        assertTrue(pg.tables(clearDb, SCHEMA).isEmpty(), "the refused connection wrote nothing: " + pg.tables(clearDb, SCHEMA));
    }

    // ================================================================== S-42-05 (P1)

    /**
     * T-14-70 (security-42 S-42-05; design sections 11 "Privileges" and 12 "Past rows cannot be
     * changed through the writing role"): the tables exist (a superuser target delivered a run). A
     * role holds exactly the rights of design section 11: USAGE on the schema, SELECT on every
     * table, INSERT on {@code bc_event} and the history tables, INSERT and UPDATE on the current
     * tables and {@code bc_source}. Guard: its Test connection is {@code ok}. Then one right at a
     * time: DELETE on {@code bc_run}, UPDATE on {@code bc_event}, UPDATE on {@code bc_change} (a
     * history table) and DELETE on {@code bc_grant} (a current table) each make Test connection a
     * {@code warning} that names the right; after each is revoked it is {@code ok} again. Guard: a
     * target with the least-privileged role delivers a run (it is a working writer).
     */
    @Test
    public void t_14_70_testConnectionWarnsAboutRightsThatChangePastRows() throws Exception {
        String db = freshDatabase("rights");
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        install(target("rights-owner", db));
        String first = build(j, "rights-first");
        awaitCount("premise: the tables exist and hold a run", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", first);
        awaitCaughtUp("rights-owner");
        install();

        String role = "bc_least_" + db.replaceAll("[^a-z0-9_]", "");
        List<String> inserted = new ArrayList<>(HISTORY_TABLES);
        inserted.add("bc_event");
        List<String> updated = new ArrayList<>(CURRENT_TABLES);
        updated.add("bc_source");
        pg.exec(db, "CREATE ROLE " + role + " LOGIN",
                "GRANT USAGE ON SCHEMA " + SCHEMA + " TO " + role,
                "GRANT SELECT ON ALL TABLES IN SCHEMA " + SCHEMA + " TO " + role,
                "GRANT USAGE ON ALL SEQUENCES IN SCHEMA " + SCHEMA + " TO " + role,
                "GRANT INSERT ON " + qualified(inserted) + " TO " + role,
                "GRANT INSERT, UPDATE ON " + qualified(updated) + " TO " + role);
        ExportDatabaseFixtures.databaseCredential("least", role, PASSWORD);
        String query = probe(db, "least");

        WebResponse least = ChannelFixtures.postQuery(j, "admin", testConnection(), query);
        assertEquals("ok", validationKind(least), "guard: the rights of design section 11 are ok: " + visible(least.getContentAsString()));

        String[][] rights = {
            {"DELETE", "bc_run"},
            {"UPDATE", "bc_event"},
            {"UPDATE", "bc_change"},
            {"DELETE", "bc_grant"},
        };
        for (String[] right : rights) {
            String table = SCHEMA + "." + right[1];
            pg.exec(db, "GRANT " + right[0] + " ON " + table + " TO " + role);
            WebResponse r = ChannelFixtures.postQuery(j, "admin", testConnection(), query);
            String shown = visible(r.getContentAsString());
            assertEquals("warning", validationKind(r), right[0] + " on " + right[1] + " must make Test connection warn: " + shown);
            assertTrue(lower(shown).contains(lower(right[0])), "the warning names " + right[0] + ": " + shown);
            pg.exec(db, "REVOKE " + right[0] + " ON " + table + " FROM " + role);
            WebResponse again = ChannelFixtures.postQuery(j, "admin", testConnection(), query);
            assertEquals("ok", validationKind(again), "guard: without " + right[0] + " on " + right[1] + " it is ok again: "
                    + visible(again.getContentAsString()));
        }

        install(database("least-writer", "127.0.0.1", pg.port(), db, SCHEMA, "least"));
        String later = build(j, "rights-later");
        awaitCount("guard: the least-privileged role writes a run", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", later);
        awaitCaughtUp("least-writer");
        assertEquals(ExportStatus.Kind.DELIVERING, status("least-writer").getKind(), describe(status("least-writer")));
    }

    // ================================================================== e2e-24 F-4, F-5 (note 412)

    /**
     * T-14-94 (design section 11 "Privileges" as amended in c2ac833c: USAGE on the schema, SELECT
     * on every {@code bc_*} table, INSERT on every {@code bc_*} table except
     * {@code bc_schema_version}, UPDATE on the current tables; "Test connection asks for exactly
     * these rights"; e2e-24 F-4, F-5): the tables exist (a superuser target created them; premise:
     * they use no sequence, so the list is complete). A role holds exactly that list. Test connection
     * answers {@code ok}, with no warning; a target with that role delivers a run and a rejected
     * request's two transitions, and is caught up and DELIVERING with no failure in a row.
     */
    @Test
    public void t_14_94_exactlyTheListedRightsAreOkAndDeliver() throws Exception {
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String db = freshDatabase("exact");
        createTablesAsOwner(db, "exact-owner", "exact-first");
        writerRole(db, "exact", null);

        WebResponse r = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(db, "exact"));
        assertEquals("ok", validationKind(r), "the rights design section 11 lists are ok, with no warning: " + visible(r.getContentAsString()));

        install(database("exact-writer", "127.0.0.1", pg.port(), db, SCHEMA, "exact"));
        String runId = build(j, "exact-run");
        String request = rejectedRequest("exact-batch");
        awaitCount("the run reaches bc_run", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId);
        awaitCount("the request's two transitions reach bc_request_transition", db, 2,
                "SELECT count(*) FROM " + SCHEMA + ".bc_request_transition WHERE request_id = ?", request);
        awaitCaughtUp("exact-writer");
        ExportStatus s = status("exact-writer");
        assertEquals(ExportStatus.Kind.DELIVERING, s.getKind(), describe(s));
        assertEquals(0, s.getFailuresInARow(), "no batch failed: " + describe(s));
    }

    /**
     * T-14-95 (design section 11 "Privileges" as amended in c2ac833c: "Test connection ... names
     * each one missing"; D-89 criterion 4 "loses nothing"; e2e-24 F-4, F-5): for each of
     * {@code bc_event}, {@code bc_request_transition} and {@code bc_schema_version}, a role holds the
     * list of T-14-94 minus SELECT on that table. Test connection is not {@code ok} and names SELECT
     * and the table, not an SQL state ({@code 42501}). For {@code bc_event} and
     * {@code bc_request_transition}, a target with that role and a superuser twin on another
     * database are added; a run is made and a request rejected. The target is NOT_DELIVERED (the
     * twin delivers both, premise); after {@code GRANT SELECT} on the table it catches up and is
     * DELIVERING, and its {@code bc_event} holds every stream event the twin's holds, with the run
     * in {@code bc_run} and the request's two transitions in {@code bc_request_transition}.
     */
    @Test
    public void t_14_95_aMissingSelectIsNamedAndNothingIsLost() throws Exception {
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String[] tables = {"bc_event", "bc_request_transition", "bc_schema_version"};
        for (int k = 0; k < tables.length; k++) {
            String table = tables[k];
            String db = freshDatabase("nosel" + k);
            createTablesAsOwner(db, "nosel-owner-" + k, "nosel-first-" + k);
            String credential = "nosel" + k;
            String role = writerRole(db, credential, table);

            WebResponse r = ChannelFixtures.postQuery(j, "admin", testConnection(), probe(db, credential));
            String shown = visible(r.getContentAsString());
            assertNotEquals("ok", validationKind(r), "without SELECT on " + table + " Test connection is not ok: " + shown);
            assertTrue(lower(shown).contains("select") && shown.contains(table), "Test connection names the missing SELECT on " + table
                    + ": " + shown);
            assertFalse(shown.contains("42501"), "Test connection names the right, not the SQL state: " + shown);
            if ("bc_schema_version".equals(table)) {
                continue; // the version check fails first; the delivery half is the other two tables'
            }

            String twinDb = freshDatabase("noseltwin" + k);
            String restricted = "restricted-" + k;
            String twin = "twin-" + k;
            install(database(restricted, "127.0.0.1", pg.port(), db, SCHEMA, credential), target(twin, twinDb));
            String runId = build(j, "nosel-run-" + k);
            String request = rejectedRequest("nosel-batch-" + k);
            awaitCount("premise: the twin receives the run", twinDb, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId);
            awaitCount("premise: the twin receives the request's transitions", twinDb, 2,
                    "SELECT count(*) FROM " + SCHEMA + ".bc_request_transition WHERE request_id = ?", request);
            awaitCaughtUp(twin);
            awaitKind(restricted, ExportStatus.Kind.NOT_DELIVERED);

            pg.exec(db, "GRANT SELECT ON " + SCHEMA + "." + table + " TO " + role);
            eventually(restricted + " catches up after the grant", () -> {
                ExportStatus s = status(restricted);
                return s.isCaughtUp() && s.getKind() == ExportStatus.Kind.DELIVERING;
            });
            Set<String> expected = streamEvents(twinDb);
            Set<String> got = streamEvents(db);
            Set<String> lost = new TreeSet<>(expected);
            lost.removeAll(got);
            assertTrue(lost.isEmpty(), "without SELECT on " + table + " nothing is lost: missing " + lost);
            assertEquals(1, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId), "the run is in bc_run");
            assertEquals(2, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_request_transition WHERE request_id = ?", request),
                    "the request's two transitions are in bc_request_transition");
            install();
        }
    }

    /** A superuser target creates the tables in {@code db} and delivers a run there; then it is removed. */
    private void createTablesAsOwner(String db, String targetName, String job) throws Exception {
        install(target(targetName, db));
        String first = build(j, job);
        awaitCount("premise: the tables exist and hold a run", db, 1, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", first);
        awaitCaughtUp(targetName);
        install();
        assertEquals(0, pg.count(db, "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " WHERE n.nspname = ? AND c.relkind = 'S'", SCHEMA), "premise: the tables use no sequence, so design 11's list is complete");
    }

    /**
     * A login role with exactly design section 11's rights (as amended in c2ac833c), without SELECT
     * on {@code withoutSelectOn} when it is not null, and a credential {@code credentialsId} for it;
     * returns the role's name.
     */
    private String writerRole(String db, String credentialsId, String withoutSelectOn) throws Exception {
        String role = "bc_w_" + db.replaceAll("[^a-z0-9_]", "");
        List<String> grants = new ArrayList<>();
        grants.add("CREATE ROLE " + role + " LOGIN");
        grants.add("GRANT USAGE ON SCHEMA " + SCHEMA + " TO " + role);
        for (String table : ExportDatabaseFixtures.TABLES) {
            if (!table.equals(withoutSelectOn)) {
                grants.add("GRANT SELECT ON " + SCHEMA + "." + table + " TO " + role);
            }
            if (!"bc_schema_version".equals(table)) {
                grants.add("GRANT INSERT ON " + SCHEMA + "." + table + " TO " + role);
            }
        }
        List<String> current = new ArrayList<>(CURRENT_TABLES);
        current.add("bc_source"); // design 11: bc_source is a current table
        grants.add("GRANT UPDATE ON " + qualified(current) + " TO " + role);
        pg.exec(db, grants.toArray(new String[0]));
        ExportDatabaseFixtures.databaseCredential(credentialsId, role, PASSWORD);
        return role;
    }

    /** A run request of u1 for a new approval-required job, rejected by a1; returns its id. */
    private String rejectedRequest(String jobName) throws Exception {
        FreeStyleProject job = ExportFixtures.controlledJob(j, jobName);
        String request = ExportFixtures.runRequest(job, "rights row");
        ExportFixtures.reject(request);
        return request;
    }

    /** The event ids of stream events (not snapshots) in {@code db}'s {@code bc_event}. */
    private static Set<String> streamEvents(String db) throws Exception {
        return pg.query(db, "SELECT event_id FROM " + SCHEMA + ".bc_event WHERE event_id NOT LIKE 'snapshot/%'").stream()
                .map(row -> row.get("event_id")).collect(Collectors.toCollection(TreeSet::new));
    }

    // ------------------------------------------------------------------ helpers

    private static String freshDatabase(String prefix) throws Exception {
        String db = pg.newDatabase(prefix);
        pg.exec(db, "CREATE SCHEMA " + SCHEMA);
        return db;
    }

    private static DatabaseExportTarget target(String name, String db) {
        return database(name, "127.0.0.1", pg.port(), db, SCHEMA, "db");
    }

    private static String testConnection() {
        return "descriptorByName/" + ExportFixtures.DATABASE_TYPE + "/testConnection";
    }

    /** The Test connection query for {@code db} with {@code credentialsId}, through the sniffer when there is one. */
    private String probe(String db, String credentialsId) {
        int port = sniffer != null ? sniffer.port() : pg.port();
        return "host=127.0.0.1&port=" + port + "&database=" + db + "&schema=" + SCHEMA + "&tlsMode=DISABLE&credentialsId=" + credentialsId;
    }

    private static String qualified(List<String> tables) {
        return tables.stream().map(t -> SCHEMA + "." + t).collect(Collectors.joining(", "));
    }

    private static void awaitCount(String what, String db, long min, String sql, Object... args) throws InterruptedException {
        eventually(what, () -> {
            try {
                return pg.count(db, sql, args) >= min;
            } catch (java.sql.SQLException e) {
                return false;
            }
        });
    }

    /** An uncontrolled, activated Freestyle job with a String parameter P and a Text parameter T. */
    private FreeStyleProject parameterised(String name) throws Exception {
        FreeStyleProject job = BatchControlFixtures.uncontrolled(j.createFreeStyleProject(name));
        job.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("P", ""), new TextParameterDefinition("T", "", "")));
        BatchControlFixtures.activateAsAdmin(job); // created under run control: not activated until then (D-45; note 109)
        return job;
    }

    /** The administrator builds {@code job} with P and T; waits until the run record is stored. */
    private FreeStyleBuild buildWith(FreeStyleProject job, String p, String t) throws Exception {
        FreeStyleBuild b;
        try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
            b = j.assertBuildStatusSuccess(job.scheduleBuild2(0, new Cause.UserIdCause("admin"),
                    new ParametersAction(new StringParameterValue("P", p), new TextParameterValue("T", t))));
        }
        j.waitUntilNoActivity(); // listeners that store the run record run when the build is finalized
        return b;
    }

    /** The {@code parameters} of the {@code bc_run} row of {@code runId}. */
    private static Map<String, Object> runParameters(String db, String runId) throws Exception {
        List<Map<String, String>> rows = pg.query(db, "SELECT parameters::text AS p FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId);
        assertEquals(1, rows.size(), "one bc_run row for " + runId);
        String json = rows.get(0).get("p");
        assertNotNull(json, runId + ": bc_run.parameters is set");
        return ChannelFixtures.Json.object(json);
    }

    /** The {@code parameters} object inside the payload of the {@code bc_event} row that {@code runId}'s {@code bc_run} row names. */
    private static Map<String, Object> payloadParameters(String db, String runId) throws Exception {
        String event = pg.query(db, "SELECT event_id FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId).get(0).get("event_id");
        List<Map<String, String>> rows = pg.query(db, "SELECT payload::text AS p FROM " + SCHEMA + ".bc_event WHERE event_id = ?", event);
        assertEquals(1, rows.size(), "one bc_event row for " + event);
        Map<String, Object> found = findObject(ChannelFixtures.Json.parse(rows.get(0).get("p")), "parameters");
        assertNotNull(found, "the payload of " + event + " carries a parameters object: " + rows.get(0).get("p"));
        return found;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> findObject(Object node, String key) {
        if (node instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) node;
            if (map.get(key) instanceof Map) {
                return (Map<String, Object>) map.get(key);
            }
            for (Object v : map.values()) {
                Map<String, Object> inner = findObject(v, key);
                if (inner != null) {
                    return inner;
                }
            }
        } else if (node instanceof List) {
            for (Object v : (List<Object>) node) {
                Map<String, Object> inner = findObject(v, key);
                if (inner != null) {
                    return inner;
                }
            }
        }
        return null;
    }

    /** The {@code parameters} of the stored run record line of {@code runId} (ARCHITECTURE 5: runs/YYYY-MM.jsonl). */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> storedRunParameters(YearMonth month, String runId) throws Exception {
        String line = Files.readAllLines(ExportFixtures.runs(month), StandardCharsets.UTF_8).stream()
                .filter(l -> l.contains("\"" + runId + "\"")).findFirst().orElse(null);
        assertNotNull(line, "the run record line of " + runId + " is in the runs file");
        Map<String, Object> record = ChannelFixtures.Json.object(line);
        Object parameters = record.get("parameters");
        assertTrue(parameters instanceof Map, "the run record line carries a parameters object: " + escaped(line));
        return (Map<String, Object>) parameters;
    }

    /** {@code value} without U+0000, U+0001 and U+FFFD. */
    private static String stripped(String value) {
        return value == null ? null : value.replace(String.valueOf(NUL), "").replace(String.valueOf(SOH), "")
                .replace(String.valueOf(REPLACEMENT), "");
    }

    /** {@code value} with every character below U+0020 and U+FFFD written as {@code <U+XXXX>}, for messages. */
    private static String escaped(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder();
        for (char c : value.toCharArray()) {
            if (c < 0x20 || c == REPLACEMENT) {
                sb.append(String.format(java.util.Locale.ROOT, "<U+%04X>", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
