package io.jenkins.plugins.batchcontrol;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import hudson.ExtensionList;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.Result;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Grant;
import io.jenkins.plugins.batchcontrol.model.GrantAction;
import io.jenkins.plugins.batchcontrol.model.GrantScope;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.ops.IncidentService;
import io.jenkins.plugins.batchcontrol.ops.RetentionPeriodicWork;
import io.jenkins.plugins.batchcontrol.ops.export.DatabaseExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.ExportCategory;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.ExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import io.jenkins.plugins.batchcontrol.ops.export.WebhookExportTarget;
import io.jenkins.plugins.batchcontrol.policy.GrantRequestService;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import io.jenkins.plugins.batchcontrol.model.CauseType;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.store.Store;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.casc.yaml.YamlSource;
import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.UnaryOperator;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Shared fixtures for the D-89 record export rows (SPEC item 14, the nine acceptance lines ending
 * "(D-89)"; matrix rows T-14-01 .. T-14-63, note 408): the timing knobs, the two kinds of target,
 * a loopback webhook receiver that records which batches it acknowledged, readers for the event
 * JSON of design section 6, the users and the workload every row uses, and the store paths of
 * design section 4. The PostgreSQL side (embedded server, TCP proxy, table readers) is in
 * {@link ExportDatabaseFixtures}, so a class that never starts a database never loads it.
 *
 * <p><b>Names.</b> Classes, methods, form and JCasC field names, URLs and system properties are the
 * frozen D-89 contract (the scratchpad {@code export-contract.md}); constructors and the few calls
 * the contract does not name are the "Expected API" of the test-author report.
 *
 * <p><b>Barriers.</b> Within one stream the order of events is exact (design section 7). A row that
 * shows something was <em>not</em> sent first waits for a later event of the same stream to be
 * acknowledged and for {@code ExportStatus#isCaughtUp()}, never for a fixed time.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 4-11 and 15,
 * and the frozen D-89 contract; no src/main knowledge.
 */
final class ExportFixtures {

    /** Prefix of the exporter's timing knobs (contract section 6). */
    static final String EXPORTER = "io.jenkins.plugins.batchcontrol.ops.export.RecordExporter.";

    /** How long a row waits for something it expects to happen. */
    static final long WAIT_MS = 30_000;

    static final String DATABASE_TYPE = "io.jenkins.plugins.batchcontrol.ops.export.DatabaseExportTarget";
    static final String WEBHOOK_TYPE = "io.jenkins.plugins.batchcontrol.ops.export.WebhookExportTarget";

    /** The Batch Control configuration page, which holds the "Record export" entry (design section 8). */
    static final String CONFIG_PAGE = "manage/batch-control-configuration/";

    /** {@code <stream>/<YYYY-MM>/<12-digit offset>-<8 hex>} (design section 6). */
    static final Pattern STREAM_EVENT_ID = Pattern.compile("(runs|changes|entities)/([0-9]{4}-[0-9]{2})/([0-9]{12})-([0-9a-f]{8})");

    /** {@code snapshot/<entity>/<key>/<hash>} (design section 6). */
    static final Pattern SNAPSHOT_EVENT_ID = Pattern.compile("snapshot/([A-Za-z]+)/(.+)/([0-9a-f]+)");

    private ExportFixtures() {
        // utility class
    }

    // ------------------------------------------------------------------ timing knobs

    /** Sets system properties for a class or a row and restores the previous values afterwards. */
    static final class Tunables {
        private final Map<String, String> previous = new LinkedHashMap<>();

        Tunables set(String key, String value) {
            if (!previous.containsKey(key)) {
                previous.put(key, System.getProperty(key));
            }
            System.setProperty(key, value);
            return this;
        }

        /** A knob of {@code RecordExporter} (contract section 6). */
        Tunables exporter(String name, String value) {
            return set(EXPORTER + name, value);
        }

        /** A knob of D-88's {@code WebhookPoster}, which the webhook kind reuses (design section 7). */
        Tunables poster(String name, String value) {
            return set(ChannelFixtures.TUNABLE + name, value);
        }

        /**
         * The knobs most rows use: retries after 100, 200 and 400 ms (the last repeats), a 100 ms poll,
         * batches of 100, connect 2 s and request 5 s for the webhook kind.
         */
        Tunables fast() {
            return exporter("retryDelaysMillis", "100,200,400").exporter("pollMillis", "100").exporter("batchSize", "100")
                    .poster("connectTimeoutSeconds", "2").poster("requestTimeoutSeconds", "5");
        }

        void restore() {
            for (Map.Entry<String, String> e : previous.entrySet()) {
                if (e.getValue() == null) {
                    System.clearProperty(e.getKey());
                } else {
                    System.setProperty(e.getKey(), e.getValue());
                }
            }
            previous.clear();
        }
    }

    // ------------------------------------------------------------------ targets

    /** A webhook target with the default start point (everything retained), all categories, no diffs, enabled. */
    static WebhookExportTarget webhook(String name, String urlCredentialsId, String signingCredentialsId) {
        return new WebhookExportTarget(name, urlCredentialsId, signingCredentialsId);
    }

    /** A database target without TLS ({@code DISABLE}, allowed to a loopback address only). */
    static DatabaseExportTarget database(String name, String host, int port, String database, String schema, String credentialsId) {
        DatabaseExportTarget t = new DatabaseExportTarget(name, host, database, credentialsId);
        t.setPort(port);
        t.setSchema(schema);
        t.setTlsMode(TlsMode.DISABLE);
        return t;
    }

    static <T extends ExportTarget> T startingAt(T target, StartPoint point, String month) {
        target.setStartPoint(point);
        target.setStartMonth(month);
        return target;
    }

    static <T extends ExportTarget> T only(T target, ExportCategory... categories) {
        target.setCategories(new ArrayList<>(Arrays.asList(categories)));
        return target;
    }

    static <T extends ExportTarget> T paused(T target) {
        target.setEnabled(false);
        return target;
    }

    static <T extends ExportTarget> T withDiffs(T target) {
        target.setIncludeDiffs(true);
        return target;
    }

    /**
     * Installs the target list the way a save does ({@code setExportTargets} and {@code save()}: the
     * save that adds a target applies its start point, design section 9) and asserts that the
     * stored list is the installed one.
     */
    static void install(ExportTarget... targets) throws IOException {
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setExportTargets(new ArrayList<>(Arrays.asList(targets)));
        cfg.save();
        List<String> expected = Arrays.stream(targets).map(ExportFixtures::describe).collect(Collectors.toList());
        assertEquals(expected, stored(), "fixture: the stored target list must be the installed one");
    }

    /** One line per target with every configured value, for exact comparisons. */
    static String describe(ExportTarget t) {
        List<String> categories = new ArrayList<>();
        for (ExportCategory c : t.getCategories()) {
            categories.add(c.name());
        }
        StringBuilder sb = new StringBuilder(t.getClass().getName())
                .append("|name=").append(t.getName())
                .append("|categories=").append(new TreeSet<>(categories))
                .append("|includeDiffs=").append(t.isIncludeDiffs())
                .append("|startPoint=").append(t.getStartPoint())
                .append("|startMonth=").append(nz(t.getStartMonth()))
                .append("|enabled=").append(t.isEnabled());
        if (t instanceof DatabaseExportTarget) {
            DatabaseExportTarget d = (DatabaseExportTarget) t;
            sb.append("|host=").append(d.getHost()).append("|port=").append(d.getPort()).append("|database=").append(d.getDatabase())
                    .append("|schema=").append(d.getSchema()).append("|tlsMode=").append(d.getTlsMode())
                    .append("|credentialsId=").append(d.getCredentialsId());
        }
        if (t instanceof WebhookExportTarget) {
            WebhookExportTarget w = (WebhookExportTarget) t;
            sb.append("|credentialsId=").append(w.getCredentialsId()).append("|signingCredentialsId=").append(nz(w.getSigningCredentialsId()));
        }
        return sb.toString();
    }

    static List<String> stored() {
        List<ExportTarget> targets = BatchControlGlobalConfiguration.get().getExportTargets();
        assertNotNull(targets, "getExportTargets() must never be null");
        return targets.stream().map(ExportFixtures::describe).collect(Collectors.toList());
    }

    static List<String> storedNames() {
        return BatchControlGlobalConfiguration.get().getExportTargets().stream().map(ExportTarget::getName).collect(Collectors.toList());
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // ------------------------------------------------------------------ status and waiting

    static ExportStatus status(String targetName) {
        ExportStatus s = RecordExporter.get().status(targetName);
        assertNotNull(s, "RecordExporter.status(" + targetName + ") must never be null for a configured target");
        return s;
    }

    static String describe(ExportStatus s) {
        return s.getKind() + " failuresInARow=" + s.getFailuresInARow() + " lastFailure=" + s.getLastFailure() + " failingSince="
                + s.getFailingSince() + " lastDeliveredAt=" + s.getLastDeliveredAt() + " caughtUp=" + s.isCaughtUp() + " held="
                + s.getHeldMonths() + " positionLostFrom=" + s.getPositionLostFrom();
    }

    // ------------------------------------------------------------------ contract section 11 (frozen 2026-12-21)

    /** One mebibyte: the SPEC 4 line limit and the webhook body limit of design section 7. */
    static final int MIB = 1024 * 1024;

    /**
     * {@code RecordExporter.get().heldEntities()} of contract section 11: target name to the number
     * of closed entities (incidents included) that retention is holding for it. Called by
     * reflection only so that the rows of note 412 compile before core-dev adds the method; a
     * missing method fails the row with the contract's name and never passes it. Replace with a
     * direct call once the method exists.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Integer> heldEntities() {
        try {
            Object held = RecordExporter.class.getMethod("heldEntities").invoke(RecordExporter.get());
            assertNotNull(held, "contract section 11: heldEntities() is never null");
            return (Map<String, Integer>) held;
        } catch (NoSuchMethodException e) {
            fail("contract section 11: RecordExporter#heldEntities() -> Map<String, Integer> must exist (SG-D89-11)");
            return Collections.emptyMap();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("RecordExporter#heldEntities() failed", e);
        }
    }

    /**
     * {@code ExportStatus#getSkippedLines()} of contract section 11: the stream and outbox lines
     * above 1 MiB this target skipped since start (SPEC 4). Called by reflection only, as
     * {@link #heldEntities()}.
     */
    static long skippedLines(ExportStatus s) {
        try {
            Object skipped = ExportStatus.class.getMethod("getSkippedLines").invoke(s);
            assertNotNull(skipped, "contract section 11: getSkippedLines() is a number");
            return ((Number) skipped).longValue();
        } catch (NoSuchMethodException e) {
            fail("contract section 11: ExportStatus#getSkippedLines() -> long must exist (SG-D89-09)");
            return -1;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("ExportStatus#getSkippedLines() failed", e);
        }
    }

    /** Polls every 50 ms until {@code condition} holds or {@link #WAIT_MS} passes. */
    static void eventually(String what, BooleanSupplier condition) throws InterruptedException {
        eventually(what, WAIT_MS, condition);
    }

    static void eventually(String what, long timeoutMs, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail(what + " did not happen within " + timeoutMs + " ms");
            }
            Thread.sleep(50); // polling with a deadline
        }
    }

    /** Waits until the target has every cursor at the end of its file and no snapshot pass running. */
    static void awaitCaughtUp(String targetName) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (!status(targetName).isCaughtUp()) {
            if (System.currentTimeMillis() > deadline) {
                fail("target " + targetName + " did not catch up within " + WAIT_MS + " ms: " + describe(status(targetName)));
            }
            Thread.sleep(50); // polling with a deadline
        }
    }

    static void awaitKind(String targetName, ExportStatus.Kind kind) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (status(targetName).getKind() != kind) {
            if (System.currentTimeMillis() > deadline) {
                fail("target " + targetName + " did not reach " + kind + " within " + WAIT_MS + " ms: " + describe(status(targetName)));
            }
            Thread.sleep(50); // polling with a deadline
        }
    }

    // ------------------------------------------------------------------ the webhook receiver

    /** One POST the receiver saw, with the status it answered (0 while held). */
    static final class Delivery {
        final String method;
        final String uri;
        final Map<String, List<String>> headers;
        final byte[] body;
        final long atMillis;
        volatile int status;

        Delivery(String method, String uri, Map<String, List<String>> headers, byte[] body) {
            this.method = method;
            this.uri = uri;
            this.headers = headers;
            this.body = body;
            this.atMillis = System.currentTimeMillis();
        }

        String header(String name) {
            List<String> values = headers.get(name);
            return values == null || values.isEmpty() ? null : values.get(0);
        }

        String body() {
            return new String(body, StandardCharsets.UTF_8);
        }

        Map<String, Object> json() {
            return ChannelFixtures.Json.object(body());
        }

        /** The {@code events} array of the body (design section 6). */
        List<Map<String, Object>> events() {
            return eventsOf(json());
        }

        boolean acknowledged() {
            return status >= 200 && status < 300;
        }

        @Override
        public String toString() {
            String b = body();
            return method + " " + uri + " -> " + status + " " + (b.length() > 400 ? b.substring(0, 400) + "..." : b);
        }
    }

    /**
     * A JDK {@link HttpServer} on {@code 127.0.0.1:0}. Every target URL is
     * {@code http://127.0.0.1:<port>/export/<marker>} (loopback {@code http} is allowed). It answers
     * the next scripted status, else the current default (204), optionally with {@code Retry-After},
     * and can hold every request until {@link #release()} or {@link #close()}.
     */
    static final class Receiver implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
        private final Deque<Integer> script = new ConcurrentLinkedDeque<>();
        private volatile int status = 204;
        private volatile String retryAfter;
        private volatile CountDownLatch hold;
        private final CountDownLatch closed = new CountDownLatch(1);

        Receiver() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(pool);
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        String url(String marker) {
            return "http://127.0.0.1:" + port() + "/export/" + marker;
        }

        /** The default answer from now on. */
        void answer(int code) {
            this.status = code;
        }

        /** Answers for the next requests (any marker), in order; then the default applies. */
        void script(int... codes) {
            for (int c : codes) {
                script.add(c);
            }
        }

        /** A {@code Retry-After} header on every answer from now on (null: none). */
        void retryAfter(String value) {
            this.retryAfter = value;
        }

        /** Holds every request from now on until {@link #release()}. */
        void hold() {
            hold = new CountDownLatch(1);
        }

        void release() {
            CountDownLatch h = hold;
            hold = null;
            if (h != null) {
                h.countDown();
            }
        }

        private void handle(HttpExchange exchange) {
            try {
                byte[] body = exchange.getRequestBody().readAllBytes();
                Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                for (Map.Entry<String, List<String>> e : exchange.getRequestHeaders().entrySet()) {
                    headers.put(e.getKey(), new ArrayList<>(e.getValue()));
                }
                Delivery d = new Delivery(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        Collections.unmodifiableMap(headers), body);
                deliveries.add(d);
                CountDownLatch h = hold;
                if (h != null) {
                    while (!h.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        if (closed.getCount() == 0) {
                            return;
                        }
                    }
                }
                Integer scripted = script.poll();
                int code = scripted != null ? scripted : status;
                String ra = retryAfter;
                if (ra != null) {
                    exchange.getResponseHeaders().add("Retry-After", ra);
                }
                d.status = code; // recorded before the answer leaves, so an acknowledged batch is never missed by a row
                exchange.sendResponseHeaders(code, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                // the client gave up; nothing left to answer
            } finally {
                exchange.close();
            }
        }

        List<Delivery> all() {
            return new ArrayList<>(deliveries);
        }

        List<Delivery> to(String marker) {
            return deliveries.stream().filter(d -> d.uri.contains(marker)).collect(Collectors.toList());
        }

        /** Every event the receiver acknowledged (2xx) for {@code marker}, in delivery order. */
        List<Map<String, Object>> acknowledged(String marker) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Delivery d : to(marker)) {
                if (d.acknowledged()) {
                    out.addAll(d.events());
                }
            }
            return out;
        }

        /** Every event posted for {@code marker}, whatever the answer. */
        List<Map<String, Object>> sent(String marker) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Delivery d : to(marker)) {
                out.addAll(d.events());
            }
            return out;
        }

        /** Waits for the first acknowledged event for {@code marker} that matches {@code filter}. */
        Map<String, Object> awaitAcknowledged(String marker, String what, Predicate<Map<String, Object>> filter) throws InterruptedException {
            long deadline = System.currentTimeMillis() + WAIT_MS;
            while (true) {
                for (Map<String, Object> e : acknowledged(marker)) {
                    if (filter.test(e)) {
                        return e;
                    }
                }
                if (System.currentTimeMillis() > deadline) {
                    fail(what + ": no acknowledged event within " + WAIT_MS + " ms; the receiver saw " + summary(marker));
                }
                Thread.sleep(25); // polling with a deadline
            }
        }

        /** Waits until {@code marker} has at least {@code count} deliveries; returns them all. */
        List<Delivery> awaitDeliveries(String marker, int count) throws InterruptedException {
            return awaitDeliveries(marker, count, WAIT_MS);
        }

        List<Delivery> awaitDeliveries(String marker, int count, long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (to(marker).size() < count) {
                if (System.currentTimeMillis() > deadline) {
                    fail("expected " + count + " deliveries to " + marker + " within " + timeoutMs + " ms; the receiver saw "
                            + summary(marker));
                }
                Thread.sleep(25); // polling with a deadline
            }
            return to(marker);
        }

        String summary(String marker) {
            StringBuilder sb = new StringBuilder();
            for (Delivery d : to(marker)) {
                sb.append("\n  ").append(d.status).append(' ');
                try {
                    sb.append(d.events().stream().map(ExportFixtures::brief).collect(Collectors.toList()));
                } catch (AssertionError | RuntimeException e) {
                    sb.append(d);
                }
            }
            return sb.length() == 0 ? "nothing" : sb.toString();
        }

        @Override
        public void close() {
            closed.countDown();
            release();
            server.stop(0);
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ events (design section 6)

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> eventsOf(Map<String, Object> body) {
        Object events = body.get("events");
        assertTrue(events instanceof List, "the body must carry an events array: " + body);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object e : (List<Object>) events) {
            assertTrue(e instanceof Map, "every event must be an object: " + e);
            out.add((Map<String, Object>) e);
        }
        return out;
    }

    static String text(Map<String, Object> map, String key) {
        Object v = map == null ? null : map.get(key);
        return v == null ? null : String.valueOf(v);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Map<String, Object> map, String key) {
        Object v = map == null ? null : map.get(key);
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    static String eventId(Map<String, Object> e) {
        return text(e, "eventId");
    }

    static String entity(Map<String, Object> e) {
        return text(e, "entity");
    }

    static String key(Map<String, Object> e) {
        return text(e, "key");
    }

    static String op(Map<String, Object> e) {
        return text(e, "op");
    }

    static String category(Map<String, Object> e) {
        return text(e, "category");
    }

    static Map<String, Object> data(Map<String, Object> e) {
        return object(e, "data");
    }

    /** {@code transition.from}, or null when there is no transition or no from. */
    static String from(Map<String, Object> e) {
        return text(object(e, "transition"), "from");
    }

    static String to(Map<String, Object> e) {
        return text(object(e, "transition"), "to");
    }

    static boolean recovered(Map<String, Object> e) {
        return Boolean.TRUE.equals(e.get("recovered"));
    }

    /** An event about {@code entity} {@code key}. */
    static Predicate<Map<String, Object>> about(String entity, String key) {
        return e -> entity.equals(entity(e)) && key.equals(key(e));
    }

    /** A run record event for {@code runId} ({@code jobFullName#number}). */
    static Predicate<Map<String, Object>> run(String runId) {
        return about("runRecord", runId);
    }

    /** An event about {@code entity} {@code key} whose transition ends in {@code to}. */
    static Predicate<Map<String, Object>> transition(String entity, String key, String to) {
        return about(entity, key).and(e -> to.equals(ExportFixtures.to(e)));
    }

    static long count(List<Map<String, Object>> events, Predicate<Map<String, Object>> filter) {
        return events.stream().filter(filter).count();
    }

    static String brief(Map<String, Object> e) {
        return op(e) + " " + entity(e) + " " + key(e) + (object(e, "transition") != null ? " " + from(e) + "->" + to(e) : "")
                + (recovered(e) ? " recovered" : "") + " " + eventId(e);
    }

    static String briefAll(List<Map<String, Object>> events) {
        return events.stream().map(ExportFixtures::brief).collect(Collectors.joining("\n  ", "\n  ", ""));
    }

    // ------------------------------------------------------------------ hashing and signing

    /** The first 8 hex digits of the SHA-256 of {@code line} (UTF-8, without its line break): design section 6. */
    static String lineHash(String line) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(line.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest).substring(0, 8);
    }

    /** {@code sha256=<lowercase hex HMAC-SHA256(secret, timestamp + "." + body)>} (design section 7). */
    static String signature(String secret, String timestamp, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(body);
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal());
    }

    // ------------------------------------------------------------------ store paths (design section 4)

    static Path store() {
        return Jenkins.get().getRootDir().toPath().resolve("batch-control");
    }

    static Path exportDir() {
        return store().resolve("export");
    }

    static Path outboxDir() {
        return exportDir().resolve("outbox");
    }

    static Path outbox(YearMonth month) {
        return outboxDir().resolve(StoreDataFixtures.monthName(month) + ".jsonl");
    }

    /** The cursor file of a target whose name needs no encoding (every row uses such names). */
    static Path cursor(String targetName) {
        return exportDir().resolve("targets").resolve(targetName + ".xml");
    }

    static Path runs(YearMonth month) {
        return store().resolve("runs").resolve(StoreDataFixtures.monthName(month) + ".jsonl");
    }

    static Path changes(YearMonth month) {
        return store().resolve("changes").resolve(StoreDataFixtures.monthName(month) + ".jsonl");
    }

    /** An incident's file (ARCHITECTURE 5: {@code incidents/<id>.xml}). */
    static Path incidentFile(String id) {
        return store().resolve("incidents").resolve(id + ".xml");
    }

    static YearMonth thisMonth() {
        return YearMonth.now(BatchClock.clock());
    }

    /** The total size of every outbox month file (0 when there is no outbox). */
    static long outboxBytes() throws IOException {
        if (!Files.isDirectory(outboxDir())) {
            return 0;
        }
        long total = 0;
        try (Stream<Path> files = Files.list(outboxDir())) {
            for (Path p : (Iterable<Path>) files::iterator) {
                total += Files.size(p);
            }
        }
        return total;
    }

    /** The lines of a JSONL file with the byte offset each starts at. */
    static LinkedHashMap<Long, String> linesWithOffsets(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        LinkedHashMap<Long, String> out = new LinkedHashMap<>();
        int start = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '\n') {
                int end = i > start && bytes[i - 1] == '\r' ? i - 1 : i;
                out.put((long) start, new String(bytes, start, end - start, StandardCharsets.UTF_8));
                start = i + 1;
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ users and workload

    /**
     * Dummy realm and a mock strategy: {@code admin} (Overall/Administer), {@code manager}
     * (Overall/Read, Item/Read, BatchControl/Manage), {@code reader} (Overall/Read), {@code u1}
     * (request runs and permission windows, build), {@code a1} (approve), {@code viewer}
     * (ViewHistory). The approver list is [a1].
     */
    static void secure(JenkinsRule j) throws IOException {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.MANAGE).everywhere().to("manager")
                .grant(Jenkins.READ).everywhere().to("reader")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST,
                        BatchControlPermissions.REQUEST_GRANT).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.VIEW_HISTORY).everywhere().to("viewer"));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setApprovers(Arrays.asList("a1"));
        cfg.save();
    }

    static <T> T as(String user, Callable<T> action) throws Exception {
        try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
            return action.call();
        }
    }

    static void runControl(boolean on) throws IOException {
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(on);
        cfg.save();
    }

    static void changeControl(boolean on) throws IOException {
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setChangeControlEnabled(on);
        cfg.save();
    }

    /** A job that requires approval (run control must be on for a request). */
    static FreeStyleProject controlledJob(JenkinsRule j, String name) throws IOException {
        FreeStyleProject job = j.createFreeStyleProject(name);
        BatchControlFixtures.setBatchControl(job, new BatchControlJobProperty(true));
        return job;
    }

    /** u1's run request for {@code job}, designated to a1; returns its id. */
    static String runRequest(Job<?, ?> job, String reason) throws Exception {
        return as("u1", () -> RunRequestService.get().create(job, new LinkedHashMap<>(), reason, "a1").getId());
    }

    static void approve(String id) throws Exception {
        as("a1", () -> {
            RunRequestService.get().approve(id, "approved by the export row");
            return null;
        });
    }

    static void reject(String id) throws Exception {
        as("a1", () -> {
            RunRequestService.get().reject(id, "rejected by the export row");
            return null;
        });
    }

    static void cancel(String id) throws Exception {
        as("u1", () -> {
            RunRequestService.get().cancel(id);
            return null;
        });
    }

    /** u1's CONFIGURE window request on {@code itemFullName} (change control must be on); returns its id. */
    static String grantRequest(String itemFullName) throws Exception {
        return as("u1", () -> GrantRequestService.get().create(new GrantScope(GrantScope.Type.ITEM, itemFullName),
                List.of(GrantAction.CONFIGURE), 30, "export row window on " + itemFullName, "a1").getId());
    }

    static Grant approveGrant(String requestId) throws Exception {
        return as("a1", () -> GrantRequestService.get().approve(requestId, "window approved by the export row"));
    }

    /**
     * One successful build of {@code name} (created uncontrolled when missing); returns its run id.
     * A job created while run control is on starts not activated, and a cause-less build is
     * unattended (SPEC 6a, D-46), so such a job is activated first, as the administrator
     * ({@link BatchControlFixtures#activateAsAdmin}, matrix note 109).
     */
    static String build(JenkinsRule j, String name) throws Exception {
        FreeStyleProject job = j.jenkins.getItemByFullName(name, FreeStyleProject.class);
        if (job == null) {
            job = unattendedReady(BatchControlFixtures.uncontrolled(j.createFreeStyleProject(name)));
        }
        FreeStyleBuild b = j.buildAndAssertSuccess(job);
        j.waitUntilNoActivity(); // listeners that store the run record run when the build is finalized
        return name + "#" + b.getNumber();
    }

    private static FreeStyleProject unattendedReady(FreeStyleProject job) throws IOException {
        if (BatchControlGlobalConfiguration.get().isRunControlEnabled()) {
            BatchControlFixtures.activateAsAdmin(job);
        }
        return job;
    }

    /**
     * One failed build of a new uncontrolled job that prints {@code consoleLine} first; returns the
     * incident it opened (SPEC 11: FAILURE opens an incident). Run control must be on.
     */
    static Incident failingBuild(JenkinsRule j, String name, String consoleLine) throws Exception {
        assertTrue(BatchControlGlobalConfiguration.get().isRunControlEnabled(),
                "fixture: incidents are opened only while run control is on (SPEC 1: installing alone changes nothing)");
        FreeStyleProject job = unattendedReady(BatchControlFixtures.uncontrolled(j.createFreeStyleProject(name)));
        job.getBuildersList().add(new TestBuilder() {
            @Override
            public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
                listener.getLogger().println(consoleLine);
                return false;
            }
        });
        j.buildAndAssertStatus(Result.FAILURE, job);
        j.waitUntilNoActivity(); // the incident is opened when the run is finalized
        Incident incident = IncidentService.get().list(YearMonth.now(BatchClock.clock())).stream()
                .filter(i -> (name + "#1").equals(i.getRunId())).findFirst().orElse(null);
        assertNotNull(incident, "fixture: the failed run of " + name + " opens an incident");
        return incident;
    }

    static void acknowledgeIncident(String id) throws Exception {
        as("admin", () -> {
            IncidentService.get().acknowledge(id, "looking");
            return null;
        });
    }

    static void resolveIncident(String id) throws Exception {
        as("admin", () -> {
            IncidentService.get().resolve(id, "fixed");
            return null;
        });
    }

    static void retention() throws Exception {
        ExtensionList.lookupSingleton(RetentionPeriodicWork.class).doRun();
    }

    /** The CONFIG_CHANGE records of the current month. */
    static List<ChangeRecord> configChanges() {
        return FileStore.get().listChangeRecords(thisMonth()).stream()
                .filter(r -> r.getType() != null && "CONFIG_CHANGE".equals(r.getType().name()))
                .collect(Collectors.toList());
    }

    static String recordText(ChangeRecord r) {
        return r.getTarget() + " " + r.getDetail() + " " + r.getDiff();
    }

    // ------------------------------------------------------------------ HTTP

    /** {@code user}'s view of {@code path} with JavaScript off: status and raw content. */
    static WebResponse get(JenkinsRule j, String user, String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        if (user != null) {
            wc.login(user);
        }
        return wc.getPage(new WebRequest(new URL(j.getURL(), path), HttpMethod.GET)).getWebResponse();
    }

    /** The visible text of the administrator's {@code manage/} page, where administrative monitors show. */
    static String manageText(JenkinsRule j) throws Exception {
        WebResponse r = get(j, "admin", "manage/");
        assertEquals(200, r.getStatusCode(), "fixture: the administrator opens manage/");
        return RenameRefusalFixtures.visible(r.getContentAsString());
    }

    static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ the past (BatchClock, SPEC "no timer dependency")

    /** Noon UTC on the 15th of {@code month}: inside the month in every zone. */
    static Instant midMonth(YearMonth month) {
        return month.atDay(15).atTime(12, 0).toInstant(ZoneOffset.UTC);
    }

    /** Runs {@code action} with the plugin clock fixed in the middle of {@code month}, then restores it. */
    static <T> T at(YearMonth month, Callable<T> action) throws Exception {
        BatchClock.setForTest(Clock.fixed(midMonth(month), ZoneOffset.UTC));
        try {
            return action.call();
        } finally {
            BatchClock.reset();
        }
    }

    /** A run record of {@code job}#1 appended through {@code Store.get()} in {@code month}; returns its run id. */
    static String pastRun(String job, YearMonth month) throws Exception {
        return at(month, () -> {
            Store.get().appendRunRecord(new RunRecord(job + "#1", job, 1, CauseType.USER, "SUCCESS", midMonth(month), 1234L));
            return job + "#1";
        });
    }

    // ------------------------------------------------------------------ JCasC

    /** Applies a JCasC document. */
    static void casc(String yaml) throws Exception {
        ConfigurationAsCode.get().configureWith(YamlSource.of(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))));
    }

    /** {@code unclassified: batchControl: exportTargets:} with the given items ({@link #yamlItem}). */
    static String cascTargets(String... items) {
        StringBuilder sb = new StringBuilder("unclassified:\n  batchControl:\n    exportTargets:\n");
        for (String item : items) {
            sb.append(item);
        }
        return sb.toString();
    }

    /** One item of {@code exportTargets}: {@code - <symbol>:} with {@code key: value} pairs (values written as given). */
    static String yamlItem(String symbol, String... keyValues) {
        StringBuilder sb = new StringBuilder("      - ").append(symbol).append(":\n");
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            sb.append("          ").append(keyValues[i]).append(": ").append(keyValues[i + 1]).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ the configuration form

    /** The {@code exportTargets} items of a submitted form document (a single item may be sent as an object). */
    static List<JSONObject> exportItems(JSONObject form) {
        JSONObject holder = ChannelFixtures.holderOf(form, "exportTargets");
        List<JSONObject> out = new ArrayList<>();
        if (holder == null) {
            return out;
        }
        Object v = holder.get("exportTargets");
        if (v instanceof JSONObject) {
            out.add((JSONObject) v);
        } else if (v instanceof JSONArray) {
            for (Object e : (JSONArray) v) {
                if (e instanceof JSONObject) {
                    out.add((JSONObject) e);
                }
            }
        }
        return out;
    }

    /** Replaces (or adds next to {@code pendingTimeoutHours}) the {@code exportTargets} of a form document. */
    static JSONObject withExportTargets(JSONObject form, List<JSONObject> items) {
        JSONObject holder = ChannelFixtures.holderOf(form, "exportTargets");
        if (holder == null) {
            holder = ChannelFixtures.holderOf(form, "pendingTimeoutHours");
        }
        assertNotNull(holder, "fixture: the form document must carry pendingTimeoutHours: " + form);
        JSONArray array = new JSONArray();
        for (JSONObject item : items) {
            array.add(JSONObject.fromObject(item.toString()));
        }
        holder.put("exportTargets", array);
        return form;
    }

    static List<JSONObject> copies(List<JSONObject> items) {
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject item : items) {
            out.add(JSONObject.fromObject(item.toString()));
        }
        return out;
    }

    /** {@code user} saves the rendered Batch Control page with its form document rewritten; returns the tap and the answer. */
    static Saved crafted(JenkinsRule j, String user, UnaryOperator<JSONObject> rewrite) throws Exception {
        JenkinsRule.WebClient wc = ChannelFixtures.formClient(j, user);
        ChannelFixtures.FormJsonTap tap = new ChannelFixtures.FormJsonTap(wc);
        tap.rewrite = rewrite;
        org.htmlunit.Page answer = ChannelFixtures.submitSettings(j, ChannelFixtures.settingsForm(j, wc, CONFIG_PAGE));
        return new Saved(tap, answer);
    }

    /** The administrator's unchanged save of the Batch Control page; returns the export items it sent. */
    static List<JSONObject> adminFormTargets(JenkinsRule j) throws Exception {
        Saved saved = crafted(j, "admin", null);
        ChannelFixtures.assertSaved(saved.answer, "premise: the administrator's unchanged save goes through");
        assertTrue(!saved.tap.sent.isEmpty(), "premise: the page submits a form document");
        return exportItems(saved.tap.sent.get(saved.tap.sent.size() - 1));
    }

    /** A crafted save: what was sent and what the server answered. */
    static final class Saved {
        final ChannelFixtures.FormJsonTap tap;
        final org.htmlunit.Page answer;

        Saved(ChannelFixtures.FormJsonTap tap, org.htmlunit.Page answer) {
            this.tap = tap;
            this.answer = answer;
        }

        int status() {
            return answer.getWebResponse().getStatusCode();
        }

        String shown() {
            return ChannelFixtures.answered(answer);
        }
    }
}
