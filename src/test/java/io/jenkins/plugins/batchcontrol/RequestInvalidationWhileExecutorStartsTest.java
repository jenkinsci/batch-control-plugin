package io.jenkins.plugins.batchcontrol;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.AbstractProject;
import hudson.model.Build;
import hudson.model.BuildListener;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Items;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Project;
import hudson.model.Queue;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.TaskListener;
import hudson.model.TopLevelItem;
import hudson.model.User;
import hudson.model.listeners.RunListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import jenkins.model.CauseOfInterruption;
import jenkins.model.InterruptedBuildAction;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 7 (D-21: a rename or move of the target job ends its PENDING and APPROVED run requests
 * INVALIDATED; #38, D-87: so does a deletion) and the state machine of SPEC section 4
 * ({@code PENDING | APPROVED -> INVALIDATED}, {@code APPROVED -> EXECUTED}) under one timing: the
 * invalidation happens while an executor is starting the approved run. Matrix rows T-07-20..26,
 * notes 387 and 388 (issue #206, decided by the maintainer on 2026-12-18: abort the starting run).
 * T-07-25 adds SPEC 1: with both switches off nothing is stopped.
 *
 * <p>The decision: when a rename, move or delete invalidates an open run request whose run an
 * executor has already taken, the plugin interrupts that executor; the build ends ABORTED with a
 * cause of interruption that names the invalidation, and the request stays INVALIDATED. A run that
 * has already fired {@code onStarted} is EXECUTED, not open, and is left alone.
 *
 * <p>Core 2.568.3 starts a queue item in two steps ({@code hudson.model.Executor#run}). Under the
 * queue lock the item leaves the queue and the build is created; after the lock the executor asks
 * {@code Run#getEstimatedDuration()} (the job's {@code getEstimatedDuration()}), copies the item's
 * actions onto the build and runs it, which fires {@code RunListener#onStarted} and then the build
 * steps. The rows' job type {@link GapHeldProject} answers {@code getEstimatedDuration()} through
 * {@link ExecutorStartHold}, armed with {@link ExecutorStartHold#armUntilReleased}, which holds that
 * executor until the test releases it or the executor is interrupted; the test renames, moves or
 * deletes the job in between. As T-07-19 explains (note 385), a {@code @TestExtension} job type is
 * active only while its enclosing test class runs, so this class declares the type for itself.
 *
 * <p>Whether the build steps ran is read from {@link StepMarker}, the job's only build step, which
 * records each build it runs in; it never writes to disk, so a log or a file closed by an
 * interruption cannot hide a step that ran.
 *
 * <p>Tagged {@code core} (note 330 (a): an invalidated approval never executes; an approved run is
 * queued and run exactly once).
 *
 * <p>Written from docs/SPEC.md items 4 and 7 and section 4, docs/TEST-MATRIX.md (T-07-09, T-07-12,
 * T-07-13, T-07-14, T-07-19, T-RT-22 and notes 297, 306, 383, 385), docs/ARCHITECTURE.md sections 2 and 5,
 * issue #206 and its decision, and core 2.568.3's {@code Executor#run}, {@code Executor#interrupt},
 * {@code Run#execute}, {@code Build.BuildExecution}, {@code AbstractItem#renameTo},
 * {@code Job#checkRename}, {@code Items#move} and {@code ItemDeletion#cancelBuildsInProgress} (no
 * src/main knowledge).
 */
@WithJenkins
@Tag("core")
public class RequestInvalidationWhileExecutorStartsTest {

    /** How long the test waits for the hold to catch the executor (core's queue maintenance runs every 5 s). */
    private static final long CATCH_LIMIT_SECONDS = 30;
    /** How long a held build step and the test wait for each other. */
    private static final long STEP_LIMIT_SECONDS = 30;
    /** How long the test polls for the queue to drop a cancelled item. */
    private static final long QUEUE_LIMIT_MILLIS = 10_000;

    private JenkinsRule j;

    /**
     * A project whose {@code getEstimatedDuration()} passes through {@link ExecutorStartHold} first,
     * like T-RT-22's {@code HeldProject} and T-07-19's {@code StartHeldProject}. Core's executor asks
     * it through {@code Run#getEstimatedDuration()} after the item left the queue and the build
     * exists, and before the build runs.
     */
    public static final class GapHeldProject extends Project<GapHeldProject, GapHeldBuild> implements TopLevelItem {

        public GapHeldProject(ItemGroup parent, String name) {
            super(parent, name);
        }

        @Override
        protected Class<GapHeldBuild> getBuildClass() {
            return GapHeldBuild.class;
        }

        @Override
        public long getEstimatedDuration() {
            ExecutorStartHold.estimatedDurationAsked(this);
            return super.getEstimatedDuration();
        }

        @Override
        public DescriptorImpl getDescriptor() {
            return (DescriptorImpl) Jenkins.get().getDescriptorOrDie(GapHeldProject.class);
        }

        /** The job type, active only while this test class runs. */
        @TestExtension
        public static final class DescriptorImpl extends AbstractProject.AbstractProjectDescriptor {
            @Override
            public GapHeldProject newInstance(ItemGroup parent, String name) {
                return new GapHeldProject(parent, name);
            }

            @Override
            public String getDisplayName() {
                return "Gap-held project (T-07-20..26)";
            }
        }
    }

    /** The build of {@link GapHeldProject}: core creates it by these constructors (new and loaded). */
    public static final class GapHeldBuild extends Build<GapHeldProject, GapHeldBuild> {

        public GapHeldBuild(GapHeldProject project) throws IOException {
            super(project);
        }

        public GapHeldBuild(GapHeldProject project, File buildDir) throws IOException {
            super(project, buildDir);
        }
    }

    /**
     * The job's build step. It records the build it runs in ({@code <job full name>#<number>} at that
     * moment), and, after {@link #holdSteps}, waits until the test lets it go on.
     */
    public static final class StepMarker extends TestBuilder {
        private static final List<String> PERFORMED = new CopyOnWriteArrayList<>();
        private static volatile CountDownLatch entered;
        private static volatile CountDownLatch proceed;

        static void reset() {
            PERFORMED.clear();
            entered = null;
            proceed = null;
        }

        /** The next steps wait in {@link #perform} until {@link #proceed()}, at most {@code STEP_LIMIT_SECONDS}. */
        static void holdSteps() {
            entered = new CountDownLatch(1);
            proceed = new CountDownLatch(1);
        }

        static boolean awaitEntered() throws InterruptedException {
            CountDownLatch e = entered;
            return e != null && e.await(STEP_LIMIT_SECONDS, TimeUnit.SECONDS);
        }

        static void proceed() {
            CountDownLatch p = proceed;
            if (p != null) {
                p.countDown();
            }
        }

        static List<String> performed() {
            return new ArrayList<>(PERFORMED);
        }

        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) throws InterruptedException {
            PERFORMED.add(build.getParent().getFullName() + "#" + build.getNumber());
            CountDownLatch e = entered;
            CountDownLatch p = proceed;
            if (e != null && p != null) {
                e.countDown();
                if (!p.await(STEP_LIMIT_SECONDS, TimeUnit.SECONDS)) {
                    listener.getLogger().println("StepMarker: the test did not let the step go on within " + STEP_LIMIT_SECONDS + " s");
                }
            }
            return true;
        }
    }

    /** Counts {@code RunListener#onStarted} for the builds of {@link GapHeldProject}, whatever the job is called by then. */
    @TestExtension
    public static final class StartWatcher extends RunListener<Run<?, ?>> {
        private static final AtomicInteger STARTED = new AtomicInteger();

        @Override
        public void onStarted(Run<?, ?> run, TaskListener listener) {
            if (run instanceof GapHeldBuild) {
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
        StepMarker.reset();
        StartWatcher.reset();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1"));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(List.of("a1"));
        cfg.save();
    }

    @AfterEach
    public void tearDown() {
        StepMarker.proceed();
        ExecutorStartHold.release();
        ExecutorStartHold.disarm();
    }

    /**
     * T-07-20 (SPEC 7 D-21, SPEC 4 / 4절; issue #206): no executor; u1's request for the
     * approval-required {@code ren-gap} is approved by a1 and its run waits in the queue (premise:
     * APPROVED, one queue item carrying the request's marker, no build, next build number 1). An
     * executor is added; the executor that takes the item is held after the item left the queue and
     * the build exists, before the build runs. The administrator renames the job to
     * {@code ren-gap-renamed} (through {@code Job#renameTo}, the path of scripts and Job DSL; core's
     * rename page refuses a job that is building, note 387). Right after the rename the request is
     * INVALIDATED (D-21). Then the build the executor was starting ends ABORTED; its build step did
     * not run; its {@code InterruptedBuildAction} holds a cause that is not core's user abort and
     * whose description names the invalidation; the request is still INVALIDATED with no
     * {@code executedRunId}, also in its stored file; the job has that one build, next build number
     * 2, and no queue item carries the request's marker. Fixture guards: the hold caught that
     * executor exactly once, with the build listed and the item no longer queued; when the job was
     * renamed the executor was held, the item was not queued and the build had fired no
     * {@code onStarted}; the hold ended by the test's release or by an interruption, not by its
     * 15 s limit. Guard rows: T-07-23 (a run past {@code onStarted}) and T-07-24 (a queued run).
     */
    @Test
    public void t_07_20_renameWhileAnExecutorStartsTheApprovedRunAbortsItsBuild() throws Exception {
        GapHeldProject job = controlledJob("ren-gap");
        j.jenkins.setNumExecutors(0);
        String id = approvedRunWaitingInTheQueue(job);
        long itemId = markedItem(id).getId();

        ExecutorStartHold.armUntilReleased("ren-gap", itemId);
        GapHeldBuild build = catchTheStartingBuild(job, itemId);
        assertInTheGap(itemId, "renamed");

        as("admin", () -> {
            job.renameTo("ren-gap-renamed");
            return null;
        });
        assertEquals("ren-gap-renamed", job.getFullName(), "premise: the job is renamed");
        assertEquals(RequestStatus.INVALIDATED, status(id), "premise (SPEC 7, D-21): renaming the job invalidates its open request");

        ExecutorStartHold.release();
        j.waitUntilNoActivity();
        assertHoldEndedByReleaseOrInterruption();
        assertStartingRunAborted(job, build, id, "rename");
    }

    /**
     * T-07-21 (SPEC 7 D-21, SPEC 4 / 4절; issue #206): as T-07-20 for {@code mv-gap}, but the
     * administrator moves the job into the folder {@code team-gap} ({@code Items#move}, the path of
     * the folders plugin's Move action, which does not refuse a building job). Right after the move
     * the request is INVALIDATED (D-21). Then, as T-07-20: the build ends ABORTED without running
     * its step, with a cause of interruption that names the invalidation; the request stays
     * INVALIDATED; {@code team-gap/mv-gap} has that one build and next build number 2; no queue item
     * carries the marker. Same fixture guards.
     */
    @Test
    public void t_07_21_moveWhileAnExecutorStartsTheApprovedRunAbortsItsBuild() throws Exception {
        GapHeldProject job = controlledJob("mv-gap");
        Folder team = j.jenkins.createProject(Folder.class, "team-gap");
        j.jenkins.setNumExecutors(0);
        String id = approvedRunWaitingInTheQueue(job);
        long itemId = markedItem(id).getId();

        ExecutorStartHold.armUntilReleased("mv-gap", itemId);
        GapHeldBuild build = catchTheStartingBuild(job, itemId);
        assertInTheGap(itemId, "moved");

        GapHeldProject moved = as("admin", () -> Items.move(job, team));
        assertEquals("team-gap/mv-gap", moved.getFullName(), "premise: the job is moved into the folder");
        assertEquals(RequestStatus.INVALIDATED, status(id), "premise (SPEC 7, D-21): moving the job invalidates its open request");

        ExecutorStartHold.release();
        j.waitUntilNoActivity();
        assertHoldEndedByReleaseOrInterruption();
        assertStartingRunAborted(moved, build, id, "move");
    }

    /**
     * T-07-22 (SPEC 7 #38 / D-87, SPEC 4 / 4절; issue #206): as T-07-20 for {@code del-gap}, but the
     * administrator deletes the job ({@code Job#delete}, as the job page's Delete does). Core's
     * deletion interrupts the job's executors itself and waits for them
     * ({@code ItemDeletion#cancelBuildsInProgress}) before item listeners hear of it, but an
     * executor interrupted in the gap still starts the build, fires {@code onStarted} and runs the
     * first build step before core's step loop sees the interruption (note 387). The request,
     * APPROVED when the deletion began, ends INVALIDATED with no {@code executedRunId} (#38); the
     * build that was starting has completed and is not SUCCESS; as in T-07-20 it is ABORTED, its
     * step did not run and a cause of its interruption names the invalidation (core's own
     * "Aborted by" cause may be there too); no queue item carries the marker. Same fixture guards;
     * the hold ends by core's interruption.
     */
    @Test
    public void t_07_22_deleteWhileAnExecutorStartsTheApprovedRunInvalidatesItAndAbortsItsBuild() throws Exception {
        GapHeldProject job = controlledJob("del-gap");
        j.jenkins.setNumExecutors(0);
        String id = approvedRunWaitingInTheQueue(job);
        long itemId = markedItem(id).getId();

        ExecutorStartHold.armUntilReleased("del-gap", itemId);
        GapHeldBuild build = catchTheStartingBuild(job, itemId);
        assertInTheGap(itemId, "deleted");

        as("admin", () -> {
            job.delete();
            return null;
        });
        assertNull(j.jenkins.getItemByFullName("del-gap"), "premise: the job is deleted");

        ExecutorStartHold.release();
        j.waitUntilNoActivity();
        assertHoldEndedByReleaseOrInterruption();
        assertDeletedJobsStartingRunAborted(build, id, "the job");
    }

    /**
     * T-07-23 (SPEC 4 / 4절 APPROVED -> EXECUTED, SPEC 6 D-27, SPEC 7 D-21; issue #206, guard): u1's
     * request for the approval-required {@code run-gap} is approved by a1 with an executor free; the
     * build's step is held running (premise: the step entered, the build is building and fired
     * {@code onStarted}, the request is EXECUTED and names {@code run-gap#1}). The administrator
     * renames the job to {@code run-gap-renamed}; the request is still EXECUTED right after the
     * rename. After the step is let go the build completes SUCCESS, its step ran exactly once, it
     * has no {@code InterruptedBuildAction}; the request is EXECUTED with the same
     * {@code executedRunId} and decision comment as before the rename; one build, next build number
     * 2. This is the counterpart of T-07-20 and T-07-21: an implementation that aborts every run of
     * a renamed job, or reopens an EXECUTED request, fails here.
     */
    @Test
    public void t_07_23_renameAfterTheApprovedRunStartedLeavesItRunningAndExecuted() throws Exception {
        GapHeldProject job = controlledJob("run-gap");
        j.jenkins.setNumExecutors(1);
        StepMarker.holdSteps();
        String id = createAsU1(job);
        approveAsA1(id);

        assertTrue(StepMarker.awaitEntered(), "premise: the approved run reaches its build step within "
                + STEP_LIMIT_SECONDS + " s; steps performed " + StepMarker.performed());
        GapHeldBuild build = job.getBuildByNumber(1);
        assertNotNull(build, "premise: the approved run is build 1");
        assertTrue(build.isBuilding(), "premise: build 1 is running");
        assertEquals(1, StartWatcher.started(), "premise: the build fired RunListener#onStarted");
        ApprovedCause cause = build.getCause(ApprovedCause.class);
        assertNotNull(cause, "premise: the build carries the approval");
        assertEquals(id, cause.getRequestId(), "premise: the build names its request");
        RunRequest before = RunRequestService.get().load(id);
        assertEquals(RequestStatus.EXECUTED, before.getStatus(), "premise (SPEC 4): a run that started is EXECUTED");
        assertEquals("run-gap#1", before.getExecutedRunId(), "premise: the request names its build");

        as("admin", () -> {
            job.renameTo("run-gap-renamed");
            return null;
        });
        assertEquals("run-gap-renamed", job.getFullName(), "premise: the job is renamed");
        assertEquals(RequestStatus.EXECUTED, status(id), "an EXECUTED request is not open, so the rename does not invalidate it");

        StepMarker.proceed();
        j.waitUntilNoActivity();

        String interruptions = interruptionCauses(build);
        assertEquals(Result.SUCCESS, build.getResult(),
                "#206: a run past onStarted is left alone when its job is renamed; it completes (interruptions: " + interruptions + ")");
        assertEquals(1, StepMarker.performed().size(), "the build's step ran exactly once: " + StepMarker.performed());
        assertNull(build.getAction(InterruptedBuildAction.class), "nothing interrupted the build: " + interruptions);
        RunRequest after = RunRequestService.get().load(id);
        assertEquals(RequestStatus.EXECUTED, after.getStatus(), "the request stays EXECUTED");
        assertEquals(before.getExecutedRunId(), after.getExecutedRunId(), "the request still names the same build");
        assertEquals(before.getDecisionComment(), after.getDecisionComment(), "the request's decision comment is unchanged");
        assertStoredStatus(id, RequestStatus.EXECUTED);
        assertEquals(1, job.getBuilds().size(), "the approved run ran exactly once");
        assertEquals(2, job.getNextBuildNumber(), "no second build number was consumed");
    }

    /**
     * T-07-24 (SPEC 7 D-21, SPEC 4 / 4절; issue #206, guard; T-07-12's rule without its role
     * strategy): no executor; u1's request for the approval-required {@code q-gap} is approved by a1
     * and its run waits in the queue (premise as T-07-20). The administrator renames the job to
     * {@code q-gap-renamed}: the request is INVALIDATED and no queue item carries its marker (polled
     * up to 10 s). Then an executor is added and the queue maintained: after
     * {@code waitUntilNoActivity()} the job has no build, its next build number is still 1, its step
     * never ran, no build fired {@code onStarted}, the queue is empty and the request is still
     * INVALIDATED with no {@code executedRunId}.
     */
    @Test
    public void t_07_24_renameWhileTheApprovedRunIsQueuedCancelsItBeforeAnyBuild() throws Exception {
        GapHeldProject job = controlledJob("q-gap");
        j.jenkins.setNumExecutors(0);
        String id = approvedRunWaitingInTheQueue(job);

        as("admin", () -> {
            job.renameTo("q-gap-renamed");
            return null;
        });
        assertEquals("q-gap-renamed", job.getFullName(), "premise: the job is renamed");
        assertEquals(RequestStatus.INVALIDATED, status(id), "SPEC 7 (D-21): renaming the job invalidates its approved request");
        assertTrue(awaitNoMarkedItem(id), "D-21: the queued run of the invalidated request is cancelled; queue: "
                + Arrays.toString(j.jenkins.getQueue().getItems()));

        j.jenkins.setNumExecutors(1);
        j.jenkins.getQueue().scheduleMaintenance();
        j.waitUntilNoActivity();
        assertTrue(job.getBuilds().isEmpty(), "no build starts for the invalidated request: " + job.getBuilds());
        assertEquals(1, job.getNextBuildNumber(), "no build number was consumed");
        assertTrue(StepMarker.performed().isEmpty(), "the job's step never ran: " + StepMarker.performed());
        assertEquals(0, StartWatcher.started(), "no build fired RunListener#onStarted");
        assertEquals(0, j.jenkins.getQueue().getItems().length, "the queue is empty");
        RunRequest after = RunRequestService.get().load(id);
        assertEquals(RequestStatus.INVALIDATED, after.getStatus(), "the request stays INVALIDATED");
        assertNull(after.getExecutedRunId(), "the invalidated request names no run");
    }

    /**
     * T-07-25 (SPEC 1: with both switches off Jenkins behaves as before, builds included; SPEC 6
     * D-27; issue #206, guard): as T-07-20 for {@code off-gap} up to the queued approved run; then
     * run control is turned off (change control is already off; premise: both off, the approved run
     * still waits in the queue). An executor is added, its start of the run is held in the gap and
     * the administrator renames the job to {@code off-gap-renamed}. With both switches off the
     * rename does not stop the run: right after the rename the executor is still held; the test,
     * not an interruption, ends the hold; build #1 completes SUCCESS, its step ran exactly once, it
     * has no {@code InterruptedBuildAction}; one build, next build number 2. SPEC does not say
     * whether D-21 applies to a request while run control is off, so the row asserts nothing about
     * the request and prints its status (note 388).
     */
    @Test
    public void t_07_25_withBothSwitchesOffARenameWhileAnExecutorStartsTheApprovedRunStopsNothing() throws Exception {
        GapHeldProject job = controlledJob("off-gap");
        j.jenkins.setNumExecutors(0);
        String id = approvedRunWaitingInTheQueue(job);
        long itemId = markedItem(id).getId();

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(false);
        cfg.save();
        assertFalse(BatchControlGlobalConfiguration.get().isRunControlEnabled(), "premise: run control is off");
        assertFalse(BatchControlGlobalConfiguration.get().isChangeControlEnabled(), "premise: change control is off");
        assertTrue(queued(itemId), "premise: the approved run still waits in the queue once run control is off");

        ExecutorStartHold.armUntilReleased("off-gap", itemId);
        GapHeldBuild build = catchTheStartingBuild(job, itemId);
        assertInTheGap(itemId, "renamed");
        String requestBeforeRename = String.valueOf(status(id));

        as("admin", () -> {
            job.renameTo("off-gap-renamed");
            return null;
        });
        assertEquals("off-gap-renamed", job.getFullName(), "premise: the job is renamed");
        String requestAfterRename = String.valueOf(status(id));
        assertTrue(ExecutorStartHold.holding(), "SPEC 1: with both switches off the rename leaves the executor that is"
                + " starting the run alone: " + ExecutorStartHold.observed());

        ExecutorStartHold.release();
        j.waitUntilNoActivity();
        String outcome = outcome(build, id) + "; request before the rename " + requestBeforeRename + ", right after it "
                + requestAfterRename;
        System.out.println("T-07-25 observation (#206, both switches off): " + outcome);
        assertEquals(Boolean.TRUE, ExecutorStartHold.releasedByTest(), "the test, not an interruption, ended the hold (" + outcome + ")");
        assertEquals(Boolean.FALSE, ExecutorStartHold.interruptedWhileHeld(), "nothing interrupted the held executor (" + outcome + ")");
        assertEquals(Result.SUCCESS, build.getResult(),
                "SPEC 1: with both switches off a rename does not stop a run, as in Jenkins without the plugin (" + outcome + ")");
        assertEquals(1, StepMarker.performed().size(), "the build's step ran exactly once (" + outcome + ")");
        assertNull(build.getAction(InterruptedBuildAction.class), "nothing interrupted the build (" + outcome + ")");
        assertEquals(1, job.getBuilds().size(), "one build: " + job.getBuilds());
        assertEquals(2, job.getNextBuildNumber(), "no second build number was consumed");
    }

    /**
     * T-07-26 (SPEC 7 #38 / D-87: deleting a folder above the job ends its open run requests
     * INVALIDATED, SPEC 4 / 4절; issue #206): as T-07-22, but the approval-required job is
     * {@code fold-gap/j} and the administrator deletes the folder {@code fold-gap} while the
     * executor is held in the gap. Core's deletion of the folder interrupts the builds of every item
     * inside it and waits for them before it deletes the job (note 388). Then, as T-07-22: the
     * request, APPROVED when the deletion began, ends INVALIDATED with no {@code executedRunId}; the
     * build has ended ABORTED (not SUCCESS), its step did not run, and a cause of its interruption
     * names the invalidation; no queue item carries the marker. Same fixture guards.
     */
    @Test
    public void t_07_26_deletingTheFolderWhileAnExecutorStartsTheApprovedRunInvalidatesItAndAbortsItsBuild() throws Exception {
        Folder folder = j.jenkins.createProject(Folder.class, "fold-gap");
        GapHeldProject job = controlledJob(folder.createProject(GapHeldProject.class, "j"));
        j.jenkins.setNumExecutors(0);
        String id = approvedRunWaitingInTheQueue(job);
        long itemId = markedItem(id).getId();

        ExecutorStartHold.armUntilReleased("fold-gap/j", itemId);
        GapHeldBuild build = catchTheStartingBuild(job, itemId);
        assertInTheGap(itemId, "deleted with its folder");

        as("admin", () -> {
            folder.delete();
            return null;
        });
        assertNull(j.jenkins.getItemByFullName("fold-gap"), "premise: the folder is deleted");
        assertNull(j.jenkins.getItemByFullName("fold-gap/j"), "premise: the job is gone with its folder");

        ExecutorStartHold.release();
        j.waitUntilNoActivity();
        assertHoldEndedByReleaseOrInterruption();
        assertDeletedJobsStartingRunAborted(build, id, "the folder above the job");
    }

    // ---------------------------------------------------------------- helpers

    /** An approval-required top-level {@link GapHeldProject}, as {@link #controlledJob(GapHeldProject)}. */
    private GapHeldProject controlledJob(String name) throws IOException {
        return controlledJob(j.jenkins.createProject(GapHeldProject.class, name));
    }

    /** Makes {@code job} approval-required with a string parameter TARGET and {@link StepMarker} as its only step. */
    private static GapHeldProject controlledJob(GapHeldProject job) throws IOException {
        job.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("TARGET", "default-target")));
        job.getBuildersList().add(new StepMarker());
        setBatchControl(job, new BatchControlJobProperty(true));
        return job;
    }

    /** u1's request for {@code job}, approved by a1 while no executor is free; asserts that its run waits in the queue. */
    private String approvedRunWaitingInTheQueue(GapHeldProject job) {
        String id = createAsU1(job);
        approveAsA1(id);
        assertEquals(RequestStatus.APPROVED, status(id), "premise: the request is APPROVED");
        Queue.Item[] items = j.jenkins.getQueue().getItems();
        assertEquals(1, items.length, "premise: the approved run waits in the queue (no executor): " + Arrays.toString(items));
        assertTrue(carriesMarker(items[0], id), "premise: the queued run carries the request's marker");
        assertTrue(job.getBuilds().isEmpty(), "premise: no build has started");
        assertEquals(1, job.getNextBuildNumber(), "premise: no build number was consumed");
        return id;
    }

    /**
     * Adds an executor, waits until the hold catches the executor that takes item {@code itemId},
     * and returns the build it is starting (already in the job's build list).
     */
    private GapHeldBuild catchTheStartingBuild(GapHeldProject job, long itemId) throws IOException, InterruptedException {
        j.jenkins.setNumExecutors(1);
        j.jenkins.getQueue().scheduleMaintenance();
        assertTrue(ExecutorStartHold.awaitCatch(CATCH_LIMIT_SECONDS, TimeUnit.SECONDS),
                "fixture: the hold must catch the executor that takes the queue item (id " + itemId + ") within "
                        + CATCH_LIMIT_SECONDS + " s; did it start at all, or does core 2.568.3's Executor#run no longer"
                        + " ask Run#getEstimatedDuration? " + ExecutorStartHold.observed());
        GapHeldBuild build = job.getBuildByNumber(1);
        assertNotNull(build, "fixture: the build the executor is starting is build 1: " + ExecutorStartHold.observed());
        return build;
    }

    /** The fixture guards that put the job's change into the gap: the executor is held, the item has left the queue, nothing started. */
    private void assertInTheGap(long itemId, String change) {
        String seen = ExecutorStartHold.observed();
        assertEquals(1, ExecutorStartHold.restoredCatches(),
                "fixture: the hold caught the executor of the queue item (id " + itemId + ") exactly once: " + seen);
        assertEquals(Boolean.TRUE, ExecutorStartHold.buildListedAtCatch(),
                "fixture: when caught, the build was already in the job's build list: " + seen);
        assertEquals(Boolean.FALSE, ExecutorStartHold.itemQueuedAtCatch(),
                "fixture: when caught, the item had left the queue: " + seen);
        assertTrue(ExecutorStartHold.holding(), "fixture: the executor is still held when the job is " + change + ": " + seen);
        assertFalse(queued(itemId), "fixture: the item is not in the queue when the job is " + change + ": " + seen);
        assertEquals(0, StartWatcher.started(),
                "fixture: the build has not fired RunListener#onStarted when the job is " + change + ": " + seen);
        assertTrue(StepMarker.performed().isEmpty(), "fixture: no step has run when the job is " + change + ": " + seen);
    }

    /** The hold ended by the test's release or by an interruption of the executor, never by its limit. */
    private static void assertHoldEndedByReleaseOrInterruption() {
        assertTrue(Boolean.TRUE.equals(ExecutorStartHold.releasedByTest()) || Boolean.TRUE.equals(ExecutorStartHold.interruptedWhileHeld()),
                "fixture: the hold must end by the test's release or by an interruption of the executor, not by its "
                        + ExecutorStartHold.HOLD_LIMIT_SECONDS + " s limit: " + ExecutorStartHold.observed());
    }

    /** The outcome #206 decided for a run whose request a {@code change} invalidated while its executor was starting it. */
    private void assertStartingRunAborted(GapHeldProject job, GapHeldBuild build, String id, String change) throws IOException {
        String outcome = outcome(build, id);
        System.out.println("T-07 observation (#206, " + change + "): " + outcome);
        assertEquals(Result.ABORTED, build.getResult(), "#206: the run an executor was starting when the " + change
                + " invalidated its request ends ABORTED (" + outcome + ")");
        assertTrue(StepMarker.performed().isEmpty(),
                "#206: an invalidated approval never executes: the build's steps did not run (" + outcome + ")");
        assertNotNull(invalidationCause(build), "#206: the build's cause of interruption names the invalidation and is not"
                + " core's user abort (a CauseOfInterruption whose short description mentions \"invalidat\") (" + outcome + ")");
        RunRequest after = RunRequestService.get().load(id);
        assertEquals(RequestStatus.INVALIDATED, after.getStatus(), "#206: the request stays INVALIDATED (" + outcome + ")");
        assertNull(after.getExecutedRunId(), "#206: the invalidated request names no run (" + outcome + ")");
        assertStoredStatus(id, RequestStatus.INVALIDATED);
        assertEquals(1, job.getBuilds().size(), "no second build: " + job.getBuilds());
        assertEquals(2, job.getNextBuildNumber(), "no second build number was consumed");
        assertNoMarkedItem(id);
    }

    /**
     * The outcome for a run whose request the deletion of {@code deleted} invalidated while its
     * executor was starting it (T-07-22, T-07-26): the request, APPROVED when the deletion began,
     * is INVALIDATED; the build ABORTED without running its step, with a cause naming the
     * invalidation next to core's own.
     */
    private static void assertDeletedJobsStartingRunAborted(GapHeldBuild build, String id, String deleted) {
        String outcome = outcome(build, id);
        System.out.println("T-07 observation (#206, deleting " + deleted + "): " + outcome);
        RunRequest after = RunRequestService.get().load(id);
        assertEquals(RequestStatus.INVALIDATED, after.getStatus(), "SPEC 7 (#38): deleting " + deleted + " invalidates the"
                + " request, APPROVED when the deletion began; its run had not fired onStarted (" + outcome + ")");
        assertNull(after.getExecutedRunId(), "the invalidated request names no run (" + outcome + ")");
        assertFalse(build.isBuilding(), "the build that was starting has ended (" + outcome + ")");
        assertNotNull(build.getResult(), "the build that was starting has a result (" + outcome + ")");
        assertNotEquals(Result.SUCCESS, build.getResult(),
                "#206 / #38: no build of the invalidated request completes SUCCESS (" + outcome + ")");
        assertEquals(Result.ABORTED, build.getResult(), "#206: the run an executor was starting when deleting " + deleted
                + " invalidated its request ends ABORTED (" + outcome + ")");
        assertTrue(StepMarker.performed().isEmpty(),
                "#206: an invalidated approval never executes: the build's steps did not run (" + outcome + ")");
        assertNotNull(invalidationCause(build), "#206: a cause of the build's interruption names the invalidation (a"
                + " CauseOfInterruption other than core's user abort whose short description mentions \"invalidat\") ("
                + outcome + ")");
        assertFalse(Arrays.stream(Jenkins.get().getQueue().getItems()).anyMatch(item -> carriesMarker(item, id)),
                "no queue item carrying the request's marker is left");
    }

    /** A cause of interruption of {@code build} that is not core's user abort and whose short description names the invalidation, or null. */
    private static CauseOfInterruption invalidationCause(Run<?, ?> build) {
        InterruptedBuildAction action = build.getAction(InterruptedBuildAction.class);
        if (action == null) {
            return null;
        }
        for (CauseOfInterruption cause : action.getCauses()) {
            String description = cause.getShortDescription();
            if (!(cause instanceof CauseOfInterruption.UserInterruption) && description != null && !description.isBlank()
                    && description.toLowerCase(Locale.ROOT).contains("invalidat")) {
                return cause;
            }
        }
        return null;
    }

    private static String interruptionCauses(Run<?, ?> build) {
        InterruptedBuildAction action = build.getAction(InterruptedBuildAction.class);
        if (action == null) {
            return "none";
        }
        return action.getCauses().stream()
                .map(cause -> cause.getClass().getName() + " \"" + cause.getShortDescription() + "\"")
                .collect(Collectors.joining(", ", "[", "]"));
    }

    /** What happened to the build and the request, for failure messages. */
    private static String outcome(GapHeldBuild build, String id) {
        RunRequest request = RunRequestService.get().load(id);
        ParametersAction parameters = build.getAction(ParametersAction.class);
        return "build " + build.getParent().getFullName() + "#" + build.getNumber() + " result " + build.getResult()
                + ", TARGET " + (parameters == null || parameters.getParameter("TARGET") == null ? null : parameters.getParameter("TARGET").getValue())
                + "; steps performed " + StepMarker.performed() + "; causes of interruption " + interruptionCauses(build)
                + "; onStarted fired " + StartWatcher.started() + "; request " + request.getStatus() + ", executedRunId "
                + request.getExecutedRunId() + ", decisionComment \"" + request.getDecisionComment() + "\"; "
                + ExecutorStartHold.observed();
    }

    /** The stored request (ARCHITECTURE 5, {@code requests/run/<id>.xml}) has {@code status}. */
    private void assertStoredStatus(String id, RequestStatus status) throws IOException {
        Path file = j.jenkins.getRootDir().toPath().resolve("batch-control").resolve("requests").resolve("run").resolve(id + ".xml");
        assertTrue(Files.isRegularFile(file), "fixture: the request is stored at the documented location " + file);
        String xml = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(xml.contains("<status>" + status + "</status>"), "the stored request is " + status + ": " + xml);
    }

    private Queue.Item markedItem(String id) {
        return Arrays.stream(j.jenkins.getQueue().getItems()).filter(item -> carriesMarker(item, id)).findFirst()
                .orElseThrow(() -> new AssertionError("premise: a queue item carries the marker of " + id));
    }

    private void assertNoMarkedItem(String id) {
        assertFalse(Arrays.stream(j.jenkins.getQueue().getItems()).anyMatch(item -> carriesMarker(item, id)),
                "no queue item carrying the request's marker is left: " + Arrays.toString(j.jenkins.getQueue().getItems()));
    }

    /** Polls (100 ms steps, at most {@link #QUEUE_LIMIT_MILLIS}) until no queue item carries the marker of {@code id}. */
    private boolean awaitNoMarkedItem(String id) throws InterruptedException {
        long deadline = System.currentTimeMillis() + QUEUE_LIMIT_MILLIS;
        while (Arrays.stream(j.jenkins.getQueue().getItems()).anyMatch(item -> carriesMarker(item, id))) {
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            Thread.sleep(100); // polling the queue state, not waiting for an expiry
        }
        return true;
    }

    private boolean queued(long itemId) {
        return Arrays.stream(j.jenkins.getQueue().getItems()).anyMatch(item -> item.getId() == itemId);
    }

    private static boolean carriesMarker(Queue.Item item, String id) {
        ApprovedRunAction marker = item.getAction(ApprovedRunAction.class);
        return marker != null && id.equals(marker.getRequestId());
    }

    private static String createAsU1(GapHeldProject job) {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get().create(job, List.of(new StringParameterValue("TARGET", "approved-target")),
                    "month-end batch whose job changes while it starts (#206)", "a1").getId();
        }
    }

    private static void approveAsA1(String id) {
        try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
            RunRequestService.get().approve(id, "approved for #206");
        }
    }

    private static RequestStatus status(String id) {
        return RunRequestService.get().load(id).getStatus();
    }

    private interface Body<T> {
        T run() throws Exception;
    }

    private static <T> T as(String userId, Body<T> body) throws Exception {
        try (ACLContext ignored = ACL.as2(User.getById(userId, true).impersonate2())) {
            return body.run();
        }
    }
}
