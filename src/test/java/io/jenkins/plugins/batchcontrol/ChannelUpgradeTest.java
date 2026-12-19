package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 13, first D-88 criterion: "The list is empty by default and an empty list opens no
 * connection, so an upgrade changes nothing." spec-review-d88 m-10 (a): a global configuration
 * file written before D-88 has no {@code notificationChannels} element. Matrix row T-13-100
 * (note 398).
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/reports/spec-review-d88.md m-10 and the
 * frozen D-88 contract; no src/main knowledge.
 */
public class ChannelUpgradeTest {

    @RegisterExtension
    final JenkinsSessionExtension session = new JenkinsSessionExtension();

    /**
     * T-13-100 (P2): the Batch Control configuration file is saved with run control on, approvers
     * [a1] and a pending timeout of 48 hours, then stripped of its {@code notificationChannels}
     * element while Jenkins is stopped, as a pre-D-88 file. After the restart the channel list is
     * empty and not null, and a new run request opens no connection to the receiver whose URL a
     * Secret text credential holds. Guards: the other settings were loaded from the file (run
     * control on, approvers [a1], 48 hours), and once a channel is added the next request reaches
     * the receiver.
     */
    @Test
    public void t_13_100_preD88ConfigurationLoadsWithAnEmptyList() throws Throwable {
        ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables().fast();
        AtomicReference<File> configFile = new AtomicReference<>();
        String m = marker("upgrade");
        try (ChannelFixtures.Receiver receiver = new ChannelFixtures.Receiver()) {
            session.then(r -> {
                secure(r);
                BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
                cfg.setRunControlEnabled(true);
                cfg.setApprovers(Arrays.asList("a1"));
                cfg.setPendingTimeoutHours(48);
                cfg.save();
                secretText("upgrade-hook", receiver.url(m));
                FreeStyleProject job = r.createFreeStyleProject("batch-x");
                setBatchControl(job, new BatchControlJobProperty(true));
                File file = new File(r.jenkins.getRootDir(), BatchControlGlobalConfiguration.class.getName() + ".xml");
                assertTrue(file.isFile(), "premise: the configuration file exists at " + file);
                configFile.set(file);
            });

            File file = configFile.get();
            String xml = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            assertTrue(xml.contains("runControlEnabled"), "premise: the file holds the Batch Control settings: " + xml);
            String preD88 = xml.replaceAll("(?s)\\s*<notificationChannels\\s*/>", "")
                    .replaceAll("(?s)\\s*<notificationChannels(\\s[^>]*)?>.*?</notificationChannels>", "");
            assertFalse(preD88.contains("notificationChannels"), "premise: the pre-D-88 file has no notificationChannels element: " + preD88);
            Files.writeString(file.toPath(), preD88, StandardCharsets.UTF_8);

            session.then(r -> {
                secure(r);
                BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
                assertTrue(cfg.isRunControlEnabled(), "guard: the file was loaded (run control on)");
                assertEquals(List.of("a1"), new ArrayList<>(cfg.getApprovers()), "guard: the file was loaded (approvers)");
                assertEquals(48, cfg.getPendingTimeoutHours(), "guard: the file was loaded (pending timeout)");
                assertNotNull(cfg.getNotificationChannels(), "a pre-D-88 file must load with a list, not null");
                assertTrue(cfg.getNotificationChannels().isEmpty(), "a pre-D-88 file must load with an empty channel list");

                FreeStyleProject job = r.jenkins.getItemByFullName("batch-x", FreeStyleProject.class);
                String first = create(job, "after the upgrade");
                assertEquals(RequestStatus.PENDING, RunRequestService.get().load(first).getStatus(), "premise: the request was created");
                Thread.sleep(NotificationCapture.QUIET_PERIOD_MS); // bounded wait: no channel, so no barrier exists
                assertTrue(receiver.all().isEmpty(), "an upgraded configuration opens no connection: " + receiver.all());

                install(new GenericWebhookChannel("after-upgrade", "upgrade-hook"));
                String second = create(job, "with a channel");
                receiver.await(m, second);
                assertTrue(receiver.hits(m, first).isEmpty(), "guard: the earlier request was not sent late");
            });
        } finally {
            tunables.restore();
        }
    }

    private static void secure(JenkinsRule r) {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1"));
    }

    private static String create(FreeStyleProject job, String reason) {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get().create(job, new LinkedHashMap<>(), reason, "a1").getId();
        }
    }
}
