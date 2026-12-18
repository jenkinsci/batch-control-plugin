package io.jenkins.plugins.batchcontrol.ops;

import hudson.init.InitMilestone;
import hudson.init.Initializer;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.store.Store;
import java.lang.ref.WeakReference;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.Timer;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Restart durability (SPEC item 4): after every startup, APPROVED requests that never
 * executed are re-submitted exactly once (idempotent via the consumption ticket and the policy
 * service's checks, under the queue lock, for the request's marker on a queue item, on an
 * executor's current work unit or on an existing build).
 *
 * <p>Runs after {@link InitMilestone#JOB_CONFIG_ADAPTED}. Jenkins core restores its queue in an
 * initializer of the same band ({@code Queue.init}), in undefined order with this one, and that
 * restore clears the live queue and enters every item of {@code queue.xml} again without asking
 * any queue decision handler. A run submitted before it could therefore be dropped, or start and
 * then be entered once more from the file (issue #200). So the submissions wait until Jenkins has
 * completed its initialization ({@link InitMilestone#COMPLETED}, reached only after every task
 * of the band, the queue restore among them): the initializer hands them to {@link Timer}, which
 * checks the init level every {@value #CHECK_INTERVAL_MILLIS} ms, so the recovered runs are queued
 * right as Jenkins comes up. Waiting on the reactor instead ({@code after = COMPLETED}) would
 * stall initialization (JENKINS-37759). A startup with no request to recover finishes in the
 * initializer. Like the reactor's tasks, timer tasks run as SYSTEM, so the recovery sees every
 * job; the policy service switches to {@code ACL.SYSTEM2} explicitly for its queue reads and
 * submissions.
 *
 * <p>When the initialization does not complete within {@value #MAX_CHECKS} checks (ten minutes;
 * core then reports the instance as not fully started), nothing is submitted, because the queue
 * may not have been restored: the requests stay APPROVED, judged from that moment, and the
 * approved-run timeout ends them. The wait also ends, without recovering, when the Jenkins instance
 * it belongs to is shut down; the next startup recovers.
 *
 * <p>The completion flag is tracked per Jenkins session (weak reference to the instance, so
 * test harnesses that boot several Jenkins in one JVM reset it naturally); it gates
 * {@link ExpiryPeriodicWork} so pre-restart approvals are never expired before recovery has
 * re-based their timeout to the recovery moment (SPEC item 7 exception). It is set when the
 * recovery has finished, or failed, for that session.
 */
@Restricted(NoExternalUse.class)
public final class StartupRecovery {

    private static final Logger LOGGER = Logger.getLogger(StartupRecovery.class.getName());

    /** How often the deferred recovery checks whether Jenkins has completed its initialization. */
    static final long CHECK_INTERVAL_MILLIS = 10;

    /** The most checks before the deferred recovery stops waiting: ten minutes of checks. */
    static final int MAX_CHECKS = (int) (10 * 60 * 1000 / CHECK_INTERVAL_MILLIS);

    private static volatile WeakReference<Jenkins> completedFor = new WeakReference<>(null);

    private StartupRecovery() {
    }

    @Initializer(after = InitMilestone.JOB_CONFIG_ADAPTED)
    public static void recover() {
        prepareStore();
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null) {
            return;
        }
        if (anythingToRecover()) {
            schedule(new AfterInitialization(jenkins));
        } else {
            markCompleted(jenkins);
        }
    }

    /**
     * Builds the store's in-memory entity index now, so the first save on the queue path
     * never pays for it.
     */
    private static void prepareStore() {
        try {
            Store.get().warmUp();
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not build the batch-control entity index", e);
        }
    }

    /**
     * Whether an approved request may need recovery; {@code true} when the requests cannot be
     * listed, so the recovery itself tries again and reports it.
     */
    private static boolean anythingToRecover() {
        try {
            return RunRequestService.get().hasApprovedRequestsToRecover();
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not list the approved run requests to recover", e);
            return true;
        }
    }

    private static void schedule(AfterInitialization wait) {
        try {
            Timer.get().schedule(wait, CHECK_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // Only while Jenkins shuts down its timer; the next startup recovers.
            LOGGER.log(Level.FINE, "Startup recovery of approved run requests was not scheduled", e);
        }
    }

    /**
     * Runs the recovery once Jenkins has completed its initialization, and core's queue restore with
     * it. Rescheduled after each check, so it never blocks a timer thread while it waits.
     */
    private static final class AfterInitialization implements Runnable {

        private final WeakReference<Jenkins> session;
        private int checks;

        AfterInitialization(Jenkins jenkins) {
            this.session = new WeakReference<>(jenkins);
        }

        @Override
        public void run() {
            Jenkins jenkins = session.get();
            if (jenkins == null || jenkins != Jenkins.getInstanceOrNull() || jenkins.isTerminating()) {
                LOGGER.fine("Startup recovery of approved run requests stopped: its Jenkins is shutting down");
                return;
            }
            if (jenkins.getInitLevel() == InitMilestone.COMPLETED) {
                finish(jenkins, true);
            } else if (++checks >= MAX_CHECKS) {
                LOGGER.warning(() -> "Jenkins has not completed its initialization (now at '" + jenkins.getInitLevel()
                        + "'), so approved run requests from before the restart are not submitted: core may not have"
                        + " restored its queue yet. They stay APPROVED and the approved-run timeout, counted from now,"
                        + " ends them.");
                finish(jenkins, false);
            } else {
                schedule(this);
            }
        }
    }

    private static void finish(Jenkins jenkins, boolean submit) {
        try {
            if (submit) {
                RunRequestService.get().recoverApprovedRequests();
            } else {
                RunRequestService.get().rebaseApprovedRequestsWithoutSubmitting();
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Startup recovery of approved run requests failed", e);
        } finally {
            // Always mark the session recovered, even on failure: expiry must not stay
            // disabled for the whole session because one request could not be recovered.
            markCompleted(jenkins);
        }
    }

    private static void markCompleted(Jenkins jenkins) {
        completedFor = new WeakReference<>(jenkins);
    }

    /** Whether recovery has completed for the currently running Jenkins instance. */
    public static boolean isCompletedForCurrentSession() {
        Jenkins current = Jenkins.getInstanceOrNull();
        return current != null && completedFor.get() == current;
    }
}
