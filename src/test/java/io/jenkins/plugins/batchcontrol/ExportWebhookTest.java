package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.ProxyConfiguration;
import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.ops.export.ExportBehindMonitor;
import io.jenkins.plugins.batchcontrol.ops.export.ExportPositionLostMonitor;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.stream.Collectors;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.briefAll;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.count;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventId;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventsOf;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.lineHash;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.linesWithOffsets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.object;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.op;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.paused;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.signature;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.text;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.transition;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The webhook kind of record export target (SPEC item 14, D-89 criteria 1, 4, 7 and 8; design
 * sections 6, 7 and 8): the body and its signature, delivery with acknowledgement and resend, a
 * paused target, the {@code eventId} of design section 6, and "Send test batch". Matrix rows
 * T-14-06, T-14-25, T-14-32, T-14-40 and T-14-49 (note 408), and T-14-72 (a loopback receiver is
 * reached without the Jenkins proxy, security-42 S-42-06; note 410); after spec-review-d89 SG-D89-12
 * (note 412), T-14-87 (order within a stream), T-14-90 (a changed URL and signing secret keep the
 * cursors) and T-14-91 (the SENDING_PAST status).
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 4-9 and the
 * frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportWebhookTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    /** Knobs a single row sets for itself (read when used, Expected API); restored after each row. */
    private final ExportFixtures.Tunables rowTunables = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private String secret;

    @BeforeAll
    public static void knobs() {
        CLASS_TUNABLES.fast();
    }

    @AfterAll
    public static void restoreKnobs() {
        CLASS_TUNABLES.restore();
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        receiver = new ExportFixtures.Receiver();
        ExportFixtures.secure(j);
        secret = "sig" + UUID.randomUUID().toString().replace("-", "");
        ChannelFixtures.secretText("sig", secret);
    }

    @AfterEach
    public void tearDown() {
        rowTunables.restore();
        if (receiver != null) {
            receiver.close();
        }
    }

    /**
     * T-14-06 (design sections 6 and 7): every batch is a POST of JSON with
     * {@code X-Batch-Control-Event: export}, a UUID {@code X-Batch-Control-Delivery} of its own, a
     * Unix-seconds {@code X-Batch-Control-Timestamp} and
     * {@code X-Batch-Control-Signature: sha256=<HMAC-SHA256(secret, timestamp + "." + body)>} over
     * the body as received. The body is {@code {schema: 1, source: {instanceId, rootUrl}, target,
     * events}}: the instance id is the controller's legacy instance id, the root URL Jenkins' root
     * URL, the target the target's name; every event has {@code eventId}, {@code category},
     * {@code entity}, {@code key}, {@code op}, an ISO-8601 {@code at}, an object {@code data}, a
     * {@code transition} key and a {@code position} of {@code {stream, month, offset}} for stream
     * events. The signing secret never appears in the body. Guard: the signature does not verify
     * with another secret.
     */
    @Test
    public void t_14_06_bodyHeadersAndSignature() throws Exception {
        String m = ChannelFixtures.marker("body");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        install(webhook("audit-copy", "hook", "sig"));
        String first = build(j, "body-1");
        receiver.awaitAcknowledged(m, "the first run", run(first));
        String second = build(j, "body-2");
        receiver.awaitAcknowledged(m, "the second run", run(second));

        List<ExportFixtures.Delivery> deliveries = receiver.to(m);
        assertTrue(deliveries.size() >= 2, "premise: two batches were delivered: " + receiver.summary(m));
        List<String> deliveryIds = new ArrayList<>();
        for (ExportFixtures.Delivery d : deliveries) {
            ChannelFixtures.assertJsonPost(new ChannelFixtures.Hit(d.method, d.uri, d.headers, d.body), "an export batch");
            assertEquals("export", d.header("X-Batch-Control-Event"), "the event header of a batch");
            String delivery = d.header("X-Batch-Control-Delivery");
            assertNotNull(delivery, "every batch carries X-Batch-Control-Delivery");
            UUID.fromString(delivery);
            deliveryIds.add(delivery);
            String timestamp = d.header("X-Batch-Control-Timestamp");
            assertNotNull(timestamp, "every batch carries X-Batch-Control-Timestamp");
            assertTrue(timestamp.matches("[0-9]{9,11}"), "the timestamp is Unix seconds: " + timestamp);
            assertEquals(signature(secret, timestamp, d.body), d.header("X-Batch-Control-Signature"),
                    "X-Batch-Control-Signature must be sha256=<HMAC-SHA256(secret, timestamp + \".\" + body)>");
            assertNotEquals(signature("another-secret", timestamp, d.body), d.header("X-Batch-Control-Signature"),
                    "guard: the signature depends on the secret");
            assertFalse(d.body().contains(secret), "the signing secret never appears in the body");

            Map<String, Object> body = d.json();
            assertEquals(1L, body.get("schema"), "schema 1");
            Map<String, Object> source = object(body, "source");
            assertNotNull(source, "the body names its source");
            assertEquals(j.jenkins.getLegacyInstanceId(), text(source, "instanceId"), "source.instanceId is the legacy instance id");
            assertEquals(j.jenkins.getRootUrl(), text(source, "rootUrl"), "source.rootUrl is the Jenkins root URL");
            assertEquals("audit-copy", text(body, "target"), "the body names the target");
            for (Map<String, Object> e : eventsOf(body)) {
                for (String key : new String[] {"eventId", "category", "entity", "key", "op", "at"}) {
                    assertTrue(e.get(key) instanceof String && !((String) e.get(key)).isEmpty(), key + " is a non-empty string: " + e);
                }
                Instant.parse(text(e, "at"));
                assertTrue(e.get("data") instanceof Map, "data is an object: " + e);
                assertTrue(e.containsKey("transition"), "every event carries the transition key (null for records): " + e);
                Matcher id = ExportFixtures.STREAM_EVENT_ID.matcher(eventId(e));
                if (id.matches()) {
                    Map<String, Object> position = object(e, "position");
                    assertNotNull(position, "a stream event carries its position: " + e);
                    assertEquals(id.group(1), text(position, "stream"), "position.stream");
                    assertEquals(id.group(2), text(position, "month"), "position.month");
                    assertEquals(Long.parseLong(id.group(3)), position.get("offset"), "position.offset is the eventId's offset");
                }
            }
        }
        assertEquals(deliveryIds.size(), deliveryIds.stream().distinct().count(), "each batch has its own delivery id: " + deliveryIds);
    }

    /**
     * T-14-25 (criterion 4: "a batch ... the webhook does not answer with 2xx, is sent again"): the
     * receiver answers 503 until released. The same batch, with the same event ids, is posted again;
     * meanwhile the status is NOT_DELIVERED with the failures counted, the failure start and
     * "HTTP 503". Once the receiver answers 204, the batch is acknowledged and the status is
     * DELIVERING, caught up, with a last delivery time and no failure in a row. Guard: while the
     * first batch was still unanswered the target was not NOT_DELIVERED.
     */
    @Test
    public void t_14_25_unacknowledgedBatchIsSentAgain() throws Exception {
        String m = ChannelFixtures.marker("retry");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String r1 = build(j, "retry-1");
        String r2 = build(j, "retry-2");
        receiver.hold();
        install(webhook("retrying", "hook", "sig"));
        receiver.awaitDeliveries(m, 1);
        assertNotEquals(ExportStatus.Kind.NOT_DELIVERED, status("retrying").getKind(),
                "guard: while its first batch is still unanswered the target is not failing");
        receiver.answer(503);
        receiver.release();

        List<ExportFixtures.Delivery> failed = receiver.awaitDeliveries(m, 2);
        List<String> firstIds = ids(failed.get(0));
        assertTrue(firstIds.stream().anyMatch(id -> id.startsWith("runs/")), "premise: the first batch carries the runs: "
                + receiver.summary(m));
        assertEquals(firstIds, ids(failed.get(1)), "the batch that was not acknowledged is posted again with the same events");
        awaitKind("retrying", ExportStatus.Kind.NOT_DELIVERED);
        ExportStatus down = status("retrying");
        assertTrue(down.getFailuresInARow() >= 1, "the failures are counted: " + describe(down));
        assertNotNull(down.getFailingSince(), "the status says since when: " + describe(down));
        assertNotNull(down.getLastFailure(), "the status names the last failure: " + describe(down));
        assertTrue(down.getLastFailure().contains("HTTP 503"), "the last failure names the HTTP status: " + describe(down));

        receiver.answer(204);
        receiver.awaitAcknowledged(m, "the batch after the receiver recovers", run(r1));
        receiver.awaitAcknowledged(m, "the second run", run(r2));
        awaitCaughtUp("retrying");
        ExportStatus up = status("retrying");
        assertEquals(ExportStatus.Kind.DELIVERING, up.getKind(), "a target that delivered again is DELIVERING: " + describe(up));
        assertEquals(0, up.getFailuresInARow(), "no failure in a row after an acknowledged batch: " + describe(up));
        assertNotNull(up.getLastDeliveredAt(), "the status names the last delivery: " + describe(up));
        assertNull(up.getFailingSince(), "no failure start after an acknowledged batch: " + describe(up));
    }

    /**
     * T-14-32 (design section 8: "a paused target keeps its cursor"): a paused target posts nothing
     * while an enabled target on the same receiver receives the run and the request (barrier), and
     * its status is PAUSED. After a save that enables it (same name), it receives that run and that
     * request: nothing made while it was paused is lost. Guard: the enabled twin received both.
     */
    @Test
    public void t_14_32_pausedTargetSendsNothingAndKeepsItsPosition() throws Exception {
        String mQuiet = ChannelFixtures.marker("quiet");
        String mLive = ChannelFixtures.marker("live");
        ChannelFixtures.secretText("quiet-hook", receiver.url(mQuiet));
        ChannelFixtures.secretText("live-hook", receiver.url(mLive));
        install(paused(webhook("quiet", "quiet-hook", "sig")), webhook("live", "live-hook", "sig"));
        runControl(true);
        FreeStyleProject job = controlledJob(j, "pause-batch");
        String request = runRequest(job, "while paused");
        String runId = build(j, "pause-run");
        receiver.awaitAcknowledged(mLive, "guard: the enabled twin receives the run", run(runId));
        receiver.awaitAcknowledged(mLive, "guard: the enabled twin receives the request", transition("runRequest", request, "PENDING"));
        awaitCaughtUp("live");
        assertEquals(ExportStatus.Kind.PAUSED, status("quiet").getKind(), "a disabled target is PAUSED: " + describe(status("quiet")));
        assertTrue(receiver.to(mQuiet).isEmpty(), "a paused target posts nothing: " + receiver.summary(mQuiet));

        install(webhook("quiet", "quiet-hook", "sig"), webhook("live", "live-hook", "sig"));
        receiver.awaitAcknowledged(mQuiet, "the run made while paused", run(runId));
        receiver.awaitAcknowledged(mQuiet, "the request made while paused", transition("runRequest", request, "PENDING"));
    }

    /**
     * T-14-40 (design section 6; criterion 7: "A different record at a position used before gets a
     * different eventId"): a run record's {@code eventId} is
     * {@code runs/<YYYY-MM>/<12-digit byte offset of its line in runs/YYYY-MM.jsonl>-<first 8 hex of
     * SHA-256 of that line>}; a change record's is the same over {@code changes/YYYY-MM.jsonl}; a run
     * request's UPSERT is the same over {@code export/outbox/YYYY-MM.jsonl}, whose line at that offset
     * names the request. A target created later receives the request as a SNAPSHOT with
     * {@code snapshot/runRequest/<id>/<hex>} and no position. A resend from the month posts the run
     * record again with the same eventId (stable across resends).
     */
    @Test
    public void t_14_40_eventIdNamesPositionAndLineHash() throws Exception {
        String m = ChannelFixtures.marker("ids");
        ChannelFixtures.secretText("hook", receiver.url(m));
        install(webhook("ids", "hook", "sig"));
        YearMonth month = thisMonth();
        String monthName = StoreDataFixtures.monthName(month);
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "ids-run");
        FreeStyleProject job = controlledJob(j, "ids-batch");
        String request = runRequest(job, "event id row");
        Map<String, Object> runEvent = receiver.awaitAcknowledged(m, "the run", run(runId));
        Map<String, Object> requestEvent = receiver.awaitAcknowledged(m, "the request", transition("runRequest", request, "PENDING"));
        Map<String, Object> toggleEvent = receiver.awaitAcknowledged(m, "the CONFIG_TOGGLE",
                e -> "changeRecord".equals(ExportFixtures.entity(e)) && "CONFIG_TOGGLE".equals(text(ExportFixtures.data(e), "type")));

        assertEquals(expectedId("runs", month, ExportFixtures.runs(month), runId), eventId(runEvent),
                "a run record's eventId is runs/<month>/<offset>-<hash of its line>");
        assertEquals(expectedId("changes", month, ExportFixtures.store().resolve("changes").resolve(monthName + ".jsonl"),
                text(ExportFixtures.data(toggleEvent), "id")), eventId(toggleEvent),
                "a change record's eventId is changes/<month>/<offset>-<hash of its line>");
        Matcher outbox = ExportFixtures.STREAM_EVENT_ID.matcher(eventId(requestEvent));
        assertTrue(outbox.matches() && "entities".equals(outbox.group(1)) && monthName.equals(outbox.group(2)),
                "a request's eventId is entities/<month>/<offset>-<hash>: " + eventId(requestEvent));
        String line = linesWithOffsets(ExportFixtures.outbox(month)).get(Long.parseLong(outbox.group(3)));
        assertNotNull(line, "the eventId's offset starts a line of the outbox month file");
        assertTrue(line.contains(request), "the outbox line at that offset names the request: " + line);
        assertEquals(lineHash(line), outbox.group(4), "the eventId's hash is the first 8 hex of the SHA-256 of that outbox line");

        String mLate = ChannelFixtures.marker("late");
        ChannelFixtures.secretText("late-hook", receiver.url(mLate));
        install(webhook("ids", "hook", "sig"), webhook("ids-late", "late-hook", "sig"));
        Map<String, Object> snapshot = receiver.awaitAcknowledged(mLate, "the request as a snapshot",
                ExportFixtures.about("runRequest", request).and(e -> "SNAPSHOT".equals(op(e))));
        assertTrue(eventId(snapshot).startsWith("snapshot/runRequest/" + request + "/")
                        && ExportFixtures.SNAPSHOT_EVENT_ID.matcher(eventId(snapshot)).matches(),
                "a snapshot's eventId is snapshot/<entity>/<key>/<hash>: " + eventId(snapshot));
        assertNull(snapshot.get("position"), "a snapshot has no position: " + snapshot);

        long before = count(receiver.acknowledged(m), e -> eventId(runEvent).equals(eventId(e)));
        WebResponse resend = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportResend",
                "target=ids&month=" + monthName);
        assertTrue(resend.getStatusCode() < 400, "premise: the administrator's resend is accepted, got " + resend.getStatusCode());
        ExportFixtures.eventually("the run record is posted again after the resend",
                () -> count(receiver.acknowledged(m), e -> eventId(runEvent).equals(eventId(e))) > before);
        List<Map<String, Object>> again = receiver.acknowledged(m).stream().filter(run(runId)).collect(Collectors.toList());
        assertTrue(again.stream().allMatch(e -> eventId(runEvent).equals(eventId(e))),
                "a resend posts the same line with the same eventId: " + briefAll(again));
    }

    /**
     * T-14-49 (criterion 8; design section 8 "Send test batch"): the administrator's crumbed POST of
     * {@code descriptorByName/<WebhookExportTarget>/sendTestBatch} posts exactly one signed batch with
     * {@code X-Batch-Control-Event: export-test} and {@code "events": []}, and answers {@code ok}
     * with "HTTP 204"; a 503 answer is an {@code error} with "HTTP 503". It saves no target. A GET is
     * refused with 405 and the Manage holder's and reader's POSTs with 403, and none of them posts
     * anything.
     */
    @Test
    public void t_14_49_sendTestBatchNeedsPostAndAdministerAndSendsNoEvents() throws Exception {
        String m = ChannelFixtures.marker("test");
        ChannelFixtures.secretText("hook", receiver.url(m));
        String path = "descriptorByName/" + ExportFixtures.WEBHOOK_TYPE + "/sendTestBatch";
        String query = "credentialsId=hook&signingCredentialsId=sig";

        WebResponse get = ChannelFixtures.getQuery(j, "admin", path, query);
        assertEquals(405, get.getStatusCode(), "Send test batch requires POST");
        for (String user : new String[] {"manager", "reader"}) {
            WebResponse refused = ChannelFixtures.postQuery(j, user, path, query);
            assertEquals(403, refused.getStatusCode(), user + " may not send a test batch");
        }
        assertTrue(receiver.to(m).isEmpty(), "a refused test posts nothing: " + receiver.summary(m));

        WebResponse ok = ChannelFixtures.postQuery(j, "admin", path, query);
        assertEquals(200, ok.getStatusCode(), "the administrator's test is answered");
        assertEquals("ok", validationKind(ok), "a 2xx is ok: " + visible(ok.getContentAsString()));
        assertTrue(visible(ok.getContentAsString()).contains("HTTP 204"), "the result names the status: "
                + visible(ok.getContentAsString()));
        List<ExportFixtures.Delivery> sent = receiver.to(m);
        assertEquals(1, sent.size(), "exactly one test batch: " + receiver.summary(m));
        ExportFixtures.Delivery d = sent.get(0);
        assertEquals("export-test", d.header("X-Batch-Control-Event"), "the test batch is marked export-test");
        assertEquals(signature(secret, d.header("X-Batch-Control-Timestamp"), d.body), d.header("X-Batch-Control-Signature"),
                "the test batch is signed like a real one");
        assertTrue(eventsOf(d.json()).isEmpty(), "the test batch carries an empty event list: " + d.body());
        assertFalse(new String(d.body, StandardCharsets.UTF_8).contains(secret), "the secret is not in the body");
        assertTrue(BatchControlGlobalConfiguration.get().getExportTargets().isEmpty(), "a test saves no target");

        receiver.answer(503);
        WebResponse failed = ChannelFixtures.postQuery(j, "admin", path, query);
        assertEquals("error", validationKind(failed), "a 503 is an error: " + visible(failed.getContentAsString()));
        assertTrue(visible(failed.getContentAsString()).contains("HTTP 503"), "the result names the status");
        assertFalse(failed.getContentAsString().contains(m), "the result never shows the URL");
    }

    /**
     * T-14-72 (security-42 S-42-06; D-89 criterion 2 "http to a loopback address"; design section 12
     * "Transport"): Jenkins has an HTTP proxy configured (a recording proxy that answers 502) with no
     * no-proxy hosts. A webhook target whose URL is {@code http://127.0.0.1:<port>/...} delivers a
     * run straight to the receiver, and the administrator's "Send test batch" with that URL reaches it
     * with "HTTP 204"; the proxy sees no request for the loopback receiver. Guard: a second target to
     * {@code https://export-proxy-guard.example/hook} goes through the proxy (it sees
     * {@code CONNECT export-proxy-guard.example:443}), as D-88's poster does for every other URL.
     */
    @Test
    public void t_14_72_loopbackReceiverIsReachedWithoutTheJenkinsProxy() throws Exception {
        String m = ChannelFixtures.marker("noproxy");
        ChannelFixtures.secretText("hook", receiver.url(m));
        ChannelFixtures.secretText("tls-hook", "https://export-proxy-guard.example/hook");
        try (RecordingProxy proxy = new RecordingProxy()) {
            j.jenkins.proxy = new ProxyConfiguration("127.0.0.1", proxy.port());
            assertTrue(j.jenkins.proxy.getNoProxyHost() == null || j.jenkins.proxy.getNoProxyHost().isBlank(),
                    "premise: no host is excluded from the proxy");
            String loopback = "127.0.0.1:" + receiver.port();
            runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            install(webhook("loopback-target", "hook", "sig"), webhook("proxied-target", "tls-hook", "sig"));
            String runId = build(j, "proxy-run");

            ExportFixtures.eventually("the loopback batch arrives, or the proxy receives it",
                    () -> !receiver.acknowledged(m).isEmpty() && receiver.acknowledged(m).stream().anyMatch(run(runId))
                            || proxy.requests().stream().anyMatch(line -> line.contains(loopback)));
            assertTrue(proxy.requests().stream().noneMatch(line -> line.contains(loopback) || line.contains(m)),
                    "a batch to a loopback receiver must not go through the Jenkins proxy: " + proxy.requests());
            receiver.awaitAcknowledged(m, "the run at the loopback receiver", run(runId));

            ExportFixtures.eventually("guard: the https target goes through the proxy",
                    () -> proxy.requests().stream().anyMatch(line -> line.startsWith("CONNECT export-proxy-guard.example:443")));

            String path = "descriptorByName/" + ExportFixtures.WEBHOOK_TYPE + "/sendTestBatch";
            WebResponse test = ChannelFixtures.postQuery(j, "admin", path, "credentialsId=hook&signingCredentialsId=sig");
            assertEquals("ok", validationKind(test), "Send test batch to the loopback receiver is ok: " + visible(test.getContentAsString()));
            assertTrue(visible(test.getContentAsString()).contains("HTTP 204"), "the receiver answered it: " + visible(test.getContentAsString()));
            assertTrue(receiver.to(m).stream().anyMatch(d -> "export-test".equals(d.header("X-Batch-Control-Event"))),
                    "the test batch reached the receiver: " + receiver.summary(m));
            assertTrue(proxy.requests().stream().noneMatch(line -> line.contains(loopback) || line.contains(m)),
                    "neither the batches nor the test batch went through the proxy: " + proxy.requests());
        } finally {
            j.jenkins.proxy = null;
        }
    }

    // ================================================================== note 412 (spec-review-d89 SG-D89-12)

    /**
     * T-14-87 (design section 7 "Order within a stream is exact"; "Batch"; "Retry ... sends the same
     * batch again"; SG-D89-12): batches of 2 ({@code batchSize=2}); the receiver answers its second
     * POST with 503 and every other with 204. Three runs are made before the target is added; after
     * it, two more runs, a request that is rejected and a request that is cancelled. For each stream
     * and month, the offsets the receiver acknowledged strictly increase in delivery order; each of
     * the five runs is acknowledged exactly once, in the order of its line in the run file; each
     * request's creation is acknowledged before its decision. Premise: one POST was answered 503
     * and its events were acknowledged later.
     */
    @Test
    public void t_14_87_orderWithinAStreamIsExact() throws Exception {
        rowTunables.exporter("batchSize", "2");
        String m = ChannelFixtures.marker("order");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        List<String> runs = new ArrayList<>();
        for (int k = 1; k <= 3; k++) {
            runs.add(build(j, "order-" + k));
        }
        receiver.script(204, 503);
        install(webhook("ordered", "hook", "sig"));
        runs.add(build(j, "order-4"));
        FreeStyleProject job = controlledJob(j, "order-batch");
        String rejected = runRequest(job, "to be rejected");
        ExportFixtures.reject(rejected);
        String cancelled = runRequest(job, "to be cancelled");
        ExportFixtures.cancel(cancelled);
        runs.add(build(j, "order-5"));
        for (String r : runs) {
            receiver.awaitAcknowledged(m, r, run(r));
        }
        receiver.awaitAcknowledged(m, "the rejection", transition("runRequest", rejected, "REJECTED"));
        receiver.awaitAcknowledged(m, "the cancellation", transition("runRequest", cancelled, "CANCELLED"));
        awaitCaughtUp("ordered");

        List<ExportFixtures.Delivery> failed = receiver.to(m).stream().filter(d -> d.status == 503).collect(Collectors.toList());
        assertFalse(failed.isEmpty(), "premise: one batch was answered 503: " + receiver.summary(m));
        List<Map<String, Object>> acked = receiver.acknowledged(m);
        List<String> ackedIds = acked.stream().map(ExportFixtures::eventId).collect(Collectors.toList());
        assertTrue(ids(failed.get(0)).stream().allMatch(ackedIds::contains), "premise: the failed batch was acknowledged later: "
                + receiver.summary(m));
        String shown = briefAll(acked);

        Map<String, Long> last = new LinkedHashMap<>();
        for (String id : ackedIds) {
            Matcher position = ExportFixtures.STREAM_EVENT_ID.matcher(id);
            if (!position.matches()) {
                continue; // a SNAPSHOT event has no position in a stream
            }
            String streamMonth = position.group(1) + "/" + position.group(2);
            long offset = Long.parseLong(position.group(3));
            Long before = last.put(streamMonth, offset);
            assertTrue(before == null || offset > before, "within " + streamMonth + " the acknowledged offsets strictly increase: "
                    + before + " then " + offset + shown);
        }
        List<Integer> order = new ArrayList<>();
        for (String r : runs) {
            assertEquals(1, count(acked, run(r)), r + " is acknowledged exactly once:" + shown);
            order.add(indexOf(acked, run(r)));
        }
        for (int k = 1; k < order.size(); k++) {
            assertTrue(order.get(k - 1) < order.get(k), "the runs arrive in the order of their lines: " + runs + " at " + order + shown);
        }
        for (String[] r : new String[][] {{rejected, "REJECTED"}, {cancelled, "CANCELLED"}}) {
            int created = indexOf(acked, transition("runRequest", r[0], "PENDING"));
            int decided = indexOf(acked, transition("runRequest", r[0], r[1]));
            assertTrue(created >= 0 && created < decided, r[0] + ": the creation is acknowledged before the " + r[1] + shown);
        }
    }

    /**
     * T-14-90 (design section 8: "a changed connection, URL or credential keeps the cursors";
     * SG-D89-12): a target delivers a run to its URL (acknowledged, caught up). The administrator
     * saves the same target name with another URL credential (a second receiver path) and another
     * signing credential. A run made afterwards is delivered to the new URL, signed with the new
     * secret; the new URL receives nothing acknowledged at the old URL and no SNAPSHOT; the old URL
     * receives nothing after the save; the target reports no lost position and the position-lost
     * monitor is off. Guard: the new signature does not verify with the old secret.
     */
    @Test
    public void t_14_90_changedUrlAndSecretKeepTheCursors() throws Exception {
        String mOld = ChannelFixtures.marker("oldurl");
        String mNew = ChannelFixtures.marker("newurl");
        ChannelFixtures.secretText("hook", receiver.url(mOld));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        install(webhook("moving", "hook", "sig"));
        String first = build(j, "moving-first");
        receiver.awaitAcknowledged(mOld, "the first run at the old URL", run(first));
        awaitCaughtUp("moving");
        List<String> oldIds = receiver.acknowledged(mOld).stream().map(ExportFixtures::eventId).collect(Collectors.toList());

        String newSecret = "moved" + UUID.randomUUID().toString().replace("-", "");
        ChannelFixtures.secretText("hook-moved", receiver.url(mNew));
        ChannelFixtures.secretText("sig-moved", newSecret);
        install(webhook("moving", "hook-moved", "sig-moved"));
        int oldDeliveries = receiver.to(mOld).size();
        String second = build(j, "moving-second");
        receiver.awaitAcknowledged(mNew, "the second run at the new URL", run(second));
        awaitCaughtUp("moving");

        String shown = briefAll(receiver.sent(mNew));
        for (Map<String, Object> e : receiver.sent(mNew)) {
            assertFalse(oldIds.contains(eventId(e)), "the new URL receives nothing the old one acknowledged: " + eventId(e) + shown);
            assertNotEquals("SNAPSHOT", op(e), "a changed URL is no new target: no snapshot pass" + shown);
        }
        assertEquals(0, count(receiver.sent(mNew), run(first)), "the first run is not sent again:" + shown);
        assertEquals(oldDeliveries, receiver.to(mOld).size(), "the old URL receives nothing after the save: " + receiver.summary(mOld));
        assertNull(status("moving").getPositionLostFrom(), "no lost position: " + describe(status("moving")));
        assertFalse(ExtensionList.lookupSingleton(ExportPositionLostMonitor.class).isActivated(), "the position-lost monitor stays off");
        for (ExportFixtures.Delivery d : receiver.to(mNew)) {
            String timestamp = d.header("X-Batch-Control-Timestamp");
            assertEquals(signature(newSecret, timestamp, d.body), d.header("X-Batch-Control-Signature"), "signed with the new secret");
            assertNotEquals(signature(secret, timestamp, d.body), d.header("X-Batch-Control-Signature"), "guard: not with the old one");
        }
    }

    /**
     * T-14-91 (design section 8 "Status": "Sending past records: a backfill or resend in progress,
     * with the month reached and the snapshot count"; contract section 4 {@code getBackfillMonth()}
     * "SENDING_PAST: the month reached"; section 7 "Warning" as amended for SG-D89-10: the age
     * counts from the first failed attempt; SG-D89-12): batches of 1, {@code behindWarningMinutes=0},
     * a request timeout of an hour; a run record of M-3 exists before the target; the receiver holds
     * every request. A target added with the default start point is SENDING_PAST with the backfill
     * month M-3, a snapshot count not above its total and no failure in a row, while its first batch
     * is held; the behind monitor stays off (nothing failed). After the release the M-3 run is
     * acknowledged, and the target is caught up, DELIVERING, with no backfill month.
     */
    @Test
    public void t_14_91_backfillIsSendingPastRecords() throws Exception {
        rowTunables.exporter("batchSize", "1").exporter("behindWarningMinutes", "0")
                .poster("requestTimeoutSeconds", ChannelFixtures.HOLD_REQUEST_TIMEOUT_SECONDS);
        YearMonth m3 = thisMonth().minusMonths(3);
        String old = ExportFixtures.pastRun("past-run", m3);
        String m = ChannelFixtures.marker("past");
        ChannelFixtures.secretText("hook", receiver.url(m));
        receiver.hold();
        try {
            install(webhook("backfilling", "hook", "sig"));
            receiver.awaitDeliveries(m, 1);
            awaitKind("backfilling", ExportStatus.Kind.SENDING_PAST);
            ExportStatus past = status("backfilling");
            assertEquals(m3, past.getBackfillMonth(), "the status names the month reached: " + describe(past));
            assertTrue(past.getSnapshotDone() >= 0 && past.getSnapshotDone() <= past.getSnapshotTotal(),
                    "the snapshot count is done of total: " + past.getSnapshotDone() + "/" + past.getSnapshotTotal());
            assertEquals(0, past.getFailuresInARow(), "a backfill is no failure: " + describe(past));
            assertFalse(ExtensionList.lookupSingleton(ExportBehindMonitor.class).isActivated(),
                    "a backfill that has not failed is not behind (SG-D89-10): " + describe(past));
        } finally {
            receiver.release();
        }
        receiver.awaitAcknowledged(m, "the M-3 run", run(old));
        awaitCaughtUp("backfilling");
        ExportStatus done = status("backfilling");
        assertEquals(ExportStatus.Kind.DELIVERING, done.getKind(), "a target that caught up is DELIVERING: " + describe(done));
        assertNull(done.getBackfillMonth(), "no backfill month once caught up: " + describe(done));
    }

    // ------------------------------------------------------------------ helpers

    private static int indexOf(List<Map<String, Object>> events, java.util.function.Predicate<Map<String, Object>> filter) {
        for (int k = 0; k < events.size(); k++) {
            if (filter.test(events.get(k))) {
                return k;
            }
        }
        return -1;
    }

    private static List<String> ids(ExportFixtures.Delivery d) {
        return d.events().stream().map(ExportFixtures::eventId).collect(Collectors.toList());
    }

    /** The eventId design section 6 gives the line of {@code file} that contains {@code needle}. */
    private static String expectedId(String stream, YearMonth month, java.nio.file.Path file, String needle) throws Exception {
        LinkedHashMap<Long, String> lines = linesWithOffsets(file);
        List<Map.Entry<Long, String>> matching = lines.entrySet().stream().filter(e -> e.getValue().contains(needle))
                .collect(Collectors.toList());
        assertEquals(1, matching.size(), "premise: exactly one line of " + file + " holds " + needle + ": " + lines.values());
        Map.Entry<Long, String> line = matching.get(0);
        return stream + "/" + StoreDataFixtures.monthName(month) + "/" + String.format(java.util.Locale.ROOT, "%012d", line.getKey())
                + "-" + lineHash(line.getValue());
    }

    /**
     * A forward proxy on {@code 127.0.0.1:0} that records the request line of every connection it
     * accepts ({@code POST http://...} for plain http, {@code CONNECT host:port} for https) and
     * answers each with 502, so nothing passes through it.
     */
    static final class RecordingProxy implements AutoCloseable {
        private final ServerSocket server;
        private final List<String> requests = new CopyOnWriteArrayList<>();

        RecordingProxy() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::acceptLoop, "export-test-recording-proxy");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return server.getLocalPort();
        }

        List<String> requests() {
            return new ArrayList<>(requests);
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                try (Socket client = server.accept()) {
                    client.setSoTimeout(5000);
                    InputStream in = client.getInputStream();
                    ByteArrayOutputStream head = new ByteArrayOutputStream();
                    int c;
                    while ((c = in.read()) >= 0) {
                        head.write(c);
                        String text = head.toString(StandardCharsets.ISO_8859_1);
                        if (text.endsWith("\r\n\r\n") || head.size() > 16_384) {
                            break;
                        }
                    }
                    String text = head.toString(StandardCharsets.ISO_8859_1);
                    int eol = text.indexOf("\r\n");
                    requests.add(eol >= 0 ? text.substring(0, eol) : text);
                    OutputStream out = client.getOutputStream();
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } catch (IOException e) {
                    if (server.isClosed()) {
                        return;
                    }
                }
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
