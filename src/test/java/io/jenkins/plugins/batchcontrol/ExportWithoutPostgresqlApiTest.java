package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The PostgreSQL API plugin is an optional dependency (design section 8: "The kind is offered only
 * while the PostgreSQL API plugin, which carries the driver, is installed"; contract section 2:
 * "Without the plugin batch-control loads normally and the Database kind is not offered ... a stored
 * database target shows status 'Not delivered: the PostgreSQL API plugin is not installed'"). Matrix
 * row T-14-60 (note 408).
 *
 * <p>The step runs in a real Jenkins JVM started without {@code postgresql-api}, so it references
 * no {@code org.postgresql} type and no {@link ExportDatabaseFixtures} (which links the embedded
 * server). The timing knobs are set inside that JVM. Its webhook receiver is started there too.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md section 8, docs/SPEC.md item 14 (D-89) and the frozen
 * D-89 contract; no src/main knowledge.
 */
public class ExportWithoutPostgresqlApiTest {

    @RegisterExtension
    final RealJenkinsExtension rr = new RealJenkinsExtension().omitPlugins("postgresql-api");

    /**
     * T-14-60: without {@code postgresql-api}, batch-control is active; a JCasC document with a
     * database target and a webhook target applies; the database target is NOT_DELIVERED with a last
     * failure saying the PostgreSQL API plugin is not installed; the administrator's Batch Control
     * page offers "Webhook" and not "Database (PostgreSQL)"; the webhook target delivers a run.
     * Then the root page, Manage Jenkins and the Batch Control screen render and an approved run
     * executes once (the shared absence check).
     */
    @Test
    public void t_14_60_withoutThePostgresqlApiPluginNothingElseBreaks() throws Throwable {
        rr.then(ExportWithoutPostgresqlApiTest::bootWithoutDriver);
    }

    private static void bootWithoutDriver(JenkinsRule r) throws Throwable {
        assertNull(r.jenkins.getPlugin("postgresql-api"), "premise: the PostgreSQL API plugin is not installed");
        new ExportFixtures.Tunables().fast();
        try (ExportFixtures.Receiver receiver = new ExportFixtures.Receiver()) {
            ExportFixtures.secure(r);
            String marker = ChannelFixtures.marker("nodriver");
            ChannelFixtures.secretText("hook", receiver.url(marker));
            ChannelFixtures.secretText("sig", "no-driver-secret");
            ChannelFixtures.usernamePassword("db", "writer", "no-driver-password");
            ExportFixtures.casc(ExportFixtures.cascTargets(
                    ExportFixtures.yamlItem("database", "name", "stored-db", "host", "127.0.0.1", "database", "audit", "tlsMode", "DISABLE",
                            "credentialsId", "db"),
                    ExportFixtures.yamlItem("webhook", "name", "hook-target", "credentialsId", "hook", "signingCredentialsId", "sig")));
            assertEquals(java.util.List.of("stored-db", "hook-target"), ExportFixtures.storedNames(), "premise: JCasC stored both targets");

            ExportFixtures.runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            String runId = ExportFixtures.build(r, "nd-run");
            receiver.awaitAcknowledged(marker, "the webhook delivers without the driver", ExportFixtures.run(runId));
            ExportFixtures.awaitKind("stored-db", ExportStatus.Kind.NOT_DELIVERED);
            String failure = ExportFixtures.status("stored-db").getLastFailure();
            assertTrue(ExportFixtures.lower(failure).contains("postgresql api plugin is not installed"),
                    "the stored database target says why it does not deliver: " + failure);

            WebResponse page = ExportFixtures.get(r, "admin", ExportFixtures.CONFIG_PAGE);
            assertEquals(200, page.getStatusCode(), "the Batch Control page renders without the driver");
            String html = page.getContentAsString();
            assertTrue(html.contains("Record export"), "guard: the Record export entry renders without the driver, so the absence"
                    + " below is measured on it ('Webhook' alone is also the D-88 channel kind; note 409)");
            assertTrue(html.contains("Webhook"), "guard: the webhook kind is offered");
            assertFalse(html.contains("Database (PostgreSQL)"), "without the driver the database kind is not offered");
            assertFalse(html.contains("NoClassDefFoundError") || html.contains("ClassNotFoundException"), "no class-loading error");
        }
        OptionalDependencyFixtures.rootPageAndApprovedRunWork(r, "postgresql-api");
    }
}
