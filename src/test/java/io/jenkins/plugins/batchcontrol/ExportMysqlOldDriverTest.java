package io.jenkins.plugins.batchcontrol;

import hudson.PluginWrapper;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.MysqlExportTarget;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The run-time driver floor (docs/DESIGN-RECORD-EXPORT.md section 11a "Driver": "below 4.0.0, which
 * is the first version that checks certificates only against the Java trust store, it makes no
 * connection and says so in the status"; contract section 12: "a missing NonRegisteringDriver class
 * also means below 4.0.0 ... lastFailure contains 'MariaDB API plugin 4.0.0 or later is required'").
 * Matrix row T-14-99 (note 416).
 *
 * <p>A real Jenkins JVM installs the MariaDB API plugin the BOM manages (release-manager 0343d39d:
 * 3.5.10, whose driver has no {@code org.mariadb.jdbc.NonRegisteringDriver}), not the 4.0.0 test
 * jar {@code JenkinsRule} sees. The step names driver classes only as strings and references no
 * {@link ExportMysqlFixtures}.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md section 11a and the frozen D-89 contract; no src/main
 * knowledge.
 */
public class ExportMysqlOldDriverTest {

    /** A quiet period of at least five backoff periods of the fast knobs (100, 200, 400 ms, the last repeating). */
    static final long QUIET_MS = 2_000;

    @RegisterExtension
    final RealJenkinsExtension rr = new RealJenkinsExtension();

    /**
     * T-14-99: premise: the installed MariaDB API plugin is a 3.x version and its class loader has
     * no {@code org.mariadb.jdbc.NonRegisteringDriver}. A MySQL / MariaDB target with DISABLE to a
     * loopback listener that counts the connections it accepts, and a webhook target, are stored; a
     * run is made. The webhook target delivers the run; the MySQL / MariaDB target is NOT_DELIVERED
     * with a last failure saying the MariaDB API plugin 4.0.0 or later is required, and the listener
     * has accepted no connection, then or after a quiet period of {@value #QUIET_MS} ms (no
     * connection is made below the floor). The root page, Manage Jenkins and the Batch Control screen
     * render and an approved run executes once.
     */
    @Test
    public void t_14_99_aDriverBelow4IsRefusedWithoutConnecting() throws Throwable {
        rr.then(ExportMysqlOldDriverTest::bootWithOldDriver);
    }

    private static void bootWithOldDriver(JenkinsRule r) throws Throwable {
        PluginWrapper plugin = r.jenkins.getPluginManager().getPlugin("mariadb-api");
        assertNotNull(plugin, "premise: the MariaDB API plugin is installed");
        assertTrue(plugin.getVersion().startsWith("3."), "premise: the installed MariaDB API plugin is below 4.0.0: " + plugin.getVersion());
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.mariadb.jdbc.NonRegisteringDriver", false, plugin.classLoader),
                "premise: the installed driver has no NonRegisteringDriver (added in 3.5.11)");

        AtomicInteger accepted = new AtomicInteger();
        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                ExportFixtures.Receiver receiver = new ExportFixtures.Receiver()) {
            Thread acceptor = new Thread(() -> {
                while (!listener.isClosed()) {
                    try (Socket s = listener.accept()) {
                        accepted.incrementAndGet();
                    } catch (IOException e) {
                        return;
                    }
                }
            }, "export-test-old-driver-listener");
            acceptor.setDaemon(true);
            acceptor.start();

            new ExportFixtures.Tunables().fast();
            ExportFixtures.secure(r);
            String marker = ChannelFixtures.marker("olddriver");
            ChannelFixtures.secretText("hook", receiver.url(marker));
            ChannelFixtures.secretText("sig", "old-driver-secret");
            ChannelFixtures.usernamePassword("my", "writer", "old-driver-password");
            MysqlExportTarget target = new MysqlExportTarget("old-my", "127.0.0.1", "audit", "my");
            target.setPort(listener.getLocalPort());
            target.setTlsMode(io.jenkins.plugins.batchcontrol.ops.export.TlsMode.DISABLE);
            ExportFixtures.install(target, ExportFixtures.webhook("hook-target", "hook", "sig"));

            ExportFixtures.runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            String runId = ExportFixtures.build(r, "od-run");
            receiver.awaitAcknowledged(marker, "guard: the webhook delivers next to the refused target", ExportFixtures.run(runId));
            ExportFixtures.eventually("the target names the driver floor", () -> {
                String failure = ExportFixtures.status("old-my").getLastFailure();
                return failure != null && ExportFixtures.lower(failure).contains("mariadb api plugin 4.0.0 or later is required");
            });
            assertEquals(ExportStatus.Kind.NOT_DELIVERED, ExportFixtures.status("old-my").getKind(),
                    ExportFixtures.describe(ExportFixtures.status("old-my")));
            assertEquals(0, accepted.get(), "below the floor no connection is made");
            Thread.sleep(QUIET_MS); // bounded quiet period: proves an absence, no event can serve as a barrier
            assertEquals(0, accepted.get(), "below the floor no connection is made, also on later attempts");
        }
        OptionalDependencyFixtures.rootPageAndApprovedRunWork(r);
    }
}
