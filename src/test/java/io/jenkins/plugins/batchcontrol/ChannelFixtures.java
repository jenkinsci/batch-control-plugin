package io.jenkins.plugins.batchcontrol;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import hudson.ExtensionList;
import hudson.util.Secret;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.ops.ChannelFailureMonitor;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.ServerSocket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.ScriptException;
import org.htmlunit.WebClient;
import org.htmlunit.WebConsole;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlOption;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.html.HtmlScript;
import org.htmlunit.html.HtmlSelect;
import org.htmlunit.javascript.JavaScriptErrorListener;
import org.htmlunit.javascript.background.JavaScriptJob;
import org.htmlunit.javascript.background.JavaScriptJobManager;
import org.htmlunit.util.MimeType;
import org.htmlunit.util.NameValuePair;
import org.htmlunit.util.WebConnectionWrapper;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jvnet.hudson.test.JenkinsRule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Shared fixtures for the D-88 rows (SPEC item 13, the five criteria ending "(D-88)"; matrix rows
 * T-13-24 .. T-13-77, note 397): a local webhook receiver, Secret text credentials, the delivery
 * tunables, a strict JSON reader for the payloads, the walkers that say where a string sits in a
 * payload, log and file scans for the webhook URL, and a tap on the configuration form's JSON.
 *
 * <p><b>Receiver.</b> A JDK {@link HttpServer} on {@code 127.0.0.1:0} with a cached thread pool
 * (so a stalled answer never blocks another request). It records method, request URI, headers and
 * the raw body of every request and replays scripted answers per marker: a status with headers
 * and a body, a stall on a latch (then an answer), or a dropped connection (the exchange is
 * closed before any status line is written, which the client sees as an {@code IOException}).
 * Every webhook URL is {@code http://127.0.0.1:<port>/hooks/<marker>}, where the marker is a
 * random token that occurs nowhere else, so a row can search logs, records, pages and files for it.
 *
 * <p><b>Ordering as a barrier.</b> The contract gives every channel its own single-thread executor
 * and FIFO queue, and a delivery's retries run on that thread before the next delivery. A later
 * event that reaches a channel therefore proves that every earlier event for that channel, with
 * its retries, has been handled. Rows use such a barrier event instead of sleeping wherever they
 * must show that something did not happen on a channel.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/DECISIONS.md D-88,
 * docs/DESIGN-CHAT-NOTIFICATIONS.md sections 4-9 and the frozen D-88 contract; no src/main
 * knowledge.
 */
final class ChannelFixtures {

    /** Prefix of the delivery tunables (contract: read through SystemProperties at use time). */
    static final String TUNABLE = "io.jenkins.plugins.batchcontrol.ops.WebhookPoster.";

    /** How long a row waits for a delivery it expects. */
    static final long DELIVERY_TIMEOUT_MS = 20_000;

    /**
     * The {@code requestTimeoutSeconds} of a row that holds a delivery until it releases it (note
     * 402). Since R3 a timed-out delivery is one attempt, after which the channel takes its next
     * delivery, so a request timeout shorter than the hold frees the channel early; how long the
     * hold lasts depends on how fast the runner creates requests (T-13-72 failed on CI at 0.27 s
     * per request). An hour is far above any row's hold; the row's release, or the receiver's
     * close, ends the hold.
     */
    static final String HOLD_REQUEST_TIMEOUT_SECONDS = "3600";

    /** The markup every injection row puts into user-controlled text (design section 9, point 4, plus a bare {@code &} and a quote). */
    static final String INJECTION = "<!channel> @everyone @here <users/all> <at>x</at> [x](https://evil.example) *b* &amp; </div> & \"q\"";

    /** The D-38a notice (frozen wording, RequesterBuildNoticeTest). */
    static final String BUILD_NOTICE = RequesterBuildNoticeTest.NOTICE;

    /** A configured Jenkins URL that cannot be confused with the test server's own. */
    static final String CONFIGURED_URL = "https://ci.example.com/";

    private ChannelFixtures() {
        // utility class
    }

    /** A random token of fixed length, so no marker is a substring of another. */
    static String marker(String label) {
        return label + "M" + UUID.randomUUID().toString().replace("-", "");
    }

    // ------------------------------------------------------------------ tunables

    /** Sets delivery tunables for one row and restores the previous values afterwards. */
    static final class Tunables {
        private final Map<String, String> previous = new LinkedHashMap<>();

        Tunables set(String name, String value) {
            String key = TUNABLE + name;
            if (!previous.containsKey(key)) {
                previous.put(key, System.getProperty(key));
            }
            System.setProperty(key, value);
            return this;
        }

        /** Short waits for the rows: connect 2 s, request 5 s, retries after 50 ms and 50 ms. */
        Tunables fast() {
            return set("connectTimeoutSeconds", "2").set("requestTimeoutSeconds", "5").set("retryDelaysMillis", "50,50");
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

    // ------------------------------------------------------------------ credentials and channels

    /** Adds a Secret text credential with scope GLOBAL to the system store. */
    static void secretText(String id, String secret) throws IOException {
        secretText(id, secret, CredentialsScope.GLOBAL);
    }

    /** Adds a Secret text credential with the given scope to the system store (contract amendment A4). */
    static void secretText(String id, String secret, CredentialsScope scope) throws IOException {
        SystemCredentialsProvider store = SystemCredentialsProvider.getInstance();
        store.getCredentials().add(new StringCredentialsImpl(scope, id, "D-88 test " + id, Secret.fromString(secret)));
        store.save();
    }

    /** Adds a Secret text credential with the given scope and description (UX-6 labels) to the system store. */
    static void secretText(String id, String secret, CredentialsScope scope, String description) throws IOException {
        SystemCredentialsProvider store = SystemCredentialsProvider.getInstance();
        store.getCredentials().add(new StringCredentialsImpl(scope, id, description, Secret.fromString(secret)));
        store.save();
    }

    /** The channel-type class names, as used in {@code descriptorByName/<name>/...}. */
    static final String SLACK_TYPE = "io.jenkins.plugins.batchcontrol.ops.SlackChannel";
    static final String TEAMS_TYPE = "io.jenkins.plugins.batchcontrol.ops.TeamsChannel";
    static final String CHAT_TYPE = "io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel";
    static final String GENERIC_TYPE = "io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel";

    /**
     * An administrator's save of the Batch Control page in which the channel list is replaced by
     * {@code keep} applied to the rendered list (every other field of the rendered form is kept).
     * Returns the answer.
     */
    static Page adminSaveWithChannels(JenkinsRule j, UnaryOperator<List<JSONObject>> keep) throws Exception {
        JenkinsRule.WebClient wc = formClient(j, "admin");
        FormJsonTap tap = new FormJsonTap(wc);
        tap.rewrite = form -> withChannels(form, keep.apply(channelItems(form)));
        Page answer = submitSettings(j, settingsForm(j, wc, CONFIG_PAGE));
        assertTrue(!tap.sent.isEmpty(), "fixture: the page submitted a form document");
        if (answer.getWebResponse().getStatusCode() >= 400) {
            // diagnostics only (the callers assert the status, with answered() in the message): what the refused save said
            System.err.println("adminSaveWithChannels: " + answered(answer));
        }
        return answer;
    }

    /** Adds a username/password credential (not Secret text) to the system store. */
    static void usernamePassword(String id, String user, String password) throws Exception {
        SystemCredentialsProvider store = SystemCredentialsProvider.getInstance();
        store.getCredentials().add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, id, "D-88 test " + id, user, password));
        store.save();
    }

    /** Installs the channel list through the API and asserts that the stored list is the installed one. */
    static void install(NotificationChannel... channels) throws IOException {
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setNotificationChannels(new ArrayList<>(Arrays.asList(channels)));
        cfg.save();
        List<String> expected = Arrays.stream(channels).map(ChannelFixtures::describe).collect(Collectors.toList());
        assertEquals(expected, describeAll(BatchControlGlobalConfiguration.get().getNotificationChannels()),
                "fixture: the stored channel list must be the installed one");
    }

    static List<NotificationEvent> events(NotificationEvent... events) {
        return new ArrayList<>(Arrays.asList(events));
    }

    /**
     * One line per channel with every configured value, for exact comparisons. Null and empty are
     * the same value for the optional text fields (contract: "null or empty = every request" for
     * the folder; empty = unset for the mention and signing ids); events are compared as a set of
     * names plus the list size.
     */
    static String describe(NotificationChannel c) {
        List<String> events = new ArrayList<>();
        for (NotificationEvent e : c.getEvents()) {
            events.add(e.name());
        }
        StringBuilder sb = new StringBuilder(c.getClass().getName())
                .append("|name=").append(c.getName())
                .append("|credentialsId=").append(c.getCredentialsId())
                .append("|folder=").append(nz(c.getFolder()))
                .append("|events=").append(new TreeSet<>(events)).append('#').append(events.size())
                .append("|includeReason=").append(c.isIncludeReason());
        if (c instanceof SlackChannel) {
            sb.append("|mentionGroupId=").append(nz(((SlackChannel) c).getMentionGroupId()));
        }
        if (c instanceof GenericWebhookChannel) {
            sb.append("|signingCredentialsId=").append(nz(((GenericWebhookChannel) c).getSigningCredentialsId()));
        }
        return sb.toString();
    }

    static List<String> describeAll(List<? extends NotificationChannel> channels) {
        assertTrue(channels != null, "getNotificationChannels() must never be null");
        return channels.stream().map(ChannelFixtures::describe).collect(Collectors.toList());
    }

    static List<String> storedChannels() {
        return describeAll(BatchControlGlobalConfiguration.get().getNotificationChannels());
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    static ChannelFailureMonitor monitor() {
        return ExtensionList.lookupSingleton(ChannelFailureMonitor.class);
    }

    // ------------------------------------------------------------------ waiting

    /** Polls {@code condition} every 50 ms until it holds or {@link #DELIVERY_TIMEOUT_MS} passes. */
    static void eventually(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + DELIVERY_TIMEOUT_MS;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail(what + " did not happen within " + DELIVERY_TIMEOUT_MS + " ms");
            }
            Thread.sleep(50); // polling with a deadline
        }
    }

    // ------------------------------------------------------------------ the receiver

    /** One request the receiver saw. */
    static final class Hit {
        final String method;
        final String uri;
        final Map<String, List<String>> headers;
        final byte[] body;
        final long atMillis;

        Hit(String method, String uri, Map<String, List<String>> headers, byte[] body) {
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
            return Json.object(body());
        }

        @Override
        public String toString() {
            String b = body();
            return method + " " + uri + " " + headers.keySet() + " " + (b.length() > 300 ? b.substring(0, 300) + "..." : b);
        }
    }

    /** A scripted answer. */
    static final class Answer {
        final int status;
        final Map<String, String> headers = new LinkedHashMap<>();
        /** Headers whose value is computed when the answer is served (for example an HTTP-date relative to that moment). */
        final Map<String, Supplier<String>> servedHeaders = new LinkedHashMap<>();
        String body = "";
        CountDownLatch stall;
        boolean drop;

        private Answer(int status) {
            this.status = status;
        }

        static Answer status(int status) {
            return new Answer(status);
        }

        /** Closes the connection without writing a status line (the client sees an IOException). */
        static Answer drop() {
            Answer a = new Answer(0);
            a.drop = true;
            return a;
        }

        /**
         * Holds the request until {@code latch} opens, then answers {@code status}. There is no
         * time limit: the hold ends when the row opens the latch or the receiver closes (which
         * opens {@link Receiver#gate} and interrupts every handler), never because the row's own
         * work took long (note 402).
         */
        static Answer stalled(CountDownLatch latch, int status) {
            Answer a = new Answer(status);
            a.stall = latch;
            return a;
        }

        Answer header(String name, String value) {
            headers.put(name, value);
            return this;
        }

        /** A header whose value is computed at the moment the answer is served. */
        Answer headerWhenServed(String name, Supplier<String> value) {
            servedHeaders.put(name, value);
            return this;
        }

        Answer body(String text) {
            this.body = text;
            return this;
        }
    }

    /** The local webhook receiver. */
    static final class Receiver implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final List<Hit> hits = new CopyOnWriteArrayList<>();
        private final Map<String, Deque<Answer>> scripts = new ConcurrentHashMap<>();
        private final Map<String, Answer> defaults = new ConcurrentHashMap<>();
        /** Opened when the receiver closes, so no stalled handler outlives the row. */
        final CountDownLatch gate = new CountDownLatch(1);

        Receiver() throws IOException {
            this(0);
        }

        /** A receiver on a given port of 127.0.0.1 (0: any free port), for a row that binds a refused port later. */
        Receiver(int port) throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
            server.createContext("/", this::handle);
            server.setExecutor(pool);
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        String url(String marker) {
            return "http://127.0.0.1:" + port() + "/hooks/" + marker;
        }

        /** Answers for the next requests to {@code marker}, in order; afterwards the default applies. */
        void script(String marker, Answer... answers) {
            scripts.computeIfAbsent(marker, k -> new ConcurrentLinkedDeque<>()).addAll(Arrays.asList(answers));
        }

        /** The answer to {@code marker} once its script is used up (otherwise 200). */
        void answerByDefault(String marker, Answer answer) {
            defaults.put(marker, answer);
        }

        /** Holds every request to {@code marker} until the receiver closes. */
        void stallForever(String marker) {
            defaults.put(marker, Answer.stalled(gate, 200));
        }

        private Answer next(String uri) {
            for (Map.Entry<String, Deque<Answer>> e : scripts.entrySet()) {
                if (uri.contains(e.getKey())) {
                    Answer a = e.getValue().poll();
                    if (a != null) {
                        return a;
                    }
                }
            }
            for (Map.Entry<String, Answer> e : defaults.entrySet()) {
                if (uri.contains(e.getKey())) {
                    return e.getValue();
                }
            }
            return Answer.status(200);
        }

        private void handle(HttpExchange exchange) {
            try {
                byte[] body = exchange.getRequestBody().readAllBytes();
                Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                for (Map.Entry<String, List<String>> e : exchange.getRequestHeaders().entrySet()) {
                    headers.put(e.getKey(), new ArrayList<>(e.getValue()));
                }
                String uri = exchange.getRequestURI().toString();
                hits.add(new Hit(exchange.getRequestMethod(), uri, Collections.unmodifiableMap(headers), body));
                Answer a = next(uri);
                if (a.stall != null) {
                    a.stall.await(); // no cap (note 402): the row's latch or close() ends the hold
                }
                if (a.drop) {
                    return; // closed in finally before any status line: the client sees an IOException
                }
                for (Map.Entry<String, String> h : a.headers.entrySet()) {
                    exchange.getResponseHeaders().add(h.getKey(), h.getValue());
                }
                for (Map.Entry<String, Supplier<String>> h : a.servedHeaders.entrySet()) {
                    exchange.getResponseHeaders().add(h.getKey(), h.getValue().get());
                }
                byte[] out = a.body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(a.status, out.length == 0 ? -1 : out.length);
                if (out.length > 0) {
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(out);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                // the client gave up (for example after its request timeout); nothing left to answer
            } finally {
                exchange.close();
            }
        }

        List<Hit> all() {
            return new ArrayList<>(hits);
        }

        List<Hit> hits(String marker) {
            return hits.stream().filter(h -> h.uri.contains(marker)).collect(Collectors.toList());
        }

        /** Hits to {@code marker} whose body contains {@code text} (for example a request id). */
        List<Hit> hits(String marker, String text) {
            return hits(marker).stream().filter(h -> h.body().contains(text)).collect(Collectors.toList());
        }

        /** Waits until {@code marker} has at least {@code count} hits; returns them all. */
        List<Hit> await(String marker, int count) throws InterruptedException {
            return awaitWhere(marker, h -> true, count);
        }

        /** Waits for the first hit to {@code marker} whose body contains {@code text}. */
        Hit await(String marker, String text) throws InterruptedException {
            return awaitWhere(marker, h -> h.body().contains(text), 1).get(0);
        }

        /** As {@link #await(String, String)}, for a hit that is due later than the usual deadline (a scheduled retry). */
        Hit awaitWithin(String marker, String text, long timeoutMs) throws InterruptedException {
            return awaitWhere(marker, h -> h.body().contains(text), 1, timeoutMs).get(0);
        }

        List<Hit> awaitWhere(String marker, Predicate<Hit> filter, int count) throws InterruptedException {
            return awaitWhere(marker, filter, count, DELIVERY_TIMEOUT_MS);
        }

        List<Hit> awaitWhere(String marker, Predicate<Hit> filter, int count, long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            List<Hit> found = select(marker, filter);
            while (found.size() < count) {
                if (System.currentTimeMillis() > deadline) {
                    fail("expected " + count + " matching request(s) to " + marker + " within " + timeoutMs
                            + " ms, got " + found.size() + "; the receiver saw: " + all());
                }
                Thread.sleep(25); // polling with a deadline
                found = select(marker, filter);
            }
            return found;
        }

        private List<Hit> select(String marker, Predicate<Hit> filter) {
            return hits(marker).stream().filter(filter).collect(Collectors.toList());
        }

        @Override
        public void close() {
            gate.countDown();
            server.stop(0);
            pool.shutdownNow();
        }
    }

    /** A port on 127.0.0.1 with no listener (bound once, then closed): a connection to it is refused. */
    static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    // ------------------------------------------------------------------ JSON

    /** A strict, small JSON reader: objects keep their key order, numbers are Long or Double, null stays null. */
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) {
            this.s = s;
        }

        static Object parse(String text) {
            Json p = new Json(text);
            p.ws();
            Object v = p.value();
            p.ws();
            if (p.i != text.length()) {
                throw new IllegalArgumentException("trailing characters at " + p.i + " in " + text);
            }
            return v;
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> object(String text) {
            Object v;
            try {
                v = parse(text);
            } catch (RuntimeException e) {
                throw new AssertionError("the body must be one JSON document: " + e.getMessage() + "; body was: " + text, e);
            }
            assertTrue(v instanceof Map, "the body must be a JSON object; was: " + text);
            return (Map<String, Object>) v;
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        private Object value() {
            if (i >= s.length()) {
                throw new IllegalArgumentException("unexpected end");
            }
            char c = s.charAt(i);
            switch (c) {
                case '{':
                    return obj();
                case '[':
                    return arr();
                case '"':
                    return str();
                case 't':
                    lit("true");
                    return Boolean.TRUE;
                case 'f':
                    lit("false");
                    return Boolean.FALSE;
                case 'n':
                    lit("null");
                    return null;
                default:
                    return num();
            }
        }

        private void lit(String word) {
            if (!s.startsWith(word, i)) {
                throw new IllegalArgumentException("bad literal at " + i);
            }
            i += word.length();
        }

        private Map<String, Object> obj() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++;
            ws();
            if (s.charAt(i) == '}') {
                i++;
                return m;
            }
            while (true) {
                ws();
                String k = str();
                ws();
                if (s.charAt(i++) != ':') {
                    throw new IllegalArgumentException("':' expected at " + (i - 1));
                }
                ws();
                m.put(k, value());
                ws();
                char c = s.charAt(i++);
                if (c == '}') {
                    return m;
                }
                if (c != ',') {
                    throw new IllegalArgumentException("',' or '}' expected at " + (i - 1));
                }
            }
        }

        private List<Object> arr() {
            List<Object> l = new ArrayList<>();
            i++;
            ws();
            if (s.charAt(i) == ']') {
                i++;
                return l;
            }
            while (true) {
                ws();
                l.add(value());
                ws();
                char c = s.charAt(i++);
                if (c == ']') {
                    return l;
                }
                if (c != ',') {
                    throw new IllegalArgumentException("',' or ']' expected at " + (i - 1));
                }
            }
        }

        private String str() {
            if (s.charAt(i) != '"') {
                throw new IllegalArgumentException("string expected at " + i);
            }
            i++;
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') {
                    return b.toString();
                }
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"': b.append('"'); break;
                        case '\\': b.append('\\'); break;
                        case '/': b.append('/'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'n': b.append('\n'); break;
                        case 'r': b.append('\r'); break;
                        case 't': b.append('\t'); break;
                        case 'u':
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("bad escape at " + (i - 1));
                    }
                } else {
                    b.append(c);
                }
            }
        }

        private Object num() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            String n = s.substring(start, i);
            if (n.isEmpty()) {
                throw new IllegalArgumentException("value expected at " + start);
            }
            if (n.contains(".") || n.contains("e") || n.contains("E")) {
                return Double.valueOf(n);
            }
            return Long.valueOf(n);
        }
    }

    /** One string value of a parsed payload, with the key it sits under and its enclosing containers. */
    static final class Str {
        final String value;
        /** The key in the enclosing object, or null for an array element. */
        final String key;
        /** Containers from the root down to the immediate container (an object or an array). */
        final List<Object> ancestors;
        final String path;

        Str(String value, String key, List<Object> ancestors, String path) {
            this.value = value;
            this.key = key;
            this.ancestors = ancestors;
            this.path = path;
        }

        /** The object holding this string directly (null for an array element). */
        @SuppressWarnings("unchecked")
        Map<String, Object> parent() {
            Object last = ancestors.get(ancestors.size() - 1);
            return last instanceof Map ? (Map<String, Object>) last : null;
        }

        Object ancestor(int levelsUp) {
            int index = ancestors.size() - 1 - levelsUp;
            return index >= 0 ? ancestors.get(index) : null;
        }

        @Override
        public String toString() {
            return path + " = " + value;
        }
    }

    /** Every string value of a parsed JSON document (keys excluded). */
    static List<Str> strings(Object root) {
        List<Str> out = new ArrayList<>();
        collect(root, null, new ArrayList<>(), "$", out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void collect(Object node, String key, List<Object> ancestors, String path, List<Str> out) {
        if (node instanceof String) {
            out.add(new Str((String) node, key, new ArrayList<>(ancestors), path));
        } else if (node instanceof Map) {
            ancestors.add(node);
            for (Map.Entry<String, Object> e : ((Map<String, Object>) node).entrySet()) {
                collect(e.getValue(), e.getKey(), ancestors, path + "." + e.getKey(), out);
            }
            ancestors.remove(ancestors.size() - 1);
        } else if (node instanceof List) {
            ancestors.add(node);
            List<Object> list = (List<Object>) node;
            for (int k = 0; k < list.size(); k++) {
                collect(list.get(k), null, ancestors, path + "[" + k + "]", out);
            }
            ancestors.remove(ancestors.size() - 1);
        }
    }

    /** Every object key anywhere in a parsed JSON document. */
    @SuppressWarnings("unchecked")
    static List<String> keys(Object node) {
        List<String> out = new ArrayList<>();
        if (node instanceof Map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) node).entrySet()) {
                out.add(e.getKey());
                out.addAll(keys(e.getValue()));
            }
        } else if (node instanceof List) {
            for (Object o : (List<Object>) node) {
                out.addAll(keys(o));
            }
        }
        return out;
    }

    /** Every object (map) anywhere in a parsed JSON document, root included. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> objects(Object node) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (node instanceof Map) {
            out.add((Map<String, Object>) node);
            for (Object v : ((Map<String, Object>) node).values()) {
                out.addAll(objects(v));
            }
        } else if (node instanceof List) {
            for (Object o : (List<Object>) node) {
                out.addAll(objects(o));
            }
        }
        return out;
    }

    static List<Str> containing(List<Str> strings, String token) {
        return strings.stream().filter(s -> s.value.contains(token)).collect(Collectors.toList());
    }

    /** The value of {@code key} in {@code map}, asserted to be of {@code type}. */
    @SuppressWarnings("unchecked")
    static <T> T at(Map<String, Object> map, String key, Class<T> type, String what) {
        Object v = map.get(key);
        assertTrue(type.isInstance(v), what + ": '" + key + "' must be a " + type.getSimpleName() + ", was " + v + " in " + map);
        return (T) v;
    }

    /** Asserts the request is a POST of {@code application/json; charset=utf-8} (contract: every type). */
    static void assertJsonPost(Hit hit, String what) {
        assertEquals("POST", hit.method, what + ": the delivery must be a POST");
        String type = hit.header("Content-Type");
        assertTrue(type != null && type.replace(" ", "").equalsIgnoreCase("application/json;charset=utf-8"),
                what + ": Content-Type must be application/json; charset=utf-8, was " + type);
    }

    // ------------------------------------------------------------------ logs and files

    /** Everything a log record can show: logger, formatted message, raw message, parameters, the thrown chain with its stack. */
    static String flatten(LogRecord r) {
        StringBuilder sb = new StringBuilder();
        sb.append(r.getLoggerName()).append(' ').append(r.getLevel()).append(' ');
        try {
            sb.append(new SimpleFormatter().format(r));
        } catch (RuntimeException e) {
            sb.append("<unformattable>");
        }
        sb.append(' ').append(r.getMessage());
        if (r.getParameters() != null) {
            for (Object p : r.getParameters()) {
                sb.append(' ').append(String.valueOf(p));
            }
        }
        for (Throwable t = r.getThrown(); t != null; t = t.getCause()) {
            sb.append(' ').append(t.getClass().getName()).append(": ").append(t.getMessage());
            for (Throwable s : t.getSuppressed()) {
                sb.append(' ').append(s);
            }
        }
        return sb.toString();
    }

    /**
     * Files under {@code root} (plugin binaries excluded) whose bytes, read as UTF-8, contain any of
     * {@code needles}; each entry is "relative path: needle".
     */
    static List<String> filesContaining(File root, String... needles) throws IOException {
        List<String> found = new ArrayList<>();
        Path base = root.toPath();
        try (Stream<Path> walk = Files.walk(base)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path rel = base.relativize(p);
                if (rel.getNameCount() > 0 && ("plugins".equals(rel.getName(0).toString()) || "war".equals(rel.getName(0).toString()))) {
                    continue;
                }
                if (!Files.isRegularFile(p) || Files.size(p) > 20L * 1024 * 1024) {
                    continue;
                }
                String text;
                try {
                    text = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    continue; // a file being replaced while walking
                }
                for (String needle : needles) {
                    if (text.contains(needle)) {
                        found.add(rel + ": " + needle);
                    }
                }
            }
        }
        return found;
    }

    // ------------------------------------------------------------------ HTTP helpers

    static String q(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    /** POST {@code path?query} as {@code user} (null = anonymous) with a crumb; redirects not followed. */
    static WebResponse postQuery(JenkinsRule j, String user, String path, String query) throws Exception {
        JenkinsRule.WebClient wc = ApproverFormFixtures.client(j, user);
        URL url = new URL(wc.createCrumbedUrl(path).toExternalForm() + (query == null || query.isEmpty() ? "" : "&" + query));
        return wc.getPage(new WebRequest(url, HttpMethod.POST)).getWebResponse();
    }

    /** GET {@code path?query} as {@code user}; redirects not followed. */
    static WebResponse getQuery(JenkinsRule j, String user, String path, String query) throws Exception {
        JenkinsRule.WebClient wc = ApproverFormFixtures.client(j, user);
        URL url = new URL(j.getURL(), path + (query == null || query.isEmpty() ? "" : "?" + query));
        return wc.getPage(new WebRequest(url, HttpMethod.GET)).getWebResponse();
    }

    // ------------------------------------------------------------------ the configuration form

    /** The Batch Control configuration page (SPEC: channels are configured on the Batch Control page). */
    static final String CONFIG_PAGE = "manage/batch-control-configuration/";

    /**
     * Records the {@code json} field of every POST the web client sends and, when {@link #rewrite}
     * is set, replaces it with the rewritten document before it leaves (a crafted save that keeps
     * every other field of the rendered form).
     */
    static final class FormJsonTap extends WebConnectionWrapper {
        volatile UnaryOperator<JSONObject> rewrite;
        final List<JSONObject> sent = new CopyOnWriteArrayList<>();

        FormJsonTap(WebClient webClient) {
            super(webClient);
        }

        @Override
        public WebResponse getResponse(WebRequest request) throws IOException {
            if (request.getHttpMethod() == HttpMethod.POST && request.getRequestParameters() != null) {
                List<NameValuePair> params = new ArrayList<>(request.getRequestParameters());
                for (int k = 0; k < params.size(); k++) {
                    if ("json".equals(params.get(k).getName())) {
                        JSONObject json = JSONObject.fromObject(params.get(k).getValue());
                        UnaryOperator<JSONObject> r = rewrite;
                        if (r != null) {
                            json = r.apply(json);
                            params.set(k, new NameValuePair("json", json.toString()));
                            request.setRequestParameters(params);
                        }
                        sent.add(json);
                    }
                }
            }
            return super.getResponse(request);
        }
    }

    /** A logged-in client with JavaScript and the script log of note 407 ({@link ScriptLog}). */
    static JenkinsRule.WebClient formClient(JenkinsRule j, String user) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
        ScriptLog.of(wc);
        wc.login(user);
        return wc;
    }

    /**
     * Opens {@code path} and returns its settings form: on the Batch Control page the form carrying
     * {@code _.pendingTimeoutHours}, on {@code manage/configure} the form named {@code config}.
     * Background JavaScript (list boxes filled from the server) is given time to finish, and the
     * page is awaited until it is settled (notes 402, 403; see {@link #awaitSettled}). Submit the
     * form with {@link #submitSettings}, which checks the page again right before the submit.
     *
     * <p>Note 407: HtmlUnit can skip a script of the page without a word (a background
     * {@code innerHTML} while the page's own thread decides whether to run the script), and a
     * page without core's deferred {@code app.js} keeps its hetero-list prototypes. When the page
     * does not settle, is still its window's page and HtmlUnit never ran one of the scripts of the
     * served markup, the page is opened once more (a line starting "[note 407]" on stderr records
     * it). A browser runs every script, so the first open says nothing about the plugin's page. A
     * second open that does not settle fails, naming both; a page that does not settle while
     * HtmlUnit ran all its scripts fails as before, without a second open.
     */
    static HtmlForm settingsForm(JenkinsRule j, JenkinsRule.WebClient wc, String path) throws Exception {
        HtmlForm form = openSettingsForm(j, wc, path);
        String skipped = settle(form, path, true);
        if (skipped == null) {
            return form;
        }
        System.err.println("[note 407] fixture: the first open of " + path + " " + skipped + "; opening it once more");
        HtmlForm again = openSettingsForm(j, wc, path);
        settle(again, path + " (opened a second time; the first open " + skipped + ")", false);
        return again;
    }

    private static HtmlForm openSettingsForm(JenkinsRule j, JenkinsRule.WebClient wc, String path) throws Exception {
        ScriptLog log = ScriptLog.of(wc);
        int from = log.size();
        Page page = wc.getPage(new WebRequest(new URL(j.getURL(), path), HttpMethod.GET));
        assertEquals(200, page.getWebResponse().getStatusCode(), "fixture: " + path + " must open");
        assertTrue(page instanceof HtmlPage, "fixture: " + path + " must be an HTML page");
        HtmlPage html = (HtmlPage) page;
        log.opened(html, from);
        wc.waitForBackgroundJavaScript(10_000);
        for (HtmlForm form : html.getForms()) {
            if ("manage/configure".equals(path) ? "config".equals(form.getNameAttribute())
                    : !form.querySelectorAll("[name='_.pendingTimeoutHours']").isEmpty()) {
                return form;
            }
        }
        fail("fixture: " + path + " must carry the settings form; the client shows " + html.getUrl() + " (document.readyState '"
                + html.getReadyState() + "'), forms: " + UsabilityFixtures.formActions(html));
        return null;
    }

    /**
     * Submits a settings form opened by {@link #settingsForm} and returns the answer. Right before
     * the submit it waits again until the page is settled (note 403), so the form document the
     * page's script builds on submit is the one the row means to send: the rows assert the
     * server's answer to that document, not to a list box a background script was still changing.
     */
    static Page submitSettings(JenkinsRule j, HtmlForm form) throws Exception {
        awaitSettled(form, "the page before the submit");
        return j.submit(form);
    }

    /**
     * Waits, up to 60 s, until the page of {@code form} is settled (note 403): its background
     * scripts have had time to finish, no prototype container ({@code .to-be-removed}, whose fields
     * the page's script would send as extra list items) is left in the form, and every credential
     * list box shows the value the server rendered for it. A page that does not settle fails with
     * its state (note 407, {@link #pageState}).
     *
     * <p>The server renders a credential list box with its stored value as its only option and as
     * its {@code value} attribute; the page's scripts then fill it from the server, sometimes more
     * than once (core's {@code SELECT.select} behaviour, and the credentials plugin re-applies the
     * behaviours from a timer). HtmlUnit runs timers and fills on its own thread, at the same time
     * as the parser and the load handlers. Note 402's wait compared the selected option with the
     * {@code value} attribute, which holds from the first byte, so it never waited; and core's
     * script removes that attribute on one path. The expected values are therefore read from the
     * response itself, parsed without scripts, leaving out what sits in prototype containers.
     */
    static void awaitSettled(HtmlForm form, String what) throws Exception {
        settle(form, what, false);
    }

    /**
     * {@link #awaitSettled}; with {@code skippedScriptEndsWait}, a page that is not settled, is
     * still its window's page and has a script of its served markup HtmlUnit never ran returns at
     * once the reasons and the page's state (such a script never runs later), for
     * {@link #settingsForm} to open the page again. Returns null once the page is settled.
     */
    private static String settle(HtmlForm form, String what, boolean skippedScriptEndsWait) throws Exception {
        HtmlPage page = (HtmlPage) form.getPage();
        WebClient wc = page.getWebClient();
        Served served = Served.of(page);
        long deadline = System.currentTimeMillis() + 60_000;
        wc.waitForBackgroundJavaScript(10_000);
        List<String> unsettled = unsettled(form, served.credentialLists);
        while (!unsettled.isEmpty()) {
            if (skippedScriptEndsWait && page.getEnclosingWindow().getEnclosedPage() == page && !served.skipped(page).isEmpty()) {
                return "did not settle: " + unsettled + "; " + pageState(form, served);
            }
            if (System.currentTimeMillis() > deadline) {
                fail("fixture: " + what + " did not settle within 60 s: " + unsettled + "; " + pageState(form, served));
            }
            wc.waitForBackgroundJavaScript(250);
            Thread.sleep(50); // polling with a deadline
            unsettled = unsettled(form, served.credentialLists);
        }
        return null;
    }

    /** What keeps the page of {@code form} from being settled (empty when it is), for {@link #awaitSettled}. */
    private static List<String> unsettled(HtmlForm form, List<String[]> served) {
        List<String> out = new ArrayList<>();
        if (!form.querySelectorAll(".to-be-removed").isEmpty()) {
            out.add("a prototype container (.to-be-removed) is still in the form");
        }
        List<HtmlSelect> shown = credentialLists((HtmlPage) form.getPage());
        if (served.size() != shown.size()) {
            // a read-only view replaces each list box with its text once filled; nothing to compare
            return out;
        }
        for (int k = 0; k < served.size(); k++) {
            String want = served.get(k)[1];
            HtmlSelect select = shown.get(k);
            List<HtmlOption> selected = select.getSelectedOptions();
            String now = selected.isEmpty() ? "" : selected.get(0).getValueAttribute();
            if (!want.isEmpty() && !want.equals(now)) {
                List<String> options = new ArrayList<>();
                for (HtmlOption o : select.getOptions()) {
                    options.add(o.getValueAttribute());
                }
                out.add("credential list box " + (k + 1) + " (" + select.getNameAttribute() + ") shows '" + now + "' of " + options
                        + ", the server rendered '" + want + "'");
            }
        }
        return out;
    }

    /** The credential list boxes of {@code page} outside prototype containers, in document order. */
    private static List<HtmlSelect> credentialLists(HtmlPage page) {
        List<HtmlSelect> out = new ArrayList<>();
        for (DomNode n : page.querySelectorAll("select")) {
            HtmlSelect select = (HtmlSelect) n;
            if (select.getNameAttribute().endsWith("redentialsId") && !insidePrototype(select)) {
                out.add(select);
            }
        }
        return out;
    }

    private static boolean insidePrototype(DomNode node) {
        for (DomNode p = node.getParentNode(); p != null; p = p.getParentNode()) {
            if (p instanceof DomElement && hasClass((DomElement) p, "to-be-removed")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasClass(DomElement element, String name) {
        return (" " + element.getAttribute("class") + " ").contains(" " + name + " ");
    }

    /**
     * Name and {@code value} attribute of each credential list box of {@code page} as the server
     * rendered it: the page's response parsed again by a client without scripts or styles,
     * prototype containers left out, in document order (note 403).
     */
    static List<String[]> servedCredentialLists(HtmlPage page) throws IOException {
        return Served.of(page).credentialLists;
    }

    // ------------------------------------------------------------------ why a page did not settle (note 407)

    /**
     * The page of a form as the server sent it, parsed again by a client without scripts or styles
     * (notes 403, 407): its credential list boxes outside prototype containers (name and
     * {@code value} attribute) and the scripts of its markup, each by its {@code src} or, inline,
     * by its text.
     */
    static final class Served {
        final List<String[]> credentialLists = new ArrayList<>();
        final Set<String> scripts = new HashSet<>();

        static Served of(HtmlPage page) throws IOException {
            Served served = new Served();
            try (WebClient plain = new WebClient()) {
                plain.getOptions().setJavaScriptEnabled(false);
                plain.getOptions().setCssEnabled(false);
                plain.getOptions().setThrowExceptionOnFailingStatusCode(false);
                Page parsed = plain.loadWebResponseInto(page.getWebResponse(), plain.getCurrentWindow());
                assertTrue(parsed instanceof HtmlPage, "fixture: the served page parses as HTML");
                for (HtmlSelect select : credentialLists((HtmlPage) parsed)) {
                    served.credentialLists.add(new String[] {select.getNameAttribute(), select.getAttribute("value")});
                }
                for (HtmlScript script : scripts((HtmlPage) parsed)) {
                    served.scripts.add(scriptKey(script));
                }
            }
            return served;
        }

        /** The scripts of {@code page} that come from the served markup. */
        List<HtmlScript> ofMarkup(HtmlPage page) {
            List<HtmlScript> out = new ArrayList<>();
            for (HtmlScript script : scripts(page)) {
                if (scripts.contains(scriptKey(script)) && !script.wasCreatedByDomParser()) {
                    out.add(script);
                }
            }
            return out;
        }

        /**
         * The scripts of the served markup that HtmlUnit never ran on {@code page}. HtmlUnit marks a
         * script as run when it decides to run it, before it loads it, so a script whose download
         * failed is not listed here (the script log names it); one that is listed was skipped.
         */
        List<HtmlScript> skipped(HtmlPage page) {
            List<HtmlScript> out = new ArrayList<>();
            for (HtmlScript script : ofMarkup(page)) {
                if (!script.isExecuted()) {
                    out.add(script);
                }
            }
            return out;
        }
    }

    /** The JavaScript elements of {@code page} with a source or a text, in document order. */
    private static List<HtmlScript> scripts(HtmlPage page) {
        List<HtmlScript> out = new ArrayList<>();
        for (DomNode n : page.querySelectorAll("script")) {
            if (n instanceof HtmlScript) {
                HtmlScript script = (HtmlScript) n;
                String type = script.getAttribute("type").trim();
                boolean javaScript = type.isEmpty() || MimeType.isJavascriptMimeType(type);
                if (javaScript && !script.hasAttribute("for") && scriptKey(script) != null) {
                    out.add(script);
                }
            }
        }
        return out;
    }

    /** {@code src <src>} or {@code inline <text>}; null for an empty inline script. */
    private static String scriptKey(HtmlScript script) {
        if (script.hasAttribute("src")) {
            return "src " + script.getAttribute("src");
        }
        String text = script.getTextContent();
        return text == null || text.isBlank() ? null : "inline " + text;
    }

    private static String describeScript(HtmlScript script) {
        if (script.hasAttribute("src")) {
            return script.getAttribute("src").replaceFirst("^.*?/(static|adjuncts)/[^/]+/", "") + (script.isDeferred() ? " (defer)" : "");
        }
        return "the inline script at line " + script.getStartLineNumber();
    }

    /** The selector of core 2.568.3's load listener that marks a form item {@code jenkins-form-item--tight}. */
    private static final String TIGHT_ITEM = ".optionalBlock-container > .row-group-start input[type='checkbox'], "
            + ".optional-block-start input[type='checkbox'], div > .jenkins-checkbox";

    /**
     * The state of the page of {@code form} for a fixture message (note 407), to tell apart why a
     * page did not settle: its {@code document.readyState} ("loading": HtmlUnit never initialized
     * it); whether it is still its window's page (HtmlUnit runs no script of a page that left its
     * window); the scripts of the served markup HtmlUnit never ran; how many form items core's load
     * listener marked {@code jenkins-form-item--tight} (did the load event reach the page) and how
     * many help buttons core's behaviours marked with {@code tabindex 9999} (did
     * {@code Behaviour.apply} run over the page); the prototype containers left in the form, each
     * with the list it belongs to and its parent's class and id; the list boxes still waiting for a
     * fill; the background jobs pending (a starved script thread leaves overdue jobs); and what
     * {@link ScriptLog} recorded for the page.
     */
    static String pageState(HtmlForm form, Served served) {
        HtmlPage page = (HtmlPage) form.getPage();
        List<String> out = new ArrayList<>();
        out.add("document.readyState '" + page.getReadyState() + "'");
        Page shown = page.getEnclosingWindow().getEnclosedPage();
        out.add(shown == page ? "the page is its window's page"
                : "the window shows " + (shown == null ? "no page" : shown.getUrl()) + ", not this page (HtmlUnit runs no script of"
                        + " a page that left its window)");
        List<HtmlScript> ofMarkup = served.ofMarkup(page);
        List<String> skipped = new ArrayList<>();
        for (HtmlScript script : served.skipped(page)) {
            skipped.add(describeScript(script));
        }
        out.add(skipped.isEmpty() ? "HtmlUnit ran all " + ofMarkup.size() + " scripts of the served markup"
                : "HtmlUnit never ran " + skipped.size() + " of the " + ofMarkup.size() + " scripts of the served markup: " + skipped);
        int items = 0;
        int tight = 0;
        for (DomNode n : page.querySelectorAll(".jenkins-form-item")) {
            if (n.querySelector(TIGHT_ITEM) != null) {
                items++;
                tight += hasClass((DomElement) n, "jenkins-form-item--tight") ? 1 : 0;
            }
        }
        out.add("core's load listener marked " + tight + " of " + items + " form items with a checkbox");
        int helps = 0;
        int marked = 0;
        for (DomNode n : page.querySelectorAll("a.jenkins-help-button")) {
            if (!insidePrototype(n)) {
                helps++;
                marked += "9999".equals(((DomElement) n).getAttribute("tabindex")) ? 1 : 0;
            }
        }
        out.add("core's behaviours marked " + marked + " of " + helps + " help buttons");
        List<String> containers = new ArrayList<>();
        for (DomNode n : form.querySelectorAll(".to-be-removed")) {
            containers.add(describeContainer((DomElement) n));
        }
        out.add("prototype containers in the form: " + containers);
        out.add("list boxes waiting for a fill: " + page.querySelectorAll("select.select-ajax-pending").size());
        JavaScriptJobManager jobs = page.getEnclosingWindow().getJobManager();
        JavaScriptJob earliest = jobs.getEarliestJob();
        out.add("background jobs pending: " + jobs.getJobCount() + (earliest == null ? ""
                : " (the earliest due " + (System.currentTimeMillis() - earliest.getTargetExecutionTime()) + " ms ago)"));
        ScriptLog log = ScriptLog.find(page.getWebClient());
        out.add(log == null ? "script problems and console messages: not recorded (no script log on this client)"
                : "script problems and console messages since the page was opened: " + log.since(page));
        return "page: " + String.join("; ", out);
    }

    private static String describeContainer(DomElement container) {
        String list = "";
        for (DomElement child : container.getChildElements()) {
            if (child.hasAttribute("name")) {
                list = " (of the list '" + child.getAttribute("name") + "')";
                break;
            }
        }
        DomNode parent = container.getParentNode();
        String in = parent instanceof DomElement ? describeElement((DomElement) parent) : String.valueOf(parent);
        return describeElement(container) + list + " in " + in;
    }

    private static String describeElement(DomElement element) {
        String classes = element.getAttribute("class").trim().replaceAll("\\s+", ".");
        String id = element.getAttribute("id");
        return element.getTagName() + (classes.isEmpty() ? "" : "." + classes) + (id.isEmpty() ? " (no id)" : "#" + id);
    }

    /**
     * What HtmlUnit reported for the pages of one web client (note 407): script errors, script
     * timeouts, scripts that could not be loaded, script warnings, and the page's
     * {@code console.error} and {@code console.warn}. Each report is still handed to the listener
     * and console logger it replaces, so the test log is unchanged. The page's own thread and
     * HtmlUnit's background thread both report, hence the synchronized list.
     */
    static final class ScriptLog implements JavaScriptErrorListener {
        private static final int LIMIT = 200;
        private static final int SHOWN = 20;

        private final JavaScriptErrorListener delegate;
        private final WebClient client;
        private static final Object INSTALL = new Object();

        private final List<String> entries = Collections.synchronizedList(new ArrayList<>());
        private final Map<HtmlPage, Integer> opened = Collections.synchronizedMap(new WeakHashMap<>());

        private ScriptLog(WebClient client, JavaScriptErrorListener delegate) {
            this.client = client;
            this.delegate = delegate;
        }

        /** The script log of {@code wc}, installed on first use. */
        static ScriptLog of(WebClient wc) {
            synchronized (INSTALL) {
                ScriptLog log = find(wc);
                if (log == null) {
                    log = new ScriptLog(wc, wc.getJavaScriptErrorListener());
                    wc.setJavaScriptErrorListener(log);
                    WebConsole.Logger console = wc.getWebConsole().getLogger();
                    wc.getWebConsole().setLogger(log.console(console));
                }
                return log;
            }
        }

        static ScriptLog find(WebClient wc) {
            return wc.getJavaScriptErrorListener() instanceof ScriptLog ? (ScriptLog) wc.getJavaScriptErrorListener() : null;
        }

        int size() {
            return entries.size();
        }

        /** Notes that {@code page} was opened when the log held {@code from} entries. */
        void opened(HtmlPage page, int from) {
            opened.put(page, from);
        }

        /** The entries recorded since {@code page} was opened (all of them when the log does not know the page). */
        String since(HtmlPage page) {
            List<String> out = new ArrayList<>();
            synchronized (entries) {
                for (int k = opened.getOrDefault(page, 0); k < entries.size(); k++) {
                    out.add(entries.get(k));
                }
            }
            if (out.size() > SHOWN) {
                int more = out.size() - SHOWN;
                out = new ArrayList<>(out.subList(0, SHOWN));
                out.add("... and " + more + " more");
            }
            return out.toString();
        }

        private void record(String what) {
            if (entries.size() < LIMIT) {
                Page page = client.getCurrentWindow().getEnclosedPage();
                String where = page == null ? "" : " [" + page.getUrl().getPath() + "]";
                String text = what.replaceAll("\\s+", " ").trim();
                entries.add((text.length() > 300 ? text.substring(0, 300) + "..." : text) + where);
            }
        }

        private static String firstLine(Throwable t) {
            return t == null ? "" : t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()).split("\n", 2)[0];
        }

        @Override
        public void scriptException(HtmlPage page, ScriptException scriptException) {
            record("script error: " + firstLine(scriptException));
            delegate.scriptException(page, scriptException);
        }

        @Override
        public void timeoutError(HtmlPage page, long allowedTime, long executionTime) {
            record("script timeout: " + executionTime + " ms of " + allowedTime + " ms allowed");
            delegate.timeoutError(page, allowedTime, executionTime);
        }

        @Override
        public void malformedScriptURL(HtmlPage page, String url, MalformedURLException malformedURLException) {
            record("malformed script URL " + url);
            delegate.malformedScriptURL(page, url, malformedURLException);
        }

        @Override
        public void loadScriptError(HtmlPage page, URL scriptUrl, Exception exception) {
            record("script not loaded: " + scriptUrl + ": " + firstLine(exception));
            delegate.loadScriptError(page, scriptUrl, exception);
        }

        @Override
        public void warn(String message, String sourceName, int line, String lineSource, int lineOffset) {
            record("script warning: " + message + " (" + sourceName + ":" + line + ")");
            delegate.warn(message, sourceName, line, lineSource, lineOffset);
        }

        private WebConsole.Logger console(WebConsole.Logger to) {
            return new WebConsole.Logger() {
                @Override
                public boolean isTraceEnabled() {
                    return to.isTraceEnabled();
                }

                @Override
                public void trace(Object message) {
                    to.trace(message);
                }

                @Override
                public boolean isDebugEnabled() {
                    return to.isDebugEnabled();
                }

                @Override
                public void debug(Object message) {
                    to.debug(message);
                }

                @Override
                public boolean isInfoEnabled() {
                    return to.isInfoEnabled();
                }

                @Override
                public void info(Object message) {
                    to.info(message);
                }

                @Override
                public boolean isWarnEnabled() {
                    return true;
                }

                @Override
                public void warn(Object message) {
                    record("console.warn: " + message);
                    if (to.isWarnEnabled()) {
                        to.warn(message);
                    }
                }

                @Override
                public boolean isErrorEnabled() {
                    return true;
                }

                @Override
                public void error(Object message) {
                    record("console.error: " + message);
                    if (to.isErrorEnabled()) {
                        to.error(message);
                    }
                }
            };
        }
    }

    // ------------------------------------------------------------------ what a form save answered (note 403)

    /** The most of a page's text an assertion message quotes. */
    private static final int ANSWER_TEXT_LIMIT = 1500;

    /**
     * What a form save answered, for an assertion message (note 403): {@code HTTP <status>} and the
     * refusal the page shows. That is the visible text of its error and alert elements (a refused
     * save of the Batch Control page re-shows the page with "Nothing was saved. ..." in one), else
     * the start of its main panel, else the start of the answer's text. A status code alone does
     * not say why a save was refused, and a refusal on a CI runner cannot be reproduced on demand.
     */
    static String answered(Page answer) {
        WebResponse response = answer.getWebResponse();
        List<String> shown = new ArrayList<>();
        if (answer instanceof HtmlPage) {
            HtmlPage page = (HtmlPage) answer;
            for (DomNode n : page.querySelectorAll(".error, .alert, .jenkins-alert, #error-description")) {
                String text = n.asNormalizedText().replaceAll("\\s+", " ").trim();
                if (!text.isEmpty() && !shown.contains(text)) {
                    shown.add(text);
                }
            }
            if (shown.isEmpty()) {
                DomNode main = page.querySelector("#main-panel");
                shown.add(cut((main != null ? main.asNormalizedText() : page.asNormalizedText()).replaceAll("\\s+", " ").trim()));
            }
        } else {
            shown.add(cut(RenameRefusalFixtures.visible(response.getContentAsString())));
        }
        return "HTTP " + response.getStatusCode() + ": " + String.join(" | ", shown);
    }

    private static String cut(String text) {
        return text.length() > ANSWER_TEXT_LIMIT ? text.substring(0, ANSWER_TEXT_LIMIT) + "..." : text;
    }

    /** Asserts that a form save went through (HTTP below 400); the message carries what the page showed (note 403). */
    static void assertSaved(Page answer, String what) {
        assertTrue(answer.getWebResponse().getStatusCode() < 400, () -> what + "; the save answered " + answered(answer));
    }

    /** Asserts that a form save answered {@code status}; the message carries what the page showed (note 403). */
    static void assertAnswered(int status, Page answer, String what) {
        assertEquals(status, answer.getWebResponse().getStatusCode(), () -> what + "; the save answered " + answered(answer));
    }

    /** The first input of {@code form} named {@code _.<field>} whose current value is {@code value}. */
    static org.htmlunit.html.HtmlInput inputWithValue(HtmlForm form, String field, String value) {
        for (DomNode n : form.querySelectorAll("input[name='_." + field + "']")) {
            org.htmlunit.html.HtmlInput input = (org.htmlunit.html.HtmlInput) n;
            if (value.equals(input.getValue())) {
                return input;
            }
        }
        fail("fixture: the form must carry an input _." + field + " holding " + value + "; form was: "
                + ApproverFormFixtures.excerpt(form.asXml()));
        return null;
    }

    /** The JSON object (anywhere in {@code root}) that holds {@code key}, or null. */
    static JSONObject holderOf(Object root, String key) {
        if (root instanceof JSONObject) {
            JSONObject o = (JSONObject) root;
            if (o.containsKey(key)) {
                return o;
            }
            for (Object k : o.keySet()) {
                JSONObject found = holderOf(o.get(k), key);
                if (found != null) {
                    return found;
                }
            }
        } else if (root instanceof JSONArray) {
            for (Object e : (JSONArray) root) {
                JSONObject found = holderOf(e, key);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** The channel items of a submitted form document (a single item may be sent as an object). */
    static List<JSONObject> channelItems(JSONObject form) {
        JSONObject holder = holderOf(form, "notificationChannels");
        List<JSONObject> out = new ArrayList<>();
        if (holder == null) {
            return out;
        }
        Object v = holder.get("notificationChannels");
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

    /** Replaces (or adds next to {@code pendingTimeoutHours}) the {@code notificationChannels} of a form document. */
    static JSONObject withChannels(JSONObject form, List<JSONObject> items) {
        JSONObject holder = holderOf(form, "notificationChannels");
        if (holder == null) {
            holder = holderOf(form, "pendingTimeoutHours");
        }
        assertTrue(holder != null, "fixture: the form document must carry pendingTimeoutHours: " + form);
        JSONArray array = new JSONArray();
        for (JSONObject item : items) {
            array.add(JSONObject.fromObject(item.toString()));
        }
        holder.put("notificationChannels", array);
        return form;
    }

    static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    /** Removes {@code key} from every object of a form document that holds it; returns whether one did. */
    static boolean removeKey(JSONObject form, String key) {
        boolean removed = false;
        for (JSONObject holder = holderOf(form, key); holder != null; holder = holderOf(form, key)) {
            holder.remove(key);
            removed = true;
        }
        return removed;
    }

    // ------------------------------------------------------------------ the stored configuration (UX-9, R1)

    /** The Batch Control configuration file in JENKINS_HOME. */
    static File configFile(JenkinsRule j) {
        return new File(j.jenkins.getRootDir(), BatchControlGlobalConfiguration.class.getName() + ".xml");
    }

    /**
     * The element of the stored configuration file that holds the channel named {@code name}: a
     * child of {@code notificationChannels} whose own {@code name} child reads {@code name}.
     */
    static org.w3c.dom.Element storedChannelElement(JenkinsRule j, String name) throws Exception {
        File file = configFile(j);
        assertTrue(file.isFile(), "fixture: the configuration file exists at " + file);
        javax.xml.parsers.DocumentBuilderFactory f = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        org.w3c.dom.Document doc = f.newDocumentBuilder().parse(file);
        org.w3c.dom.NodeList lists = doc.getElementsByTagName("notificationChannels");
        for (int k = 0; k < lists.getLength(); k++) {
            for (org.w3c.dom.Node c = lists.item(k).getFirstChild(); c != null; c = c.getNextSibling()) {
                if (c instanceof org.w3c.dom.Element) {
                    org.w3c.dom.Element nameEl = child((org.w3c.dom.Element) c, "name");
                    if (nameEl != null && name.equals(nameEl.getTextContent().trim())) {
                        return (org.w3c.dom.Element) c;
                    }
                }
            }
        }
        fail("fixture: the stored configuration holds no channel named " + name + ":\n"
                + new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        return null;
    }

    /** The first direct child element of {@code parent} named {@code tag}, or null. */
    static org.w3c.dom.Element child(org.w3c.dom.Element parent, String tag) {
        for (org.w3c.dom.Node c = parent.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c instanceof org.w3c.dom.Element && tag.equals(((org.w3c.dom.Element) c).getTagName())) {
                return (org.w3c.dom.Element) c;
            }
        }
        return null;
    }

    /** The texts of the element children of {@code events} (the stored event names, in order). */
    static List<String> storedEventNames(org.w3c.dom.Element events) {
        List<String> out = new ArrayList<>();
        for (org.w3c.dom.Node c = events.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c instanceof org.w3c.dom.Element) {
                out.add(c.getTextContent().trim());
            }
        }
        return out;
    }

    /** A JCasC export of the running configuration, as text. */
    static String cascExport() throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        io.jenkins.plugins.casc.ConfigurationAsCode.get().export(out);
        return out.toString(StandardCharsets.UTF_8);
    }

    /**
     * The channels of a JCasC export ({@code unclassified: batchControl: notificationChannels}),
     * by name: the attributes under the channel's symbol.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> exportedChannels(String yaml) {
        Object root = new org.yaml.snakeyaml.Yaml().load(yaml);
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        Object unclassified = root instanceof Map ? ((Map<String, Object>) root).get("unclassified") : null;
        Object batchControl = unclassified instanceof Map ? ((Map<String, Object>) unclassified).get("batchControl") : null;
        Object channels = batchControl instanceof Map ? ((Map<String, Object>) batchControl).get("notificationChannels") : null;
        assertTrue(channels instanceof List, "fixture: the export carries unclassified.batchControl.notificationChannels:\n" + yaml);
        for (Object entry : (List<Object>) channels) {
            assertTrue(entry instanceof Map && ((Map<String, Object>) entry).size() == 1,
                    "fixture: each exported channel is one symbol: " + entry);
            Object attributes = ((Map<String, Object>) entry).values().iterator().next();
            assertTrue(attributes instanceof Map, "fixture: an exported channel holds its attributes: " + entry);
            out.put(String.valueOf(((Map<String, Object>) attributes).get("name")), (Map<String, Object>) attributes);
        }
        return out;
    }
}
