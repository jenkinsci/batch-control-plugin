package io.jenkins.plugins.batchcontrol.listener;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Extension;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.Environment;
import hudson.model.Executor;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.listeners.RunListener;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedRunAction;
import io.jenkins.plugins.batchcontrol.queue.RequestInvalidatedInterruption;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.queue.ItemDeletion;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Issue #206 (decided 2026-12-18: abort the starting run): an approved run whose request was
 * invalidated while an executor was starting its build, before the build fired {@code onStarted},
 * never runs a build step. Its build ends ABORTED with a {@link RequestInvalidatedInterruption}, and
 * the request stays INVALIDATED. A run that fired {@code onStarted} first is EXECUTED and is left
 * alone (D-27).
 *
 * <p>Core takes a queue item off the queue and creates its build under the queue lock, but copies
 * the item's actions onto the build, fires {@code onStarted} and runs the build steps only after it
 * (issues #203, #204). A rename, move (D-21) or deletion (#38) in between ends the request
 * INVALIDATED although no queue item is left to cancel ({@link RequestInvalidationListener}).
 * Interrupting the executor from the thread that changed the job does not stop the build in time:
 * core still fires {@code onStarted} and runs the first build step before it looks at the
 * interruption. So the build stops itself, on its executor, in
 * {@link #setUpEnvironment}: core calls it after {@code onStarted} and before the workspace, the SCM
 * checkout, the build wrappers and the build steps. It interrupts its own executor with the cause
 * ({@link Executor#interrupt(Result, jenkins.model.CauseOfInterruption...)}) and throws
 * {@link InterruptedException}; {@code Run#execute} then ends the build with the executor's abort
 * result, records the executor's causes in the build's {@code InterruptedBuildAction} and prints
 * them to the build log, as for any aborted build. The high ordinal makes this the first run
 * listener asked, so no other listener's environment is set up first.
 *
 * <p>A deletion: core interrupts the job's executors itself after every
 * {@code ItemListener#onCheckDelete} veto has passed, waits for them to stop and only then fires
 * {@code onDeleted}, while the interrupted build still fires {@code onStarted}. Core registers the
 * deletion ({@link ItemDeletion}) between the vetoes and that interruption, so a build that fires
 * {@code onStarted} while its job, or a folder above it, is registered belongs to a deletion no
 * listener refused: {@link RunRequestExecutionListener} leaves its request APPROVED instead of
 * EXECUTED, this listener stops the build, and {@code onDeleted} ends the request INVALIDATED. A
 * deletion that fails after that (a build that does not stop within core's limit, a child of a
 * deleted folder that refuses its own deletion) leaves the job with its request APPROVED and no
 * run; the approved-run timeout ends it (SPEC item 7). No request state is added.
 *
 * <p>Only a build of a job whose runs the queue gate controls is stopped
 * ({@link RunRequestService#requiresApprovalToRun}): with run control off, or on a job that does not
 * require approval, the gate does not consume markers, so a build may carry a copied marker of an
 * ended request, and Jenkins behaves as before. Only an {@link AbstractBuild} reaches
 * {@code setUpEnvironment}; a Pipeline run is neither stopped nor kept from EXECUTED, so it behaves
 * as before.
 */
@Extension(ordinal = 1000)
@Restricted(NoExternalUse.class)
public class StartingRunStopListener extends RunListener<Run<?, ?>> {

    private static final Logger LOGGER = Logger.getLogger(StartingRunStopListener.class.getName());

    @Override
    @SuppressWarnings("rawtypes") // the signature of RunListener#setUpEnvironment
    public Environment setUpEnvironment(AbstractBuild build, Launcher launcher, BuildListener listener)
            throws IOException, InterruptedException {
        AbstractBuild<?, ?> starting = build;
        ApprovedRunAction marker = starting.getAction(ApprovedRunAction.class);
        if (marker != null && RunRequestService.requiresApprovalToRun(starting.getParent())) {
            String reason = stopReason(marker.getRequestId(), deletionInProgress(starting.getParent()));
            if (reason != null) {
                stop(starting, marker.getRequestId(), reason);
            }
        }
        return super.setUpEnvironment(build, launcher, listener);
    }

    /**
     * The reason of a deletion in progress of {@code run}'s job, or of a folder above it, when this
     * listener will stop {@code run} for it; {@code null} otherwise. {@link RunRequestExecutionListener}
     * asks this in {@code onStarted}, so a run it leaves APPROVED is one this listener stops.
     */
    @CheckForNull
    static String deletionStopping(Run<?, ?> run) {
        if (!(run instanceof AbstractBuild) || !RunRequestService.requiresApprovalToRun(run.getParent())) {
            return null;
        }
        return deletionInProgress(run.getParent());
    }

    /**
     * The reason the run requests on {@code job} end with when the deletion in progress of
     * {@code job}, or of the nearest folder above it, completes; {@code null} if neither is being
     * deleted. Core registers a deletion only after every {@code onCheckDelete} veto has passed.
     */
    @CheckForNull
    private static String deletionInProgress(Job<?, ?> job) {
        if (!ItemDeletion.contains(job)) {
            return null;
        }
        Item item = job;
        while (item != null) {
            if (ItemDeletion.isRegistered(item)) {
                return RunRequestService.deletionReason(item.getFullName(), job.getFullName());
            }
            item = item.getParent() instanceof Item parent ? parent : null;
        }
        return null; // the deletion ended between the two reads
    }

    /** The service's answer; a request that cannot be read lets the build run, as before #206. */
    @CheckForNull
    private static String stopReason(String requestId, @CheckForNull String deletionReason) {
        try {
            return RunRequestService.get().startingRunStopReason(requestId, deletionReason);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not read run request " + requestId + " while its approved run starts;"
                    + " the run goes on", e);
            return null;
        }
    }

    private static void stop(AbstractBuild<?, ?> build, String requestId, String reason) throws InterruptedException {
        LOGGER.info(() -> "Stopping " + build.getFullDisplayName() + " before its first build step: run request "
                + requestId + " was invalidated before the build started (" + reason + ")");
        Executor executor = Executor.currentExecutor();
        if (executor != null) {
            // Core records this cause on the build and ends it ABORTED when the exception below reaches
            // Run#execute.
            executor.interrupt(Result.ABORTED, new RequestInvalidatedInterruption(requestId, reason));
        }
        throw new InterruptedException("Run request " + requestId + " was invalidated before its build started");
    }
}
