package io.jenkins.plugins.batchcontrol;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.ops.BatchControlNotifier;
import io.jenkins.plugins.batchcontrol.ops.ExpiryPeriodicWork;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.Notification;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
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
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * SPEC item 13, third D-88 criterion: "a channel receives each subscribed event once, whatever its
 * recipients, when the request's job or scope is the filter folder or below it", the default
 * subscription (all but GRANT_EXPIRING), and the two {@code Notification} getters the contract
 * adds ({@code getApprovers()}, {@code getActor()}). Matrix rows T-13-46 .. T-13-50 (note 383).
 *
 * <p>All channels are generic webhooks, whose {@code requestId} and {@code X-Batch-Control-Event}
 * identify each delivery. Absence on a channel is shown with a later barrier event that the
 * channel does receive (one thread and one FIFO queue per channel, {@link ChannelFixtures}).
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/DESIGN-CHAT-NOTIFICATIONS.md sections 4 and 6
 * and the frozen D-88 contract; no src/main knowledge.
 */
@WithJenkins
public class ChannelRoutingTest {

    private static final Instant T0 = Instant.parse("2026-09-20T00:00:00Z");

    private JenkinsRule j;
    private BatchControlGlobalConfiguration cfg;
    private FreeStyleProject job;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();

    /** What the {@code Notification} getters returned, per delivered event (T-13-50 only). */
    static final List<String[]> GETTERS = new CopyOnWriteArrayList<>();

    @TestExtension("t_13_50_notificationNamesApproversAndActor")
    public static class GetterCapture extends BatchControlNotifier {
        @Override
        public void notify(NotificationEvent event, Notification n) {
            List<String> approvers = n.getApprovers();
            GETTERS.add(new String[] {event.name(), n.getRequestId(),
                    approvers == null ? null : String.join(",", new java.util.TreeSet<>(approvers)),
                    n.getActor(), n.getRecipients() == null ? null : String.join(",", n.getRecipients())});
        }
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        GETTERS.clear();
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
        job = j.createFreeStyleProject("batch-x");
        setBatchControl(job, new BatchControlJobProperty(true));
    }

    @AfterEach
    public void tearDown() {
        BatchClock.reset();
        GETTERS.clear();
        if (receiver != null) {
            receiver.close();
        }
        tunables.restore();
    }

    /**
     * T-13-46: a channel filtered on {@code payments} (and one on {@code " payments/ "}: trimmed,
     * one trailing slash stripped) receives the change request on the folder {@code payments}
     * itself and the run requests of {@code payments/x} and {@code payments/sub/y}, never the one
     * of {@code payments2/x}. Guard: an unfiltered channel receives all four.
     */
    @Test
    public void t_13_46_folderFilterMatchesTheFolderAndBelowOnly() throws Exception {
        Folder payments = j.jenkins.createProject(Folder.class, "payments");
        Folder payments2 = j.jenkins.createProject(Folder.class, "payments2");
        Folder sub = payments.createProject(Folder.class, "sub");
        FreeStyleProject x = payments.createProject(FreeStyleProject.class, "x");
        FreeStyleProject x2 = payments2.createProject(FreeStyleProject.class, "x");
        FreeStyleProject y = sub.createProject(FreeStyleProject.class, "y");
        for (FreeStyleProject p : new FreeStyleProject[] {x, x2, y}) {
            setBatchControl(p, new BatchControlJobProperty(true));
        }
        String mPay = marker("pay");
        String mSlash = marker("slash");
        String mAll = marker("all");
        secretText("pay-hook", receiver.url(mPay));
        secretText("slash-hook", receiver.url(mSlash));
        secretText("all-hook", receiver.url(mAll));
        GenericWebhookChannel pay = new GenericWebhookChannel("pay", "pay-hook");
        pay.setFolder("payments");
        GenericWebhookChannel slash = new GenericWebhookChannel("pay-slash", "slash-hook");
        slash.setFolder(" payments/ ");
        install(pay, slash, new GenericWebhookChannel("all", "all-hook"));
        cfg.setChangeControlEnabled(true);
        cfg.save();

        String outside = submitRunOk(j, "u1", x2, "payments2 batch", "a1");
        String onFolder = submitGrantOk(j, "u1", "payments", Arrays.asList("CONFIGURE"), 30, "folder settings", null, "a1");
        String nested = submitRunOk(j, "u1", y, "nested batch", "a1");
        String inside = submitRunOk(j, "u1", x, "payments batch", "a1");

        for (String m : new String[] {mPay, mSlash}) {
            receiver.awaitWhere(m, h -> inside.equals(h.json().get("requestId")), 1); // barrier: the last event arrived
            assertEquals(List.of(onFolder, nested, inside), requestIds(m), "the folder channel receives the folder and below, in order,"
                    + " never payments2/x (" + outside + ")");
        }
        receiver.awaitWhere(mAll, h -> inside.equals(h.json().get("requestId")), 1);
        assertEquals(List.of(outside, onFolder, nested, inside), requestIds(mAll), "guard: the unfiltered channel receives all four");
    }

    /**
     * T-13-47: a channel subscribed to APPROVED only receives the APPROVED delivery and not the
     * earlier REQUEST_CREATED. Guard: a default channel receives both.
     */
    @Test
    public void t_13_47_channelReceivesOnlySubscribedEvents() throws Exception {
        String mOnly = marker("only");
        String mDefault = marker("default");
        secretText("only-hook", receiver.url(mOnly));
        secretText("default-hook", receiver.url(mDefault));
        GenericWebhookChannel only = new GenericWebhookChannel("approved-only", "only-hook");
        only.setEvents(events(NotificationEvent.APPROVED));
        install(only, new GenericWebhookChannel("default", "default-hook"));

        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        assertSuccess(decideRun(j, "a1", id, "approve", "ok"), "fixture: a1 approves");
        j.waitUntilNoActivity();

        receiver.awaitWhere(mOnly, h -> "APPROVED".equals(h.header("X-Batch-Control-Event")), 1); // barrier: APPROVED came after REQUEST_CREATED
        assertEquals(List.of("APPROVED"), eventsOf(mOnly), "a channel subscribed to APPROVED only must receive nothing else");
        receiver.awaitWhere(mDefault, h -> "APPROVED".equals(h.header("X-Batch-Control-Event")), 1);
        assertEquals(List.of("REQUEST_CREATED", "APPROVED"), eventsOf(mDefault), "guard: the default channel receives both");
    }

    /**
     * T-13-48: a channel with the default subscription does not receive GRANT_EXPIRING; a channel
     * subscribed to it does (guard). Barrier: a later run request reaches the default channel.
     */
    @Test
    public void t_13_48_defaultSubscriptionLeavesOutGrantExpiring() throws Exception {
        BatchClock.setForTest(Clock.fixed(T0, ZoneOffset.UTC));
        String mDefault = marker("default");
        String mGrant = marker("grant");
        secretText("default-hook", receiver.url(mDefault));
        secretText("grant-hook", receiver.url(mGrant));
        GenericWebhookChannel grant = new GenericWebhookChannel("grant-expiring", "grant-hook");
        grant.setEvents(events(NotificationEvent.GRANT_EXPIRING));
        install(new GenericWebhookChannel("default", "default-hook"), grant);
        cfg.setChangeControlEnabled(true);
        cfg.save();

        String g = submitGrantOk(j, "u1", "batch-x", Arrays.asList("CONFIGURE"), 30, "fix the cron expression", null, "a1");
        assertSuccess(decideGrant(j, "a1", g, "approve", "ok"), "fixture: the window opens");
        runExpiryWorkAt(T0.plus(Duration.ofMinutes(21)));
        receiver.awaitWhere(mGrant, h -> "GRANT_EXPIRING".equals(h.header("X-Batch-Control-Event")) && g.equals(h.json().get("requestId")), 1);

        String later = submitRunOk(j, "u1", job, "later batch", "a1");
        receiver.awaitWhere(mDefault, h -> later.equals(h.json().get("requestId")), 1); // barrier
        assertTrue(receiver.hits(mDefault).stream().noneMatch(h -> "GRANT_EXPIRING".equals(h.header("X-Batch-Control-Event"))),
                "the default subscription must leave out GRANT_EXPIRING; the channel received " + eventsOf(mDefault));
        assertEquals(List.of("REQUEST_CREATED", "APPROVED", "REQUEST_CREATED"), eventsOf(mDefault),
                "the default channel receives the change request's events and the later run request");
    }

    /**
     * T-13-49: each subscribed event reaches each channel exactly once, whatever its recipients:
     * REQUEST_CREATED to two approvers, APPROVED to the requester, and CANCELLED by the requester
     * (who is not mailed) are one delivery each, on both of two channels.
     */
    @Test
    public void t_13_49_eachEventOncePerChannelWhateverItsRecipients() throws Exception {
        String mA = marker("a");
        String mB = marker("b");
        secretText("a-hook", receiver.url(mA));
        secretText("b-hook", receiver.url(mB));
        install(new GenericWebhookChannel("first", "a-hook"), new GenericWebhookChannel("second", "b-hook"));

        String r1 = submitRunOk(j, "u1", job, "first batch", "a1", "a2");
        assertSuccess(decideRun(j, "a1", r1, "approve", "ok"), "fixture: a1 approves");
        j.waitUntilNoActivity();
        String r2 = submitRunOk(j, "u1", job, "second batch", "a1", "a2");
        cancelRunRequest("u1", r2);
        String barrier = submitRunOk(j, "u1", job, "third batch", "a1");

        for (String m : new String[] {mA, mB}) {
            receiver.awaitWhere(m, h -> barrier.equals(h.json().get("requestId")), 1);
            assertEquals(List.of("REQUEST_CREATED " + r1, "APPROVED " + r1, "REQUEST_CREATED " + r2, "CANCELLED " + r2,
                    "REQUEST_CREATED " + barrier), deliveries(m), "one delivery per event and channel, in order");
        }
    }

    /**
     * T-13-50: {@code Notification#getApprovers()} is the designated set on every event (never
     * null) and {@code #getActor()} is the decider for APPROVED/REJECTED, the canceller for
     * CANCELLED and null otherwise (REQUEST_CREATED, APPROVERS_CHANGED, EXPIRING, EXPIRED,
     * GRANT_EXPIRING). APPROVED goes to the requester as recipient, yet names the approvers.
     */
    @Test
    public void t_13_50_notificationNamesApproversAndActor() throws Exception {
        BatchClock.setForTest(Clock.fixed(T0, ZoneOffset.UTC));
        cfg.setPendingTimeoutHours(1);
        cfg.save();
        String r1 = submitRunOk(j, "u1", job, "first batch", "a1", "a2");
        assertSuccess(changeRunApprovers(j, "u1", r1, "a2"), "fixture: u1 re-designates");
        assertSuccess(decideRun(j, "a2", r1, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();
        String r2 = submitRunOk(j, "u1", job, "second batch", "a1", "a2");
        assertSuccess(decideRun(j, "a1", r2, "reject", "no"), "fixture: a1 rejects");
        String r3 = submitRunOk(j, "u1", job, "third batch", "a1");
        cancelRunRequest("u1", r3);
        String r4 = submitRunOk(j, "u1", job, "fourth batch", "a1");
        cfg.setChangeControlEnabled(true);
        cfg.save();
        String g = submitGrantOk(j, "u1", "batch-x", Arrays.asList("CONFIGURE"), 30, "fix the cron expression", null, "a2");
        assertSuccess(decideGrant(j, "a2", g, "approve", "ok"), "fixture: a2 approves the window");
        runExpiryWorkAt(T0.plus(Duration.ofMinutes(21)));
        runExpiryWorkAt(T0.plus(Duration.ofMinutes(51)));
        runExpiryWorkAt(T0.plus(Duration.ofMinutes(61)));

        expect("REQUEST_CREATED", r1, "a1,a2", null);
        expect("APPROVERS_CHANGED", r1, "a2", null);
        String[] approved = expect("APPROVED", r1, "a2", "a2");
        assertEquals("u1", approved[4], "premise: APPROVED goes to the requester");
        expect("REQUEST_CREATED", r2, "a1,a2", null);
        expect("REJECTED", r2, "a1,a2", "a1");
        expect("CANCELLED", r3, "a1", "u1");
        expect("EXPIRING", r4, "a1", null);
        expect("EXPIRED", r4, "a1", null);
        expect("REQUEST_CREATED", g, "a2", null);
        expect("APPROVED", g, "a2", "a2");
        expect("GRANT_EXPIRING", g, "a2", null);
    }

    // ---------------------------------------------------------------- helpers

    private List<String> requestIds(String m) {
        return receiver.hits(m).stream().map(h -> String.valueOf(h.json().get("requestId"))).collect(Collectors.toList());
    }

    private List<String> eventsOf(String m) {
        return receiver.hits(m).stream().map(h -> h.header("X-Batch-Control-Event")).collect(Collectors.toList());
    }

    private List<String> deliveries(String m) {
        return receiver.hits(m).stream().map(h -> h.header("X-Batch-Control-Event") + " " + h.json().get("requestId"))
                .collect(Collectors.toList());
    }

    /** Waits for the (event, id) notification and checks its getters; returns the captured row. */
    private static String[] expect(String event, String id, String approvers, String actor) throws InterruptedException {
        long deadline = System.currentTimeMillis() + NotificationCapture.DELIVERY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (String[] row : GETTERS) {
                if (event.equals(row[0]) && id.equals(row[1])) {
                    assertNotNull(row[2], event + " " + id + ": getApprovers() must never be null");
                    assertEquals(approvers, row[2], event + " " + id + ": getApprovers() is the designated set");
                    if (actor == null) {
                        assertNull(row[3], event + " " + id + ": nobody caused this event, getActor() is null");
                    } else {
                        assertEquals(actor, row[3], event + " " + id + ": getActor() names who caused it");
                    }
                    return row;
                }
            }
            Thread.sleep(50); // polling for asynchronous delivery
        }
        fail("no " + event + " for " + id + " within " + NotificationCapture.DELIVERY_TIMEOUT_MS + " ms; captured "
                + GETTERS.stream().map(Arrays::toString).collect(Collectors.toList()));
        return null;
    }

    private static void runExpiryWorkAt(Instant instant) throws Exception {
        BatchClock.setForTest(Clock.fixed(instant, ZoneOffset.UTC));
        ExtensionList.lookupSingleton(ExpiryPeriodicWork.class).doRun();
    }
}
