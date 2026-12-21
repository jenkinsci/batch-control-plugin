package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.init.Terminator;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.ExportJson;
import io.jenkins.plugins.batchcontrol.store.ExportingStore;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: delivers the records of Batch Control to the record export targets
 * (docs/DESIGN-RECORD-EXPORT.md sections 7, 9 and 10). One thread per target reads the three
 * streams ({@code runs}, {@code changes} and the outbox, {@code entities}) from its cursors,
 * merges them by time, and sends batches; a batch counts as delivered only when the target
 * acknowledges it, and the cursors then move past it. Anything else sends the same batch again
 * after a backoff, without limit. A new target starts at its start point, applied once by the save
 * that adds it; a target whose cursor is lost or no longer matches its files sends again from the
 * oldest retained month. While a target has not acknowledged a month, retention keeps it.
 *
 * <p>The writer reads files without the store's locks, as the History screens do, so a target that
 * is down costs the store and the queue gate nothing. Nothing here logs a password, URL or secret.
 */
@Restricted(NoExternalUse.class)
public final class RecordExporter {

    private static final Logger LOGGER = Logger.getLogger(RecordExporter.class.getName());

    private static final String PREFIX = RecordExporter.class.getName() + ".";

    /** A webhook body stays below this size; a larger event has its diff cut (design section 6). */
    static final int MAX_BYTES = 1024 * 1024;

    /** The longest stream or outbox line the writer reads (SPEC 4); a longer one is skipped. */
    static final int MAX_LINE_BYTES = ExportingStore.MAX_LINE_BYTES;

    /** The most bytes of one event: a webhook body holding it, with its envelope, stays within {@link #MAX_BYTES}. */
    static final int MAX_EVENT_BYTES = MAX_BYTES - 4096;

    private static final RecordExporter INSTANCE = new RecordExporter();

    private final Object monitor = new Object();
    private Session session;

    private RecordExporter() {
    }

    public static RecordExporter get() {
        return INSTANCE;
    }

    // ------------------------------------------------------------------ timing knobs (read when used)

    static List<Long> retryDelaysMillis() {
        String text = System.getProperty(PREFIX + "retryDelaysMillis", "2000,10000,60000,300000");
        List<Long> out = new ArrayList<>();
        for (String part : text.split(",")) {
            try {
                long v = Long.parseLong(part.trim());
                if (v >= 0) {
                    out.add(v);
                }
            } catch (NumberFormatException e) {
                // ignored
            }
        }
        return out.isEmpty() ? List.of(2000L, 10000L, 60000L, 300000L) : out;
    }

    static long behindWarningMinutes() {
        return longProperty("behindWarningMinutes", 60, 0);
    }

    static long pollMillis() {
        return longProperty("pollMillis", 1000, 10);
    }

    static int batchSize() {
        return (int) Math.min(10_000, longProperty("batchSize", 100, 1));
    }

    private static long longProperty(String name, long fallback, long min) {
        try {
            long v = Long.parseLong(System.getProperty(PREFIX + name, Long.toString(fallback)).trim());
            return v < min ? fallback : v;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // ------------------------------------------------------------------ session

    private static final class Session {
        final WeakReference<Jenkins> owner;
        final Map<String, Worker> workers = new LinkedHashMap<>();
        List<ExportTarget> applied = new ArrayList<>();
        boolean started;

        Session(@CheckForNull Jenkins owner) {
            this.owner = new WeakReference<>(owner);
        }
    }

    private Session session() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        synchronized (monitor) {
            if (session == null || session.owner.get() != jenkins) {
                if (session != null) {
                    for (Worker w : session.workers.values()) {
                        w.stop();
                    }
                }
                session = new Session(jenkins);
            }
            return session;
        }
    }

    private static ExportingStore store() {
        return ExportingStore.get();
    }

    // ------------------------------------------------------------------ configuration hooks

    /** The configuration was loaded: these targets exist already (none of them is new). */
    public void configurationLoaded(List<ExportTarget> targets) {
        store().configurationLoaded(!targets.isEmpty());
        store().setWriteListener(this::wakeAll);
        synchronized (monitor) {
            Session s = session();
            s.applied = new ArrayList<>(targets);
            if (s.started) {
                syncWorkers(s);
            }
        }
        store().setHold(targets.isEmpty() ? null : hold);
    }

    /**
     * The first save of new targets (design section 9, "Applied once"): each gets its first cursor,
     * at its start point. Called before the configuration that adds them is written, so a target
     * never exists without its cursor.
     *
     * <p>security-42 S-42-03: names are unique without letter case, so an added name that differs
     * from a saved one only in case renames it, and on a file system that ignores case (Windows,
     * macOS by default) both name one cursor file. The writer of the old name is stopped first, so
     * it can no longer write that file, and its cursor is deleted before the new one is written.
     * {@link #apply} then leaves the file alone.
     */
    public void writeFirstCursors(List<ExportTarget> added) {
        Path exportDir = store().exportDir();
        for (ExportTarget t : added) {
            for (Worker w : takeWorkersRenamedTo(t.getName())) {
                w.stopAndRelease();
                try {
                    ExportCursor.delete(exportDir, w.name);
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "Could not delete the cursor of the renamed record export target {0}: {1}",
                            new Object[] {w.name, e.getClass().getName()});
                }
            }
            try {
                initialCursor(t).write(exportDir);
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "Could not write the first cursor of the record export target {0}: {1}",
                        new Object[] {t.getName(), e.getClass().getName()});
            }
        }
    }

    /** Removes and returns the running writers whose name differs from {@code name} in letter case only. */
    private List<Worker> takeWorkersRenamedTo(String name) {
        List<Worker> taken = new ArrayList<>();
        synchronized (monitor) {
            Session s = session();
            for (String existing : new ArrayList<>(s.workers.keySet())) {
                if (!existing.equals(name) && existing.equalsIgnoreCase(name)) {
                    Worker w = s.workers.remove(existing);
                    w.stop();
                    taken.add(w);
                }
            }
        }
        return taken;
    }

    /**
     * A save applied the target list: a removed target loses its cursor, which releases its
     * retention hold; the others keep their cursors; the writers follow the list. The writer of a
     * removed target is stopped before its cursor is deleted, so it cannot write it again. A
     * removed name that a listed target spells in other letter case keeps the file: it is the
     * listed target's cursor now ({@link #writeFirstCursors}, security-42 S-42-03).
     */
    public void apply(List<ExportTarget> targets, Set<String> removedNames) {
        Path exportDir = store().exportDir();
        store().setWriteListener(this::wakeAll);
        List<Worker> stopped = new ArrayList<>();
        synchronized (monitor) {
            Session s = session();
            for (String removed : removedNames) {
                Worker w = s.workers.remove(removed);
                if (w != null) {
                    w.stop();
                    stopped.add(w);
                }
            }
        }
        for (Worker w : stopped) {
            w.stopAndRelease();
        }
        for (String removed : removedNames) {
            if (namesCaseInsensitively(targets, removed)) {
                continue;
            }
            try {
                ExportCursor.delete(exportDir, removed);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Could not delete the cursor of the removed record export target {0}: {1}",
                        new Object[] {removed, e.getClass().getName()});
            }
        }
        synchronized (monitor) {
            Session s = session();
            s.applied = new ArrayList<>(targets);
            if (s.started) {
                syncWorkers(s);
            }
        }
        store().targetsApplied(!targets.isEmpty());
        store().setHold(targets.isEmpty() ? null : hold);
    }

    /** Whether a target of {@code targets} has {@code name}, ignoring letter case. */
    private static boolean namesCaseInsensitively(List<ExportTarget> targets, String name) {
        for (ExportTarget t : targets) {
            if (t.getName().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The configuration that {@link #writeFirstCursors} prepared could not be written: the writers
     * follow the applied list again. A writer that a case-only rename stopped starts again, and
     * finds its position lost (its cursor was replaced), so it sends again from the oldest retained
     * month rather than skip anything.
     */
    public void saveFailed() {
        synchronized (monitor) {
            Session s = session();
            if (s.started) {
                syncWorkers(s);
            }
        }
    }

    /** Starts, updates and stops workers to match the applied list. Called with {@link #monitor} held. */
    private void syncWorkers(Session s) {
        Set<String> names = new HashSet<>();
        for (ExportTarget t : s.applied) {
            names.add(t.getName());
            Worker w = s.workers.get(t.getName());
            if (w == null) {
                w = new Worker(t);
                s.workers.put(t.getName(), w);
                w.start();
            } else {
                w.update(t);
            }
        }
        for (String name : new ArrayList<>(s.workers.keySet())) {
            if (!names.contains(name)) {
                s.workers.remove(name).stop();
            }
        }
    }

    // ------------------------------------------------------------------ startup and shutdown

    /** Sending resumes at startup (design section 7), after JCasC applied the configuration. */
    @Initializer(after = InitMilestone.JOB_CONFIG_ADAPTED)
    public static void startup() {
        BatchControlGlobalConfiguration.get();
        get().start();
    }

    void start() {
        store().reconcileAtStartup();
        synchronized (monitor) {
            Session s = session();
            s.started = true;
            syncWorkers(s);
        }
    }

    /** The threads stop; the cursors reflect the last acknowledgement. */
    @Terminator
    public static void shutdown() {
        get().stopAll();
    }

    void stopAll() {
        List<Worker> stopping;
        synchronized (monitor) {
            if (session == null) {
                return;
            }
            stopping = new ArrayList<>(session.workers.values());
            session.workers.clear();
            session.started = false;
        }
        for (Worker w : stopping) {
            w.stop();
        }
        for (Worker w : stopping) {
            w.join();
        }
    }

    // ------------------------------------------------------------------ the API of the screens

    /** The status of a configured target; {@code null} for a name that is not configured. */
    @CheckForNull
    public ExportStatus status(String targetName) {
        Worker w;
        synchronized (monitor) {
            w = session().workers.get(targetName);
        }
        if (w != null) {
            return w.status();
        }
        for (ExportTarget t : configured()) {
            if (t.getName().equals(targetName)) {
                return new ExportStatus(targetName, ExportStatus.Kind.NEW, null, null, 0, null, null, List.of(), null, 0, 0,
                        null, false, 0, null);
            }
        }
        return null;
    }

    private static List<ExportTarget> configured() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null) {
            return List.of();
        }
        try {
            return BatchControlGlobalConfiguration.get().getExportTargets();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** The months a resend may start from, oldest first: every retained month and the current one. */
    public List<YearMonth> retainedMonths() {
        TreeSet<YearMonth> months = new TreeSet<>(store().listStoredMonths());
        months.add(currentMonth());
        return new ArrayList<>(months);
    }

    /**
     * Month to the names of the targets that keep it from retention, oldest first (design section
     * 10). Only the months retention would delete now are named: those older than the retention
     * period. The Manage Jenkins warning and the configuration page read this.
     */
    public Map<YearMonth, List<String>> heldMonths() {
        return held(null);
    }

    /**
     * {@link #heldMonths()} for a retention run, which also notes, per target, the incidents the
     * held months keep for it ({@link #heldEntities()}).
     */
    public Map<YearMonth, List<String>> retentionHolds() {
        Map<String, Integer> incidents = new TreeMap<>();
        Map<YearMonth, List<String>> held = held(incidents);
        heldIncidents = Collections.unmodifiableMap(incidents);
        if (workers().isEmpty()) {
            heldClosedEntities = Map.of(); // no hold asked the store this time
        }
        return held;
    }

    private Map<YearMonth, List<String>> held(@CheckForNull Map<String, Integer> incidentsOut) {
        Map<YearMonth, List<String>> held = new TreeMap<>();
        List<Worker> workers = workers();
        if (workers.isEmpty() || Jenkins.getInstanceOrNull() == null) {
            return held;
        }
        TreeSet<YearMonth> candidates = retentionCandidates();
        if (candidates.isEmpty()) {
            return held;
        }
        Map<YearMonth, List<ExportingStore.LastLine>> incidents = incidentLines(candidates);
        for (Worker w : workers) {
            for (YearMonth m : w.heldMonths(candidates, incidents, incidentsOut)) {
                held.computeIfAbsent(m, k -> new ArrayList<>()).add(w.name);
            }
        }
        return held;
    }

    private List<Worker> workers() {
        synchronized (monitor) {
            return new ArrayList<>(session().workers.values());
        }
    }

    /** The stored months retention would delete now: those older than the retention period. */
    private static TreeSet<YearMonth> retentionCandidates() {
        YearMonth oldestKept = currentMonth().minusMonths(retentionMonths());
        TreeSet<YearMonth> candidates = new TreeSet<>();
        for (YearMonth m : store().listStoredMonths()) {
            if (m.isBefore(oldestKept)) {
                candidates.add(m);
            }
        }
        return candidates;
    }

    /** The incidents of each month, as where each one's last outbox line starts (design section 10 "Incidents"). */
    private static Map<YearMonth, List<ExportingStore.LastLine>> incidentLines(Set<YearMonth> months) {
        Map<YearMonth, List<ExportingStore.LastLine>> out = new TreeMap<>();
        for (YearMonth m : months) {
            List<ExportingStore.LastLine> lines = store().incidentLinesOf(m);
            if (!lines.isEmpty()) {
                out.put(m, lines);
            }
        }
        return out;
    }

    /**
     * Target name to the number of closed entities, incidents included, that the last retention run
     * kept for it (design section 10, SG-D89-11), so Manage Jenkins names the target also when no
     * month is held. A target that has caught up since is left out.
     */
    public Map<String, Integer> heldEntities() {
        Map<String, Integer> closed = heldClosedEntities;
        Map<String, Integer> incidents = heldIncidents;
        Map<String, Integer> out = new TreeMap<>();
        for (Worker w : workers()) {
            int n = closed.getOrDefault(w.name, 0) + incidents.getOrDefault(w.name, 0);
            if (n > 0 && w.holdsAnything()) {
                out.put(w.name, n);
            }
        }
        return out;
    }

    /**
     * Deletes the outbox months older than {@code oldestKept} that every target has passed
     * (design section 10, "The outbox's own months"). Returns the months deleted.
     */
    public List<YearMonth> pruneOutbox(YearMonth oldestKept) {
        List<Worker> workers;
        synchronized (monitor) {
            workers = new ArrayList<>(session().workers.values());
        }
        List<YearMonth> deleted = new ArrayList<>();
        for (Map.Entry<YearMonth, Path> f : monthFiles(ExportingStore.OUTBOX_STREAM).entrySet()) {
            if (!f.getKey().isBefore(oldestKept)) {
                continue;
            }
            boolean passed = true;
            for (Worker w : workers) {
                passed &= w.passedOutbox(f.getKey(), f.getValue());
            }
            if (passed) {
                try {
                    Files.deleteIfExists(f.getValue());
                    deleted.add(f.getKey());
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "Could not delete the record export outbox month {0}: {1}",
                            new Object[] {f.getKey(), e.getClass().getName()});
                }
            }
        }
        return deleted;
    }

    /** Retry now (design section 8): the pending batch is sent at once. {@code false} for an unknown target. */
    public boolean retry(String targetName) {
        Worker w;
        synchronized (monitor) {
            w = session().workers.get(targetName);
        }
        if (w == null) {
            return false;
        }
        w.retryNow();
        return true;
    }

    /** Whether {@code targetName} is a saved (applied) target. */
    public boolean isSaved(String targetName) {
        synchronized (monitor) {
            Session s = session();
            if (s.workers.containsKey(targetName)) {
                return true;
            }
            for (ExportTarget t : s.applied) {
                if (t.getName().equals(targetName)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Resend from {@code month} (design section 9): every cursor of the target goes back to
     * {@code month}, or to the oldest retained month if that is later, and a snapshot pass runs.
     *
     * @throws IllegalArgumentException for a month that is not retained (the caller answers 400)
     * @throws IllegalStateException    for a target that has no writer: not saved, or not started yet
     *                                  (the caller answers 404; security-42 S-42-09)
     */
    public void resend(String targetName, YearMonth month) {
        if (!retainedMonths().contains(month)) {
            throw new IllegalArgumentException("Not a retained month: " + month);
        }
        Worker w;
        synchronized (monitor) {
            w = session().workers.get(targetName);
        }
        if (w == null) {
            throw new IllegalStateException("The record export target has no writer yet");
        }
        w.resend(month);
    }

    /**
     * The targets that are behind (design section 7 "Warning"): three failures in a row; the batch
     * now being retried failing for longer than the limit, counted from its first failed attempt
     * and kept in memory, so a restart counts again ({@link ExportStatus#getFailingFor()},
     * SG-D89-10); or a target a newer table version stopped (it makes no further attempt, so it
     * would never reach three in a row; {@link ExportStatus#isStopped()}, SG-D89-06).
     */
    public List<ExportStatus> behind() {
        List<Worker> workers;
        synchronized (monitor) {
            workers = new ArrayList<>(session().workers.values());
        }
        List<ExportStatus> out = new ArrayList<>();
        Duration limit = Duration.ofMinutes(behindWarningMinutes());
        for (Worker w : workers) {
            ExportStatus st = w.status();
            if (st.getKind() == ExportStatus.Kind.PAUSED || st.getKind() == ExportStatus.Kind.NEW) {
                continue;
            }
            Duration failing = st.getFailingFor();
            if (st.getFailuresInARow() >= 3 || (failing != null && failing.compareTo(limit) > 0) || st.isStopped()) {
                out.add(st);
            }
        }
        return out;
    }

    /** The status of every saved target, in configuration order. */
    public List<ExportStatus> statuses() {
        List<Worker> workers;
        synchronized (monitor) {
            workers = new ArrayList<>(session().workers.values());
        }
        List<ExportStatus> out = new ArrayList<>();
        for (Worker w : workers) {
            out.add(w.status());
        }
        return out;
    }

    /** Wakes every writer (a store write happened). */
    public void wakeAll() {
        List<Worker> workers;
        synchronized (monitor) {
            if (session == null) {
                return;
            }
            workers = new ArrayList<>(session.workers.values());
        }
        for (Worker w : workers) {
            w.wake();
        }
    }

    // ------------------------------------------------------------------ retention's questions to the targets

    /** Target name to the closed entities the last retention run kept for it (see {@link #heldEntities()}). */
    private volatile Map<String, Integer> heldClosedEntities = Map.of();

    /** Target name to the incidents the months held by the last retention run keep for it. */
    private volatile Map<String, Integer> heldIncidents = Map.of();

    private final ExportingStore.Hold hold = new ExportingStore.Hold() {
        @Override
        public Set<String> holders(@CheckForNull YearMonth lineMonth, long lineOffset) {
            Set<String> out = new TreeSet<>();
            for (Worker w : workers()) {
                // design 10: while a snapshot pass has not finished no closed entity goes, since
                // one the pass has not reached yet is owed only as a snapshot
                if (w.snapshotOwesClosedEntities() || (lineMonth != null && w.hasNotRead(lineMonth, lineOffset))) {
                    out.add(w.name);
                }
            }
            return out;
        }

        @Override
        public void closedEntitiesHeld(Map<String, Integer> held) {
            heldClosedEntities = Collections.unmodifiableMap(new TreeMap<>(held));
        }
    };

    // ------------------------------------------------------------------ files

    /** The retention period of the configuration, in months. */
    static int retentionMonths() {
        return BatchControlGlobalConfiguration.get().getRetentionMonths();
    }

    static YearMonth currentMonth() {
        return YearMonth.from(BatchClock.now().atZone(BatchClock.clock().getZone()));
    }

    /** The month files of a stream, by month. */
    static TreeMap<YearMonth, Path> monthFiles(String stream) {
        TreeMap<YearMonth, Path> files = new TreeMap<>();
        Path dir = store().streamDir(stream);
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.jsonl")) {
            for (Path p : s) {
                Path fileName = p.getFileName();
                YearMonth m = fileName == null ? null : ExportingStore.monthOfFile(fileName.toString());
                if (m != null && Files.isRegularFile(p)) {
                    files.put(m, p);
                }
            }
        } catch (NoSuchFileException e) {
            return files;
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Could not list the {0} files: {1}", new Object[] {stream, e.getClass().getName()});
        }
        return files;
    }

    static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    /** The oldest retained month of the stored records (runs, changes, incidents), or the current month. */
    static YearMonth oldestRetained() {
        YearMonth oldest = currentMonth();
        for (YearMonth m : store().listStoredMonths()) {
            if (m.isBefore(oldest)) {
                oldest = m;
            }
        }
        return oldest;
    }

    /** The oldest month of the outbox, or {@link #oldestRetained()} if that is earlier. */
    static YearMonth oldestOutbox() {
        YearMonth oldest = oldestRetained();
        TreeMap<YearMonth, Path> files = monthFiles(ExportingStore.OUTBOX_STREAM);
        if (!files.isEmpty() && files.firstKey().isBefore(oldest)) {
            oldest = files.firstKey();
        }
        return oldest;
    }

    /** The full SHA-256 of the line that ends at {@code end} (the byte before is its line break), or {@code null}. */
    @CheckForNull
    static String hashOfLineEndingAt(Path file, long end) {
        if (end <= 0) {
            return null;
        }
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            if (ch.size() < end) {
                return null;
            }
            long lineEnd = end - 1; // the '\n'
            ByteBuffer one = ByteBuffer.allocate(1);
            if (ch.read(one, lineEnd) != 1 || one.get(0) != '\n') {
                return "";
            }
            long start = lineEnd;
            int window = 4096;
            while (start > 0) {
                long from = Math.max(0, start - window);
                ByteBuffer buf = ByteBuffer.allocate((int) (start - from));
                ch.read(buf, from);
                buf.flip();
                int found = -1;
                for (int i = buf.limit() - 1; i >= 0; i--) {
                    if (buf.get(i) == '\n') {
                        found = i;
                        break;
                    }
                }
                if (found >= 0) {
                    start = from + found + 1;
                    break;
                }
                start = from;
                window = Math.min(window * 2, 16 * 1024 * 1024);
            }
            long len = lineEnd - start;
            if (len > MAX_LINE_BYTES) {
                return hashOfLongLine(ch, start, lineEnd);
            }
            ByteBuffer line = ByteBuffer.allocate((int) len);
            ch.read(line, start);
            byte[] bytes = line.array();
            int n = bytes.length;
            if (n > 0 && bytes[n - 1] == '\r') {
                n--;
            }
            return ExportJson.sha256Hex(new String(bytes, 0, n, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * The SHA-256 of a line longer than {@link #MAX_LINE_BYTES} (its bytes from {@code start} to
     * {@code lineEnd}, without a final carriage return), read in pieces: such a line is skipped
     * (SPEC 4) and never held whole, and {@link #readLines} hashes it the same way.
     */
    private static String hashOfLongLine(FileChannel ch, long start, long lineEnd) throws IOException {
        MessageDigest digest = sha256();
        long end = lineEnd;
        ByteBuffer one = ByteBuffer.allocate(1);
        if (end > start && ch.read(one, end - 1) == 1 && one.get(0) == '\r') {
            end--;
        }
        ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
        long pos = start;
        while (pos < end) {
            buf.clear();
            buf.limit((int) Math.min(buf.capacity(), end - pos));
            int n = ch.read(buf, pos);
            if (n <= 0) {
                break;
            }
            buf.flip();
            digest.update(buf);
            pos += n;
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * One complete line of a stream file and its hash. A line longer than {@link #MAX_LINE_BYTES}
     * has no {@code text}: it is skipped (SPEC 4), and only its place and hash are kept.
     */
    record Line(String stream, YearMonth month, long offset, long end, @CheckForNull String text, String hash) {

        boolean skipped() {
            return text == null;
        }
    }

    /**
     * Up to {@code max} complete lines of {@code file} from {@code offset}. A line longer than
     * {@link #MAX_LINE_BYTES} (its bytes before the line break) is returned as skipped, without
     * being held (design section 6 "Size", SG-D89-09).
     */
    static List<Line> readLines(String stream, YearMonth month, Path file, long offset, int max) {
        List<Line> out = new ArrayList<>();
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            long pos = offset;
            java.io.ByteArrayOutputStream current = new java.io.ByteArrayOutputStream();
            MessageDigest longLine = null; // set once the line in hand is longer than the limit
            boolean carriageReturn = false; // a '\r' held back from longLine: it may end the line
            long length = 0;
            long lineStart = offset;
            ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
            while (pos < size && out.size() < max) {
                buf.clear();
                int n = ch.read(buf, pos);
                if (n <= 0) {
                    break;
                }
                buf.flip();
                for (int i = 0; i < n && out.size() < max; i++) {
                    byte b = buf.get(i);
                    if (b == '\n') {
                        long end = pos + i + 1;
                        if (longLine != null) {
                            out.add(new Line(stream, month, lineStart, end, null, HexFormat.of().formatHex(longLine.digest())));
                        } else {
                            byte[] bytes = current.toByteArray();
                            int len = bytes.length;
                            if (len > 0 && bytes[len - 1] == '\r') {
                                len--;
                            }
                            String text = new String(bytes, 0, len, StandardCharsets.UTF_8);
                            out.add(new Line(stream, month, lineStart, end, text, ExportJson.sha256Hex(text)));
                        }
                        current.reset();
                        longLine = null;
                        carriageReturn = false;
                        length = 0;
                        lineStart = end;
                    } else if (longLine != null) {
                        if (carriageReturn) {
                            longLine.update((byte) '\r');
                        }
                        carriageReturn = b == '\r';
                        if (!carriageReturn) {
                            longLine.update(b);
                        }
                        length++;
                    } else {
                        current.write(b);
                        length++;
                        if (length > MAX_LINE_BYTES) {
                            longLine = sha256();
                            byte[] held = current.toByteArray();
                            int len = held.length;
                            carriageReturn = held[len - 1] == '\r';
                            longLine.update(held, 0, carriageReturn ? len - 1 : len);
                            current = new java.io.ByteArrayOutputStream();
                        }
                    }
                }
                pos += n;
            }
        } catch (NoSuchFileException e) {
            return out;
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Could not read a {0} file: {1}", new Object[] {stream, e.getClass().getName()});
        }
        return out;
    }

    // ------------------------------------------------------------------ cursors: start points, lost positions

    /** The first cursor of a new target (design section 9, the start point table). */
    static ExportCursor initialCursor(ExportTarget t) {
        Instant now = BatchClock.now();
        ExportCursor c = new ExportCursor(t.getName(), now);
        YearMonth oldest = oldestRetained();
        for (String stream : new String[] {"runs", "changes"}) {
            ExportCursor.StreamCursor sc;
            switch (t.getStartPoint()) {
                case FROM_MONTH:
                    YearMonth m = t.startYearMonth();
                    sc = new ExportCursor.StreamCursor(m != null && m.isAfter(oldest) ? m : oldest);
                    break;
                case NOW:
                    sc = atEnd(stream, oldest);
                    break;
                default:
                    sc = new ExportCursor.StreamCursor(oldest);
            }
            c.streams.put(stream, sc);
        }
        c.streams.put(ExportingStore.OUTBOX_STREAM, atEnd(ExportingStore.OUTBOX_STREAM, oldestOutbox()));
        c.snapshotPending = true;
        switch (t.getStartPoint()) {
            case FROM_MONTH:
                c.snapshotSince = t.startYearMonth();
                break;
            case NOW:
                c.snapshotOpenOnly = true;
                break;
            default:
                c.snapshotSince = null;
        }
        return c;
    }

    /** A stream cursor at the current end of every file from {@code base} on. */
    private static ExportCursor.StreamCursor atEnd(String stream, YearMonth base) {
        ExportCursor.StreamCursor sc = new ExportCursor.StreamCursor(base);
        for (Map.Entry<YearMonth, Path> f : monthFiles(stream).entrySet()) {
            if (f.getKey().isBefore(base)) {
                continue;
            }
            long end = completeEnd(f.getValue());
            if (end > 0) {
                String hash = hashOfLineEndingAt(f.getValue(), end);
                sc.files.put(f.getKey(), new ExportCursor.Pos(end, hash == null ? "" : hash));
            }
        }
        return sc;
    }

    /** The offset after the last complete line of a file. */
    private static long completeEnd(Path file) {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            long pos = size;
            ByteBuffer one = ByteBuffer.allocate(1);
            while (pos > 0) {
                one.clear();
                ch.read(one, pos - 1);
                if (one.get(0) == '\n') {
                    return pos;
                }
                pos--;
            }
            return 0;
        } catch (IOException e) {
            return 0;
        }
    }

    /** The cursor of a target that lost its position: every stream from the oldest retained month, and a snapshot pass. */
    static ExportCursor lostCursor(String name, @CheckForNull Instant createdAt) {
        YearMonth oldest = oldestRetained();
        ExportCursor c = new ExportCursor(name, createdAt == null ? BatchClock.now() : createdAt);
        c.streams.put("runs", new ExportCursor.StreamCursor(oldest));
        c.streams.put("changes", new ExportCursor.StreamCursor(oldest));
        c.streams.put(ExportingStore.OUTBOX_STREAM, new ExportCursor.StreamCursor(oldestOutbox()));
        c.snapshotPending = true;
        c.snapshotSince = oldest;
        c.positionLostFrom = oldest;
        return c;
    }

    /** Whether every stored position still names the line it was written after (design section 9). */
    static boolean matchesFiles(ExportCursor c) {
        for (Map.Entry<String, ExportCursor.StreamCursor> s : c.streams.entrySet()) {
            Map<YearMonth, Path> files = monthFiles(s.getKey());
            for (Map.Entry<YearMonth, ExportCursor.Pos> p : s.getValue().files.entrySet()) {
                Path f = files.get(p.getKey());
                long offset = p.getValue().offset();
                if (f == null || offset == 0) {
                    continue; // a month retention deleted, or nothing read yet
                }
                if (size(f) < offset) {
                    return false;
                }
                String hash = hashOfLineEndingAt(f, offset);
                if (hash == null || !hash.equals(p.getValue().hash())) {
                    return false;
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ events

    private static String position12(long offset) {
        return String.format(Locale.ROOT, "%012d", offset);
    }

    /**
     * The event of a stream line for {@code t}, or {@code null} for a line that carries none (a
     * marker, an unreadable line, a line above 1 MiB).
     */
    @CheckForNull
    static Map<String, Object> streamEvent(ExportTarget t, Line line, String hash) {
        String text = line.text();
        if (text == null) {
            return null; // above 1 MiB: skipped (SPEC 4)
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventId", line.stream() + "/" + line.month() + "/" + position12(line.offset()) + "-" + hash.substring(0, 8));
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("stream", line.stream());
        position.put("month", line.month().toString());
        position.put("offset", line.offset());
        switch (line.stream()) {
            case "runs": {
                RunRecord r = ExportingStore.parseRunRecordLine(text);
                if (r == null) {
                    return null;
                }
                Instant at = r.getAppendedAt() != null ? r.getAppendedAt()
                        : r.getStartedAt().plusMillis(Math.max(0, r.getDurationMs()));
                e.put("category", ExportCategory.RUN.name());
                e.put("entity", "runRecord");
                e.put("key", r.getRunId());
                e.put("op", "APPEND");
                e.put("transition", null);
                e.put("position", position);
                e.put("at", at.truncatedTo(ChronoUnit.MILLIS).toString());
                e.put("data", ExportFields.data(r));
                return e;
            }
            case "changes": {
                ChangeRecord r = ExportingStore.parseChangeRecordLine(text);
                if (r == null) {
                    return null;
                }
                Map<String, Object> data = ExportFields.data(r);
                boolean hasDiff = store().hasDiff(r.getId());
                data.put("hasDiff", hasDiff);
                if (hasDiff && t.isIncludeDiffs()) {
                    data.put("diff", store().readDiff(r.getId()));
                }
                e.put("category", ExportCategory.CHANGE.name());
                e.put("entity", "changeRecord");
                e.put("key", r.getId());
                e.put("op", "APPEND");
                e.put("transition", null);
                e.put("position", position);
                e.put("at", r.getAt().truncatedTo(ChronoUnit.MILLIS).toString());
                e.put("data", data);
                return e;
            }
            default: {
                Map<String, Object> l;
                try {
                    l = ExportJson.parseObject(text);
                } catch (IllegalArgumentException ex) {
                    return null;
                }
                if (!(l.get("entity") instanceof String) || !(l.get("key") instanceof String) || !(l.get("at") instanceof String)) {
                    return null; // a marker line
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> data = l.get("data") instanceof Map ? new LinkedHashMap<>((Map<String, Object>) l.get("data"))
                        : new LinkedHashMap<>();
                if (!t.isIncludeDiffs()) {
                    ExportFields.dropLogTail(data);
                }
                e.put("category", l.get("category"));
                e.put("entity", l.get("entity"));
                e.put("key", l.get("key"));
                e.put("op", l.get("op"));
                e.put("transition", l.get("transition"));
                if (Boolean.TRUE.equals(l.get("recovered"))) {
                    e.put("recovered", Boolean.TRUE);
                }
                if (l.get("previousKey") instanceof String) {
                    e.put("previousKey", l.get("previousKey"));
                }
                e.put("position", position);
                e.put("at", l.get("at"));
                e.put("data", data);
                return e;
            }
        }
    }

    /** The {@code SNAPSHOT} event of an entity read at {@code readAt}. */
    static Map<String, Object> snapshotEvent(ExportTarget t, Object entity, Instant readAt) {
        Map<String, Object> data = ExportFields.data(entity);
        if (!t.isIncludeDiffs()) {
            ExportFields.dropLogTail(data);
        }
        String name = ExportFields.entityName(entity.getClass());
        String key = ExportingStore.keyOf(entity);
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventId", "snapshot/" + name + "/" + key + "/" + ExportJson.sha256Hex(ExportJson.write(data)).substring(0, 16));
        e.put("category", ExportingStore.categoryOf(entity.getClass()));
        e.put("entity", name);
        e.put("key", key);
        e.put("op", "SNAPSHOT");
        e.put("transition", null);
        e.put("position", null);
        e.put("at", readAt.truncatedTo(ChronoUnit.MILLIS).toString());
        e.put("data", data);
        return e;
    }

    /**
     * Fits an event within {@link #MAX_EVENT_BYTES} (design section 6 "Size"): its diff is cut and
     * {@code diffTruncated: true} set, then, if it is still too large, its console tail is cut and
     * {@code logTailTruncated: true} set. Returns its size in bytes.
     */
    @SuppressWarnings("unchecked")
    static int fit(Map<String, Object> e) {
        int size = bytes(e);
        if (size <= MAX_EVENT_BYTES || !(e.get("data") instanceof Map)) {
            return size;
        }
        Map<String, Object> data = (Map<String, Object>) e.get("data");
        if (data.get("diff") instanceof String) {
            String diff = (String) data.get("diff");
            int keep = Math.max(0, diff.length() - (size - MAX_EVENT_BYTES) - 4096);
            if (keep > 0 && Character.isHighSurrogate(diff.charAt(keep - 1))) {
                keep--;
            }
            data.put("diff", diff.substring(0, keep));
            data.put("diffTruncated", Boolean.TRUE);
            size = bytes(e);
        }
        if (size > MAX_EVENT_BYTES && ExportFields.fitLogTail(data, MAX_EVENT_BYTES, () -> bytes(e))) {
            size = bytes(e);
        }
        return size;
    }

    private static int bytes(Map<String, Object> e) {
        return ExportJson.write(e).getBytes(StandardCharsets.UTF_8).length;
    }

    // ------------------------------------------------------------------ one target

    /** A batch: its events and how far each stream moves once it is acknowledged. */
    static final class Batch {
        final long generation;
        final List<Map<String, Object>> events = new ArrayList<>();
        final Map<String, Map<YearMonth, ExportCursor.Pos>> advance = new HashMap<>();
        /** The lines longer than 1 MiB the batch moves past (SPEC 4), logged and counted once it is acknowledged. */
        final List<Line> skipped = new ArrayList<>();
        int snapshotTaken;
        boolean finishesSnapshot;

        Batch(long generation) {
            this.generation = generation;
        }
    }

    /**
     * An entity a snapshot pass owes, by kind and key: the pass keeps these, and loads each entity
     * only when its batch is built (security-42 S-42-08), so no list of every entity is held.
     */
    private record EntityRef(Class<?> type, String key) {
    }

    /** An entry of a stream's buffer during the merge. */
    private record Item(Line line, String hash, @CheckForNull Map<String, Object> event, @CheckForNull Instant at) {
    }

    final class Worker implements Runnable {
        final String name;
        private volatile ExportTarget target;
        private final Thread thread;
        private volatile boolean stopping;
        private final Object wakeLock = new Object();
        private boolean woken;

        /** Set under this worker's monitor, so a cursor write in progress has finished once it is set. */
        private volatile boolean released;

        /*
         * Guarded by this worker's monitor: the position (cursor, pending batch, snapshot pass) and
         * every field the status shows. A batch result changes them in one critical section, and
         * status() reads them in one, so a reader never sees a half-applied result: the cursors
         * moved past an acknowledged batch while its failure is still shown, or a failure counted
         * without its time and kind.
         */
        private ExportCursor cursor;
        private Batch pending;
        private long generation;
        private List<EntityRef> snapshotQueue;
        private int snapshotIndex;
        private Instant snapshotReadAt;
        private BatchWriter writer;
        private String writerFor;
        private Instant lastDeliveredAt;
        private Instant failingSince;
        private int failuresInARow;
        private String lastFailure;
        /**
         * {@link System#nanoTime()} at the first failed attempt of the batch now pending, or 0 while
         * it has not failed (design section 7 "Warning", SG-D89-10). Memory only: a restart counts
         * again.
         */
        private long batchFailingSinceNanos;
        private int snapshotDone;
        private int snapshotTotal;
        /** The lines above 1 MiB this target moved past since the start (design section 6 "Size"). */
        private long skippedLines;

        /**
         * Why the target is stopped, or {@code null}: a newer table version (design section 7,
         * SG-D89-06). No attempt is made until Retry now ({@link #retryNow}), a configuration save
         * ({@link #update}) or a restart. Set by a failed batch under this worker's monitor, with
         * the failure it comes from; cleared by Retry now and a save, which change nothing else
         * the status shows, so they need not wait for the monitor.
         */
        private volatile ExportStatus.StopReason stopReason;

        /** When the next attempt is due after a failure ({@link System#nanoTime()}); 0 for at once. */
        private volatile long nextAttemptNanos;

        Worker(ExportTarget target) {
            this.name = target.getName();
            this.target = target;
            this.cursor = loadCursor(target.getName());
            this.thread = new Thread(this, "Batch Control record export: " + name);
            this.thread.setDaemon(true);
        }

        void start() {
            thread.start();
        }

        /** A configuration save: the target's settings, and a stopped target may try again. */
        void update(ExportTarget t) {
            this.target = t;
            if (stopReason != null) {
                stopReason = null;
                nextAttemptNanos = 0;
            }
            wake();
        }

        void stop() {
            stopping = true;
            thread.interrupt();
            wake();
        }

        /**
         * Stops the writer and returns once it can no longer write its cursor file, which then
         * belongs to the save (a removal or a case-only rename): the cursor is written only under
         * this worker's monitor and never once it is released, so a write in progress has finished
         * when the monitor is taken here.
         */
        void stopAndRelease() {
            stop();
            synchronized (this) {
                released = true;
            }
        }

        void join() {
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void wake() {
            synchronized (wakeLock) {
                woken = true;
                wakeLock.notifyAll();
            }
        }

        /** Retry now: the pending batch is sent at once, also by a stopped target, which makes exactly one attempt. */
        void retryNow() {
            stopReason = null;
            nextAttemptNanos = 0;
            wake();
        }

        private void sleep(long millis) throws InterruptedException {
            synchronized (wakeLock) {
                if (!woken && millis > 0) {
                    wakeLock.wait(millis);
                }
                woken = false;
            }
        }

        private ExportCursor loadCursor(String targetName) {
            Path dir = store().exportDir();
            String why;
            try {
                ExportCursor c = ExportCursor.read(dir, targetName);
                if (c != null && matchesFiles(c)) {
                    return c;
                }
                why = c == null ? "its cursor is missing" : "its cursor no longer matches the files";
            } catch (ExportCursor.Unreadable e) {
                why = "its cursor " + e.getMessage();
            }
            ExportCursor lost = lostCursor(targetName, null);
            LOGGER.log(Level.WARNING, "Record export target {0} lost its position ({1}); it sends again from {2}, and events"
                    + " it already has are ignored by the target", new Object[] {targetName, why, lost.positionLostFrom});
            persist(lost);
            return lost;
        }

        /** Writes the cursor, unless the file was released. Called with this worker's monitor held (or before it starts). */
        private void persist(ExportCursor c) {
            if (released) {
                return; // the cursor file belongs to the save that removed or renamed this target
            }
            try {
                c.write(store().exportDir());
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "Could not save the cursor of the record export target {0}: {1}",
                        new Object[] {name, e.getClass().getName()});
            }
        }

        @Override
        public void run() {
            while (!stopping) {
                try {
                    store().reconcilePending();
                    ExportTarget t = target;
                    if (!t.isEnabled() || stopReason != null) {
                        closeWriter();
                        sleep(pollMillis());
                        continue;
                    }
                    long wait = nextAttemptNanos - System.nanoTime();
                    if (wait > 0 && isFailing()) {
                        sleep(Math.max(1, wait / 1_000_000));
                        continue;
                    }
                    Batch b;
                    synchronized (this) {
                        if (pending == null) {
                            pending = assemble(t);
                            batchFailingSinceNanos = 0;
                        }
                        b = pending;
                        if (b == null) {
                            clearLostWhenCaughtUp(); // with the monitor held: caught up and found again at once
                        }
                    }
                    if (b == null) {
                        sleep(pollMillis());
                        continue;
                    }
                    if (b.events.isEmpty()) {
                        acknowledge(b, false);
                        continue;
                    }
                    BatchWriter.Result r = writer(t).deliver(b.events);
                    if (stopping) {
                        return;
                    }
                    if (r.ok()) {
                        acknowledge(b, true);
                    } else {
                        failed(r, b);
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException | LinkageError e) {
                    // A LinkageError is a driver class that cannot be loaded; the thread must survive it
                    // and keep retrying, as for any other failure.
                    if (stopping) {
                        return;
                    }
                    LOGGER.log(Level.WARNING, "Record export target {0}: {1}", new Object[] {name, e.getClass().getName()});
                    failed(BatchWriter.Result.failed("internal error"), null);
                }
            }
            closeWriter();
        }

        private synchronized BatchWriter writer(ExportTarget t) {
            String settings = t.describe();
            if (writer == null || !settings.equals(writerFor)) {
                if (writer != null) {
                    writer.close();
                }
                writer = newWriter(t);
                writerFor = settings;
            }
            return writer;
        }

        /**
         * The writer of {@code t}'s kind; a database kind writes through its dialect (design section
         * 11a). No dialect links a driver class: the MySQL / MariaDB one reaches its driver only
         * through {@link MariadbConnector}, by name, when it connects.
         */
        private BatchWriter newWriter(ExportTarget t) {
            if (t instanceof DatabaseExportTarget) {
                return new DatabaseWriter(t.getName(), new PostgresDialect((DatabaseExportTarget) t));
            }
            if (t instanceof MysqlExportTarget) {
                return new DatabaseWriter(t.getName(), new MysqlDialect((MysqlExportTarget) t));
            }
            return new WebhookWriter((WebhookExportTarget) t);
        }

        private synchronized void closeWriter() {
            if (writer != null) {
                writer.close();
                writer = null;
            }
        }

        /** Whether a batch failed since the last acknowledged one, so the backoff applies. */
        private synchronized boolean isFailing() {
            return failuresInARow > 0;
        }

        /**
         * A batch was not acknowledged. The count, the failure start, the last failure and a stop
         * change in one critical section, so the status never shows a failure counted without its
         * time and kind; the log follows outside it. {@code b} is the batch that failed, or
         * {@code null} for a failure before one was sent: a batch a resend replaced while it was on
         * its way does not start the failing time of the batch now pending (SG-D89-10).
         */
        private void failed(BatchWriter.Result r, @CheckForNull Batch b) {
            int n;
            boolean first;
            synchronized (this) {
                n = ++failuresInARow;
                if (batchFailingSinceNanos == 0 && (b == null || b == pending)) {
                    batchFailingSinceNanos = System.nanoTime();
                }
                first = failingSince == null;
                if (first) {
                    failingSince = BatchClock.now();
                }
                lastFailure = r.failure();
                if (r.fatal()) {
                    stopReason = r.stop();
                }
            }
            if (r.fatal()) {
                LOGGER.log(Level.WARNING, "Record export target {0}: not delivered ({1}); the target is stopped until Retry"
                        + " now, a configuration save or a restart", new Object[] {name, r.failure()});
            } else if (first) {
                LOGGER.log(Level.WARNING, "Record export target {0}: not delivered ({1}); the batch is sent again",
                        new Object[] {name, r.failure()});
            }
            List<Long> delays = retryDelaysMillis();
            long cap = delays.get(delays.size() - 1);
            Long retryAfter = r.retryAfterMillis();
            long delay = retryAfter != null ? Math.min(retryAfter, cap) : delays.get(Math.min(n - 1, delays.size() - 1));
            nextAttemptNanos = System.nanoTime() + delay * 1_000_000L;
        }

        /**
         * The batch was acknowledged ({@code delivered}) or held no event. The cursors move past it,
         * the skipped lines are counted, a delivery clears the failure, and a target that lost its
         * position and has now read everything is found again, all in one critical section: a
         * reader that sees the cursors at the end of the files sees the rest of the result too.
         * The log follows outside it.
         */
        private void acknowledge(Batch b, boolean delivered) {
            boolean deliveringAgain = false;
            synchronized (this) {
                if (b.generation != generation || pending != b) {
                    pending = null;
                    return;
                }
                for (Map.Entry<String, Map<YearMonth, ExportCursor.Pos>> s : b.advance.entrySet()) {
                    ExportCursor.StreamCursor sc = cursor.stream(s.getKey());
                    sc.files.putAll(s.getValue());
                }
                if (b.snapshotTaken > 0 || b.finishesSnapshot) {
                    snapshotIndex += b.snapshotTaken;
                    snapshotDone = snapshotIndex;
                    if (b.finishesSnapshot) {
                        finishSnapshot();
                    }
                }
                pending = null;
                persist(cursor);
                skippedLines += b.skipped.size();
                if (delivered) {
                    lastDeliveredAt = BatchClock.now();
                    deliveringAgain = failuresInARow > 0;
                    failuresInARow = 0;
                    failingSince = null;
                    batchFailingSinceNanos = 0;
                    lastFailure = null;
                }
                clearLostWhenCaughtUp();
            }
            for (Line line : b.skipped) {
                LOGGER.log(Level.WARNING, "Record export target {0}: skipped a line longer than {1} bytes in the {2} stream,"
                        + " month {3}, at byte offset {4} (SPEC 4)", new Object[] {name, Integer.toString(MAX_LINE_BYTES),
                            line.stream(), line.month().toString(), Long.toString(line.offset())});
            }
            if (deliveringAgain) {
                LOGGER.log(Level.INFO, "Record export target {0}: delivering again", name);
            }
        }

        /** Called with this worker's monitor held. */
        private void finishSnapshot() {
            cursor.snapshotPending = false;
            cursor.snapshotOpenOnly = false;
            cursor.snapshotSince = null;
            snapshotQueue = null;
            snapshotIndex = 0;
            snapshotDone = 0;
            snapshotTotal = 0;
        }

        /**
         * A target that lost its position and has read everything is found again. Called with this
         * worker's monitor held, in the critical section that made it caught up, so no reader sees
         * it caught up and still lost.
         */
        private void clearLostWhenCaughtUp() {
            if (cursor.positionLostFrom != null && pending == null && !cursor.snapshotPending && atEndOfFiles()) {
                LOGGER.log(Level.INFO, "Record export target {0} caught up after it lost its position", name);
                cursor.positionLostFrom = null;
                persist(cursor);
            }
        }

        /**
         * The next batch. Called with this worker's monitor held. While a snapshot pass runs, its
         * events come first and the stream events fill the rest of the batch, so neither waits for
         * the other to finish.
         */
        private Batch assemble(ExportTarget t) {
            Batch b = new Batch(generation);
            int size = batchSize();
            boolean webhook = t instanceof WebhookExportTarget;
            int bytes = 0;
            if (cursor.snapshotPending) {
                if (snapshotQueue == null) {
                    snapshotQueue = selectSnapshot(cursor, t);
                    snapshotReadAt = BatchClock.now();
                    snapshotIndex = 0;
                    snapshotDone = 0;
                    snapshotTotal = snapshotQueue.size();
                }
                if (snapshotIndex >= snapshotQueue.size()) {
                    finishSnapshot();
                    persist(cursor);
                } else {
                    int taken = 0;
                    boolean full = false;
                    for (int i = snapshotIndex; i < snapshotQueue.size(); i++) {
                        if (b.events.size() >= size) {
                            full = true;
                            break;
                        }
                        EntityRef ref = snapshotQueue.get(i);
                        Map<String, Object> e;
                        try {
                            Object entity = store().loadEntity(ref.type(), ref.key());
                            if (entity == null) {
                                taken++; // deleted since the pass selected it: nothing left to send
                                continue;
                            }
                            e = snapshotEvent(t, entity, snapshotReadAt);
                        } catch (RuntimeException ex) {
                            taken++;
                            continue;
                        }
                        int eventBytes = fit(e);
                        if (webhook && !b.events.isEmpty() && bytes + eventBytes > MAX_BYTES - 4096) {
                            full = true;
                            break;
                        }
                        bytes += eventBytes;
                        b.events.add(e);
                        taken++;
                    }
                    b.snapshotTaken = taken;
                    b.finishesSnapshot = snapshotIndex + taken >= snapshotQueue.size();
                    if (full || !b.finishesSnapshot) {
                        return b;
                    }
                }
            }
            Map<String, Deque<Item>> buffers = new LinkedHashMap<>();
            Map<String, Boolean> more = new HashMap<>();
            for (String stream : ExportCursor.STREAMS) {
                List<Line> lines = new ArrayList<>();
                ExportCursor.StreamCursor sc = cursor.stream(stream);
                for (Map.Entry<YearMonth, Path> f : monthFiles(stream).entrySet()) {
                    if (f.getKey().isBefore(sc.base) || lines.size() >= size) {
                        continue;
                    }
                    long offset = sc.offset(f.getKey());
                    if (size(f.getValue()) <= offset) {
                        continue;
                    }
                    lines.addAll(readLines(stream, f.getKey(), f.getValue(), offset, size - lines.size()));
                }
                Deque<Item> items = new ArrayDeque<>();
                for (Line line : lines) {
                    String hash = line.hash();
                    Map<String, Object> e;
                    try {
                        e = streamEvent(t, line, hash);
                    } catch (RuntimeException ex) {
                        e = null;
                    }
                    Instant at = null;
                    if (e != null) {
                        try {
                            at = Instant.parse(String.valueOf(e.get("at")));
                        } catch (RuntimeException ex) {
                            at = Instant.EPOCH;
                        }
                    }
                    items.add(new Item(line, hash, e, at));
                }
                buffers.put(stream, items);
                more.put(stream, lines.size() >= size);
            }
            while (b.events.size() < size) {
                String pick = null;
                Deque<Item> from = null;
                Item head = null;
                Instant headAt = null;
                boolean blocked = false;
                for (Map.Entry<String, Deque<Item>> s : buffers.entrySet()) {
                    Item h = s.getValue().peekFirst();
                    if (h == null) {
                        if (Boolean.TRUE.equals(more.get(s.getKey()))) {
                            blocked = true;
                        }
                        continue;
                    }
                    Instant at = h.at();
                    if (at == null) {
                        pick = s.getKey();
                        from = s.getValue();
                        head = h;
                        headAt = null;
                        break;
                    }
                    if (head == null || (headAt != null && at.isBefore(headAt))) {
                        pick = s.getKey();
                        from = s.getValue();
                        head = h;
                        headAt = at;
                    }
                }
                if (head == null || from == null || (blocked && headAt != null)) {
                    break;
                }
                Map<String, Object> e = head.event();
                if (head.line().skipped()) {
                    b.skipped.add(head.line());
                }
                if (e != null && selects(t, e)) {
                    int eventBytes = fit(e);
                    if (webhook && !b.events.isEmpty() && bytes + eventBytes > MAX_BYTES - 4096) {
                        break;
                    }
                    bytes += eventBytes;
                    b.events.add(e);
                }
                from.pollFirst();
                b.advance.computeIfAbsent(pick, k -> new HashMap<>())
                        .put(head.line().month(), new ExportCursor.Pos(head.line().end(), head.hash()));
            }
            return b.events.isEmpty() && b.advance.isEmpty() && b.snapshotTaken == 0 && !b.finishesSnapshot ? null : b;
        }

        private boolean selects(ExportTarget t, Map<String, Object> e) {
            try {
                return t.selects(ExportCategory.valueOf(String.valueOf(e.get("category"))));
            } catch (IllegalArgumentException ex) {
                return false;
            }
        }

        /**
         * The entities of a snapshot pass, in the categories the target selects, by kind and key.
         * The store hands over one entity at a time and only the references of the selected ones
         * are kept (security-42 S-42-08). A stopped writer gives up the selection.
         */
        private List<EntityRef> selectSnapshot(ExportCursor c, ExportTarget t) {
            Instant now = BatchClock.now();
            Instant since = c.snapshotSince == null ? null
                    : c.snapshotSince.atDay(1).atStartOfDay(BatchClock.clock().getZone()).toInstant();
            List<EntityRef> out = new ArrayList<>();
            store().forEachEntity(e -> {
                if (stopping) {
                    throw new java.util.concurrent.CancellationException("The record export writer is stopping");
                }
                if (selectsForSnapshot(c, t, e, now, since)) {
                    out.add(new EntityRef(e.getClass(), ExportingStore.keyOf(e)));
                }
            });
            return out;
        }

        private boolean selectsForSnapshot(ExportCursor c, ExportTarget t, Object e, Instant now, @CheckForNull Instant since) {
            ExportCategory category;
            try {
                category = ExportCategory.valueOf(ExportingStore.categoryOf(e.getClass()));
            } catch (IllegalArgumentException ex) {
                return false;
            }
            if (!t.selects(category)) {
                return false;
            }
            boolean open = ExportingStore.isOpen(e, now);
            if (c.snapshotOpenOnly) {
                return open;
            }
            if (since == null || open) {
                return true;
            }
            Instant last = ExportingStore.lastActivity(e);
            return last != null && !last.isBefore(since);
        }

        void resend(YearMonth month) {
            synchronized (this) {
                YearMonth oldest = oldestRetained();
                YearMonth from = month.isAfter(oldest) ? month : oldest;
                for (String stream : ExportCursor.STREAMS) {
                    ExportCursor.StreamCursor sc = new ExportCursor.StreamCursor(from);
                    cursor.streams.put(stream, sc);
                }
                cursor.snapshotPending = true;
                cursor.snapshotOpenOnly = false;
                cursor.snapshotSince = from;
                snapshotQueue = null;
                // the new pass and the dropped batch: no count of the pass this one replaces, and
                // no failing time until a batch of the new position fails (SG-D89-10)
                snapshotIndex = 0;
                snapshotDone = 0;
                snapshotTotal = 0;
                batchFailingSinceNanos = 0;
                generation++;
                pending = null;
                persist(cursor);
            }
            nextAttemptNanos = 0;
            wake();
        }

        /** Called with this worker's monitor held. */
        private boolean atEndOfFiles() {
            for (String stream : ExportCursor.STREAMS) {
                ExportCursor.StreamCursor sc = cursor.stream(stream);
                for (Map.Entry<YearMonth, Path> f : monthFiles(stream).entrySet()) {
                    if (!f.getKey().isBefore(sc.base) && size(f.getValue()) > sc.offset(f.getKey())) {
                        return false;
                    }
                }
            }
            return true;
        }

        synchronized boolean snapshotOwesClosedEntities() {
            return cursor.snapshotPending && !cursor.snapshotOpenOnly;
        }

        synchronized boolean hasNotRead(YearMonth month, long offset) {
            return notRead(month, offset);
        }

        /** Called with this worker's monitor held. */
        private boolean notRead(YearMonth month, long offset) {
            ExportCursor.StreamCursor sc = cursor.stream(ExportingStore.OUTBOX_STREAM);
            return !month.isBefore(sc.base) && sc.offset(month) <= offset;
        }

        synchronized boolean passedOutbox(YearMonth month, Path file) {
            ExportCursor.StreamCursor sc = cursor.stream(ExportingStore.OUTBOX_STREAM);
            return month.isBefore(sc.base) || sc.offset(month) >= size(file);
        }

        /**
         * Which of {@code candidates} (the months retention would delete now) this target keeps
         * (design section 10): a month of runs or changes it has not read; every month from the
         * earliest outbox month it has not read on; the months its snapshot pass still owes; and a
         * month holding an incident whose last outbox line it has not read, or any incident while
         * its snapshot pass has not finished (SG-D89-02). Counts those incidents into
         * {@code incidentsOut} under its name, when given.
         */
        synchronized List<YearMonth> heldMonths(Set<YearMonth> candidates, Map<YearMonth, List<ExportingStore.LastLine>> incidents,
                                                @CheckForNull Map<String, Integer> incidentsOut) {
            TreeSet<YearMonth> held = new TreeSet<>();
            for (String stream : new String[] {"runs", "changes"}) {
                ExportCursor.StreamCursor sc = cursor.stream(stream);
                for (Map.Entry<YearMonth, Path> f : monthFiles(stream).entrySet()) {
                    if (candidates.contains(f.getKey()) && !f.getKey().isBefore(sc.base) && size(f.getValue()) > sc.offset(f.getKey())) {
                        held.add(f.getKey());
                    }
                }
            }
            YearMonth outboxAt = earliestUnread(ExportingStore.OUTBOX_STREAM);
            if (outboxAt != null) {
                for (YearMonth m : candidates) {
                    if (!m.isBefore(outboxAt)) {
                        held.add(m);
                    }
                }
            }
            if (cursor.snapshotPending && !cursor.snapshotOpenOnly) {
                for (YearMonth m : candidates) {
                    if (cursor.snapshotSince == null || !m.isBefore(cursor.snapshotSince)) {
                        held.add(m);
                    }
                }
            }
            int keptIncidents = 0;
            for (Map.Entry<YearMonth, List<ExportingStore.LastLine>> e : incidents.entrySet()) {
                int n = 0;
                for (ExportingStore.LastLine l : e.getValue()) {
                    YearMonth lineMonth = l.month();
                    if (cursor.snapshotPending || (lineMonth != null && notRead(lineMonth, l.offset()))) {
                        n++;
                    }
                }
                if (n > 0) {
                    held.add(e.getKey());
                    keptIncidents += n;
                }
            }
            if (incidentsOut != null && keptIncidents > 0) {
                incidentsOut.merge(name, keptIncidents, Integer::sum);
            }
            return new ArrayList<>(held);
        }

        /** The earliest month of {@code stream} with a line this target has not read, or {@code null}. Called with this worker's monitor held. */
        @CheckForNull
        private YearMonth earliestUnread(String stream) {
            ExportCursor.StreamCursor sc = cursor.stream(stream);
            for (Map.Entry<YearMonth, Path> f : monthFiles(stream).entrySet()) {
                if (!f.getKey().isBefore(sc.base) && size(f.getValue()) > sc.offset(f.getKey())) {
                    return f.getKey();
                }
            }
            return null;
        }

        /** Whether this target still keeps something from retention: a snapshot pass or an outbox line it has not read. */
        synchronized boolean holdsAnything() {
            return cursor.snapshotPending || earliestUnread(ExportingStore.OUTBOX_STREAM) != null;
        }

        /** The earliest month of runs or changes not read yet, if it is before the current month. Called with this worker's monitor held. */
        private YearMonth backfillMonth() {
            YearMonth current = currentMonth();
            YearMonth earliest = null;
            for (String stream : new String[] {"runs", "changes"}) {
                ExportCursor.StreamCursor sc = cursor.stream(stream);
                for (Map.Entry<YearMonth, Path> f : monthFiles(stream).entrySet()) {
                    if (!f.getKey().isBefore(sc.base) && size(f.getValue()) > sc.offset(f.getKey())
                            && (earliest == null || f.getKey().isBefore(earliest))) {
                        earliest = f.getKey();
                    }
                }
            }
            return earliest != null && earliest.isBefore(current) ? earliest : null;
        }

        /**
         * One consistent snapshot of this target: everything that depends on the position or on a
         * batch result is read in one critical section, the one every result is applied in, so
         * the kind, the failure fields, the last delivery and "caught up" always belong to the
         * same moment. What retention would delete is read before it, from the store alone.
         */
        ExportStatus status() {
            TreeSet<YearMonth> candidates = Jenkins.getInstanceOrNull() == null ? new TreeSet<>() : retentionCandidates();
            Map<YearMonth, List<ExportingStore.LastLine>> incidents = candidates.isEmpty() ? Map.of() : incidentLines(candidates);
            ExportTarget t;
            boolean snapshot;
            YearMonth lost;
            boolean caughtUp;
            List<YearMonth> held;
            YearMonth backfill;
            int failures;
            long since;
            Instant delivered;
            Instant failing;
            String failure;
            int done;
            int total;
            long skipped;
            ExportStatus.StopReason stop;
            synchronized (this) {
                t = target;
                stop = stopReason;
                snapshot = cursor.snapshotPending;
                lost = cursor.positionLostFrom;
                caughtUp = pending == null && !snapshot && atEndOfFiles();
                held = candidates.isEmpty() ? List.of() : heldMonths(candidates, incidents, null);
                backfill = backfillMonth();
                failures = failuresInARow;
                since = batchFailingSinceNanos;
                delivered = lastDeliveredAt;
                failing = failingSince;
                failure = lastFailure;
                done = snapshotDone;
                total = snapshotTotal;
                skipped = skippedLines;
            }
            ExportStatus.Kind kind;
            if (!t.isEnabled()) {
                kind = ExportStatus.Kind.PAUSED;
            } else if (failures > 0) {
                kind = ExportStatus.Kind.NOT_DELIVERED;
            } else if (snapshot || lost != null || backfill != null) {
                kind = ExportStatus.Kind.SENDING_PAST;
            } else {
                kind = ExportStatus.Kind.DELIVERING;
            }
            Duration failingFor = failures > 0 && since != 0
                    ? Duration.ofNanos(Math.max(0, System.nanoTime() - since)) : null;
            return new ExportStatus(name, kind, delivered, failing, failures, failure, failingFor, held,
                    kind == ExportStatus.Kind.SENDING_PAST ? (backfill != null ? backfill : lost) : null,
                    done, total, lost, caughtUp && t.isEnabled(), skipped, stop);
        }
    }

    /** Names of the saved targets (for tests and views). */
    public List<String> savedNames() {
        synchronized (monitor) {
            return Collections.unmodifiableList(new ArrayList<>(session().workers.keySet()));
        }
    }
}
