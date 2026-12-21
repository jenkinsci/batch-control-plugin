package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import java.util.List;
import java.util.Map;

/** D-89: delivers one batch to a target; the acknowledgement is a {@code null} failure. */
interface BatchWriter extends AutoCloseable {

    /**
     * What one attempt came to. {@code fatal} stops the target: no further attempt is made until
     * Retry now, a configuration save or a restart (a newer table version, design section 7).
     */
    record Result(@CheckForNull String failure, @CheckForNull Long retryAfterMillis, boolean fatal) {

        static final Result OK = new Result(null, null, false);

        static Result failed(String failure) {
            return new Result(failure, null, false);
        }

        boolean ok() {
            return failure == null;
        }
    }

    /** Delivers {@code events} (in order) as one batch. Never throws; never puts a URL or secret into the failure. */
    Result deliver(List<Map<String, Object>> events);

    @Override
    void close();
}
