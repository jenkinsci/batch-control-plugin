package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import java.util.List;
import java.util.Map;

/** D-89: delivers one batch to a target; the acknowledgement is a {@code null} failure. */
interface BatchWriter extends AutoCloseable {

    /**
     * What one attempt came to. A {@code stop} reason stops the target: no further attempt is made
     * until Retry now, a configuration save or a restart (a newer table version, design section 7,
     * SG-D89-06).
     */
    record Result(@CheckForNull String failure, @CheckForNull Long retryAfterMillis,
                  @CheckForNull ExportStatus.StopReason stop) {

        static final Result OK = new Result(null, null, null);

        static Result failed(String failure) {
            return new Result(failure, null, null);
        }

        /** A failure that stops the target until Retry now, a configuration save or a restart. */
        static Result stopped(String failure, ExportStatus.StopReason reason) {
            return new Result(failure, null, reason);
        }

        boolean ok() {
            return failure == null;
        }

        boolean fatal() {
            return stop != null;
        }
    }

    /** Delivers {@code events} (in order) as one batch. Never throws; never puts a URL or secret into the failure. */
    Result deliver(List<Map<String, Object>> events);

    @Override
    void close();
}
