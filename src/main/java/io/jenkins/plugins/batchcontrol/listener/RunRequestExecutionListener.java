package io.jenkins.plugins.batchcontrol.listener;

import hudson.Extension;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedRunAction;
import java.util.logging.Logger;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Completes the APPROVED → EXECUTED transition (SPEC section 4): when a build carrying the
 * approval marker starts, the linked request is marked EXECUTED with the run id
 * ({@code jobFullName#number}).
 *
 * <p>Issue #206: a build that starts while its job, or a folder above it, is being deleted is
 * stopped before its first build step ({@link StartingRunStopListener}), so its request is left
 * APPROVED here, and the deletion ends it INVALIDATED (#38).
 */
@Extension
@Restricted(NoExternalUse.class)
public class RunRequestExecutionListener extends RunListener<Run<?, ?>> {

    private static final Logger LOGGER = Logger.getLogger(RunRequestExecutionListener.class.getName());

    @Override
    public void onStarted(Run<?, ?> run, TaskListener listener) {
        ApprovedRunAction marker = run.getAction(ApprovedRunAction.class);
        if (marker == null) {
            return;
        }
        String runId = run.getParent().getFullName() + "#" + run.getNumber();
        String deletion = StartingRunStopListener.deletionStopping(run);
        if (deletion != null) {
            LOGGER.info(() -> "Not marking run request " + marker.getRequestId() + " EXECUTED by " + runId
                    + ": the run is stopped before its first build step (" + deletion + ")");
            return;
        }
        RunRequestService.get().markExecuted(marker.getRequestId(), runId);
    }
}
