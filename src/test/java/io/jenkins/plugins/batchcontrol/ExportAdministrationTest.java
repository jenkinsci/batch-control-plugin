package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.ops.export.DatabaseExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.ExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import io.jenkins.plugins.batchcontrol.ops.export.WebhookExportTarget;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.sf.json.JSONObject;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.CONFIG_PAGE;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.adminFormTargets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.configChanges;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.copies;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.count;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.crafted;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.database;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.lower;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.paused;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.recordText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.startingAt;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.stored;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.storedNames;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withExportTargets;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Administration of record export targets (SPEC item 14, D-89 criteria 2 and 8; design section 8
 * and contract sections 2 and 3): the refusals on save (TLS off to a host that is not loopback, a
 * webhook without a signing secret or with a URL that is neither {@code https} nor loopback
 * {@code http}, names, schema, a start month), who may add, change, remove, retry and resend, the
 * {@code CONFIG_CHANGE} record and the add menu. Matrix rows T-14-13 .. T-14-15, T-14-45 .. T-14-47,
 * T-14-52, T-14-53 and T-14-61 (note 408), and the security-42 regressions T-14-67 (target names that
 * name a safe cursor file, S-42-03), T-14-69 (the CONFIG_CHANGE holds field names only, S-42-04) and
 * T-14-73 (a resend that cannot act is a client error, S-42-09) (note 410).
 *
 * <p>Refusals through the API are {@code setExportTargets} throwing {@code IllegalArgumentException}
 * with the stored list unchanged, as D-88's channels (ChannelNameTest; contract section 2 "follow
 * D-88's channel handling exactly"); through the page they are HTTP 400 with the list unchanged
 * (D-53). Targets that a row only stores are paused, so no row depends on a connection.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md section 8 and the frozen
 * D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportAdministrationTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private String marker;
    private String signingSecret;

    @BeforeAll
    public static void knobs() {
        CLASS_TUNABLES.fast();
    }

    @AfterAll
    public static void restoreKnobs() {
        CLASS_TUNABLES.restore();
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        receiver = new ExportFixtures.Receiver();
        ExportFixtures.secure(j);
        marker = ChannelFixtures.marker("admin");
        signingSecret = "sig-" + UUID.randomUUID().toString().replace("-", "");
        ChannelFixtures.secretText("hook", receiver.url(marker));
        ChannelFixtures.secretText("sig", signingSecret);
        ChannelFixtures.secretText("plain-http", "http://db.example.com/hook");
        ChannelFixtures.secretText("ftp-url", "ftp://127.0.0.1/hook");
        ChannelFixtures.secretText("https-url", "https://receiver.example.com/hook");
        ChannelFixtures.secretText("localhost-url", "http://localhost:1/hook");
        ExportDatabaseFixtures.databaseCredential("db", "writer", "unused-password");
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
    }

    private static BatchControlGlobalConfiguration cfg() {
        return BatchControlGlobalConfiguration.get();
    }

    private static List<ExportTarget> list(ExportTarget... targets) {
        return new ArrayList<>(Arrays.asList(targets));
    }

    private static void assertRefused(String what, ExportTarget... targets) {
        List<String> before = stored();
        assertThrows(IllegalArgumentException.class, () -> cfg().setExportTargets(list(targets)), what + " must be refused");
        assertEquals(before, stored(), what + ": a refused list leaves the stored list unchanged");
    }

    private static void assertAccepted(String what, ExportTarget... targets) {
        cfg().setExportTargets(list(targets));
        assertEquals(targets.length, cfg().getExportTargets().size(), what + " must be accepted");
    }

    private static DatabaseExportTarget plainDb(String name, String host) {
        return paused(database(name, host, 5432, "audit", "batch_control", "db"));
    }

    // ================================================================== refusals (criterion 2)

    /**
     * T-14-13 (criterion 2: "A database target without TLS to a host that is not a loopback address
     * is refused"): DISABLE to {@code db.example.com}, {@code 10.0.0.5}, {@code 128.0.0.1},
     * {@code 0.0.0.0} and {@code ::2} is refused. Guards: DISABLE to {@code localhost},
     * {@code 127.0.0.1}, {@code 127.5.6.7} and {@code ::1} is accepted, and VERIFY_FULL to
     * {@code db.example.com} is accepted.
     */
    @Test
    public void t_14_13_plainDatabaseConnectionOnlyToLoopback() {
        for (String host : new String[] {"db.example.com", "10.0.0.5", "128.0.0.1", "0.0.0.0", "::2"}) {
            assertRefused("DISABLE to " + host, plainDb("plain", host));
        }
        for (String host : new String[] {"localhost", "127.0.0.1", "127.5.6.7", "::1"}) {
            assertAccepted("guard: DISABLE to the loopback address " + host, plainDb("plain", host));
        }
        DatabaseExportTarget verified = plainDb("verified", "db.example.com");
        verified.setTlsMode(TlsMode.VERIFY_FULL);
        assertAccepted("guard: VERIFY_FULL to db.example.com", verified);
    }

    /**
     * T-14-14 (criterion 2: "a webhook target without a signing secret, or with a URL that is
     * neither https nor http to a loopback address, is refused"): a webhook without a signing
     * credential (null or blank), one whose URL credential holds {@code http://db.example.com/hook}
     * and one with {@code ftp://127.0.0.1/hook} are refused. Guards: {@code https://...},
     * {@code http://127.0.0.1:<port>/...} and {@code http://localhost:1/...} with a signing secret
     * are accepted.
     */
    @Test
    public void t_14_14_webhookNeedsASigningSecretAndAnAllowedUrl() {
        assertRefused("a webhook without a signing secret", paused(webhook("unsigned", "hook", null)));
        assertRefused("a webhook with a blank signing secret", paused(webhook("unsigned", "hook", "")));
        assertRefused("a webhook to plain http on another host", paused(webhook("plain", "plain-http", "sig")));
        assertRefused("a webhook to ftp", paused(webhook("ftp", "ftp-url", "sig")));
        assertAccepted("guard: https", paused(webhook("tls", "https-url", "sig")));
        assertAccepted("guard: http to 127.0.0.1", paused(webhook("loop", "hook", "sig")));
        assertAccepted("guard: http to localhost", paused(webhook("local", "localhost-url", "sig")));
    }

    /**
     * T-14-15 (criterion 2 through the page; D-53): the administrator's crafted saves of the Batch
     * Control page, each changing one item of {@code exportTargets}, answer HTTP 400 and leave the
     * stored list unchanged: DISABLE to {@code db.example.com}, a blank signing credential, a URL
     * credential with plain http to another host, two targets of one name, a schema
     * {@code a;drop}, and a new target from a month without a month. Guard: a crafted save adding a
     * valid target is stored.
     */
    @Test
    public void t_14_15_pageSaveRefusesWithStatus400() throws Exception {
        install(plainDb("base-db", "127.0.0.1"), paused(webhook("base-hook", "hook", "sig")));
        List<String> before = stored();
        List<JSONObject> items = adminFormTargets(j);
        assertEquals(2, items.size(), "premise: the page carries both targets: " + items);
        assertEquals(before, stored(), "premise: the administrator's unchanged save keeps the list");
        int db = "base-db".equals(items.get(0).optString("name")) ? 0 : 1;
        int hook = 1 - db;

        Map<String, UnaryOperator<JSONObject>> attempts = new LinkedHashMap<>();
        attempts.put("DISABLE to db.example.com", f -> withExportTargets(f, change(items, db, "host", "db.example.com")));
        attempts.put("a blank signing credential", f -> withExportTargets(f, change(items, hook, "signingCredentialsId", "")));
        attempts.put("plain http to another host", f -> withExportTargets(f, change(items, hook, "credentialsId", "plain-http")));
        attempts.put("two targets of one name", f -> withExportTargets(f, change(items, hook, "name", "base-db")));
        attempts.put("the schema a;drop", f -> withExportTargets(f, change(items, db, "schema", "a;drop")));
        attempts.put("from a month without a month", f -> {
            List<JSONObject> copy = copies(items);
            JSONObject extra = JSONObject.fromObject(items.get(hook).toString());
            extra.put("name", "new-from-month");
            extra.put("startPoint", "FROM_MONTH");
            extra.put("startMonth", "");
            copy.add(extra);
            return withExportTargets(f, copy);
        });
        for (Map.Entry<String, UnaryOperator<JSONObject>> attempt : attempts.entrySet()) {
            ExportFixtures.Saved saved = crafted(j, "admin", attempt.getValue());
            assertFalse(saved.tap.sent.isEmpty(), "premise: the crafted document was sent (" + attempt.getKey() + ")");
            assertEquals(400, saved.status(), attempt.getKey() + " must answer 400; " + saved.shown());
            assertEquals(before, stored(), attempt.getKey() + " must leave the stored list unchanged");
        }

        ExportFixtures.Saved ok = crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(items);
            JSONObject extra = JSONObject.fromObject(items.get(hook).toString());
            extra.put("name", "added-by-page");
            copy.add(extra);
            return withExportTargets(f, copy);
        });
        ChannelFixtures.assertSaved(ok.answer, "guard: a valid added target is saved");
        assertTrue(storedNames().contains("added-by-page"), "guard: the page binds exportTargets: " + storedNames());
    }

    /**
     * T-14-53 (contract section 2): names: two that differ only in case, blank, spaces only,
     * non-ASCII, with a tab, and 65 characters are refused; a 64-character name is accepted.
     * Schemas {@code Batch_control}, {@code 1abc}, {@code a-b}, {@code a;drop} and 64 characters are
     * refused; 63 characters are accepted. FROM_MONTH without a month, with {@code 2026-13} or with
     * {@code 26-01} is refused; with {@code 2026-01} it is accepted.
     */
    @Test
    public void t_14_53_namesSchemasAndStartMonthsAreChecked() {
        assertRefused("names that differ only in case", paused(webhook("Audit", "hook", "sig")), paused(webhook("audit", "hook", "sig")));
        for (String bad : new String[] {"", "   ", "감사", "a\tb", "n".repeat(65)}) {
            assertRefused("the name '" + bad + "'", paused(webhook(bad, "hook", "sig")));
        }
        assertAccepted("guard: a 64-character name", paused(webhook("n".repeat(64), "hook", "sig")));

        for (String bad : new String[] {"Batch_control", "1abc", "a-b", "a;drop", "s".repeat(64)}) {
            assertRefused("the schema '" + bad + "'", paused(database("schema", "127.0.0.1", 5432, "audit", bad, "db")));
        }
        assertAccepted("guard: a 63-character schema", paused(database("schema", "127.0.0.1", 5432, "audit", "s".repeat(63), "db")));

        for (String bad : new String[] {null, "", "2026-13", "26-01"}) {
            assertRefused("FROM_MONTH with the month '" + bad + "'",
                    paused(startingAt(webhook("from", "hook", "sig"), StartPoint.FROM_MONTH, bad)));
        }
        assertAccepted("guard: FROM_MONTH 2026-01", paused(startingAt(webhook("from", "hook", "sig"), StartPoint.FROM_MONTH, "2026-01")));
    }

    // ================================================================== permissions (criterion 8)

    /**
     * T-14-45 (criterion 8 "only Overall/Administer adds, changes, removes"; contract section 2 "A
     * BatchControl/Manage-only save keeps the stored list"): the Manage holder's save of the
     * rendered page goes through (the pending timeout is stored) and keeps the target list; the
     * Manage holder's crafted saves that remove every target, point the database at another host,
     * or add a target leave the list exactly as before. Guard: the administrator's identical
     * crafted removal empties the list.
     */
    @Test
    public void t_14_45_onlyAdministratorsChangeTheList() throws Exception {
        install(plainDb("kept-db", "127.0.0.1"), paused(webhook("kept-hook", "hook", "sig")));
        List<String> before = stored();
        List<JSONObject> items = adminFormTargets(j);
        int db = "kept-db".equals(items.get(0).optString("name")) ? 0 : 1;

        org.htmlunit.html.HtmlForm form = ChannelFixtures.settingsForm(j, ChannelFixtures.formClient(j, "manager"), CONFIG_PAGE);
        UsabilityFixtures.setField(form, "pendingTimeoutHours", "47");
        ChannelFixtures.assertSaved(ChannelFixtures.submitSettings(j, form), "premise: the manager's save goes through");
        assertEquals(47, cfg().getPendingTimeoutHours(), "premise: the manager's save was stored");
        assertEquals(before, stored(), "a Manage holder's save keeps the target list");

        Map<String, UnaryOperator<JSONObject>> attempts = new LinkedHashMap<>();
        attempts.put("remove every target", f -> withExportTargets(f, new ArrayList<>()));
        attempts.put("point the database at another host", f -> withExportTargets(f, change(items, db, "host", "127.0.0.9")));
        attempts.put("add a target", f -> {
            List<JSONObject> copy = copies(items);
            JSONObject extra = JSONObject.fromObject(items.get(1 - db).toString());
            extra.put("name", "intruder");
            copy.add(extra);
            return withExportTargets(f, copy);
        });
        for (Map.Entry<String, UnaryOperator<JSONObject>> attempt : attempts.entrySet()) {
            ExportFixtures.Saved saved = crafted(j, "manager", attempt.getValue());
            assertFalse(saved.tap.sent.isEmpty(), "premise: the crafted document was sent (" + attempt.getKey() + ")");
            assertEquals(before, stored(), "a Manage holder must not " + attempt.getKey());
        }
        crafted(j, "admin", f -> withExportTargets(f, new ArrayList<>()));
        assertTrue(stored().isEmpty(), "guard: the administrator's identical crafted removal empties the list");
    }

    /**
     * T-14-46 (criterion 8 "resends"; contract section 3 {@code exportResend}): a GET answers 405;
     * the Manage holder's and the reader's POSTs answer 403; an unknown target answers 404; a month
     * that is not retained ({@code 1999-01}) and a malformed month answer 400; none of these writes
     * a CONFIG_CHANGE. The administrator's resend of this month redirects back (below 400), writes
     * one CONFIG_CHANGE by {@code admin} reading "Record export target resend-target: resend from
     * <month>", and the run already delivered is acknowledged again.
     */
    @Test
    public void t_14_46_resendNeedsPostAndAdministerAndIsRecorded() throws Exception {
        install(webhook("resend-target", "hook", "sig"));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "adm-resend");
        receiver.awaitAcknowledged(marker, "the run", run(runId));
        ExportFixtures.awaitCaughtUp("resend-target");
        String month = StoreDataFixtures.monthName(thisMonth());
        String path = CONFIG_PAGE + "exportResend";
        String query = "target=resend-target&month=" + month;
        int records = configChanges().size();

        assertEquals(405, ChannelFixtures.getQuery(j, "admin", path, query).getStatusCode(), "a resend requires POST");
        for (String user : new String[] {"manager", "reader"}) {
            assertEquals(403, ChannelFixtures.postQuery(j, user, path, query).getStatusCode(), user + " may not resend");
        }
        assertEquals(404, ChannelFixtures.postQuery(j, "admin", path, "target=no-such-target&month=" + month).getStatusCode(),
                "an unknown target is 404");
        for (String bad : new String[] {"1999-01", "2026-13", "x"}) {
            assertEquals(400, ChannelFixtures.postQuery(j, "admin", path, "target=resend-target&month=" + bad).getStatusCode(),
                    "the month " + bad + " is not a retained month");
        }
        assertEquals(records, configChanges().size(), "refused resends write nothing");

        long acknowledged = count(receiver.acknowledged(marker), run(runId));
        WebResponse ok = ChannelFixtures.postQuery(j, "admin", path, query);
        assertTrue(ok.getStatusCode() < 400, "the administrator's resend is accepted, got " + ok.getStatusCode());
        List<ChangeRecord> after = configChanges();
        assertEquals(records + 1, after.size(), "a resend writes one CONFIG_CHANGE");
        ChangeRecord record = after.get(after.size() - 1);
        assertEquals("admin", record.getUser(), "the record names the administrator");
        assertTrue(recordText(record).contains("Record export target resend-target: resend from " + month),
                "the record reads as the contract says: " + recordText(record));
        ExportFixtures.eventually("the resend sends the run again",
                () -> count(receiver.acknowledged(marker), run(runId)) > acknowledged);
    }

    /**
     * T-14-47 (criterion 8 "retries"; contract section 3 {@code exportRetry}): a GET answers 405; the
     * Manage holder's and the reader's POSTs answer 403; an unknown target answers 404. Guard: the
     * administrator's POST redirects back (below 400).
     */
    @Test
    public void t_14_47_retryNeedsPostAndAdminister() throws Exception {
        install(paused(webhook("retry-target", "hook", "sig")));
        String path = CONFIG_PAGE + "exportRetry";
        assertEquals(405, ChannelFixtures.getQuery(j, "admin", path, "target=retry-target").getStatusCode(), "Retry now requires POST");
        for (String user : new String[] {"manager", "reader"}) {
            assertEquals(403, ChannelFixtures.postQuery(j, user, path, "target=retry-target").getStatusCode(), user + " may not retry");
        }
        assertEquals(404, ChannelFixtures.postQuery(j, "admin", path, "target=no-such-target").getStatusCode(), "an unknown target is 404");
        assertTrue(ChannelFixtures.postQuery(j, "admin", path, "target=retry-target").getStatusCode() < 400, "guard: the administrator retries");
    }

    // ================================================================== recording and the page

    /**
     * T-14-52 (design sections 8 and 9 "Recording"; D-52): the administrator adds a webhook target
     * from now on the page: one CONFIG_CHANGE by {@code admin} names the target and its start point,
     * and never the URL, the receiver's address or the signing secret. Removing it writes one more
     * naming it. An unchanged save writes none.
     */
    @Test
    public void t_14_52_addingAndRemovingATargetIsRecordedWithoutSecrets() throws Exception {
        install(paused(webhook("existing", "hook", "sig")));
        List<JSONObject> items = adminFormTargets(j);
        int records = configChanges().size();

        ExportFixtures.Saved added = crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(items);
            JSONObject extra = JSONObject.fromObject(items.get(0).toString());
            extra.put("name", "recorded-target");
            extra.put("startPoint", "NOW");
            extra.put("enabled", false);
            copy.add(extra);
            return withExportTargets(f, copy);
        });
        ChannelFixtures.assertSaved(added.answer, "premise: the administrator adds a target");
        assertTrue(storedNames().contains("recorded-target"), "premise: the target is stored: " + storedNames());
        List<ChangeRecord> after = configChanges();
        assertEquals(records + 1, after.size(), "adding a target writes one CONFIG_CHANGE");
        ChangeRecord record = after.get(after.size() - 1);
        String text = recordText(record);
        assertEquals("admin", record.getUser(), "the record names the administrator");
        assertTrue(text.contains("recorded-target"), "the record names the target: " + text);
        assertTrue(text.contains("NOW") || lower(text).contains("from now"), "the record names the start point: " + text);
        assertNoSecrets(text);

        ExportFixtures.Saved removed = crafted(j, "admin", f -> withExportTargets(f, copies(items)));
        ChannelFixtures.assertSaved(removed.answer, "premise: the administrator removes the target");
        assertFalse(storedNames().contains("recorded-target"), "premise: the target is removed");
        List<ChangeRecord> afterRemoval = configChanges();
        assertEquals(records + 2, afterRemoval.size(), "removing a target writes one CONFIG_CHANGE");
        assertTrue(recordText(afterRemoval.get(afterRemoval.size() - 1)).contains("recorded-target"), "the removal names the target");
        assertNoSecrets(recordText(afterRemoval.get(afterRemoval.size() - 1)));

        adminFormTargets(j);
        assertEquals(records + 2, configChanges().size(), "an unchanged save writes no CONFIG_CHANGE: " + configChanges());
    }

    /**
     * T-14-61 (design section 8; contract section 8): the administrator's Batch Control page has the
     * "Record export" entry and offers "Database (PostgreSQL)" and "Webhook" to add; a saved paused
     * target's block shows its name and the status "Paused". Negative: the page never shows the
     * signing secret or the receiver's address.
     */
    @Test
    public void t_14_61_pageOffersBothKindsOfTarget() throws Exception {
        install(paused(webhook("shown-target", "hook", "sig")));
        WebResponse page = ExportFixtures.get(j, "admin", CONFIG_PAGE);
        assertEquals(200, page.getStatusCode(), "the administrator opens the page");
        String html = page.getContentAsString();
        String text = visible(html);
        assertTrue(html.contains("Record export"), "the page has the Record export entry");
        assertTrue(html.contains("Database (PostgreSQL)"), "the add menu offers the database kind");
        assertTrue(html.contains("Webhook"), "the add menu offers the webhook kind");
        assertTrue(html.contains("shown-target"), "the saved target's block is shown");
        assertTrue(text.contains("Paused"), "a paused target's status line says Paused: " + text);
        assertFalse(html.contains(signingSecret), "the page never shows the signing secret");
        assertFalse(html.contains(marker), "the page never shows the receiver's address");
    }


    // ================================================================== security-42 (note 410)

    /**
     * T-14-67 (security-42 S-42-03; design section 8 "Name: unique regardless of letter case, 1 to 64
     * letters, digits, {@code .}, {@code -} or {@code _}, not starting with {@code .} and not a
     * Windows device name"; contract section 2): the names {@code " audit"}, {@code "audit "},
     * {@code .hidden}, {@code a/b}, {@code ..}, {@code CON}, {@code nul}, {@code com1.txt},
     * {@code LPT9}, {@code Aux.log}, {@code prn}, 65 characters and the empty name are refused by
     * {@code setExportTargets} (IllegalArgumentException, the stored list unchanged), and the
     * administrator's POST of {@code checkName} (through both kinds) answers {@code error} for each.
     * Guards: {@code audit-copy}, {@code A_1.b}, {@code CONSOLE}, {@code com10} and 64 characters are
     * accepted exactly as given and are no error for {@code checkName}.
     */
    @Test
    public void t_14_67_targetNamesAreSafeFileNames() throws Exception {
        String[] refused = {" audit", "audit ", ".hidden", "a/b", "..", "CON", "nul", "com1.txt", "LPT9", "Aux.log", "prn",
            "n".repeat(65), ""};
        for (String bad : refused) {
            assertRefused("the name '" + bad + "'", paused(webhook(bad, "hook", "sig")));
            for (String type : new String[] {ExportFixtures.DATABASE_TYPE, ExportFixtures.WEBHOOK_TYPE}) {
                WebResponse r = ChannelFixtures.postQuery(j, "admin", "descriptorByName/" + type + "/checkName", "value=" + ChannelFixtures.q(bad));
                assertEquals(200, r.getStatusCode(), type + ": checkName answers for '" + bad + "'");
                assertEquals("error", validationKind(r), type + ": checkName must refuse '" + bad + "': "
                        + ApproverFormFixtures.excerpt(r.getContentAsString()));
            }
        }
        for (String good : new String[] {"audit-copy", "A_1.b", "CONSOLE", "com10", "n".repeat(64)}) {
            assertAccepted("guard: the name '" + good + "'", paused(webhook(good, "hook", "sig")));
            assertEquals(List.of(good), cfg().getExportTargets().stream().map(ExportTarget::getName).collect(Collectors.toList()),
                    "guard: the name is kept exactly as given");
            for (String type : new String[] {ExportFixtures.DATABASE_TYPE, ExportFixtures.WEBHOOK_TYPE}) {
                WebResponse r = ChannelFixtures.postQuery(j, "admin", "descriptorByName/" + type + "/checkName", "value=" + ChannelFixtures.q(good));
                assertNotEquals("error", validationKind(r), type + ": guard: checkName accepts '" + good + "': "
                        + ApproverFormFixtures.excerpt(r.getContentAsString()));
            }
        }
    }

    /**
     * T-14-69 (security-42 S-42-04, fix direction (a); design section 8 "A save that changes a target
     * writes CONFIG_CHANGE (D-52) with field names only"; section 9 "The CONFIG_CHANGE that records
     * the new target names its start point"): the administrator, on the page, (1) adds a database
     * target (VERIFY_CA to a distinctive host, port 54329, database, schema and credential id) and a
     * webhook target (distinctive URL and signing credential ids), both from now and paused; (2)
     * changes every connection field of both; (3) removes both. Each save writes CONFIG_CHANGE
     * records by {@code admin} that name both targets (the first also the start point, the second
     * the changed fields {@code host}, {@code port}, {@code schema}, {@code tlsMode},
     * {@code credentialsId} and {@code signingCredentialsId}) and hold none of the values: no host,
     * port, database, schema, TLS mode, credential id, URL, signing credential id or secret, old or
     * new. Premise: each save was stored.
     */
    @Test
    public void t_14_69_configChangeOfATargetHoldsFieldNamesOnly() throws Exception {
        String tok = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String host1 = "auditdb-" + tok + ".internal";
        String host2 = "auditdb2-" + tok + ".internal";
        String db1 = "auditdb_" + tok;
        String db2 = "auditdb2_" + tok;
        String schema1 = "sch_" + tok;
        String schema2 = "sch2_" + tok;
        String cred1 = "cred-" + tok;
        String cred2 = "cred2-" + tok;
        String url1 = "url-" + tok;
        String url2 = "url2-" + tok;
        String sign1 = "sign-" + tok;
        String sign2 = "sign2-" + tok;
        String secret1 = "SIGNA" + tok;
        String secret2 = "SIGNB" + tok;
        ExportDatabaseFixtures.databaseCredential(cred1, "writer", "pw-" + tok);
        ExportDatabaseFixtures.databaseCredential(cred2, "writer", "pw-" + tok);
        ChannelFixtures.secretText(url1, "https://recv-" + tok + ".example/hook");
        ChannelFixtures.secretText(url2, "https://recv2-" + tok + ".example/hook");
        ChannelFixtures.secretText(sign1, secret1);
        ChannelFixtures.secretText(sign2, secret2);
        List<String> values = List.of(host1, host2, "54329", "54330", db1, db2, schema1, schema2, cred1, cred2, url1, url2, sign1, sign2,
                "recv-" + tok, "recv2-" + tok, secret1, secret2, "pw-" + tok, "VERIFY_CA", "verify-ca", "VERIFY_FULL", "verify-full",
                "127.0.0.1", signingSecret, marker);

        install(plainDb("base-db", "127.0.0.1"), paused(webhook("base-hook", "hook", "sig")));
        List<JSONObject> items = adminFormTargets(j);
        int db = "base-db".equals(items.get(0).optString("name")) ? 0 : 1;
        int hook = 1 - db;

        JSONObject addDb = JSONObject.fromObject(items.get(db).toString());
        addDb.put("name", "rec-db");
        addDb.put("host", host1);
        addDb.put("port", "54329");
        addDb.put("database", db1);
        addDb.put("schema", schema1);
        addDb.put("tlsMode", "VERIFY_CA");
        addDb.put("credentialsId", cred1);
        addDb.put("startPoint", "NOW");
        addDb.put("enabled", false);
        JSONObject addHook = JSONObject.fromObject(items.get(hook).toString());
        addHook.put("name", "rec-hook");
        addHook.put("credentialsId", url1);
        addHook.put("signingCredentialsId", sign1);
        addHook.put("startPoint", "NOW");
        addHook.put("enabled", false);
        int before = configChanges().size();
        ExportFixtures.Saved added = crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(items);
            copy.add(addDb);
            copy.add(addHook);
            return withExportTargets(f, copy);
        });
        ChannelFixtures.assertSaved(added.answer, "premise: the administrator adds both targets");
        assertEquals(host1, storedDatabase("rec-db").getHost(), "premise: the database target is stored as added");
        assertEquals(sign1, storedWebhook("rec-hook").getSigningCredentialsId(), "premise: the webhook target is stored as added");
        String addText = newRecordsText(before, "adding the targets");
        assertTrue(addText.contains("rec-db") && addText.contains("rec-hook"), "the records name both targets: " + addText);
        assertTrue(addText.contains("NOW") || lower(addText).contains("from now"), "the records name the start point: " + addText);
        assertNoValues(addText, values, "adding the targets");

        List<JSONObject> current = adminFormTargets(j);
        before = configChanges().size();
        ExportFixtures.Saved changed = crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(current);
            for (JSONObject item : copy) {
                if ("rec-db".equals(item.optString("name"))) {
                    item.put("host", host2);
                    item.put("port", "54330");
                    item.put("database", db2);
                    item.put("schema", schema2);
                    item.put("tlsMode", "VERIFY_FULL");
                    item.put("credentialsId", cred2);
                } else if ("rec-hook".equals(item.optString("name"))) {
                    item.put("credentialsId", url2);
                    item.put("signingCredentialsId", sign2);
                }
            }
            return withExportTargets(f, copy);
        });
        ChannelFixtures.assertSaved(changed.answer, "premise: the administrator changes both targets");
        DatabaseExportTarget storedDb = storedDatabase("rec-db");
        assertEquals(List.of(host2, 54330, db2, schema2, TlsMode.VERIFY_FULL, cred2),
                List.of(storedDb.getHost(), storedDb.getPort(), storedDb.getDatabase(), storedDb.getSchema(), storedDb.getTlsMode(),
                        storedDb.getCredentialsId()), "premise: every connection field of the database target changed");
        assertEquals(List.of(url2, sign2), List.of(storedWebhook("rec-hook").getCredentialsId(), storedWebhook("rec-hook").getSigningCredentialsId()),
                "premise: both credentials of the webhook target changed");
        String changeText = newRecordsText(before, "changing the targets");
        assertTrue(changeText.contains("rec-db") && changeText.contains("rec-hook"), "the records name both targets: " + changeText);
        for (String field : new String[] {"host", "schema", "tlsMode", "credentialsId", "signingCredentialsId"}) {
            assertTrue(lower(changeText).contains(lower(field)), "the records name the changed field " + field + ": " + changeText);
        }
        assertTrue(Pattern.compile("(?i)\\bport\\b").matcher(changeText).find(), "the records name the changed field port: " + changeText);
        assertNoValues(changeText, values, "changing the targets");

        List<JSONObject> last = adminFormTargets(j);
        before = configChanges().size();
        ExportFixtures.Saved removed = crafted(j, "admin", f -> withExportTargets(f, last.stream()
                .filter(item -> !item.optString("name").startsWith("rec-")).map(item -> JSONObject.fromObject(item.toString()))
                .collect(Collectors.toList())));
        ChannelFixtures.assertSaved(removed.answer, "premise: the administrator removes both targets");
        assertEquals(List.of("base-db", "base-hook"), storedNames().stream().sorted().collect(Collectors.toList()), "premise: both are removed");
        String removeText = newRecordsText(before, "removing the targets");
        assertTrue(removeText.contains("rec-db") && removeText.contains("rec-hook"), "the records name both targets: " + removeText);
        assertNoValues(removeText, values, "removing the targets");
    }

    /**
     * T-14-73 (security-42 S-42-09; contract section 3 {@code exportResend}: "400 for a month that
     * is not retained", {@code exportRetry} and {@code exportResend}: "404 for an unknown target";
     * design section 8 "Resend ... acts on the saved target, so a block not saved yet has none"): a
     * default target delivers an M-3 run record; retention with a one-month period then deletes M-3
     * (premise: {@code retainedMonths()} named M-3 before and does not after). The administrator's
     * resend from M-3 and from next month each answer 400; with a second target set by
     * {@code setExportTargets} but not saved (the state of a JCasC apply or a page save before
     * {@code save()}), a resend and a retry naming it answer 404. None writes a CONFIG_CHANGE and
     * none answers 500. Guard: the resend of this month for the saved target is accepted. Not
     * covered: the startup window of S-42-09 itself (note 410).
     */
    @Test
    public void t_14_73_resendThatCannotActIsAClientError() throws Exception {
        YearMonth m3 = thisMonth().minusMonths(3);
        String oldRun = ExportFixtures.pastRun("gone-old", m3);
        install(webhook("gone-target", "hook", "sig"));
        receiver.awaitAcknowledged(marker, "the M-3 run record", run(oldRun));
        ExportFixtures.awaitCaughtUp("gone-target");
        assertTrue(RecordExporter.get().retainedMonths().contains(m3), "premise: M-3 is a retained month: " + RecordExporter.get().retainedMonths());
        cfg().setRetentionMonths(1);
        cfg().save();
        ExportFixtures.retention();
        assertTrue(FileStore.get().listRunRecords(m3).isEmpty(), "premise: retention deleted M-3");
        assertFalse(RecordExporter.get().retainedMonths().contains(m3), "premise: M-3 is no longer a retained month: "
                + RecordExporter.get().retainedMonths());

        String path = CONFIG_PAGE + "exportResend";
        WebResponse ok = ChannelFixtures.postQuery(j, "admin", path, "target=gone-target&month=" + StoreDataFixtures.monthName(thisMonth()));
        assertTrue(ok.getStatusCode() < 400, "guard: the resend of this month is accepted, got " + ok.getStatusCode());
        int records = configChanges().size();

        for (YearMonth month : new YearMonth[] {m3, thisMonth().plusMonths(1)}) {
            WebResponse r = ChannelFixtures.postQuery(j, "admin", path, "target=gone-target&month=" + StoreDataFixtures.monthName(month));
            assertEquals(400, r.getStatusCode(), "a resend from " + month + ", which is not retained, is a client error");
        }
        cfg().setExportTargets(list(webhook("gone-target", "hook", "sig"), paused(webhook("not-saved", "hook", "sig"))));
        WebResponse resend = ChannelFixtures.postQuery(j, "admin", path, "target=not-saved&month=" + StoreDataFixtures.monthName(thisMonth()));
        assertEquals(404, resend.getStatusCode(), "a resend of a target that is not saved yet is 404, never 500");
        WebResponse retry = ChannelFixtures.postQuery(j, "admin", CONFIG_PAGE + "exportRetry", "target=not-saved");
        assertEquals(404, retry.getStatusCode(), "a retry of a target that is not saved yet is 404, never 500");
        assertEquals(records, configChanges().size(), "refused resends write no CONFIG_CHANGE");
    }

    // ------------------------------------------------------------------ helpers

    /** The stored database target named {@code name}. */
    private static DatabaseExportTarget storedDatabase(String name) {
        return (DatabaseExportTarget) cfg().getExportTargets().stream().filter(t -> name.equals(t.getName())).findFirst()
                .orElseThrow(() -> new AssertionError("no stored target " + name + ": " + storedNames()));
    }

    /** The stored webhook target named {@code name}. */
    private static WebhookExportTarget storedWebhook(String name) {
        return (WebhookExportTarget) cfg().getExportTargets().stream().filter(t -> name.equals(t.getName())).findFirst()
                .orElseThrow(() -> new AssertionError("no stored target " + name + ": " + storedNames()));
    }

    /** The text of the CONFIG_CHANGE records written since there were {@code before}; fails unless there is one by admin. */
    private static String newRecordsText(int before, String what) {
        List<ChangeRecord> all = configChanges();
        assertTrue(all.size() > before, what + " writes a CONFIG_CHANGE");
        List<ChangeRecord> fresh = all.subList(before, all.size());
        for (ChangeRecord r : fresh) {
            assertEquals("admin", r.getUser(), what + ": the record names the administrator: " + recordText(r));
        }
        return fresh.stream().map(ExportFixtures::recordText).collect(Collectors.joining("\n"));
    }

    private static void assertNoValues(String text, List<String> values, String what) {
        for (String value : values) {
            assertFalse(text.toLowerCase(Locale.ROOT).contains(value.toLowerCase(Locale.ROOT)),
                    what + ": a CONFIG_CHANGE holds field names only, never the value '" + value + "': " + text);
        }
    }

    private void assertNoSecrets(String text) {
        for (String secret : new String[] {signingSecret, marker, "127.0.0.1:" + receiver.port(), "unused-password"}) {
            assertFalse(text.contains(secret), "a record never carries a URL or a secret (" + secret + "): " + text);
        }
    }

    /** A copy of {@code items} with {@code key} of item {@code index} set to {@code value}. */
    private static List<JSONObject> change(List<JSONObject> items, int index, String key, Object value) {
        List<JSONObject> copy = copies(items);
        copy.get(index).put(key, value);
        return copy;
    }
}
