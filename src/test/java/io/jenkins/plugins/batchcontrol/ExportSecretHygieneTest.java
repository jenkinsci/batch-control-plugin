package io.jenkins.plugins.batchcontrol;

import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import net.sf.json.JSONObject;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
import static io.jenkins.plugins.batchcontrol.ExportFixtures.database;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.recordText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withExportTargets;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 14, eighth D-89 criterion, second half: "passwords, URLs and secrets never appear in
 * logs, records or screens" (design section 8 "The status never shows a password, a URL or a
 * secret"; contract section 7 "Never log a password, URL or secret"). Matrix rows T-14-50 and
 * T-14-51 (note 408).
 *
 * <p>Every path that handles a secret runs: a webhook that delivers (signed), a webhook answered
 * 503, a database target that delivers to the embedded PostgreSQL, a database target whose database
 * does not exist, Test connection, Send test batch, a resend, and the administrator's page saves that
 * add and remove a target. The needles are the database password, the webhook URL's marker, the
 * receiver's address and the signing secret.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 8 and 12 and the
 * frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportSecretHygieneTest {

    static final String SCHEMA = "batch_control";

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportDatabaseFixtures.Pg pg;

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private String password;
    private String signingSecret;
    private String okMarker;
    private String failMarker;
    private String db;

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
        receiver = new ExportFixtures.Receiver();
        ExportFixtures.secure(j);
        String token = UUID.randomUUID().toString().replace("-", "");
        password = "PGPASSMARK" + token;
        signingSecret = "SIGMARK" + token;
        okMarker = ChannelFixtures.marker("okhook");
        failMarker = ChannelFixtures.marker("failhook");
        ChannelFixtures.secretText("ok-hook", receiver.url(okMarker));
        ChannelFixtures.secretText("fail-hook", receiver.url(failMarker));
        ChannelFixtures.secretText("sig", signingSecret);
        ExportDatabaseFixtures.databaseCredential("export-db-cred", "postgres", password);
        db = pg.newDatabase("hygiene");
        pg.exec(db, "CREATE SCHEMA " + SCHEMA);
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
    }

    /** Runs every path that handles a secret and waits until each target has reached its state. */
    private void everyPath() throws Exception {
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        install(webhook("ok-hook-target", "ok-hook", "sig"), webhook("fail-hook-target", "fail-hook", "sig"),
                database("ok-db-target", "127.0.0.1", pg.port(), db, SCHEMA, "export-db-cred"),
                database("missing-db-target", "127.0.0.1", pg.port(), "no_such_database", SCHEMA, "export-db-cred"));
        receiver.answer(204);
        String runId = build(j, "hy-run");
        receiver.awaitAcknowledged(okMarker, "the run on the good webhook", run(runId));
        eventually("the run reaches the database", () -> {
            try {
                return pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_run WHERE run_id = ?", runId) == 1;
            } catch (java.sql.SQLException e) {
                return false;
            }
        });
        awaitCaughtUp("ok-db-target");
        awaitKind("missing-db-target", ExportStatus.Kind.NOT_DELIVERED);

        WebResponse probe = ChannelFixtures.postQuery(j, "admin", "descriptorByName/" + ExportFixtures.DATABASE_TYPE + "/testConnection",
                "host=127.0.0.1&port=" + pg.port() + "&database=" + db + "&schema=" + SCHEMA + "&tlsMode=DISABLE&credentialsId=export-db-cred");
        assertEquals(200, probe.getStatusCode(), "premise: Test connection answers");
        assertNoSecret(probe.getContentAsString(), "the Test connection answer");
        WebResponse test = ChannelFixtures.postQuery(j, "admin", "descriptorByName/" + ExportFixtures.WEBHOOK_TYPE + "/sendTestBatch",
                "credentialsId=ok-hook&signingCredentialsId=sig");
        assertEquals(200, test.getStatusCode(), "premise: Send test batch answers");
        assertNoSecret(test.getContentAsString(), "the Send test batch answer");
        WebResponse resend = ChannelFixtures.postQuery(j, "admin", CONFIG_PAGE + "exportResend",
                "target=ok-hook-target&month=" + StoreDataFixtures.monthName(thisMonth()));
        assertTrue(resend.getStatusCode() < 400, "premise: the resend is accepted");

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

        receiver.answer(503);
        build(j, "hy-run");
        receiver.awaitDeliveries(failMarker, 1);
        awaitKind("fail-hook-target", ExportStatus.Kind.NOT_DELIVERED);
    }

    /**
     * T-14-50: no record of the plugin's loggers, at any level, holds the database password, a
     * webhook URL marker, the receiver's address or the signing secret (message, parameters and the
     * thrown chain included). Premise: the paths that fail (a database that does not exist, a
     * webhook answered 503) did fail, and the password is the one the database target used to
     * deliver (so the check is not vacuous).
     */
    @Test
    public void t_14_50_noLogRecordCarriesAPasswordUrlOrSecret() throws Exception {
        List<LogRecord> records;
        try (LogRecorder log = new LogRecorder().record("io.jenkins.plugins.batchcontrol", Level.ALL).capture(50000).quiet()) {
            everyPath();
            records = new ArrayList<>(log.getRecords());
        }
        StandardUsernamePasswordCredentials used = (StandardUsernamePasswordCredentials) SystemCredentialsProvider.getInstance()
                .getCredentials().stream().filter(c -> c instanceof StandardUsernamePasswordCredentials
                        && "export-db-cred".equals(((StandardUsernamePasswordCredentials) c).getId())).findFirst().orElseThrow();
        assertEquals(password, used.getPassword().getPlainText(), "premise: the delivering database target used this password");
        for (LogRecord r : records) {
            assertNoSecret(ChannelFixtures.flatten(r), "log record " + r.getLoggerName() + " " + r.getLevel());
        }
    }

    /**
     * T-14-51: after every path, no file under JENKINS_HOME (the outbox, the cursors and the saved
     * configuration included) holds a needle; no CONFIG_CHANGE record does; the administrator's
     * Batch Control page (which shows each target's status, including the two failures), Manage
     * Jenkins and the Manage holder's Batch Control page do not; no {@code bc_event} payload in the
     * database does. Guard: the saved configuration names the credential id {@code export-db-cred},
     * and the page names the failing targets.
     */
    @Test
    public void t_14_51_noFileRecordOrScreenCarriesAPasswordUrlOrSecret() throws Exception {
        everyPath();
        List<String> needles = needles();
        assertEquals(List.of(), ChannelFixtures.filesContaining(j.jenkins.getRootDir(), needles.toArray(new String[0])),
                "no JENKINS_HOME file may hold a password, a URL or a secret in clear");
        assertFalse(ChannelFixtures.filesContaining(j.jenkins.getRootDir(), "export-db-cred").isEmpty(),
                "guard: the saved target list names its credential id");
        for (ChangeRecord r : configChanges()) {
            assertNoSecret(recordText(r), "CONFIG_CHANGE " + r.getId());
        }
        WebResponse page = ExportFixtures.get(j, "admin", CONFIG_PAGE);
        assertTrue(page.getContentAsString().contains("missing-db-target") && page.getContentAsString().contains("fail-hook-target"),
                "guard: the page shows the failing targets");
        assertNoSecret(page.getContentAsString(), "the administrator's Batch Control page");
        assertNoSecret(ExportFixtures.get(j, "admin", "manage/").getContentAsString(), "Manage Jenkins");
        assertNoSecret(ExportFixtures.get(j, "manager", CONFIG_PAGE).getContentAsString(), "the Manage holder's Batch Control page");
        for (String needle : needles) {
            assertEquals(0, pg.count(db, "SELECT count(*) FROM " + SCHEMA + ".bc_event WHERE payload::text LIKE ?", "%" + needle + "%"),
                    "no exported event holds " + needle);
        }
    }

    private List<String> needles() {
        return List.of(password, signingSecret, okMarker, failMarker, "127.0.0.1:" + receiver.port());
    }

    private void assertNoSecret(String text, String where) {
        for (String needle : needles()) {
            assertFalse(text.contains(needle), where + " must never hold " + needle);
        }
    }
}
