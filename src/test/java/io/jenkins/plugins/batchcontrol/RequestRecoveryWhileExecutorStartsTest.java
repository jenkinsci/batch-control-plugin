package io.jenkins.plugins.batchcontrol;

import hudson.model.AbstractProject;
import hudson.model.Build;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Project;
import hudson.model.Queue;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.TopLevelItem;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.GlobalMatrixAuthorizationStrategy;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedCause;
import io.jenkins.plugins.batchcontrol.queue.ApprovedRunAction;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.matrixauth.PermissionEntry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 4 ("승인됐지만 큐 투입 전 재시작된 요청은 재시작 후 자동으로 큐에 투입된다(중복 투입 없음)")
 * under one startup ordering: Batch Control's restart recovery runs while an executor is starting
 * the request's run that core restored from {@code queue.xml}. Matrix row T-RT-22, note 383
 * (issue #203).
 *
 * <p>Core 2.568.3 starts a queue item in two steps ({@code hudson.model.Executor#run}). Under the
 * queue lock the item leaves the queue and the build is created; after the lock, and after
 * {@code executable.getEstimatedDuration()}, the item's actions are copied onto the build. In
 * between, the build exists without the request's marker and the item is no longer queued.
 * {@link HeldProject} answers {@code getEstimatedDuration()} through {@link ExecutorStartHold},
 * which holds the restored item's executor in that gap until Jenkins has completed its startup
 * and the restart recovery has acted, and two more seconds have passed. Its startup gate holds the
 * {@code COMPLETED} milestone until that catch, so core's queue maintenance dispatches the restored
 * item before startup completes, as it does when the remaining initializers are slow. The run
 * waits in the queue at the restart as in T-RT-17 (approved under quiet-down). Persistable
 * security as in RestartRecoveryTest and T-RT-21.
 *
 * <p>The recovery runs after startup has completed, from a timer (issue #200, docs/LIMITATIONS.md
 * item 57), and must leave this request alone, so the request itself shows no sign of it. A
 * sentinel request on {@code recovery-sentinel} (note 395 (d)), approved before the restart while
 * the queue refused it, is what the recovery must submit: the hold waits until the sentinel is
 * queued or built, and the row asserts that this happened while the executor was held, not before
 * the catch or after the release (note 405). Without that guard a recovery that ran after the hold
 * would find the build already carrying the request's marker, and the row would pass without the
 * #203 fix.
 *
 * <p>Tagged {@code core} like T-RT-21 (note 330 (a) an approved run is queued exactly once, (c)
 * persistence across a restart).
 *
 * <p>Written from docs/SPEC.md item 4, docs/TEST-MATRIX.md (T-RT-17, T-RT-21, notes 395 and 405),
 * docs/ARCHITECTURE.md section 2, docs/LIMITATIONS.md item 57, issue #203 and core 2.568.3's
 * {@code Executor#run}, {@code Run#getEstimatedDuration}, {@code Queue#init} and
 * {@code jenkins.InitReactorRunner} (no src/main knowledge).
 */
@Tag("core")
public class RequestRecoveryWhileExecutorStartsTest {

    private static final String JOB = "rq-gap";
    private static final String VALUE = "started-once";

    @RegisterExtension
    final JenkinsSessionExtension session = new JenkinsSessionExtension();

    private String requestId;
    private String sentinelId;
    private long restoredItemId;

    /**
     * A project whose {@code getEstimatedDuration()} passes through {@link ExecutorStartHold}
     * first. Core's executor asks it through {@code Run#getEstimatedDuration()} after creating the
     * build and before copying the queue item's actions onto it.
     */
    public static final class HeldProject extends Project<HeldProject, HeldBuild> implements TopLevelItem {

        public HeldProject(ItemGroup parent, String name) {
            super(parent, name);
        }

        @Override
        protected Class<HeldBuild> getBuildClass() {
            return HeldBuild.class;
        }

        @Override
        public long getEstimatedDuration() {
            ExecutorStartHold.estimatedDurationAsked(this);
            return super.getEstimatedDuration();
        }

        @Override
        public DescriptorImpl getDescriptor() {
            return (DescriptorImpl) Jenkins.get().getDescriptorOrDie(HeldProject.class);
        }

        /** The job type, active only while this test class runs. */
        @TestExtension
        public static final class DescriptorImpl extends AbstractProject.AbstractProjectDescriptor {
            @Override
            public HeldProject newInstance(ItemGroup parent, String name) {
                return new HeldProject(parent, name);
            }

            @Override
            public String getDisplayName() {
                return "Held project (T-RT-22)";
            }
        }
    }

    /** The build of {@link HeldProject}: core creates it by these constructors (new and loaded). */
    public static final class HeldBuild extends Build<HeldProject, HeldBuild> {

        public HeldBuild(HeldProject project) throws IOException {
            super(project);
        }

        public HeldBuild(HeldProject project, File buildDir) throws IOException {
            super(project, buildDir);
        }
    }

    /**
     * T-RT-22 (SPEC 4, issue #203): u1's request with TARGET=started-once is approved by a1 under
     * quiet-down, so its run waits in the queue at the restart (premise: APPROVED, one queue item
     * carrying the request's marker, no build, next build number 1). At the next startup core
     * restores the item; the executor that starts it is held after the build exists and before the
     * item's actions are on the build, until Jenkins has reached COMPLETED and the restart recovery
     * has submitted the sentinel, and 2 s more have passed (it waits for the two at most 30 s from
     * the catch; the COMPLETED milestone waits for the catch, at most 15 s). After startup the job
     * has exactly one build; no queue item carrying the request's marker appeared while the
     * executor was held, and none is left; the request is EXECUTED and names that build, which
     * received TARGET=started-once and an {@code ApprovedCause} naming the request; the next build
     * number is 2. Fixture guards: the hold caught the restored item's executor exactly once, with
     * the build already listed and the item no longer queued; Jenkins reached COMPLETED while that
     * executor was held; the recovery submitted the sentinel while that executor was held (not
     * before the catch, not after the release; note 405), and the sentinel ran once and is EXECUTED.
     * A hold that never caught the executor, or a recovery that never overlapped the hold, fails the
     * guards, never passes.
     */
    @Test
    public void t_rt_22_recoveryWhileAnExecutorStartsTheRestoredRunStillRunsTheRequestExactlyOnce() throws Throwable {
        session.then(r -> {
            prepare(r);
            HeldProject job = r.jenkins.createProject(HeldProject.class, JOB);
            job.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("TARGET", "default-target")));
            setBatchControl(job, new BatchControlJobProperty(true));
            String id = createAsU1(job, List.of(new StringParameterValue("TARGET", VALUE)));
            requestId = id;
            // note 405: what the recovery must submit after the restart, so that it is seen acting while the
            // executor is held (this row's own request must be left alone and shows no sign of it)
            sentinelId = plantSentinel(r);

            r.jenkins.doQuietDown();
            approveAsA1(id);
            // as T-RT-17: the approved run is queued but cannot start, so the session ends with it
            // in the queue and core writes it to queue.xml
            Queue.Item[] items = r.jenkins.getQueue().getItems();
            assertEquals(1, items.length, "premise: the approved run waits in the queue at the restart");
            assertTrue(carriesMarker(items[0], id), "premise: the queued run carries the request's marker");
            restoredItemId = items[0].getId();
            assertEquals(RequestStatus.APPROVED, RunRequestService.get().load(id).getStatus(), "premise: approved, not started");
            assertTrue(job.getBuilds().isEmpty(), "premise: nothing ran before the restart");
            assertEquals(1, job.getNextBuildNumber(), "premise: no build number was consumed before the restart");
        });
        String id = requestId;
        String sentinel = sentinelId;
        ExecutorStartHold.arm(JOB, restoredItemId, item -> carriesMarker(item, id),
                RequestRecoveryWhileExecutorStartsTest::sentinelSubmitted);
        try {
            session.then(r -> {
                // the sentinel's run is the recovery's visible effect (note 395 (d)); wait for it, then for
                // the restored run, which the hold releases 2 s after it saw the sentinel submitted
                RecoveryWaitFixtures.awaitSentinelRecovered(r, sentinel);
                r.waitUntilNoActivity();
                String seen = ExecutorStartHold.observed();
                assertEquals(1, ExecutorStartHold.restoredCatches(),
                        "fixture: the hold must catch the executor of the restored queue item (id " + restoredItemId
                                + ") exactly once; did it start at all, or does core 2.568.3's Executor#run no longer ask"
                                + " Run#getEstimatedDuration? " + seen);
                assertTrue(ExecutorStartHold.buildListedAtCatch(),
                        "fixture: when caught, the build must already be in the job's build list: " + seen);
                assertFalse(ExecutorStartHold.itemQueuedAtCatch(),
                        "fixture: when caught, the restored item must have left the queue: " + seen);
                assertTrue(ExecutorStartHold.completedWhileHeld(),
                        "fixture: Jenkins must reach InitMilestone.COMPLETED while the executor is held; is"
                                + " META-INF/services/hudson.init.InitReactorListener read? " + seen);
                assertTrue(ExecutorStartHold.recoveryActedWhileHeld(),
                        "fixture (note 405): the restart recovery must run while the restored item's executor is"
                                + " held: its submission of the sentinel request " + sentinel + " (job "
                                + RecoveryWaitFixtures.SENTINEL_JOB + ") must be first seen after the catch and"
                                + " before the release, within " + ExecutorStartHold.RECOVERY_LIMIT_SECONDS
                                + " s of the catch; otherwise the row did not test the overlap of issue #203 and"
                                + " would pass without its fix: " + seen);

                HeldProject job = r.jenkins.getItemByFullName(JOB, HeldProject.class);
                assertNotNull(job);
                assertEquals(1, job.getBuilds().size(),
                        "SPEC 4: the approved run restored from the queue runs exactly once although the recovery ran"
                                + " while its executor was starting it (" + seen + ")");
                assertEquals(0, ExecutorStartHold.markedItemsSeenWhileHeld(),
                        "no second queue item carrying the request's marker while the executor was held: " + seen);
                assertFalse(Arrays.stream(r.jenkins.getQueue().getItems()).anyMatch(item -> carriesMarker(item, id)),
                        "no queue item carrying the request's marker is left");

                HeldBuild build = job.getBuildByNumber(1);
                assertNotNull(build, "guard: the one build is build 1");
                ApprovedCause cause = build.getCause(ApprovedCause.class);
                assertNotNull(cause, "guard: the build carries the approval");
                assertEquals(id, cause.getRequestId(), "guard: the build names its request");
                assertEquals(VALUE, build.getAction(ParametersAction.class).getParameter("TARGET").getValue(),
                        "the build receives the approved value");
                RunRequest reloaded = RunRequestService.get().load(id);
                assertEquals(RequestStatus.EXECUTED, reloaded.getStatus(), "the request is EXECUTED");
                assertEquals(JOB + "#1", reloaded.getExecutedRunId(), "the request names its one build");
                assertEquals(2, job.getNextBuildNumber(), "no second build number was consumed");
            });
        } finally {
            ExecutorStartHold.disarm();
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Refuses armed jobs before Batch Control's queue gate (QueueRefusalFixtures; the sentinel of notes 395 and 405). */
    @TestExtension
    public static final class RefuseBeforeGate extends QueueRefusalFixtures.RefusingHandler {
    }

    /**
     * Note 405: u1's request on the sentinel job, approved by a1 while the queue refuses it, so it
     * is APPROVED and never queued: the restart recovery must submit it.
     */
    private static String plantSentinel(JenkinsRule r) throws Exception {
        FreeStyleProject job = RecoveryWaitFixtures.sentinelJob(r);
        String id;
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            id = RunRequestService.get().create(job, List.of(), "recovery sentinel (note 405)", "a1").getId();
        }
        QueueRefusalFixtures.refusedBeforeTheGate(job, () -> {
            try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
                RunRequestService.get().approve(id, "approved before the restart");
            }
        });
        RecoveryWaitFixtures.assertSentinelPlanted(r, id);
        return id;
    }

    /**
     * The hold's signal (note 405): the sentinel's job has a queue item or a build. Nothing but the
     * restart recovery submits it after the restart (the row later asserts that its one build names
     * the sentinel), and once true it stays true.
     */
    private static boolean sentinelSubmitted() {
        // SYSTEM: the hold reads this on an executor thread, whatever that thread's authentication; it
        // only looks at the sentinel's job and the queue, and no permission check of the row runs here
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            FreeStyleProject job = Jenkins.get().getItemByFullName(RecoveryWaitFixtures.SENTINEL_JOB, FreeStyleProject.class);
            return job != null && (Jenkins.get().getQueue().getItem(job) != null || job.getLastBuild() != null);
        }
    }

    private static boolean carriesMarker(Queue.Item item, String id) {
        ApprovedRunAction marker = item.getAction(ApprovedRunAction.class);
        return marker != null && id.equals(marker.getRequestId());
    }

    private static String createAsU1(HeldProject job, List<ParameterValue> values) {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get().create(job, values, "recovery while an executor starts the run (#203)", "a1").getId();
        }
    }

    private static void approveAsA1(String id) {
        try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
            RunRequestService.get().approve(id, "approved before the restart");
        }
    }

    private static void prepare(JenkinsRule r) throws Exception {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        GlobalMatrixAuthorizationStrategy strategy = new GlobalMatrixAuthorizationStrategy();
        strategy.add(Jenkins.ADMINISTER, PermissionEntry.user("admin"));
        for (String userId : new String[] {"u1", "a1"}) {
            strategy.add(Jenkins.READ, PermissionEntry.user(userId));
            strategy.add(Item.READ, PermissionEntry.user(userId));
        }
        strategy.add(BatchControlPermissions.REQUEST, PermissionEntry.user("u1"));
        strategy.add(BatchControlPermissions.APPROVE, PermissionEntry.user("a1"));
        r.jenkins.setAuthorizationStrategy(strategy);
        r.jenkins.save();

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(List.of("a1"));
        cfg.save();
    }
}
