package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.MysqlExportTarget;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MariaDB API plugin is an optional dependency (docs/DESIGN-RECORD-EXPORT.md section 11a
 * "Without the plugin the kind is not offered"; contract section 12: {@code isAvailable()} "true only
 * with mariadb-api", and a stored target's last failure "MariaDB API plugin is not installed").
 * Matrix row T-14-98 (note 416), the twin of T-14-60 for the third kind.
 *
 * <p>The step runs in a real Jenkins JVM started without {@code mariadb-api}, so it references no
 * {@code org.mariadb} type and no {@link ExportMysqlFixtures} (which links the embedded server and
 * the driver). The timing knobs are set inside that JVM, and its webhook receiver is started there.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 8 and 11a, docs/SPEC.md item 14 (D-89) and
 * the frozen D-89 contract; no src/main knowledge.
 */
public class ExportMysqlWithoutMariadbApiTest {

    @RegisterExtension
    final RealJenkinsExtension rr = new RealJenkinsExtension().omitPlugins("mariadb-api");

    /**
     * T-14-98: without {@code mariadb-api}, batch-control is active; the kind's descriptor exists
     * (a stored target still binds) and {@code isAvailable()} is false; the administrator's Batch
     * Control page, with no such target stored, renders the "Record export" entry and offers
     * "Database (PostgreSQL)" and "Webhook" but not "Database (MySQL / MariaDB)". A JCasC document
     * with a {@code mysql} target and a webhook target then applies; the MySQL / MariaDB target is
     * NOT_DELIVERED with a last failure saying the MariaDB API plugin is not installed, while the
     * webhook target delivers a run. The root page, Manage Jenkins and the Batch Control screen
     * render and an approved run executes once (the shared absence check).
     */
    @Test
    public void t_14_98_withoutTheMariadbApiPluginNothingElseBreaks() throws Throwable {
        rr.then(ExportMysqlWithoutMariadbApiTest::bootWithoutDriver);
    }

    private static void bootWithoutDriver(JenkinsRule r) throws Throwable {
        assertNull(r.jenkins.getPlugin("mariadb-api"), "premise: the MariaDB API plugin is not installed");
        new ExportFixtures.Tunables().fast();
        try (ExportFixtures.Receiver receiver = new ExportFixtures.Receiver()) {
            ExportFixtures.secure(r);
            MysqlExportTarget.DescriptorImpl d = r.jenkins.getDescriptorByType(MysqlExportTarget.DescriptorImpl.class);
            assertNotNull(d, "the kind's descriptor is registered without the driver, so a stored target binds");
            assertFalse(d.isAvailable(), "without the MariaDB API plugin the kind is not available");

            WebResponse page = ExportFixtures.get(r, "admin", ExportFixtures.CONFIG_PAGE);
            assertEquals(200, page.getStatusCode(), "the Batch Control page renders without the driver");
            String html = page.getContentAsString();
            assertTrue(html.contains("Record export"), "guard: the Record export entry renders, so the absence below is measured on it");
            assertTrue(html.contains("Database (PostgreSQL)") && html.contains("Webhook"), "guard: the add menu offers the other kinds");
            assertFalse(html.contains("Database (MySQL / MariaDB)"), "without the driver the MySQL / MariaDB kind is not offered");
            assertFalse(html.contains("NoClassDefFoundError") || html.contains("ClassNotFoundException"), "no class-loading error");

            String marker = ChannelFixtures.marker("nomariadb");
            ChannelFixtures.secretText("hook", receiver.url(marker));
            ChannelFixtures.secretText("sig", "no-mariadb-secret");
            ChannelFixtures.usernamePassword("my", "writer", "no-mariadb-password");
            ExportFixtures.casc(ExportFixtures.cascTargets(
                    ExportFixtures.yamlItem("mysql", "name", "stored-my", "host", "127.0.0.1", "port", "3306", "database", "audit",
                            "tlsMode", "DISABLE", "credentialsId", "my"),
                    ExportFixtures.yamlItem("webhook", "name", "hook-target", "credentialsId", "hook", "signingCredentialsId", "sig")));
            assertEquals(java.util.List.of("stored-my", "hook-target"), ExportFixtures.storedNames(), "premise: JCasC stored both targets");

            ExportFixtures.runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            String runId = ExportFixtures.build(r, "nm-run");
            receiver.awaitAcknowledged(marker, "the webhook delivers without the driver", ExportFixtures.run(runId));
            ExportFixtures.awaitKind("stored-my", ExportStatus.Kind.NOT_DELIVERED);
            String failure = ExportFixtures.status("stored-my").getLastFailure();
            assertTrue(ExportFixtures.lower(failure).contains("mariadb api plugin is not installed"),
                    "the stored target says why it does not deliver: " + failure);
            WebResponse again = ExportFixtures.get(r, "admin", ExportFixtures.CONFIG_PAGE);
            assertEquals(200, again.getStatusCode(), "the page renders with the stored target");
            assertTrue(again.getContentAsString().contains("stored-my"), "the stored target's block is shown");
        }
        OptionalDependencyFixtures.rootPageAndApprovedRunWork(r, "mariadb-api");
    }
}
