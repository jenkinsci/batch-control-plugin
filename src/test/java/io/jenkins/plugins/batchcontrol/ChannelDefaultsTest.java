package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.ops.BatchControlNotifier;
import io.jenkins.plugins.batchcontrol.ops.ExpiryPeriodicWork;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel;
import io.jenkins.plugins.batchcontrol.ops.Notification;
import io.jenkins.plugins.batchcontrol.ops.NotificationChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.assertSuccess;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.cancelRunRequest;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.changeRunApprovers;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.decideGrant;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.decideRun;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitGrantOk;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.events;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.monitor;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.storedChannels;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 13, first D-88 criterion: the channel list, its per-channel defaults, and "the list is
 * empty by default and an empty list opens no connection, so an upgrade changes nothing". Matrix
 * rows T-13-24 .. T-13-26 (note 383).
 *
 * <p>T-13-25 and its guard T-13-26 drive every {@link NotificationEvent} (all nine of SPEC 13) with
 * the plugin clock fixed and moved ({@code BatchClock}, {@code ExpiryPeriodicWork.doRun()}), so no
 * row waits for an expiry in real time. In T-13-25 a Secret text credential holding the receiver's
 * URL exists, so a channel layer that delivered without a configured channel would be seen.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/DESIGN-CHAT-NOTIFICATIONS.md sections 5 and 6
 * and the frozen D-88 contract; no src/main knowledge.
 */
@WithJenkins
public class ChannelDefaultsTest {

    private static final Instant T0 = Instant.parse("2026-09-20T00:00:00Z");

    private JenkinsRule j;
    private BatchControlGlobalConfiguration cfg;
    private FreeStyleProject jobX;
    private FreeStyleProject jobY;
    private FreeStyleProject jobZ;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();

    /** Proves that each event fired, independently of any channel. */
    @TestExtension
    public static class CapturingNotifier extends BatchControlNotifier {
        @Override
        public void notify(NotificationEvent event, Notification notification) {
            NotificationCapture.record(event, notification);
        }
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        NotificationCapture.clear();
        tunables.fast();
        receiver = new ChannelFixtures.Receiver();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST,
                        BatchControlPermissions.REQUEST_GRANT).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1", "a2"));
        cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(Arrays.asList("a1", "a2"));
        cfg.save();
        jobX = j.createFreeStyleProject("batch-x");
        jobY = j.createFreeStyleProject("batch-y");
        jobZ = j.createFreeStyleProject("batch-z");
        for (FreeStyleProject job : new FreeStyleProject[] {jobX, jobY, jobZ}) {
            setBatchControl(job, new BatchControlJobProperty(true));
        }
    }

    @AfterEach
    public void tearDown() {
        BatchClock.reset();
        NotificationCapture.clear();
        if (receiver != null) {
            receiver.close();
        }
        tunables.restore();
    }

    /**
     * T-13-24: on a fresh installation the channel list is empty and never null; a new channel of
     * each of the four types has no folder, subscribes to every event except GRANT_EXPIRING, does
     * not include the reason, and (Slack) mentions no group / (generic) signs nothing. A configured
     * list survives a reload of the configuration file exactly.
     */
    @Test
    public void t_13_24_channelListAndPerChannelDefaults() throws Exception {
        assertNotNull(cfg.getNotificationChannels(), "getNotificationChannels() must never be null");
        assertTrue(cfg.getNotificationChannels().isEmpty(), "the channel list must be empty by default (D-12, an upgrade changes nothing)");

        SlackChannel slack = new SlackChannel("ops-slack", "slack-hook");
        TeamsChannel teams = new TeamsChannel("ops-teams", "teams-hook");
        GoogleChatChannel chat = new GoogleChatChannel("ops-chat", "chat-hook");
        GenericWebhookChannel generic = new GenericWebhookChannel("ops-generic", "generic-hook");
        Set<NotificationEvent> expected = EnumSet.complementOf(EnumSet.of(NotificationEvent.GRANT_EXPIRING));
        String[][] constructed = {{"ops-slack", "slack-hook"}, {"ops-teams", "teams-hook"}, {"ops-chat", "chat-hook"},
                {"ops-generic", "generic-hook"}};
        List<NotificationChannel> four = List.of(slack, teams, chat, generic);
        for (int k = 0; k < four.size(); k++) {
            NotificationChannel c = four.get(k);
            String what = c.getClass().getSimpleName();
            assertEquals(constructed[k][0], c.getName(), what + ": getName() returns the constructor's name");
            assertEquals(constructed[k][1], c.getCredentialsId(), what + ": getCredentialsId() returns the constructor's id");
            assertTrue(c.getFolder() == null || c.getFolder().isEmpty(), what + ": no folder filter by default, was " + c.getFolder());
            List<NotificationEvent> events = c.getEvents();
            assertNotNull(events, what + ": getEvents() must never be null");
            assertEquals(expected, events.isEmpty() ? EnumSet.noneOf(NotificationEvent.class) : EnumSet.copyOf(events),
                    what + ": the default subscription is every event except GRANT_EXPIRING");
            assertEquals(expected.size(), events.size(), what + ": each default event once: " + events);
            assertFalse(c.isIncludeReason(), what + ": includeReason defaults to false");
        }
        assertTrue(slack.getMentionGroupId() == null || slack.getMentionGroupId().isEmpty(), "Slack mentions no group by default");
        assertTrue(generic.getSigningCredentialsId() == null || generic.getSigningCredentialsId().isEmpty(),
                "the generic webhook is unsigned by default");

        slack.setMentionGroupId("S0614TZR7");
        slack.setFolder("payments");
        generic.setEvents(events(NotificationEvent.APPROVED, NotificationEvent.GRANT_EXPIRING));
        generic.setIncludeReason(true);
        generic.setSigningCredentialsId("generic-hmac");
        install(slack, teams, chat, generic);
        List<String> stored = storedChannels();
        assertTrue(stored.get(0).contains("mentionGroupId=S0614TZR7") && stored.get(0).contains("folder=payments"),
                "premise: the Slack setters took effect: " + stored);
        assertTrue(stored.get(3).contains("includeReason=true") && stored.get(3).contains("signingCredentialsId=generic-hmac")
                && stored.get(3).contains("GRANT_EXPIRING"), "premise: the generic setters took effect: " + stored);

        cfg.load();
        assertEquals(stored, storedChannels(), "the channel list must survive a reload of the configuration file exactly");

        cfg.setNotificationChannels(null);
        assertNotNull(cfg.getNotificationChannels(), "getNotificationChannels() must never be null, also after a null was set");
        assertTrue(cfg.getNotificationChannels().isEmpty(), "a null list is an empty list");
    }

    /**
     * T-13-25 (upgrade changes nothing): with the channel list empty (default) and a Secret text
     * credential holding the receiver's URL in the system store, every event type fires (captured)
     * and the receiver gets no request at all; the failure monitor stays quiet.
     */
    @Test
    public void t_13_25_emptyChannelListSendsNothingOnAnyEvent() throws Exception {
        String m = marker("unused");
        secretText("unused-hook", receiver.url(m));
        assertTrue(cfg.getNotificationChannels().isEmpty(), "premise: no channel is configured");

        List<String[]> fired = driveEveryEvent();
        assertEquals(EnumSet.allOf(NotificationEvent.class), eventTypes(fired), "premise: every event type fired");

        Thread.sleep(NotificationCapture.QUIET_PERIOD_MS); // bounded wait for a delivery that must NOT happen (no channel to barrier on)
        assertEquals(0, receiver.all().size(), "an empty channel list must open no connection, got " + receiver.all());
        assertFalse(monitor().isActivated(), "with no channel the failure monitor must stay quiet");
    }

    /**
     * T-13-26 (guard of T-13-25): the same events with one generic channel subscribed to all nine
     * reach the receiver, each (event, request) exactly once, named in X-Batch-Control-Event.
     */
    @Test
    public void t_13_26_channelSubscribedToEveryEventReceivesEachOnce() throws Exception {
        String m = marker("all");
        secretText("all-hook", receiver.url(m));
        GenericWebhookChannel all = new GenericWebhookChannel("all-events", "all-hook");
        all.setEvents(events(NotificationEvent.values()));
        install(all);

        List<String[]> fired = driveEveryEvent();
        String[] last = fired.get(fired.size() - 1);
        // barrier: the last event reached the channel, so every earlier one (FIFO, one thread per channel) has been handled
        receiver.awaitWhere(m, h -> last[0].equals(h.header("X-Batch-Control-Event")) && last[1].equals(h.json().get("requestId")), 1);

        for (String[] pair : fired) {
            long count = receiver.hits(m).stream()
                    .filter(h -> pair[0].equals(h.header("X-Batch-Control-Event")) && pair[1].equals(h.json().get("requestId")))
                    .count();
            assertEquals(1, count, pair[0] + " for " + pair[1] + " must reach the channel exactly once; the receiver saw "
                    + receiver.all());
        }
        assertEquals(fired.size(), receiver.hits(m).size(), "nothing but the fired events may reach the channel");
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Fires all nine events, in this order, and returns (event, request id) pairs as fired:
     * REQUEST_CREATED + INVALIDATED (rename of batch-z), REQUEST_CREATED + APPROVERS_CHANGED +
     * APPROVED (batch-x), REQUEST_CREATED + REJECTED, REQUEST_CREATED + CANCELLED, REQUEST_CREATED
     * (batch-y, left pending), a change request with REQUEST_CREATED + APPROVED, then
     * GRANT_EXPIRING at +21 min, EXPIRING at +51 min and EXPIRED at +61 min.
     */
    private List<String[]> driveEveryEvent() throws Exception {
        List<String[]> fired = new ArrayList<>();
        BatchClock.setForTest(Clock.fixed(T0, ZoneOffset.UTC));
        cfg.setPendingTimeoutHours(1);
        cfg.save();

        String inv = submitRunOk(j, "u1", jobZ, "nightly reload", "a1");
        fired.add(pair(NotificationEvent.REQUEST_CREATED, inv));
        jobZ.renameTo("batch-z-renamed"); // change control is still off: an ordinary rename
        assertEquals(RequestStatus.INVALIDATED, RunRequestService.get().load(inv).getStatus(), "fixture: invalidated by the rename");
        fired.add(pair(NotificationEvent.INVALIDATED, inv));

        String r1 = submitRunOk(j, "u1", jobX, "month-end close", "a1");
        fired.add(pair(NotificationEvent.REQUEST_CREATED, r1));
        assertSuccess(changeRunApprovers(j, "u1", r1, "a2"), "fixture: u1 re-designates");
        fired.add(pair(NotificationEvent.APPROVERS_CHANGED, r1));
        assertSuccess(decideRun(j, "a2", r1, "approve", "ok"), "fixture: a2 approves");
        fired.add(pair(NotificationEvent.APPROVED, r1));
        j.waitUntilNoActivity();

        String r2 = submitRunOk(j, "u1", jobX, "second batch", "a1");
        fired.add(pair(NotificationEvent.REQUEST_CREATED, r2));
        assertSuccess(decideRun(j, "a1", r2, "reject", "not today"), "fixture: a1 rejects");
        fired.add(pair(NotificationEvent.REJECTED, r2));

        String r3 = submitRunOk(j, "u1", jobX, "third batch", "a1");
        fired.add(pair(NotificationEvent.REQUEST_CREATED, r3));
        cancelRunRequest("u1", r3);
        fired.add(pair(NotificationEvent.CANCELLED, r3));

        String r4 = submitRunOk(j, "u1", jobY, "stays pending", "a1");
        fired.add(pair(NotificationEvent.REQUEST_CREATED, r4));

        cfg.setChangeControlEnabled(true);
        cfg.save();
        String g = submitGrantOk(j, "u1", "batch-y", Arrays.asList("CONFIGURE"), 30, "fix the cron expression", null, "a1");
        fired.add(pair(NotificationEvent.REQUEST_CREATED, g));
        assertSuccess(decideGrant(j, "a1", g, "approve", "ok"), "fixture: a1 approves the change window");
        fired.add(pair(NotificationEvent.APPROVED, g));

        runExpiryWorkAt(T0.plus(Duration.ofMinutes(21)));
        fired.add(pair(NotificationEvent.GRANT_EXPIRING, g));
        runExpiryWorkAt(T0.plus(Duration.ofMinutes(51)));
        fired.add(pair(NotificationEvent.EXPIRING, r4));
        runExpiryWorkAt(T0.plus(Duration.ofMinutes(61)));
        assertEquals(RequestStatus.EXPIRED, RunRequestService.get().load(r4).getStatus(), "fixture: r4 expired");
        fired.add(pair(NotificationEvent.EXPIRED, r4));

        for (String[] p : fired) {
            NotificationCapture.await(NotificationEvent.valueOf(p[0]), p[1]); // premise: the event fired
        }
        return fired;
    }

    private static String[] pair(NotificationEvent event, String id) {
        return new String[] {event.name(), id};
    }

    private static Set<NotificationEvent> eventTypes(List<String[]> fired) {
        Set<NotificationEvent> out = EnumSet.noneOf(NotificationEvent.class);
        for (String[] p : fired) {
            out.add(NotificationEvent.valueOf(p[0]));
        }
        return out;
    }

    private static void runExpiryWorkAt(Instant instant) throws Exception {
        BatchClock.setForTest(Clock.fixed(instant, ZoneOffset.UTC));
        ExtensionList.lookupSingleton(ExpiryPeriodicWork.class).doRun();
    }
}
