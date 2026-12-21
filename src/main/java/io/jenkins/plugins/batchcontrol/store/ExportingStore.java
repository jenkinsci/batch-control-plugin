package io.jenkins.plugins.batchcontrol.store;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.model.ParameterValue;
import io.jenkins.plugins.batchcontrol.model.ActivationRequest;
import io.jenkins.plugins.batchcontrol.model.ActivationState;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Grant;
import io.jenkins.plugins.batchcontrol.model.GrantRequest;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.IncidentStatus;
import io.jenkins.plugins.batchcontrol.model.IncidentTransition;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.ops.export.ExportFields;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: the capture point of record export (docs/DESIGN-RECORD-EXPORT.md section 5).
 * {@link Store#get()} returns this decorator around {@link FileStore}; every {@link Store} method
 * is classified in {@link #classification()}, as one of the two append-only streams, as an entity
 * save that goes to the outbox, or as never exported.
 *
 * <p>The two streams ({@code runs}, {@code changes}) need nothing here: the record exporter reads
 * their files. An entity save, once the delegate has stored the file, appends one line to
 * {@code export/outbox/YYYY-MM.jsonl} under the same file-stripe lock: the entity, its key, the
 * operation, the transition from the last exported status, the time, the masked after-image and its
 * hash. The outbox is written only while at least one record export target exists. An outbox
 * failure never fails the save: it is logged, and the entity is reconciled later (an event with
 * {@code recovered: true}). The last exported status and hash of each entity are kept in memory and
 * rebuilt from the outbox at startup, so a save never reads the old file. When capture starts (the
 * first target is added, or one is added again after a period with none: a marker line
 * {@code {"mark":"capture"}}), the map is set from the entity files as they are then, and a
 * restart rebuilds it from the lines after the newest marker the same way, so a transition's
 * {@code from} is never a status from before a period that was not captured.
 *
 * <p>No outbox line is longer than 1 MiB, the line limit of every reader (SPEC 4): an incident
 * whose console tail would make it longer has the tail cut and {@code logTailTruncated: true} set
 * (design section 6 "Size").
 *
 * <p>Secrets: the after-image is built from the stored entity, whose parameters are the masked text
 * of D-72; the typed values ({@code *.values.xml}) and configuration snapshots are never exported.
 */
@Restricted(NoExternalUse.class)
public final class ExportingStore implements Store {

    private static final Logger LOGGER = Logger.getLogger(ExportingStore.class.getName());

    /** How a {@link Store} method is captured for record export. */
    public enum Capture {
        /** Appends to one of the two append-only streams, which the record exporter reads directly. */
        STREAM,
        /** Saves or deletes an exported entity: one outbox line follows. */
        OUTBOX,
        /** Never exported: a read, the typed values, configuration snapshots, helpers, retention. */
        NOT_EXPORTED
    }

    /**
     * What retention asks before deleting a closed entity (design section 10), answered by the
     * record exporter.
     */
    public interface Hold {

        /**
         * The names of the targets that keep a closed entity from retention: every target whose
         * snapshot pass still owes closed entities, and every target that has not read the
         * entity's last outbox line, at {@code lineOffset} of {@code lineMonth} ({@code null} for an
         * entity with no line since capture started). Empty when none keeps it.
         */
        Set<String> holders(@CheckForNull YearMonth lineMonth, long lineOffset);

        /** What one retention pass over the closed entities kept, per target: its name to the number kept. */
        void closedEntitiesHeld(Map<String, Integer> held);
    }

    /** Where an entity's last outbox line starts; {@code month} is {@code null} when it has none since capture started. */
    public record LastLine(@CheckForNull YearMonth month, long offset) {
    }

    /** The outbox stream name, as event ids and positions name it. */
    public static final String OUTBOX_STREAM = "entities";

    /** The slack of the startup reconciliation: entity files this much older than the last outbox line are checked too. */
    private static final Duration RECONCILE_SLACK = Duration.ofSeconds(2);

    /** The longest line a reader takes (SPEC 4, {@link ReverseLineReader#MAX_LINE_BYTES}); a longer one is skipped. */
    public static final int MAX_LINE_BYTES = ReverseLineReader.MAX_LINE_BYTES;

    /**
     * The most bytes of an outbox line's {@code data}: the rest of the line (the entity, its key,
     * the transition, the hash) fits in what is left of {@link #MAX_LINE_BYTES}, and so does the
     * event made from it (design sections 6 and 7).
     */
    static final int MAX_DATA_BYTES = MAX_LINE_BYTES - 16 * 1024;

    private static final ExportingStore INSTANCE = new ExportingStore(FileStore.get());

    private static final Map<String, Class<?>> ENTITY_TYPES = entityTypes();

    private static final ThreadLocal<String> RELOCATING_FROM = new ThreadLocal<>();

    private final FileStore delegate;

    /** Serialises outbox appends and the in-memory map (taken after an entity's file-stripe lock, never before). */
    private final ReentrantLock outboxLock = new ReentrantLock();

    private final Object stateMonitor = new Object();

    private volatile State state;

    /** Woken after every exported write (the record exporter's writers); the poll is the safety net. */
    private volatile Runnable writeListener;

    private ExportingStore(FileStore delegate) {
        this.delegate = delegate;
    }

    /** The decorator; {@link Store#get()} returns it. */
    public static ExportingStore get() {
        return INSTANCE;
    }

    private static Map<String, Class<?>> entityTypes() {
        Map<String, Class<?>> m = new LinkedHashMap<>();
        for (Class<?> c : List.of(RunRequest.class, GrantRequest.class, ActivationRequest.class, Grant.class,
                ActivationState.class, Incident.class)) {
            m.put(ExportFields.entityName(c), c);
        }
        return Collections.unmodifiableMap(m);
    }

    // ------------------------------------------------------------------ classification

    /** Every method of {@link Store} and how it is captured (design section 5). */
    public static Map<Method, Capture> classification() {
        Map<Method, Capture> table = new LinkedHashMap<>();
        for (Method m : Store.class.getMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) {
                continue;
            }
            table.put(m, captureOf(m));
        }
        return table;
    }

    private static Capture captureOf(Method m) {
        switch (m.getName()) {
            case "appendRunRecord":
            case "appendChangeRecord":
                return Capture.STREAM;
            case "saveRunRequest":
            case "saveNewRunRequest":
            case "saveGrantRequest":
            case "saveGrant":
            case "saveActivationRequest":
            case "saveActivationState":
            case "deleteActivationState":
            case "createIncident":
            case "saveIncident":
                return Capture.OUTBOX;
            default:
                // Reads, the typed values (*.values.xml), configuration snapshots, the activation
                // schema marker, the case-matching helpers and retention: never exported.
                return Capture.NOT_EXPORTED;
        }
    }

    // ------------------------------------------------------------------ per-session state

    /**
     * An entity's last outbox line: the status it exported, the hash of its after-image, its
     * position. An entry set from the entity's file when capture started has no position
     * ({@code month} is {@code null}).
     */
    private record Last(@CheckForNull String status, String hash, @CheckForNull YearMonth month, long offset, boolean deleted) {
    }

    /** The state of one Jenkins session (a restart in the same JVM starts a new one). */
    private static final class State {
        final WeakReference<Jenkins> owner;
        volatile boolean capturing;
        volatile Hold hold;
        volatile boolean loaded;
        boolean reconciledAtStartup;
        @CheckForNull
        Instant newestLineAt;
        final Map<String, Last> last = new HashMap<>();
        final Set<String> unreconciled = ConcurrentHashMap.newKeySet();
        /** Entities whose save is between its file write and its outbox line: the map is not set from their files. */
        final Set<String> inFlight = ConcurrentHashMap.newKeySet();
        /** Whether the map is still to be set from the entity files (capture started, or the outbox was read at startup). */
        volatile boolean seedPending;
        /** Counts the requests to set the map from the files, so a pass that a newer request overtook does not count. */
        int seedGeneration;
        /** Only files last modified before this time are read for the map ({@code null}: every file). */
        @CheckForNull
        Instant seedBefore;
        /** Held while the map is set from the files, so a save waits for it instead of missing its entity's status. */
        final ReentrantLock seedLock = new ReentrantLock();

        State(@CheckForNull Jenkins owner) {
            this.owner = new WeakReference<>(owner);
        }
    }

    private State state() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        State current = state;
        if (current != null && current.owner.get() == jenkins) {
            return current;
        }
        synchronized (stateMonitor) {
            current = state;
            if (current == null || current.owner.get() != jenkins) {
                current = new State(jenkins);
                state = current;
            }
            return current;
        }
    }

    /**
     * The configuration was loaded (startup): the outbox is written from now on while
     * {@code anyTarget}, without a marker line.
     */
    public void configurationLoaded(boolean anyTarget) {
        state().capturing = anyTarget;
    }

    /**
     * A save applied the target list. When the first target appears, capture starts: a marker line
     * is appended, so the startup reconciliation never takes a change made while there was no
     * target for a lost outbox line, and the map is set from the entity files as they are now
     * (design section 5, SG-D89-07), so the first change of an entity that existed already carries
     * the status it had, never one from before a period without target. When the last target goes,
     * the outbox stops.
     */
    public void targetsApplied(boolean anyTarget) {
        State st = state();
        boolean was = st.capturing;
        st.capturing = anyTarget;
        if (anyTarget && !was) {
            outboxLock.lock();
            try {
                // What the outbox said before is not read: the map starts again from the files.
                st.loaded = true;
                st.last.clear();
                st.seedBefore = null;
                st.seedGeneration++;
                st.seedPending = true;
                Instant at = now();
                Map<String, Object> mark = new LinkedHashMap<>();
                mark.put("mark", "capture");
                mark.put("at", at.toString());
                appendOutboxLine(st, ExportJson.write(mark), at);
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "Could not write the record export outbox marker: {0}", e.getClass().getName());
            } finally {
                outboxLock.unlock();
            }
            seedIfPending(st);
        }
    }

    /** Sets what is run after every exported write, or {@code null}. */
    public void setWriteListener(@CheckForNull Runnable listener) {
        this.writeListener = listener;
    }

    private void written() {
        Runnable listener = writeListener;
        if (listener != null && state().capturing) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                LOGGER.log(Level.FINE, "The record export wake-up failed: {0}", e.getClass().getName());
            }
        }
    }

    /** Whether entity saves are being captured (at least one target exists). */
    public boolean isCapturing() {
        return state().capturing;
    }

    /** The record exporter's answer to retention (design section 10); {@code null} removes it. */
    public void setHold(@CheckForNull Hold hold) {
        state().hold = hold;
    }

    // ------------------------------------------------------------------ paths and reads for the exporter

    /** {@code $JENKINS_HOME/batch-control/export}. */
    public Path exportDir() {
        return delegate.exportRoot().resolve("export");
    }

    /** The directory of the month files of a stream: {@code runs}, {@code changes} or {@code entities} (the outbox). */
    public Path streamDir(String stream) {
        switch (stream) {
            case "runs":
                return delegate.exportRoot().resolve("runs");
            case "changes":
                return delegate.exportRoot().resolve("changes");
            case OUTBOX_STREAM:
                return outboxDir();
            default:
                throw new IllegalArgumentException("Unknown stream " + stream);
        }
    }

    private Path outboxDir() {
        return exportDir().resolve("outbox");
    }

    /** The month of a {@code YYYY-MM.jsonl} file name, or {@code null}. */
    @CheckForNull
    public static YearMonth monthOfFile(String fileName) {
        return FileStore.monthOfFileName(fileName);
    }

    /** {@code YYYY-MM.jsonl}. */
    public static String monthFile(YearMonth month) {
        return FileStore.monthFileName(month);
    }

    /** The run record of a {@code runs} line, or {@code null}. */
    @CheckForNull
    public static RunRecord parseRunRecordLine(String line) {
        return FileStore.parseRunRecordLine(line);
    }

    /** The change record of a {@code changes} line (without its diff), or {@code null}. */
    @CheckForNull
    public static ChangeRecord parseChangeRecordLine(String line) {
        return FileStore.parseChangeRecordLine(line);
    }

    /** Whether change record {@code id} has a diff. */
    public boolean hasDiff(String id) {
        return delegate.hasDiff(id);
    }

    /** The diff of change record {@code id} as the History screens show it, or {@code null}. */
    @CheckForNull
    public String readDiff(String id) {
        return delegate.readDiff(id);
    }

    /** Every stored incident. */
    public List<Incident> listAllIncidents() {
        return delegate.listAllIncidents();
    }

    /**
     * Whether an entity is open (design section 9): a pending request (a run request also while
     * approved and not yet run), a grant that has not ended, any activation state, an incident that
     * is not resolved.
     */
    public static boolean isOpen(Object entity, Instant now) {
        if (entity instanceof RunRequest) {
            RequestStatus s = ((RunRequest) entity).getStatus();
            return s == RequestStatus.PENDING || s == RequestStatus.APPROVED;
        }
        if (entity instanceof GrantRequest) {
            return ((GrantRequest) entity).getStatus() == RequestStatus.PENDING;
        }
        if (entity instanceof ActivationRequest) {
            return ((ActivationRequest) entity).getStatus() == RequestStatus.PENDING;
        }
        if (entity instanceof Grant) {
            Grant g = (Grant) entity;
            return g.getRevokedAt() == null && g.getExpiresAt() != null && g.getExpiresAt().isAfter(now);
        }
        if (entity instanceof ActivationState) {
            return true;
        }
        if (entity instanceof Incident) {
            return ((Incident) entity).getStatus() != IncidentStatus.RESOLVED;
        }
        return false;
    }

    /** The last activity of an entity, as retention judges it (a request's last activity, a grant's end). */
    @CheckForNull
    public static Instant lastActivity(Object entity) {
        if (entity instanceof RunRequest) {
            return EntityIndex.lastActivity((RunRequest) entity);
        }
        if (entity instanceof GrantRequest) {
            return EntityIndex.lastActivity((GrantRequest) entity);
        }
        if (entity instanceof ActivationRequest) {
            return EntityIndex.lastActivity((ActivationRequest) entity);
        }
        if (entity instanceof Grant) {
            Grant g = (Grant) entity;
            return g.getRevokedAt() != null ? g.getRevokedAt() : g.getExpiresAt();
        }
        if (entity instanceof Incident) {
            Incident i = (Incident) entity;
            Instant last = i.getCreatedAt();
            for (IncidentTransition t : i.getTransitions()) {
                Instant at = t.getAt();
                if (at != null && (last == null || at.isAfter(last))) {
                    last = at;
                }
            }
            return last;
        }
        if (entity instanceof ActivationState) {
            ActivationState s = (ActivationState) entity;
            Instant a = s.getActivatedAt();
            Instant d = s.getDeactivatedAt();
            return a == null ? d : d == null || a.isAfter(d) ? a : d;
        }
        return null;
    }

    /** The key of an exported entity: its id, the job full name for an activation state. */
    public static String keyOf(Object entity) {
        if (entity instanceof RunRequest) {
            return ((RunRequest) entity).getId();
        }
        if (entity instanceof GrantRequest) {
            return ((GrantRequest) entity).getId();
        }
        if (entity instanceof ActivationRequest) {
            return ((ActivationRequest) entity).getId();
        }
        if (entity instanceof Grant) {
            return ((Grant) entity).getId();
        }
        if (entity instanceof ActivationState) {
            return ((ActivationState) entity).getJobFullName();
        }
        if (entity instanceof Incident) {
            return ((Incident) entity).getId();
        }
        throw new IllegalArgumentException("Not an exported entity: " + entity.getClass().getName());
    }

    /** {@code REQUEST} for the three request kinds, {@code ENTITY} for the others. */
    public static String categoryOf(Class<?> type) {
        return type == RunRequest.class || type == GrantRequest.class || type == ActivationRequest.class ? "REQUEST" : "ENTITY";
    }

    /** The status an entity carries (requests and incidents), or {@code null}. */
    @CheckForNull
    public static String statusOf(Object entity) {
        if (entity instanceof RunRequest) {
            return name(((RunRequest) entity).getStatus());
        }
        if (entity instanceof GrantRequest) {
            return name(((GrantRequest) entity).getStatus());
        }
        if (entity instanceof ActivationRequest) {
            return name(((ActivationRequest) entity).getStatus());
        }
        if (entity instanceof Incident) {
            return name(((Incident) entity).getStatus());
        }
        return null;
    }

    @CheckForNull
    private static String name(@CheckForNull Enum<?> e) {
        return e == null ? null : e.name();
    }

    /**
     * Every exported entity stored now (requests, grants, activation states and incidents), read
     * one at a time and handed to {@code consumer}: the snapshot pass keeps only what it selects
     * (security-42 S-42-08), never a list of every entity.
     */
    public void forEachEntity(Consumer<Object> consumer) {
        delegate.forEachEntity(consumer);
    }

    /** The stored entity of {@code type} with {@code key} (its id, or a job full name), or {@code null}. */
    @CheckForNull
    public Object loadEntity(Class<?> type, String key) {
        return load(type, key);
    }

    // ------------------------------------------------------------------ rename scope

    /** Closes a {@link #relocating} scope. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Marks the saves of this thread, until the scope closes, as the new key of a renamed or moved
     * job: its activation state's event carries {@code previousKey} (design section 5).
     */
    public static Scope relocating(String oldFullName) {
        String before = RELOCATING_FROM.get();
        RELOCATING_FROM.set(oldFullName);
        return () -> {
            if (before == null) {
                RELOCATING_FROM.remove();
            } else {
                RELOCATING_FROM.set(before);
            }
        };
    }

    // ------------------------------------------------------------------ capture

    private static Instant now() {
        return BatchClock.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @FunctionalInterface
    private interface Save {
        void run();
    }

    private void saveEntity(Class<?> type, @CheckForNull String key, Object entity, Save save) {
        State st = state();
        Path file = st.capturing && key != null ? delegate.entityFile(type, key) : null;
        if (file == null) {
            save.run();
            return;
        }
        prepare(st);
        ReentrantLock lock = delegate.writeLockOf(file);
        String ref = ExportFields.entityName(type) + "/" + key;
        lock.lock();
        try {
            st.inFlight.add(ref);
            save.run();
            String previousKey = null;
            if (type == ActivationState.class) {
                String from = RELOCATING_FROM.get();
                previousKey = from != null && !from.equals(key) ? from : null;
            }
            capture(st, type, key, entity, "UPSERT", false, previousKey);
        } finally {
            lock.unlock();
            st.inFlight.remove(ref);
        }
        afterCapture(st);
    }

    /** An entity's exported after-image and its hash. */
    private record AfterImage(Map<String, Object> data, String hash) {
    }

    /**
     * The {@code data} an outbox line carries for {@code entity} and its hash. An incident's console
     * tail is cut so that the line stays within {@link #MAX_LINE_BYTES} (design section 6 "Size"):
     * a reader skips a longer line (SPEC 4), which would drop the incident instead of its tail.
     */
    private static AfterImage afterImage(Object entity, String op) {
        Map<String, Object> data = ExportFields.data(entity);
        ExportFields.fitLogTail(data, MAX_DATA_BYTES, () -> utf8Length(ExportJson.write(data)));
        return new AfterImage(data, ExportJson.sha256Hex(op + ":" + ExportJson.write(data)));
    }

    private static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Appends the outbox line of one change. Never throws: a failure is logged and the entity is
     * queued for reconciliation. Called with the entity's file-stripe lock held.
     */
    private void capture(State st, Class<?> type, String key, @CheckForNull Object entity, String op, boolean recovered,
                         @CheckForNull String previousKey) {
        String ref = ExportFields.entityName(type) + "/" + key;
        try {
            Map<String, Object> data;
            String status;
            String hash;
            if (entity == null) {
                data = new LinkedHashMap<>();
                data.put("jobFullName", key);
                status = null;
                hash = ExportJson.sha256Hex(op + ":" + ExportJson.write(data));
            } else {
                AfterImage image = afterImage(entity, op);
                data = image.data();
                status = statusOf(entity);
                hash = image.hash();
            }
            outboxLock.lock();
            try {
                ensureLoaded(st);
                Last previous = st.last.get(ref);
                boolean deletedBefore = previous == null || previous.deleted();
                if ("DELETE".equals(op) && deletedBefore && !recovered) {
                    st.unreconciled.remove(ref);
                    return; // nothing exported to delete
                }
                if ("UPSERT".equals(op) && previous != null && !previous.deleted() && previous.hash().equals(hash)) {
                    st.unreconciled.remove(ref);
                    return; // nothing exported changed (an internal field, such as a reminder flag)
                }
                Instant at = now();
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("entity", ExportFields.entityName(type));
                line.put("key", key);
                line.put("category", categoryOf(type));
                line.put("op", op);
                Map<String, Object> transition = null;
                if (status != null) {
                    transition = new LinkedHashMap<>();
                    if (previous != null && previous.status() != null && !previous.deleted()) {
                        transition.put("from", previous.status());
                    }
                    transition.put("to", status);
                }
                line.put("transition", transition);
                line.put("at", at.toString());
                if (recovered) {
                    line.put("recovered", Boolean.TRUE);
                }
                if (previousKey != null) {
                    line.put("previousKey", previousKey);
                }
                line.put("hash", hash);
                line.put("data", data);
                Position position = appendOutboxLine(st, ExportJson.write(line), at);
                st.last.put(ref, new Last(status, hash, position.month(), position.offset(), "DELETE".equals(op)));
                st.unreconciled.remove(ref);
            } finally {
                outboxLock.unlock();
            }
        } catch (IOException | RuntimeException e) {
            st.unreconciled.add(ref);
            LOGGER.log(Level.WARNING, "Could not append the record export outbox line of {0} {1} ({2}); the change is"
                    + " stored and is sent once the outbox can be written again", new Object[] {
                        ExportFields.entityName(type), key, e.getClass().getName()});
        }
    }

    private record Position(YearMonth month, long offset) {
    }

    /** Appends one line (forced to disk) to the outbox month of {@code at}; returns where it starts. */
    private Position appendOutboxLine(State st, String line, Instant at) throws IOException {
        YearMonth month = YearMonth.from(at.atZone(BatchClock.clock().getZone()));
        Path dir = outboxDir();
        Path file = PathCodec.resolveUnder(dir, FileStore.monthFileName(month));
        Files.createDirectories(dir);
        boolean created = !Files.exists(file);
        long start;
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE)) {
            long end = channel.size();
            String text = line + "\n";
            start = end;
            if (end > 0) {
                ByteBuffer last = ByteBuffer.allocate(1);
                if (channel.read(last, end - 1) == 1 && last.get(0) != '\n') {
                    text = "\n" + text; // a torn line is ended first
                    start = end + 1;
                }
            }
            ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            long pos = end;
            while (bytes.hasRemaining()) {
                pos += channel.write(bytes, pos);
            }
            channel.force(true);
        }
        if (created) {
            DurableFiles.forceDirectory(dir);
        }
        if (st.newestLineAt == null || at.isAfter(st.newestLineAt)) {
            st.newestLineAt = at;
        }
        return new Position(month, start);
    }

    /** Runs the queued reconciliations once no lock is held. */
    private void afterCapture(State st) {
        if (!st.unreconciled.isEmpty()) {
            reconcilePending();
        }
        written();
    }

    // ------------------------------------------------------------------ the in-memory map

    /**
     * Rebuilds the map from the outbox, once per session. Called with {@link #outboxLock} held.
     * Only the lines after the newest capture marker count: an entity's line from before it is
     * from before a period without target (design section 5, SG-D89-07). The entities no such line
     * names are then set from their files ({@link #seedIfPending}), except those changed since
     * the starting point of the startup reconciliation, which compares them with the outbox.
     */
    private void ensureLoaded(State st) {
        if (st.loaded) {
            return;
        }
        st.loaded = true;
        Path dir = outboxDir();
        TreeMap<YearMonth, Path> files = new TreeMap<>();
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.jsonl")) {
                for (Path p : stream) {
                    Path fileName = p.getFileName();
                    YearMonth m = fileName == null ? null : FileStore.monthOfFileName(fileName.toString());
                    if (m != null) {
                        files.put(m, p);
                    }
                }
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Could not list the record export outbox: {0}", e.getClass().getName());
                return;
            }
        }
        for (Map.Entry<YearMonth, Path> f : files.entrySet()) {
            readLines(f.getValue(), (offset, text) -> {
                Map<String, Object> line;
                try {
                    line = ExportJson.parseObject(text);
                } catch (IllegalArgumentException e) {
                    return;
                }
                if (line.get("at") instanceof String) {
                    try {
                        Instant at = Instant.parse((String) line.get("at"));
                        if (st.newestLineAt == null || at.isAfter(st.newestLineAt)) {
                            st.newestLineAt = at;
                        }
                    } catch (RuntimeException e) {
                        // not a time; ignored
                    }
                }
                if ("capture".equals(line.get("mark"))) {
                    st.last.clear(); // capture started again: nothing exported before counts
                    return;
                }
                Object entity = line.get("entity");
                Object key = line.get("key");
                Object hash = line.get("hash");
                if (!(entity instanceof String) || !(key instanceof String) || !(hash instanceof String)) {
                    return;
                }
                String status = null;
                Object transition = line.get("transition");
                if (transition instanceof Map) {
                    Object to = ((Map<?, ?>) transition).get("to");
                    status = to instanceof String ? (String) to : null;
                }
                st.last.put(entity + "/" + key, new Last(status, (String) hash, f.getKey(), offset,
                        "DELETE".equals(line.get("op"))));
            });
        }
        // security-42 S-42-08: an entity retention has deleted since its last outbox line is not
        // kept. An activation state is, even without its file: reconciliation sends its DELETE.
        st.last.keySet().removeIf(this::deletedByRetention);
        // A file changed since the startup reconciliation's starting point is left to it, which
        // compares it with the outbox: a change whose line was lost is sent, not taken as exported.
        st.seedBefore = st.newestLineAt == null ? null : st.newestLineAt.minus(RECONCILE_SLACK);
        st.seedGeneration++;
        st.seedPending = true;
    }

    /**
     * Sets the map from the entity files (design section 5, SG-D89-07) when capture started or the
     * outbox was read: each entity no outbox line names gets its status and hash as its file has
     * them, with no position. An entity whose save is in progress, or whose line is still to be
     * reconciled, is left alone: its own line follows. Called with no lock held (a save calls it
     * before it takes its file's lock, so it waits for a pass in progress); reads one file at a time.
     */
    private void seedIfPending(State st) {
        if (!st.seedPending || !st.capturing) {
            return;
        }
        st.seedLock.lock();
        try {
            Instant before;
            int generation;
            outboxLock.lock();
            try {
                if (!st.seedPending) {
                    return;
                }
                before = st.seedBefore;
                generation = st.seedGeneration;
            } finally {
                outboxLock.unlock();
            }
            try {
                delegate.forEachEntity(before, entity -> seed(st, entity, generation));
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Could not read the entities when record export capture started: {0}",
                        e.getClass().getName());
            }
            outboxLock.lock();
            try {
                if (st.seedGeneration == generation) {
                    st.seedPending = false;
                }
            } finally {
                outboxLock.unlock();
            }
        } finally {
            st.seedLock.unlock();
        }
    }

    private void seed(State st, Object entity, int generation) {
        String ref = ExportFields.entityName(entity.getClass()) + "/" + keyOf(entity);
        if (st.inFlight.contains(ref) || st.unreconciled.contains(ref)) {
            return;
        }
        AfterImage image = afterImage(entity, "UPSERT");
        outboxLock.lock();
        try {
            // Checked again after the read: a save that wrote the file meanwhile is in flight or has its line.
            if (st.seedGeneration == generation && !st.inFlight.contains(ref) && !st.unreconciled.contains(ref)) {
                st.last.putIfAbsent(ref, new Last(statusOf(entity), image.hash(), null, 0, false));
            }
        } finally {
            outboxLock.unlock();
        }
    }

    /** Reads the outbox and sets the map from the files, if not done yet, before a save takes its file's lock. */
    private void prepare(State st) {
        if (st.seedPending || !st.loaded) {
            outboxLock.lock();
            try {
                ensureLoaded(st);
            } finally {
                outboxLock.unlock();
            }
            seedIfPending(st);
        }
    }

    /** Whether {@code ref} names a request, grant or incident whose file is gone. */
    private boolean deletedByRetention(String ref) {
        int slash = ref.indexOf('/');
        Class<?> type = slash < 0 ? null : ENTITY_TYPES.get(ref.substring(0, slash));
        if (type == null || type == ActivationState.class) {
            return false;
        }
        Path file = delegate.entityFile(type, ref.substring(slash + 1));
        return file == null || !Files.exists(file);
    }

    /** One complete line of a JSONL file and the byte offset it starts at. */
    @FunctionalInterface
    public interface LineConsumer {
        void accept(long offset, String line);
    }

    /**
     * Reads every complete line (one that ends with a line break) of {@code file}, without the
     * break. A line longer than {@link #MAX_LINE_BYTES} is skipped without being held, as every
     * reader skips it (SPEC 4), and the skips are logged once.
     */
    public static void readLines(Path file, LineConsumer consumer) {
        int skipped = 0;
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            java.io.ByteArrayOutputStream current = new java.io.ByteArrayOutputStream();
            long offset = 0;
            long lineStart = 0;
            long length = 0;
            int n;
            while ((n = in.read(buffer)) > 0) {
                for (int i = 0; i < n; i++) {
                    byte b = buffer[i];
                    offset++;
                    if (b == '\n') {
                        if (length > MAX_LINE_BYTES) {
                            skipped++;
                        } else {
                            byte[] bytes = current.toByteArray();
                            int len = bytes.length;
                            if (len > 0 && bytes[len - 1] == '\r') {
                                len--;
                            }
                            String text = new String(bytes, 0, len, StandardCharsets.UTF_8);
                            if (!text.isBlank()) {
                                consumer.accept(lineStart, text);
                            }
                        }
                        current.reset();
                        length = 0;
                        lineStart = offset;
                    } else {
                        length++;
                        if (length <= MAX_LINE_BYTES) {
                            current.write(b);
                        } else if (current.size() > 0) {
                            current.reset(); // too long: nothing of it is held
                        }
                    }
                }
            }
        } catch (NoSuchFileException e) {
            // gone (retention); nothing to read
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Could not read {0}: {1}", new Object[] {file.getFileName(), e.getClass().getName()});
        }
        if (skipped > 0) {
            LOGGER.log(Level.WARNING, "Skipped {0} line(s) longer than {1} bytes in {2}", new Object[] {
                Integer.toString(skipped), Integer.toString(MAX_LINE_BYTES), file.getFileName()});
        }
    }

    // ------------------------------------------------------------------ reconciliation

    /**
     * The startup reconciliation (design section 5): every entity whose file changed at or after
     * the newest outbox line (less a small slack) is compared with what the outbox last exported;
     * a difference is appended with {@code recovered: true}. Also the activation states the outbox
     * still names whose file is gone. Runs once per session, and only while a target exists.
     */
    public void reconcileAtStartup() {
        State st = state();
        if (!st.capturing) {
            return;
        }
        Instant since;
        Map<String, Last> snapshot;
        outboxLock.lock();
        try {
            if (st.reconciledAtStartup) {
                return;
            }
            st.reconciledAtStartup = true;
            ensureLoaded(st);
        } finally {
            outboxLock.unlock();
        }
        seedIfPending(st);
        outboxLock.lock();
        try {
            if (st.newestLineAt == null) {
                return;
            }
            since = st.newestLineAt.minus(RECONCILE_SLACK);
            snapshot = new HashMap<>(st.last);
        } finally {
            outboxLock.unlock();
        }
        for (Object entity : delegate.entitiesModifiedSince(since)) {
            st.unreconciled.add(ExportFields.entityName(entity.getClass()) + "/" + keyOf(entity));
        }
        String prefix = ExportFields.entityName(ActivationState.class) + "/";
        for (Map.Entry<String, Last> e : snapshot.entrySet()) {
            if (e.getKey().startsWith(prefix) && !e.getValue().deleted()) {
                st.unreconciled.add(e.getKey());
            }
        }
        reconcilePending();
    }

    /** Reconciles the entities whose outbox line could not be written (or that startup found changed). */
    public void reconcilePending() {
        State st = state();
        if (!st.capturing) {
            st.unreconciled.clear();
            return;
        }
        seedIfPending(st);
        for (String ref : new ArrayList<>(st.unreconciled)) {
            int slash = ref.indexOf('/');
            Class<?> type = ENTITY_TYPES.get(ref.substring(0, slash));
            String key = ref.substring(slash + 1);
            if (type == null) {
                st.unreconciled.remove(ref);
                continue;
            }
            Path file = delegate.entityFile(type, key);
            if (file == null) {
                st.unreconciled.remove(ref);
                continue;
            }
            ReentrantLock lock = delegate.writeLockOf(file);
            lock.lock();
            try {
                Object entity;
                try {
                    entity = load(type, key);
                } catch (RuntimeException e) {
                    LOGGER.log(Level.FINE, "Could not load {0} for reconciliation: {1}", new Object[] {ref, e.getClass().getName()});
                    continue;
                }
                if (entity == null) {
                    if (type == ActivationState.class) {
                        capture(st, type, key, null, "DELETE", true, null);
                    } else {
                        st.unreconciled.remove(ref);
                    }
                } else {
                    capture(st, type, key, entity, "UPSERT", true, null);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    @CheckForNull
    private Object load(Class<?> type, String key) {
        if (type == RunRequest.class) {
            return delegate.loadRunRequest(key);
        }
        if (type == GrantRequest.class) {
            return delegate.loadGrantRequest(key);
        }
        if (type == Grant.class) {
            return delegate.loadGrant(key);
        }
        if (type == ActivationRequest.class) {
            return delegate.loadActivationRequest(key);
        }
        if (type == ActivationState.class) {
            return delegate.loadActivationState(key);
        }
        if (type == Incident.class) {
            return delegate.loadIncident(key);
        }
        return null;
    }

    /** The outbox position of an entity's last line, or {@code null} (for retention's hold). */
    @CheckForNull
    private Last lastLine(State st, String ref) {
        outboxLock.lock();
        try {
            ensureLoaded(st);
            return st.last.get(ref);
        } finally {
            outboxLock.unlock();
        }
    }

    /**
     * The incidents {@code month} holds, each as where its last outbox line starts (design section
     * 10 "Incidents": an incident is deleted with its month, so a month holding one a target has
     * not acknowledged is held).
     */
    public List<LastLine> incidentLinesOf(YearMonth month) {
        List<String> ids = delegate.incidentIdsOf(month);
        List<LastLine> out = new ArrayList<>(ids.size());
        if (ids.isEmpty()) {
            return out;
        }
        State st = state();
        String prefix = ExportFields.entityName(Incident.class) + "/";
        outboxLock.lock();
        try {
            ensureLoaded(st);
            for (String id : ids) {
                Last l = st.last.get(prefix + id);
                out.add(l == null ? new LastLine(null, 0) : new LastLine(l.month(), l.offset()));
            }
        } finally {
            outboxLock.unlock();
        }
        return out;
    }

    // ------------------------------------------------------------------ Store: entity saves (OUTBOX)

    @Override
    public void saveRunRequest(RunRequest request) {
        saveEntity(RunRequest.class, request.getId(), request, () -> delegate.saveRunRequest(request));
    }

    @Override
    public void saveNewRunRequest(RunRequest request, List<ParameterValue> values) {
        saveEntity(RunRequest.class, request.getId(), request, () -> delegate.saveNewRunRequest(request, values));
    }

    @Override
    public void saveGrantRequest(GrantRequest request) {
        saveEntity(GrantRequest.class, request.getId(), request, () -> delegate.saveGrantRequest(request));
    }

    @Override
    public void saveGrant(Grant grant) {
        saveEntity(Grant.class, grant.getId(), grant, () -> delegate.saveGrant(grant));
    }

    @Override
    public void saveActivationRequest(ActivationRequest request) {
        saveEntity(ActivationRequest.class, request.getId(), request, () -> delegate.saveActivationRequest(request));
    }

    @Override
    public void saveActivationState(ActivationState activationState) {
        saveEntity(ActivationState.class, activationState.getJobFullName(), activationState,
                () -> delegate.saveActivationState(activationState));
    }

    @Override
    public boolean deleteActivationState(String jobFullName) {
        State st = state();
        Path file = st.capturing ? delegate.entityFile(ActivationState.class, jobFullName) : null;
        if (file == null) {
            return delegate.deleteActivationState(jobFullName);
        }
        prepare(st);
        ReentrantLock lock = delegate.writeLockOf(file);
        String ref = ExportFields.entityName(ActivationState.class) + "/" + jobFullName;
        boolean deleted = false;
        lock.lock();
        try {
            st.inFlight.add(ref);
            deleted = delegate.deleteActivationState(jobFullName);
            if (deleted) {
                capture(st, ActivationState.class, jobFullName, null, "DELETE", false, null);
            }
        } finally {
            lock.unlock();
            st.inFlight.remove(ref);
        }
        afterCapture(st);
        return deleted;
    }

    @Override
    public void createIncident(Incident incident) {
        saveEntity(Incident.class, incident.getId(), incident, () -> delegate.createIncident(incident));
    }

    @Override
    public void saveIncident(Incident incident) {
        saveEntity(Incident.class, incident.getId(), incident, () -> delegate.saveIncident(incident));
    }

    // ------------------------------------------------------------------ Store: streams (STREAM)

    @Override
    public void appendRunRecord(RunRecord record) {
        delegate.appendRunRecord(record);
        written();
    }

    @Override
    public void appendChangeRecord(ChangeRecord record) {
        delegate.appendChangeRecord(record);
        written();
    }

    // ------------------------------------------------------------------ Store: retention with the hold

    @Override
    public RetentionResult deleteClosedEntitiesBefore(Instant cutoff) {
        State st = state();
        Hold hold = st.hold;
        if (hold == null) {
            return delegate.deleteClosedEntitiesBefore(cutoff, ref -> false, ref -> forget(st, ref));
        }
        // Each kept entity is counted for every target that keeps it, so Manage Jenkins can name
        // the target also when no month is held (design section 10, SG-D89-11).
        Map<String, Integer> held = new TreeMap<>();
        RetentionResult result = delegate.deleteClosedEntitiesBefore(cutoff, ref -> {
            Last l = lastLine(st, ref);
            Set<String> holders = hold.holders(l == null ? null : l.month(), l == null ? 0 : l.offset());
            for (String name : holders) {
                held.merge(name, 1, Integer::sum);
            }
            return !holders.isEmpty();
        }, ref -> forget(st, ref));
        hold.closedEntitiesHeld(held);
        return result;
    }

    /**
     * Retention deleted the entity {@code ref} ({@code <entity>/<key>}): what the outbox last
     * exported of it is no longer needed (security-42 S-42-08). Deletes by retention are not
     * exported (design section 10), and an id is never used again.
     */
    private void forget(State st, String ref) {
        outboxLock.lock();
        try {
            st.last.remove(ref);
        } finally {
            outboxLock.unlock();
        }
        st.unreconciled.remove(ref);
    }

    // ------------------------------------------------------------------ Store: never exported

    @Override
    public void warmUp() {
        delegate.warmUp();
    }

    @Override
    public RunRequest loadRunRequest(String id) {
        return delegate.loadRunRequest(id);
    }

    @Override
    public List<ParameterValue> loadRunRequestValues(String id) {
        return delegate.loadRunRequestValues(id);
    }

    @Override
    public void deleteRunRequestValues(String id) {
        delegate.deleteRunRequestValues(id);
    }

    @Override
    public List<RunRequest> listRunRequests() {
        return delegate.listRunRequests();
    }

    @Override
    public List<RunRequest> listOpenRunRequests() {
        return delegate.listOpenRunRequests();
    }

    @Override
    public List<RunRequest> listOpenRunRequests(Consumer<String> unreadable) {
        return delegate.listOpenRunRequests(unreadable);
    }

    @Override
    public List<RequestSummary> listRunRequestSummaries() {
        return delegate.listRunRequestSummaries();
    }

    @Override
    public boolean hasRunRequestBy(String user) {
        return delegate.hasRunRequestBy(user);
    }

    @Override
    public GrantRequest loadGrantRequest(String id) {
        return delegate.loadGrantRequest(id);
    }

    @Override
    public List<GrantRequest> listGrantRequests() {
        return delegate.listGrantRequests();
    }

    @Override
    public List<GrantRequest> listOpenGrantRequests() {
        return delegate.listOpenGrantRequests();
    }

    @Override
    public Grant loadGrant(String id) {
        return delegate.loadGrant(id);
    }

    @Override
    public List<Grant> listGrants() {
        return delegate.listGrants();
    }

    @Override
    public ActivationRequest loadActivationRequest(String id) {
        return delegate.loadActivationRequest(id);
    }

    @Override
    public List<ActivationRequest> listActivationRequests() {
        return delegate.listActivationRequests();
    }

    @Override
    public List<ActivationRequest> listOpenActivationRequests() {
        return delegate.listOpenActivationRequests();
    }

    @Override
    public List<ActivationRequest> listOpenActivationRequests(Consumer<String> unreadable) {
        return delegate.listOpenActivationRequests(unreadable);
    }

    @Override
    public boolean hasActivationRequestBy(String user) {
        return delegate.hasActivationRequestBy(user);
    }

    @Override
    public ActivationState loadActivationState(String jobFullName) {
        return delegate.loadActivationState(jobFullName);
    }

    @Override
    public List<ActivationState> listActivationStates() {
        return delegate.listActivationStates();
    }

    @Override
    public boolean isSameActivationFile(String oldFullName, String newFullName) {
        return delegate.isSameActivationFile(oldFullName, newFullName);
    }

    @Override
    public void matchActivationFileCase(String jobFullName) {
        delegate.matchActivationFileCase(jobFullName);
    }

    @Override
    public boolean isActivationSchemaMarked() {
        return delegate.isActivationSchemaMarked();
    }

    @Override
    public void markActivationSchema() {
        delegate.markActivationSchema();
    }

    @Override
    public void saveConfigSnapshot(String itemFullName, String xml) {
        delegate.saveConfigSnapshot(itemFullName, xml);
    }

    @Override
    public String loadConfigSnapshot(String itemFullName) {
        return delegate.loadConfigSnapshot(itemFullName);
    }

    @Override
    public boolean hasConfigSnapshot(String itemFullName) {
        return delegate.hasConfigSnapshot(itemFullName);
    }

    @Override
    public void deleteConfigSnapshot(String itemFullName) {
        delegate.deleteConfigSnapshot(itemFullName);
    }

    @Override
    public List<RunRecord> listRunRecords(YearMonth month) {
        return delegate.listRunRecords(month);
    }

    @Override
    public RecordPage<RunRecord> pageRunRecords(Collection<YearMonth> months, Period period,
                                                Predicate<? super RunRecord> filter, int offset, int limit, int maxScanned) {
        return delegate.pageRunRecords(months, period, filter, offset, limit, maxScanned);
    }

    @Override
    public RunMonthStats runMonthStats(YearMonth month) {
        return delegate.runMonthStats(month);
    }

    @Override
    public List<ChangeRecord> listChangeRecords(YearMonth month) {
        return delegate.listChangeRecords(month);
    }

    @Override
    public RecordPage<ChangeRecord> pageChangeRecords(Collection<YearMonth> months, Predicate<? super ChangeRecord> filter,
                                                      int offset, int limit, int maxScanned) {
        return delegate.pageChangeRecords(months, filter, offset, limit, maxScanned);
    }

    @Override
    public RecordPage<ChangeRecord> pageChangeRecords(Collection<YearMonth> months, Period period,
                                                      Predicate<? super ChangeRecord> filter, int offset, int limit, int maxScanned) {
        return delegate.pageChangeRecords(months, period, filter, offset, limit, maxScanned);
    }

    @Override
    public RecordPage<ChangeRecord> grantRevokeRecordsSince(Instant since, Set<String> grantIds,
                                                            Predicate<? super ChangeRecord> filter) {
        return delegate.grantRevokeRecordsSince(since, grantIds, filter);
    }

    @Override
    public Incident loadIncident(String id) {
        return delegate.loadIncident(id);
    }

    @Override
    public List<Incident> listIncidents(YearMonth month) {
        return delegate.listIncidents(month);
    }

    @Override
    public RecordPage<Incident> pageIncidents(Collection<YearMonth> months, Period period,
                                              Predicate<? super IncidentSummary> indexFilter, Predicate<? super Incident> filter,
                                              int offset, int limit, int maxScanned) {
        return delegate.pageIncidents(months, period, indexFilter, filter, offset, limit, maxScanned);
    }

    @Override
    public List<YearMonth> listStoredMonths() {
        return delegate.listStoredMonths();
    }

    @Override
    public List<YearMonth> listStoredMonths(Period period) {
        return delegate.listStoredMonths(period);
    }

    @Override
    public boolean deleteMonth(YearMonth month) {
        State st = state();
        String incident = ExportFields.entityName(Incident.class) + "/";
        return delegate.deleteMonth(month, id -> forget(st, incident + id));
    }

}
