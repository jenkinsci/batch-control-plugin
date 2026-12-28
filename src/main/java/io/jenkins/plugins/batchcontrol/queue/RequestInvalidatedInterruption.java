package io.jenkins.plugins.batchcontrol.queue;

import java.util.Objects;
import jenkins.model.CauseOfInterruption;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Issue #206: why the build of an approved run was aborted before its first build step. Its run
 * request was invalidated (D-21: the job was renamed or moved; #38: the job, or a folder above it,
 * is being deleted) while an executor was starting the build, before the build fired
 * {@code onStarted}, so the approval must never execute
 * ({@link io.jenkins.plugins.batchcontrol.listener.StartingRunStopListener}).
 *
 * <p>Handed to core's {@code Executor#interrupt(Result, CauseOfInterruption...)}; core records it in
 * the build's {@code InterruptedBuildAction}, which shows it on the build page, and prints it to the
 * build log.
 */
@Restricted(NoExternalUse.class)
public final class RequestInvalidatedInterruption extends CauseOfInterruption {

    private static final long serialVersionUID = 1L;

    private final String requestId;
    private final String reason;

    public RequestInvalidatedInterruption(String requestId, String reason) {
        this.requestId = Objects.requireNonNull(requestId, "requestId");
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public String getRequestId() {
        return requestId;
    }

    public String getReason() {
        return reason;
    }

    @Override
    public String getShortDescription() {
        return "Aborted by Batch Control: approved run request " + requestId
                + " was invalidated before its build started (" + reason + ")";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof RequestInvalidatedInterruption)) {
            return false;
        }
        RequestInvalidatedInterruption that = (RequestInvalidatedInterruption) o;
        return requestId.equals(that.requestId) && reason.equals(that.reason);
    }

    @Override
    public int hashCode() {
        return Objects.hash(requestId, reason);
    }
}
