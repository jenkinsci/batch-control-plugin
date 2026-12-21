package io.jenkins.plugins.batchcontrol.ui;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.ExtensionList;
import io.jenkins.plugins.batchcontrol.ops.export.DatabaseExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.ExportCategory;
import io.jenkins.plugins.batchcontrol.ops.export.ExportRetentionHeldMonitor;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.ExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.MysqlExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.ops.export.WebhookExportTarget;
import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: the words of the record export screens (docs/DESIGN-RECORD-EXPORT.md sections 7 and 8):
 * the status line at the top of a target's block, the read-only target table of a
 * {@code BatchControl/Manage} holder, the line under "Retention period", the remove confirmation
 * and the Manage Jenkins warnings. The views reach it through the root action
 * ({@code BatchControlRootAction#exportScreens}), as every other ui helper, because
 * {@code j:invokeStatic} cannot see plugin classes in a real Jenkins.
 *
 * <p>Plain text only: every value here (a target name, a failure kind) is escaped by the Jelly view
 * that prints it. Nothing here ever reads a credential: the status carries an HTTP status, an SQL
 * state or a fixed failure kind, never a password, a URL or a secret. Points in time use
 * {@link Dates#format} and lengths {@link Dates#span}, the plugin's one time vocabulary (U-07).
 */
@Restricted(NoExternalUse.class)
public final class ExportScreens {

    private static final Logger LOGGER = Logger.getLogger(ExportScreens.class.getName());

    /** The status line of a block that is not saved yet. */
    static final String NEW_TEXT = "New target. Nothing is sent until you save.";

    /** A stopped target ({@link ExportStatus#isStopped}; design section 7, SG-D89-06). */
    static final String STOPPED_TEXT = "The target is stopped: it makes no further attempt until Retry now, a configuration save"
            + " or a restart of Jenkins.";

    private final Map<YearMonth, List<String>> heldBeyondRetention;
    private final Map<String, Integer> heldEntities;

    private ExportScreens(Map<YearMonth, List<String>> heldBeyondRetention, Map<String, Integer> heldEntities) {
        this.heldBeyondRetention = heldBeyondRetention;
        this.heldEntities = heldEntities;
    }

    /**
     * The screens' view of the current state: the months retention keeps for some target and the
     * closed entities it kept for one at its last run, read once.
     */
    public static ExportScreens current() {
        ExportRetentionHeldMonitor monitor = heldMonitor();
        return new ExportScreens(heldBeyondRetention(monitor), heldEntities(monitor));
    }

    @CheckForNull
    private static ExportRetentionHeldMonitor heldMonitor() {
        try {
            return ExtensionList.lookupSingleton(ExportRetentionHeldMonitor.class);
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not find the retention-held warning of record export", e);
            return null;
        }
    }

    /**
     * The months older than the retention period that a target keeps, with the names of the targets
     * holding each (the retention-held warning's own list, so the configuration page and Manage
     * Jenkins never disagree). Empty when it cannot be read.
     */
    private static Map<YearMonth, List<String>> heldBeyondRetention(@CheckForNull ExportRetentionHeldMonitor monitor) {
        if (monitor == null) {
            return Collections.emptyMap();
        }
        try {
            return monitor.getHeld();
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not read the months held for record export targets", e);
            return Collections.emptyMap();
        }
    }

    /**
     * Target name to the closed entities, incidents included, that the last retention run kept for
     * it (the retention-held warning's own list, design section 10, SG-D89-11). Empty when it cannot
     * be read.
     */
    private static Map<String, Integer> heldEntities(@CheckForNull ExportRetentionHeldMonitor monitor) {
        if (monitor == null) {
            return Collections.emptyMap();
        }
        try {
            return monitor.getHeldEntities();
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not read the entities held for record export targets", e);
            return Collections.emptyMap();
        }
    }

    // ------------------------------------------------------------------ the page

    /** The view of a target's block or table row; {@code target} is {@code null} for a block just added. */
    public TargetView target(@CheckForNull ExportTarget target) {
        ExportStatus status = null;
        if (target != null && target.getName() != null) {
            try {
                status = RecordExporter.get().status(target.getName());
            } catch (RuntimeException e) {
                LOGGER.log(Level.FINE, "Could not read the status of a record export target", e);
            }
        }
        return new TargetView(target, status, heldBy(target == null ? null : target.getName()));
    }

    /** The view of a status alone (the Manage Jenkins warnings). */
    public TargetView status(ExportStatus status) {
        return new TargetView(null, status, heldBy(status.getName()));
    }

    private List<YearMonth> heldBy(@CheckForNull String name) {
        List<YearMonth> out = new ArrayList<>();
        if (name == null) {
            return out;
        }
        for (Map.Entry<YearMonth, List<String>> e : heldBeyondRetention.entrySet()) {
            if (e.getValue().contains(name)) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /** The months retention keeps for a target, oldest first, each with the targets holding it. */
    public List<HeldMonth> getHeldMonths() {
        List<HeldMonth> out = new ArrayList<>();
        for (Map.Entry<YearMonth, List<String>> e : heldBeyondRetention.entrySet()) {
            out.add(new HeldMonth(e.getKey(), e.getValue()));
        }
        return out;
    }

    /**
     * The targets the last retention run kept closed entities for, in name order, each with the
     * number kept: the line under "Retention period" and the retention-held warning name a target
     * this way also while it holds no month (design section 10, SG-D89-11).
     */
    public List<HeldEntities> getHeldEntities() {
        List<HeldEntities> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : heldEntities.entrySet()) {
            if (e.getValue() != null && e.getValue() > 0) {
                out.add(new HeldEntities(e.getKey(), e.getValue()));
            }
        }
        return out;
    }

    /** Whether retention keeps anything for a target: a month or a closed entity. */
    public boolean isRetentionHeld() {
        return !heldBeyondRetention.isEmpty() || !getHeldEntities().isEmpty();
    }

    /** The months a resend or a new target may start from, newest first ({@code YYYY-MM}). */
    public List<String> getRetainedMonths() {
        List<String> out = new ArrayList<>();
        try {
            for (YearMonth m : RecordExporter.get().retainedMonths()) {
                out.add(0, month(m));
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not read the retained months", e);
        }
        return out;
    }

    /** The retained months as one space-separated attribute value, newest first (the Resend dialog's list). */
    public String getRetainedMonthsText() {
        return String.join(" ", getRetainedMonths());
    }

    /** The oldest retained month, or {@code null}. */
    @CheckForNull
    public String getOldestRetainedMonth() {
        List<String> months = getRetainedMonths();
        return months.isEmpty() ? null : months.get(months.size() - 1);
    }

    static String month(YearMonth m) {
        return String.format(Locale.ROOT, "%04d-%02d", m.getYear(), m.getMonthValue());
    }

    static String months(List<YearMonth> months) {
        List<String> names = new ArrayList<>();
        for (YearMonth m : months) {
            names.add(month(m));
        }
        return String.join(", ", names);
    }

    /** One month retention keeps for record export targets. */
    public static final class HeldMonth {
        private final YearMonth month;
        private final List<String> names;

        HeldMonth(YearMonth month, List<String> names) {
            this.month = month;
            this.names = List.copyOf(names);
        }

        public String getMonth() {
            return month(month);
        }

        /** The names of the targets holding the month. */
        public List<String> getNames() {
            return names;
        }
    }

    /** The closed entities the last retention run kept for one target. */
    public static final class HeldEntities {
        private final String name;
        private final int count;

        HeldEntities(String name, int count) {
            this.name = name;
            this.count = count;
        }

        /** The target's name. */
        public String getName() {
            return name;
        }

        public int getCount() {
            return count;
        }

        /** "1 closed request, grant or incident", "3 closed requests, grants or incidents". */
        public String getWhat() {
            return count == 1 ? "1 closed request, grant or incident"
                    : number(count) + " closed requests, grants or incidents";
        }

        /** "it" or "them", for the sentence's end. */
        public String getPronoun() {
            return count == 1 ? "it" : "them";
        }
    }

    // ------------------------------------------------------------------ one target

    /** What the screens show about one target. */
    public static final class TargetView {
        @CheckForNull
        private final ExportTarget target;
        @CheckForNull
        private final ExportStatus status;
        private final List<YearMonth> held;

        TargetView(@CheckForNull ExportTarget target, @CheckForNull ExportStatus status, List<YearMonth> held) {
            this.target = target;
            this.status = status;
            this.held = held;
        }

        @CheckForNull
        private ExportStatus.Kind kind() {
            ExportStatus s = status;
            return s == null ? null : s.getKind();
        }

        /** The status of a saved target, or {@code null} (a block not saved yet, or a target not applied: NEW). */
        @CheckForNull
        private ExportStatus saved() {
            ExportStatus s = status;
            return s == null || s.getKind() == ExportStatus.Kind.NEW ? null : s;
        }

        /**
         * Whether the target is saved: it has a status other than {@code NEW}. Retry now, Resend
         * and the start point's read-only sentence need a saved target; a block added on the page
         * (or renamed) is new until the configuration is saved.
         */
        public boolean isSaved() {
            return saved() != null;
        }

        /** The saved target's name (for the Retry now and Resend buttons), or {@code null}. */
        @CheckForNull
        public String getSavedName() {
            ExportStatus s = saved();
            return s == null ? null : s.getName();
        }

        /** The status's constant name, {@code NEW} for a block not saved yet (a stable hook for tests and scripts). */
        public String getKind() {
            ExportStatus.Kind kind = kind();
            return kind == null ? ExportStatus.Kind.NEW.name() : kind.name();
        }

        /** The badge label of the status. */
        public String getLabel() {
            ExportStatus.Kind kind = kind();
            if (kind == null) {
                return "New";
            }
            return switch (kind) {
                case DELIVERING -> "Delivering";
                case SENDING_PAST -> "Sending past records";
                case NOT_DELIVERED -> "Not delivered";
                case PAUSED -> "Paused";
                case NEW -> "New";
            };
        }

        /**
         * The tone of the status: {@code success}, {@code info}, {@code danger} or {@code neutral}
         * (the plugin's badge tones, StatusLabels).
         */
        public String getTone() {
            ExportStatus.Kind kind = kind();
            if (kind == null) {
                return "neutral";
            }
            return switch (kind) {
                case DELIVERING -> "success";
                case SENDING_PAST -> "info";
                case NOT_DELIVERED -> "danger";
                case PAUSED, NEW -> "neutral";
            };
        }

        /** Core's alert variant of the status line; none (core's plain bordered alert) for a paused or new target. */
        public String getAlertClass() {
            return switch (getTone()) {
                case "success" -> "jenkins-alert-success";
                case "info" -> "jenkins-alert-info";
                case "danger" -> "jenkins-alert-danger";
                default -> "";
            };
        }

        /** The bold start of the status line, or {@code null} (a new block). */
        @CheckForNull
        public String getHeadline() {
            ExportStatus s = saved();
            if (s == null) {
                return null;
            }
            return switch (s.getKind()) {
                case DELIVERING -> "Delivering.";
                case SENDING_PAST -> "Sending past records:";
                case NOT_DELIVERED -> s.getFailingSince() == null ? "Not delivered"
                        : "Not delivered since " + Dates.format(s.getFailingSince());
                case PAUSED -> "Paused.";
                case NEW -> null;
            };
        }

        /** The rest of the status line's first sentence group. */
        public String getDetail() {
            ExportStatus s = saved();
            if (s == null) {
                return NEW_TEXT;
            }
            StringBuilder text = new StringBuilder();
            switch (s.getKind()) {
                case DELIVERING -> {
                    if (s.getLastDeliveredAt() != null) {
                        text.append("Last delivered ").append(Dates.format(s.getLastDeliveredAt())).append('.');
                    } else {
                        text.append("Nothing delivered yet.");
                    }
                    text.append(s.isCaughtUp() ? " Nothing unsent." : " Sending the newest records.");
                }
                case SENDING_PAST -> {
                    YearMonth lost = s.getPositionLostFrom();
                    YearMonth reached = s.getBackfillMonth();
                    if (lost != null) {
                        text.append("the target lost its position, so it sends again from ").append(month(lost)).append('.');
                        if (reached != null && !reached.equals(lost)) {
                            text.append(" Now at ").append(month(reached)).append('.');
                        }
                    } else if (reached != null) {
                        text.append("now at ").append(month(reached)).append('.');
                    } else {
                        text.append("the current state of every entity.");
                    }
                    if (s.getSnapshotTotal() > 0) {
                        text.append(" Entity snapshot ").append(number(s.getSnapshotDone())).append(" of ")
                                .append(number(s.getSnapshotTotal())).append('.');
                    }
                }
                case NOT_DELIVERED -> text.append(failureDetail(s));
                case PAUSED -> text.append("Nothing is sent. The target keeps its position.");
                default -> {
                }
            }
            return text.toString();
        }

        /**
         * "(5 batches in a row). Last failure: HTTP 503. Failing for 3 hr 12 min." The length is how
         * long the batch now being retried has been failing, from its first failed attempt (design
         * sections 7 and 8, SG-D89-10; {@link ExportStatus#getFailingFor}). It is kept in
         * memory, so a restart of Jenkins counts again: it is not the age of a record.
         */
        private static String failureDetail(ExportStatus s) {
            StringBuilder text = new StringBuilder();
            int failures = s.getFailuresInARow();
            text.append('(').append(failures == 1 ? "1 batch failed" : failures + " batches in a row").append(").");
            String failure = s.getLastFailure();
            if (failure != null) {
                text.append(" Last failure: ").append(failure).append('.');
            }
            Duration failing = s.getFailingFor();
            if (failing != null && !Dates.span(failing.toMillis()).isEmpty()) {
                text.append(" Failing for ").append(Dates.span(failing.toMillis())).append('.');
            }
            return text.toString();
        }

        /**
         * The Manage Jenkins line of a target that is behind (after {@code "Target <name>: "}), for
         * example "not delivered since ... (5 batches in a row). Last failure: HTTP 503. Failing for
         * 3 hr 12 min." A stopped target ({@link ExportStatus#isStopped}, today a newer table version)
         * also says that it is stopped: it is listed at once, before three batches fail in a row.
         */
        public String getBehindText() {
            StringBuilder text = new StringBuilder("not delivered");
            ExportStatus s = status;
            if (s == null) {
                return text.append('.').toString();
            }
            if (s.getFailingSince() != null) {
                text.append(" since ").append(Dates.format(s.getFailingSince()));
            }
            text.append(' ').append(failureDetail(s));
            if (s.isStopped()) {
                text.append(' ').append(STOPPED_TEXT);
            }
            return text.toString();
        }

        /**
         * The status line's sentence for a stopped target ({@link ExportStatus#isStopped}; design
         * section 7, SG-D89-06), or {@code null}. A newer table version (the last failure before it
         * names both versions) also says how to resolve it.
         */
        @CheckForNull
        public String getStoppedText() {
            ExportStatus s = saved();
            if (s == null || !s.isStopped()) {
                return null;
            }
            return s.getStopReason() == ExportStatus.StopReason.NEWER_TABLES
                    ? STOPPED_TEXT + " Update Batch Control to a version that knows these tables." : STOPPED_TEXT;
        }

        /**
         * The status line's sentence about the lines above 1 MiB the target moved past since
         * Jenkins started (design section 6 "Size", SG-D89-09; SPEC 4: every reader skips such a
         * line, and the log names the stream, the month and the offset of each), or {@code null}.
         */
        @CheckForNull
        public String getSkippedText() {
            ExportStatus s = saved();
            long n = s == null ? 0 : s.getSkippedLines();
            if (n <= 0) {
                return null;
            }
            String what = n == 1 ? "1 over-long record (larger than 1 MiB) was"
                    : number(n) + " over-long records (larger than 1 MiB) were";
            return "Since Jenkins started, " + what + " skipped and not sent. The controller log names the file and"
                    + " position of each.";
        }

        /** The snapshot pass's progress, for a progress bar: events sent ... */
        public int getSnapshotDone() {
            ExportStatus s = status;
            return s == null ? 0 : s.getSnapshotDone();
        }

        /** ... of this many (0 when no pass runs). */
        public int getSnapshotTotal() {
            ExportStatus s = status;
            return s == null || s.getKind() != ExportStatus.Kind.SENDING_PAST ? 0 : s.getSnapshotTotal();
        }

        /** The months older than the retention period that the target keeps, or {@code null}. */
        @CheckForNull
        public String getHeldText() {
            return held.isEmpty() ? null : months(held);
        }

        /** The month a target that lost its position sends from again, or {@code null}. */
        @CheckForNull
        public String getPositionLostFrom() {
            ExportStatus s = status;
            YearMonth lost = s == null ? null : s.getPositionLostFrom();
            return lost == null ? null : month(lost);
        }

        /**
         * The status line's sentence about a lost position (design section 9) when the line does
         * not already say it (a target sending past records says it in its detail), or {@code null}.
         */
        @CheckForNull
        public String getPositionLostText() {
            ExportStatus s = saved();
            if (s == null || s.getKind() == ExportStatus.Kind.SENDING_PAST) {
                return null;
            }
            YearMonth lost = s.getPositionLostFrom();
            if (lost == null) {
                return null;
            }
            return "It lost its position, so it sends again from " + month(lost) + ", the oldest retained month.";
        }

        /** Retry now is offered while the target is not delivering. */
        public boolean isRetryShown() {
            return kind() == ExportStatus.Kind.NOT_DELIVERED;
        }

        /**
         * The remove confirmation (design section 8) for a saved target that holds retention or may
         * have unsent events; {@code null} when removing it loses nothing (it is caught up and holds
         * no month), or for a block not saved yet.
         */
        @CheckForNull
        public String getRemoveMessage() {
            ExportStatus s = saved();
            if (s == null) {
                return null;
            }
            boolean unsent = !s.isCaughtUp();
            if (!unsent && held.isEmpty()) {
                return null;
            }
            StringBuilder text = new StringBuilder();
            if (unsent) {
                text.append("Records it has not received yet will not be sent. ");
            }
            text.append("When you save, its position is deleted");
            if (!held.isEmpty()) {
                text.append(", and the retention hold on ").append(months(held)).append(" is released at the next retention run");
            }
            text.append('.');
            if (isDatabase()) {
                text.append(" Its tables and rows in the database stay.");
            }
            text.append(" Adding it again later starts a new target with its own start point.");
            return text.toString();
        }

        /** The title of the remove confirmation. */
        @CheckForNull
        public String getRemoveTitle() {
            ExportStatus s = saved();
            return s == null ? null : "Remove target " + s.getName() + "?";
        }

        /** Whether the target writes to a database (PostgreSQL, or MySQL / MariaDB), whose tables a removal leaves. */
        private boolean isDatabase() {
            return target instanceof DatabaseExportTarget || target instanceof MysqlExportTarget;
        }

        // ---------------------------------------------------------- the read-only table

        /**
         * The kind in the read-only table: "Database (PostgreSQL)", "Database (MySQL / MariaDB)" or
         * "Webhook", so the two database kinds read as a pair. The kind only: the table never shows
         * a host, a database, a credential or a failure text.
         */
        public String getKindLabel() {
            if (target instanceof DatabaseExportTarget) {
                return "Database (PostgreSQL)";
            }
            if (target instanceof MysqlExportTarget) {
                return "Database (MySQL / MariaDB)";
            }
            if (target instanceof WebhookExportTarget) {
                return "Webhook";
            }
            return target == null ? "" : target.getDescriptor().getDisplayName();
        }

        /** "All", or the selected categories ("Runs, changes"). */
        public String getRecordsText() {
            if (target == null) {
                return "";
            }
            List<ExportCategory> categories = target.getCategories();
            if (categories.containsAll(EnumSet.allOf(ExportCategory.class))) {
                return "All";
            }
            if (categories.isEmpty()) {
                return "None";
            }
            List<String> names = new ArrayList<>();
            for (ExportCategory c : categories) {
                names.add(categoryShort(c));
            }
            String joined = String.join(", ", names);
            return Character.toUpperCase(joined.charAt(0)) + joined.substring(1);
        }

        /** "Included" or "Not included". */
        public String getDiffsText() {
            return target != null && target.isIncludeDiffs() ? "Included" : "Not included";
        }

        /** "Everything retained", "From 2026-01" or "From now". */
        public String getStartPointText() {
            if (target == null) {
                return "";
            }
            StartPoint point = target.getStartPoint();
            return switch (point) {
                case ALL_RETAINED -> "Everything retained";
                case FROM_MONTH -> "From " + (target.getStartMonth() == null ? "a month" : target.getStartMonth());
                case NOW -> "From now";
            };
        }

        /** The saved block's read-only sentence about its start point. */
        public String getStartPointSentence() {
            return getStartPointText() + ", chosen when the target was added. The start point cannot be changed;"
                    + " use Resend to send an earlier month again.";
        }

        /** When the last batch was acknowledged, or "Never". */
        public String getLastDeliveredText() {
            ExportStatus s = saved();
            if (s == null) {
                return "";
            }
            return s.getLastDeliveredAt() == null ? "Never" : Dates.format(s.getLastDeliveredAt());
        }
    }

    /** The label of a category on the block's checkboxes. */
    public String categoryTitle(ExportCategory category) {
        return title(category);
    }

    static String title(ExportCategory category) {
        return switch (category) {
            case RUN -> "Run records";
            case CHANGE -> "Change records";
            case REQUEST -> "Request state changes";
            case ENTITY -> "Grants, activation states and incidents";
        };
    }

    static String categoryShort(ExportCategory category) {
        return switch (category) {
            case RUN -> "runs";
            case CHANGE -> "changes";
            case REQUEST -> "requests";
            case ENTITY -> "other entities";
        };
    }

    private static String number(long n) {
        return String.format(Locale.ENGLISH, "%,d", n);
    }
}
