package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: what a record export target's status line and the Manage Jenkins warnings show
 * (docs/DESIGN-RECORD-EXPORT.md section 8). An immutable view; it never holds a password, a URL or
 * a secret: failures are an HTTP status, an SQL state or a fixed failure kind.
 */
@Restricted(NoExternalUse.class)
public final class ExportStatus {

    /** The state of a target. */
    public enum Kind {
        /** Added but not saved yet: nothing is sent until the configuration is saved. */
        NEW,
        /** Delivering: nothing unsent, or the newest records on their way. */
        DELIVERING,
        /** Sending past records: a backfill, a resend or a snapshot pass in progress. */
        SENDING_PAST,
        /** The last batch was not acknowledged; it is sent again after the backoff. */
        NOT_DELIVERED,
        /** Paused: sends nothing, keeps its position and its retention hold. */
        PAUSED
    }

    private final String name;
    private final Kind kind;
    @CheckForNull
    private final Instant lastDeliveredAt;
    @CheckForNull
    private final Instant failingSince;
    private final int failuresInARow;
    @CheckForNull
    private final String lastFailure;
    @CheckForNull
    private final Duration oldestUnsentAge;
    private final List<YearMonth> heldMonths;
    @CheckForNull
    private final YearMonth backfillMonth;
    private final int snapshotDone;
    private final int snapshotTotal;
    @CheckForNull
    private final YearMonth positionLostFrom;
    private final boolean caughtUp;
    private final long skippedLines;

    @SuppressWarnings("checkstyle:ParameterNumber")
    ExportStatus(String name, Kind kind, @CheckForNull Instant lastDeliveredAt, @CheckForNull Instant failingSince,
                 int failuresInARow, @CheckForNull String lastFailure, @CheckForNull Duration oldestUnsentAge,
                 List<YearMonth> heldMonths, @CheckForNull YearMonth backfillMonth, int snapshotDone, int snapshotTotal,
                 @CheckForNull YearMonth positionLostFrom, boolean caughtUp, long skippedLines) {
        this.name = name;
        this.kind = kind;
        this.lastDeliveredAt = lastDeliveredAt;
        this.failingSince = failingSince;
        this.failuresInARow = failuresInARow;
        this.lastFailure = lastFailure;
        this.oldestUnsentAge = oldestUnsentAge;
        this.heldMonths = List.copyOf(heldMonths);
        this.backfillMonth = backfillMonth;
        this.snapshotDone = snapshotDone;
        this.snapshotTotal = snapshotTotal;
        this.positionLostFrom = positionLostFrom;
        this.caughtUp = caughtUp;
        this.skippedLines = skippedLines;
    }

    /** The target's name. */
    public String getName() {
        return name;
    }

    public Kind getKind() {
        return kind;
    }

    /** When the last batch was acknowledged, or {@code null}. */
    @CheckForNull
    public Instant getLastDeliveredAt() {
        return lastDeliveredAt;
    }

    /** When the current run of failures began, or {@code null}. */
    @CheckForNull
    public Instant getFailingSince() {
        return failingSince;
    }

    /** How many batches in a row have failed. */
    public int getFailuresInARow() {
        return failuresInARow;
    }

    /** The last failure: {@code HTTP 503}, {@code SQL state 08001}, {@code cannot connect}, a fixed kind; or {@code null}. */
    @CheckForNull
    public String getLastFailure() {
        return lastFailure;
    }

    /** The age of the oldest unsent event while batches fail, or {@code null}. */
    @CheckForNull
    public Duration getOldestUnsentAge() {
        return oldestUnsentAge;
    }

    /** The months the target keeps from retention, oldest first. */
    public List<YearMonth> getHeldMonths() {
        return heldMonths;
    }

    /** While sending past records: the month reached, or {@code null}. */
    @CheckForNull
    public YearMonth getBackfillMonth() {
        return backfillMonth;
    }

    /** Snapshot events sent by the running snapshot pass. */
    public int getSnapshotDone() {
        return snapshotDone;
    }

    /** Snapshot events of the running snapshot pass (0 when none runs). */
    public int getSnapshotTotal() {
        return snapshotTotal;
    }

    /** The month the target sends from again after it lost its position, while it catches up; or {@code null}. */
    @CheckForNull
    public YearMonth getPositionLostFrom() {
        return positionLostFrom;
    }

    /** Whether every cursor is at the end of its file, no batch is pending and no snapshot pass is running. */
    public boolean isCaughtUp() {
        return caughtUp;
    }

    /**
     * The stream and outbox lines longer than 1 MiB this target moved past since Jenkins started
     * (design section 6 "Size", SG-D89-09): every reader skips such a line (SPEC 4), and each skip
     * is logged as a warning naming the stream, the month and the byte offset.
     */
    public long getSkippedLines() {
        return skippedLines;
    }

    /** One line for logs and tests: never a URL or a secret. */
    @Override
    public String toString() {
        return name + ": " + kind + (lastFailure == null ? "" : " (" + lastFailure + ", " + failuresInARow + " in a row)");
    }
}
