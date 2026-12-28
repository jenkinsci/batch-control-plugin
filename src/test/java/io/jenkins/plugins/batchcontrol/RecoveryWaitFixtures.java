package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import hudson.model.Job;
import hudson.model.Run;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedCause;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import jenkins.model.Jenkins;
import org.jvnet.hudson.test.JenkinsRule;

import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Waits, with a deadline, for the restart recovery of approved run requests (SPEC item 4) before a
 * restarted session asserts what that recovery did or did not do (matrix note 395).
 *
 * <p>Since issue #200 the recovery does not submit during startup: it submits from a timer shortly
 * after Jenkins has completed its initialization (docs/LIMITATIONS.md item 57). A restarted
 * session's test body can therefore start before that submission; {@code
 * JenkinsRule#waitUntilNoActivity()} then sees an empty queue and idle executors and returns at
 * once, and a row that expects the recovered run finds no build. So a restarted session first waits
 * here for an observable effect of the recovery, then calls {@code waitUntilNoActivity()}, then
 * asserts.
 *
 * <ul>
 *   <li>{@link #awaitLeftApproved}: the requests the recovery has to act on are no longer APPROVED
 *       (their recovered run has started, or something else ended them; the row's own assertions
 *       that follow say which outcome is right). A recovery that never acts fails here, naming the
 *       requests still APPROVED, after {@link #LIMIT_SECONDS}.</li>
 *   <li>A sentinel, for a row whose own request gives no such signal (the recovery must leave it
 *       alone: a run restored from {@code queue.xml}, a cancelled queue item, a vanished job): an
 *       extra request on its own job ({@link #sentinelJob}), approved before the restart while the
 *       queue refuses it ({@link QueueRefusalFixtures#refusedBeforeTheGate}), so it is APPROVED and
 *       never queued, exactly what the recovery must submit. {@link #awaitSentinelRecovered} waits
 *       for it and checks that it ran once, so "nothing else was submitted" is judged after the
 *       recovery has run, not before it.</li>
 * </ul>
 *
 * <p>The waits poll with a short sleep for an asynchronous submission; they never wait for an
 * expiry (the plugin clock is not involved).
 *
 * <p>Written from docs/SPEC.md items 4 and 7, docs/LIMITATIONS.md item 57 and the observable
 * behaviour described in issue #200 (no src/main knowledge).
 */
final class RecoveryWaitFixtures {

    /** The longest a restarted session waits for the recovery (it normally acts well under a second after startup). */
    static final long LIMIT_SECONDS = 60;

    /** The full name of the sentinel's job. */
    static final String SENTINEL_JOB = "recovery-sentinel";

    private static final long POLL_MILLIS = 50;

    private RecoveryWaitFixtures() {
        // utility class
    }

    /**
     * Waits until none of {@code requestIds} is APPROVED any more; fails if one still is after
     * {@link #LIMIT_SECONDS}. {@code what} names the requests in the failure message.
     */
    static void awaitLeftApproved(String what, String... requestIds) throws InterruptedException {
        await("the restart recovery (SPEC 4) must act on " + what + ": none of them may still be APPROVED",
                () -> stillApproved(requestIds).isEmpty(),
                () -> "still APPROVED: " + stillApproved(requestIds));
    }

    /**
     * Waits until {@code done} holds; fails with {@code expectation} and the current {@code state}
     * if it does not within {@link #LIMIT_SECONDS}.
     */
    static void await(String expectation, BooleanSupplier done, Supplier<String> state) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() - deadline >= 0) {
                fail("note 395: " + expectation + "; not reached after waiting " + LIMIT_SECONDS + " s ("
                        + state.get() + "; queue items: " + Jenkins.get().getQueue().getItems().length + ")");
            }
            Thread.sleep(POLL_MILLIS); // polling for the recovery's deferred submission, not waiting for an expiry
        }
    }

    /** Before the restart: the sentinel's approval-required job, {@link #SENTINEL_JOB}. */
    static FreeStyleProject sentinelJob(JenkinsRule r) throws Exception {
        FreeStyleProject job = r.createFreeStyleProject(SENTINEL_JOB);
        setBatchControl(job, new BatchControlJobProperty(true));
        return job;
    }

    /**
     * Before the restart: asserts that the sentinel {@code id}, approved while the queue refused it,
     * is APPROVED with nothing queued or built for it.
     */
    static void assertSentinelPlanted(JenkinsRule r, String id) {
        FreeStyleProject job = r.jenkins.getItemByFullName(SENTINEL_JOB, FreeStyleProject.class);
        assertNotNull(job, "fixture (note 395): the sentinel's job exists");
        assertEquals(RequestStatus.APPROVED, status(id), "fixture (note 395): the sentinel is APPROVED before the restart");
        assertTrue(job.getBuilds().isEmpty(), "fixture (note 395): the sentinel has no build before the restart");
        assertEquals(1, job.getNextBuildNumber(), "fixture (note 395): no build number of the sentinel's job was consumed");
        assertNull(r.jenkins.getQueue().getItem(job), "fixture (note 395): the sentinel is not queued before the restart");
    }

    /**
     * After the restart: waits until the recovery has submitted the sentinel {@code id} and its run
     * (build 1 of {@link #SENTINEL_JOB}) has finished, and asserts that the build names the sentinel
     * and the sentinel is EXECUTED. It waits for that one build only, not for the whole queue to
     * drain, so a row whose own run is held in the queue (a label no agent has) can use it before
     * releasing that run.
     */
    static void awaitSentinelRecovered(JenkinsRule r, String id) throws Exception {
        awaitLeftApproved("the sentinel request on " + SENTINEL_JOB, id);
        Job<?, ?> job = r.jenkins.getItemByFullName(SENTINEL_JOB, Job.class);
        assertNotNull(job, "fixture (note 395): the sentinel's job survives the restart");
        await("the sentinel's recovered run must be build 1 of " + SENTINEL_JOB, () -> job.getBuildByNumber(1) != null,
                () -> "builds of " + SENTINEL_JOB + ": " + job.getBuilds().size());
        Run<?, ?> build = job.getBuildByNumber(1);
        r.waitForCompletion(build);
        assertEquals(1, job.getBuilds().size(), "fixture (note 395): the recovery submits the sentinel once");
        ApprovedCause cause = build.getCause(ApprovedCause.class);
        assertNotNull(cause, "fixture (note 395): the sentinel's build carries the approval");
        assertEquals(id, cause.getRequestId(), "fixture (note 395): the sentinel's build names the sentinel");
        assertEquals(RequestStatus.EXECUTED, status(id), "fixture (note 395): the recovered sentinel is EXECUTED");
    }

    private static List<String> stillApproved(String... requestIds) {
        List<String> still = new ArrayList<>();
        for (String id : requestIds) {
            if (status(id) == RequestStatus.APPROVED) {
                still.add(id);
            }
        }
        return still;
    }

    private static RequestStatus status(String id) {
        RunRequest request = RunRequestService.get().load(id);
        assertNotNull(request, "note 395: run request " + id + " must load after the restart");
        return request.getStatus();
    }
}
