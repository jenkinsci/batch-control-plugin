package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.ops.export.DatabaseExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.ExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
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
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Administration of record export targets (SPEC item 14, D-89 criteria 2 and 8; design section 8
 * and contract sections 2 and 3): the refusals on save (TLS off to a host that is not loopback, a
 * webhook without a signing secret or with a URL that is neither {@code https} nor loopback
 * {@code http}, names, schema, a start month), who may add, change, remove, retry and resend, the
 * {@code CONFIG_CHANGE} record and the add menu. Matrix rows T-14-13 .. T-14-15, T-14-45 .. T-14-47,
 * T-14-52, T-14-53 and T-14-61 (note 408).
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

    // ------------------------------------------------------------------ helpers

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
