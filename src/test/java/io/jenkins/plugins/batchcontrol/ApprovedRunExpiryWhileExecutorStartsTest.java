package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.model.AbstractProject;
import hudson.model.Build;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Project;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.TaskListener;
import hudson.model.TopLevelItem;
import hudson.model.User;
import hudson.model.listeners.RunListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.tasks.Mailer;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.CauseType;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.ops.BatchControlNotifier;
import io.jenkins.plugins.batchcontrol.ops.ExpiryPeriodicWork;
import io.jenkins.plugins.batchcontrol.ops.Notification;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedCause;
import io.jenkins.plugins.batchcontrol.queue.ApprovedRunAction;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import jakarta.mail.Message;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.jvnet.mock_javamail.Mailbox;

import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 7 (an APPROVED request expires after {@code approvedRunTimeoutMinutes} only when it was
 * not submitted to the queue) and item 4 / the 4절 state machine ({@code APPROVED -> EXECUTED}: a
 * run that starts is recorded as EXECUTED and linked to its request) under one timing: the expiry
 * work runs while an executor is starting the run of a request whose timeout passed while it waited
 * in the queue. Matrix row T-07-19, note 385 (issue #204).
 *
 * <p>Core 2.568.3 starts a queue item in two steps ({@code hudson.model.Executor#run}). Under the
 * queue lock the item leaves the queue and the build is created; after the lock the executor asks
 * {@code Run#getEstimatedDuration()} (the job's {@code getEstimatedDuration()}), copies the item's
 * actions onto the build and runs it, which fires {@code RunListener#onStarted}. The row's job type
 * answers {@code getEstimatedDuration()} through {@link ExecutorStartHold}, armed with
 * {@link ExecutorStartHold#armUntilReleased}, which holds that executor until the test releases it;
 * the test runs the expiry work in between. {@link RequestRecoveryWhileExecutorStartsTest.HeldProject}
 * cannot be used here: its descriptor is a {@code @TestExtension} of T-RT-22's class, and the test
 * harness activates a {@code @TestExtension} class only while its enclosing test class runs, so this
 * class declares the same job type for itself ({@link StartHeldProject}).
 *
 * <p>As in T-07-17 the run waits in the queue because the controller has no executor, and time moves
 * through {@link BatchClock} with the expiry work run directly ({@link ExpiryPeriodicWork#doRun()});
 * nothing waits for an expiry in real time. Notifications are observed as T-07-18 observes them (u1's
 * mails through mock-javamail, e-mail notifications on) and, wording-free, through a capturing
 * {@link BatchControlNotifier}.
 *
 * <p>Written from docs/SPEC.md items 4, 7, 10 and 13 (D-54), docs/TEST-MATRIX.md (T-07-17, T-07-18,
 * T-04-22, T-RT-22 and notes 370, 371, 383), docs/ARCHITECTURE.md sections 2 and 5, issue #204 and
 * core 2.568.3's {@code Executor#run} and {@code Run#getEstimatedDuration} (no src/main knowledge).
 */
@WithJenkins
public class ApprovedRunExpiryWhileExecutorStartsTest {

    private static final String JOB = "exp-gap";
    private static final String VALUE = "started-after-the-wait";
    private static final Instant T0 = Instant.parse("2026-09-20T00:00:00Z");
    private static final int TIMEOUT_MINUTES = 5;
    private static final String U1_MAIL = "requester.one@example.com";
    private static final String A1_MAIL = "alpha.one@example.com";
    /** How long the test waits for the hold to catch the executor (core's queue maintenance runs every 5 s). */
    private static final long CATCH_LIMIT_SECONDS = 30;

    private JenkinsRule j;

    /**
     * A project whose {@code getEstimatedDuration()} passes through {@link ExecutorStartHold} first,
     * like T-RT-22's {@code HeldProject}. Core's executor asks it through
     * {@code Run#getEstimatedDuration()} after the item left the queue and the build exists, and
     * before the build runs.
     */
    public static final class StartHeldProject extends Project<StartHeldProject, StartHeldBuild> implements TopLevelItem {

        public StartHeldProject(ItemGroup parent, String name) {
            super(parent, name);
        }

        @Override
        protected Class<StartHeldBuild> getBuildClass() {
            return StartHeldBuild.class;
        }

        @Override
        public long getEstimatedDuration() {
            ExecutorStartHold.estimatedDurationAsked(this);
            return super.getEstimatedDuration();
        }

        @Override
        public DescriptorImpl getDescriptor() {
            return (DescriptorImpl) Jenkins.get().getDescriptorOrDie(StartHeldProject.class);
        }

        /** The job type, active only while this test class runs. */
        @TestExtension
        public static final class DescriptorImpl extends AbstractProject.AbstractProjectDescriptor {
            @Override
            public StartHeldProject newInstance(ItemGroup parent, String name) {
                return new StartHeldProject(parent, name);
            }

            @Override
            public String getDisplayName() {
                return "Start-held project (T-07-19)";
            }
        }
    }

    /** The build of {@link StartHeldProject}: core creates it by these constructors (new and loaded). */
    public static final class StartHeldBuild extends Build<StartHeldProject, StartHeldBuild> {

        public StartHeldBuild(StartHeldProject project) throws IOException {
            super(project);
        }

        public StartHeldBuild(StartHeldProject project, File buildDir) throws IOException {
            super(project, buildDir);
        }
    }

    /** Records every notification, so that an EXPIRED notice for the request would be seen. */
    @TestExtension
    public static class CapturingNotifier extends BatchControlNotifier {
        @Override
        public void notify(NotificationEvent event, Notification notification) {
            NotificationCapture.record(event, notification);
        }
    }

    /** Counts {@code RunListener#onStarted} for the builds of {@link #JOB}. */
    @TestExtension
    public static final class StartWatcher extends RunListener<Run<?, ?>> {
        private static final AtomicInteger STARTED = new AtomicInteger();

        @Override
        public void onStarted(Run<?, ?> run, TaskListener listener) {
            if (JOB.equals(run.getParent().getFullName())) {
                STARTED.incrementAndGet();
            }
        }

        static int started() {
            return STARTED.get();
        }

        static void reset() {
            STARTED.set(0);
        }
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        Mailbox.clearAll();
        NotificationCapture.clear();
        StartWatcher.reset();
        JenkinsLocationConfiguration.get().setAdminAddress("batch-control@example.com");
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1"));
        User.getById("u1", true).addProperty(new Mailer.UserProperty(U1_MAIL));
        User.getById("a1", true).addProperty(new Mailer.UserProperty(A1_MAIL));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(List.of("a1"));
        cfg.setApprovedRunTimeoutMinutes(TIMEOUT_MINUTES);
        cfg.setEmailNotifications(true);
        cfg.save();
        assertEquals(TIMEOUT_MINUTES, BatchControlGlobalConfiguration.get().getApprovedRunTimeoutMinutes(),
                "premise: approvedRunTimeoutMinutes is " + TIMEOUT_MINUTES);
        assertTrue(BatchControlGlobalConfiguration.get().isEmailNotifications(), "premise: e-mail notifications are on");
    }

    @AfterEach
    public void tearDown() {
        BatchClock.reset();
        Mailbox.clearAll();
        NotificationCapture.clear();
    }

    /**
     * T-07-19 (SPEC 7, SPEC 4 / 4절 APPROVED -> EXECUTED, SPEC 10, SPEC 13 D-54; issue #204):
     * approvedRunTimeoutMinutes 5, no executor, BatchClock fixed at T0. At T0 u1's request for the
     * approval-required {@code exp-gap} with TARGET={@value #VALUE} is approved by a1; its run waits in
     * the queue (premise: APPROVED, one queue item carrying the request's marker, no build, next build
     * number 1; u1 is notified of the approval, by event and by mail). Guard (T-07-17's rule): at
     * T0 + 10 min the expiry work leaves the request APPROVED with its run still queued. Then an
     * executor is added; the executor that takes the item is held after the item left the queue and
     * before the build runs, and the expiry work runs once, still at T0 + 10 min, while it is held.
     * After the release: one build, #1, with TARGET={@value #VALUE} and an {@code ApprovedCause}
     * naming the request; the request is EXECUTED and names {@code exp-gap#1}; the stored request is
     * neither EXPIRED nor says its run did not start; the build's run record links the request; no
     * EXPIRED notification for the request (event or mail to u1). Fixture guards: the hold caught that
     * executor exactly once, with the build listed and the item no longer queued; the expiry pass
     * ended while the executor was still held, with the item not in the queue and no
     * {@code onStarted} fired for the build; the test, not the hold's limit, ended the hold. A hold
     * that never catches the executor fails a guard, never passes.
     */
    @Test
    public void t_07_19_approvedRunPastItsTimeoutIsExecutedWhenTheExpiryRunsWhileItsExecutorStarts() throws Exception {
        BatchClock.setForTest(Clock.fixed(T0, ZoneOffset.UTC));
        j.jenkins.setNumExecutors(0);
        StartHeldProject job = j.jenkins.createProject(StartHeldProject.class, JOB);
        job.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("TARGET", "default-target")));
        setBatchControl(job, new BatchControlJobProperty(true));

        String id = createAsU1(job);
        approveAsA1(id);
        assertEquals(RequestStatus.APPROVED, status(id), "premise: the request is APPROVED");
        Queue.Item[] items = j.jenkins.getQueue().getItems();
        assertEquals(1, items.length, "premise: the approved run waits in the queue (no executor)");
        assertTrue(carriesMarker(items[0], id), "premise: the queued run carries the request's marker");
        long itemId = items[0].getId();
        assertTrue(job.getBuilds().isEmpty(), "premise: no build has started");
        assertEquals(1, job.getNextBuildNumber(), "premise: no build number was consumed");
        NotificationCapture.await(NotificationEvent.APPROVED, id);
        assertFalse(awaitMails(id, "").isEmpty(), "fixture: u1's approval mail naming " + id + " must arrive, so the"
                + " mail channel the row reads works; mailbox held " + Mailbox.get(U1_MAIL).size() + " message(s)");
        assertTrue(mails(id, "expired").isEmpty(), "premise: no mail to u1 names " + id + " and \"expired\" yet");

        BatchClock.setForTest(Clock.fixed(T0.plus(Duration.ofMinutes(2L * TIMEOUT_MINUTES)), ZoneOffset.UTC));
        runExpiryWork();
        assertEquals(RequestStatus.APPROVED, status(id),
                "guard (SPEC 7, T-07-17): a request whose run waits in the queue does not expire, however long it waits");
        assertTrue(queued(itemId), "guard: its run still waits in the queue after the expiry work");
        assertTrue(job.getBuilds().isEmpty(), "guard: still no executor, so no build yet");

        ExecutorStartHold.armUntilReleased(JOB, itemId);
        try {
            String whileHeld = expiryWhileTheExecutorStarts(itemId, id);
            j.waitUntilNoActivity();

            String seen = ExecutorStartHold.observed();
            assertEquals(1, ExecutorStartHold.restoredCatches(),
                    "fixture: the hold must catch the executor of the queue item (id " + itemId + ") exactly once: " + seen);
            assertEquals(Boolean.TRUE, ExecutorStartHold.buildListedAtCatch(),
                    "fixture: when caught, the build must already be in the job's build list: " + seen);
            assertEquals(Boolean.FALSE, ExecutorStartHold.itemQueuedAtCatch(),
                    "fixture: when caught, the item must have left the queue: " + seen);
            assertEquals(Boolean.TRUE, ExecutorStartHold.releasedByTest(),
                    "fixture: the test, not the hold's limit, must end the hold: " + seen);

            assertEquals(1, job.getBuilds().size(), "the approved run runs exactly once: " + seen);
            StartHeldBuild build = job.getBuildByNumber(1);
            assertNotNull(build, "guard: the one build is build 1");
            assertEquals(2, job.getNextBuildNumber(), "no second build number was consumed");
            assertFalse(Arrays.stream(j.jenkins.getQueue().getItems()).anyMatch(item -> carriesMarker(item, id)),
                    "no queue item carrying the request's marker is left");
            ApprovedCause cause = build.getCause(ApprovedCause.class);
            assertNotNull(cause, "guard: the build carries the approval");
            assertEquals(id, cause.getRequestId(), "guard: the build names its request");
            assertEquals(VALUE, build.getAction(ParametersAction.class).getParameter("TARGET").getValue(),
                    "the build receives the approved value");
            assertEquals(1, StartWatcher.started(), "guard: the build fired RunListener#onStarted once, after the release");

            RunRequest reloaded = RunRequestService.get().load(id);
            String outcome = "request " + reloaded.getStatus() + ", executedRunId " + reloaded.getExecutedRunId()
                    + ", decisionComment \"" + reloaded.getDecisionComment() + "\"; status right after the expiry pass,"
                    + " with the executor held: " + whileHeld + "; build " + build.getResult() + "; " + seen;
            assertEquals(RequestStatus.EXECUTED, reloaded.getStatus(), "SPEC 4 / SPEC 7: a run that starts is EXECUTED;"
                    + " the approved-run timeout ends only a run that never reached the queue (" + outcome + ")");
            assertEquals(JOB + "#1", reloaded.getExecutedRunId(), "the request links its one build (" + outcome + ")");
            assertStoredNotExpired(id);
            RunRecord record = runRecord(JOB + "#1", build);
            assertNotNull(record, "SPEC 10: the started build has a run record");
            assertEquals(CauseType.APPROVED_REQUEST, record.getCauseType(), "SPEC 10: the run record says an approved request started it");
            assertEquals(id, record.getRunRequestId(), "SPEC 10: the run record links the request");

            List<NotificationCapture> expired = NotificationCapture.afterQuietPeriod(NotificationEvent.EXPIRED, id);
            assertTrue(expired.isEmpty(), "D-54: no EXPIRED notification for a request whose run started: " + expired);
            List<String> expiredMails = mails(id, "expired");
            assertTrue(expiredMails.isEmpty(), "D-54: u1 receives no EXPIRED mail for a request whose run started: " + expiredMails);
        } finally {
            ExecutorStartHold.release();
            ExecutorStartHold.disarm();
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Adds an executor, waits until the hold catches the executor that takes item {@code itemId},
     * runs the expiry work once while it is held, checks that the window held throughout, and
     * releases the executor. Returns the request's status right after the expiry pass.
     */
    private String expiryWhileTheExecutorStarts(long itemId, String id) throws Exception {
        try {
            j.jenkins.setNumExecutors(1);
            j.jenkins.getQueue().scheduleMaintenance();
            assertTrue(ExecutorStartHold.awaitCatch(CATCH_LIMIT_SECONDS, TimeUnit.SECONDS),
                    "fixture: the hold must catch the executor that takes the queue item (id " + itemId + ") within "
                            + CATCH_LIMIT_SECONDS + " s; did it start at all, or does core 2.568.3's Executor#run no longer"
                            + " ask Run#getEstimatedDuration? " + ExecutorStartHold.observed());
            assertEquals(0, StartWatcher.started(), "fixture: at the catch the build has not fired RunListener#onStarted");

            runExpiryWork();

            String seen = ExecutorStartHold.observed();
            assertTrue(ExecutorStartHold.holding(), "fixture: the expiry pass must end while the executor is still held: " + seen);
            assertFalse(queued(itemId), "fixture: while the expiry ran the item was not in the queue: " + seen);
            assertEquals(0, StartWatcher.started(),
                    "fixture: while the expiry ran the build had not fired RunListener#onStarted: " + seen);
            return String.valueOf(status(id));
        } finally {
            ExecutorStartHold.release();
        }
    }

    private boolean queued(long itemId) {
        return Arrays.stream(j.jenkins.getQueue().getItems()).anyMatch(item -> item.getId() == itemId);
    }

    private static boolean carriesMarker(Queue.Item item, String id) {
        ApprovedRunAction marker = item.getAction(ApprovedRunAction.class);
        return marker != null && id.equals(marker.getRequestId());
    }

    private static String createAsU1(StartHeldProject job) {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get().create(job, List.of(new StringParameterValue("TARGET", VALUE)),
                    "month-end batch that waits for an executor (#204)", "a1").getId();
        }
    }

    private static void approveAsA1(String id) {
        try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
            RunRequestService.get().approve(id, "approved at T0");
        }
    }

    private static RequestStatus status(String id) {
        return RunRequestService.get().load(id).getStatus();
    }

    private static void runExpiryWork() throws Exception {
        ExtensionList.lookupSingleton(ExpiryPeriodicWork.class).doRun();
    }

    /** The stored request (ARCHITECTURE 5, {@code requests/run/<id>.xml}) is not EXPIRED and says nothing of a run that did not start. */
    private void assertStoredNotExpired(String id) throws IOException {
        Path file = j.jenkins.getRootDir().toPath().resolve("batch-control").resolve("requests").resolve("run").resolve(id + ".xml");
        assertTrue(Files.isRegularFile(file), "fixture: the request is stored at the documented location " + file);
        String xml = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(xml.contains("<status>EXECUTED</status>"), "the stored request is EXECUTED: " + xml);
        // "not start" covers "did not start" and "not started" (T-04-22's reading)
        assertFalse(xml.toLowerCase(Locale.ROOT).contains("not start"),
                "the stored request carries no \"approved run did not start\" expiry: " + xml);
    }

    /** The run record of {@code runId}, looked up in the months of the plugin clock, of T0 and of the build's start. */
    private static RunRecord runRecord(String runId, Run<?, ?> build) {
        Set<YearMonth> months = new LinkedHashSet<>();
        months.add(YearMonth.now(BatchClock.clock()));
        months.add(YearMonth.from(T0.atZone(ZoneOffset.UTC)));
        months.add(YearMonth.from(Instant.ofEpochMilli(build.getStartTimeInMillis()).atZone(BatchClock.clock().getZone())));
        return months.stream()
                .flatMap(month -> FileStore.get().listRunRecords(month).stream())
                .filter(rec -> runId.equals(rec.getRunId()))
                .findFirst().orElse(null);
    }

    /** u1's mails naming {@code id}, polled for the asynchronous delivery (as T-07-18). */
    private static List<String> awaitMails(String id, String word) throws Exception {
        long deadline = System.currentTimeMillis() + NotificationCapture.DELIVERY_TIMEOUT_MS;
        List<String> found = mails(id, word);
        while (found.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50); // polling for asynchronous delivery, not waiting for an expiry
            found = mails(id, word);
        }
        return found;
    }

    /** u1's mails whose subject and body name {@code id} and contain {@code word} (any case). */
    private static List<String> mails(String id, String word) throws Exception {
        List<String> out = new ArrayList<>();
        for (Message message : new ArrayList<>(Mailbox.get(U1_MAIL))) {
            String text = message.getSubject() + "\n" + message.getContent();
            if (text.contains(id) && text.toLowerCase(Locale.ROOT).contains(word)) {
                out.add(text);
            }
        }
        return out;
    }
}
