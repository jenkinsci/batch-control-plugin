package io.jenkins.plugins.batchcontrol;

import hudson.ProxyConfiguration;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.tasks.Mailer;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Answer;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Hit;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import jakarta.mail.Message;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.stream.Collectors;
import jenkins.UserAgentURLConnectionDecorator;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.htmlunit.Page;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.jvnet.mock_javamail.Mailbox;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.flatten;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.monitor;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloadTest.expectedSignature;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * SPEC item 13, fifth D-88 criterion: "delivery runs on its own bounded background thread, never
 * delays the request or the e-mail, follows no redirect, uses the Jenkins proxy, retries at most
 * twice on connection failure, 429 or 5xx", with the contract's HTTP rules (any 2xx is success; a
 * 3xx is a failure; no retry on another 4xx; {@code Retry-After} in seconds or as an HTTP-date,
 * capped; one attempt while a channel is failing; a bounded queue of 1000 whose overflow is
 * dropped and logged). Matrix rows T-13-61 .. T-13-72 (note 397). Code-review fix R3 (note 400)
 * narrows the retries to failures where nothing can have reached the receiver (a refused
 * connection, a connect timeout, an unknown host) and to 429 and 5xx, as SPEC 13 says "a channel
 * receives each subscribed event once": T-13-68 and T-13-69 now expect one attempt, T-13-122 shows
 * the retries of a refused connection, T-13-125 the cap of R5, and T-13-119 and T-13-121 the
 * queued deliveries of a changed or removed channel (R2). T-13-133 (spec-review-d89 SG-D89-01,
 * note 412) shows that record export's loopback proxy bypass does not reach the channels.
 *
 * <p>Waits are shortened with the contract's tunables (connect 2 s, request 5 s unless a row says
 * otherwise, retries after 50 ms and 50 ms) and restored after each row. The plugin clock is not
 * fixed here, so an HTTP-date {@code Retry-After} is measured against real time. Each delivery is
 * one run request's REQUEST_CREATED to a generic channel, identified by its {@code requestId}; a
 * later delivery on the same channel is the barrier that proves the earlier one, with all its
 * retries, is over.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/DESIGN-CHAT-NOTIFICATIONS.md section 8 and the
 * frozen D-88 contract; no src/main knowledge.
 */
@WithJenkins
public class ChannelDeliveryTest {

    private static final String A1_MAIL = "alpha.one@example.com";

    private JenkinsRule j;
    private FreeStyleProject job;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();
    private int reasons;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        Mailbox.clearAll();
        tunables.fast();
        receiver = new ChannelFixtures.Receiver();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1"));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(Arrays.asList("a1"));
        cfg.save();
        job = j.createFreeStyleProject("batch-x");
        setBatchControl(job, new BatchControlJobProperty(true));
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
        tunables.restore();
        Mailbox.clearAll();
    }

    /**
     * T-13-61: one channel's receiver stalls past the request timeout (10 s here; one attempt since
     * R3, three before, note 400). Two requests submitted one after the other each return in under
     * 4 s, and for each the other channel's delivery and the approver's e-mail arrive within 4 s of
     * the submission, while the stalled channel still holds the first request. A request that
     * waited for the stalled channel would take at least 10 s; a shared delivery thread would hold
     * the second request's deliveries behind the stalled one for at least 10 s. A first submission
     * before any channel exists
     * takes the web client's and the mail's start-up cost out of the measured rounds (note 398:
     * the first full run measured 4.8 s for round 1 under four parallel forks).
     */
    @Test
    public void t_13_61_stalledChannelDelaysNeitherOtherChannelsNorMailNorTheRequest() throws Exception {
        JenkinsLocationConfiguration.get().setAdminAddress("batch-control@example.com");
        User.getById("a1", true).addProperty(new Mailer.UserProperty(A1_MAIL));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setEmailNotifications(true);
        cfg.save();
        tunables.set("requestTimeoutSeconds", "10");
        String warmUp = submit();
        awaitMail(A1_MAIL, warmUp); // fixture: the client, the form and the mail path are warm
        String mStall = marker("stall");
        String mFast = marker("fast");
        receiver.stallForever(mStall);
        install(channel("stalled", mStall), channel("fast", mFast));

        String second = null;
        Hit secondFast = null;
        for (int round = 1; round <= 2; round++) {
            long start = System.currentTimeMillis();
            String id = submit();
            long submitMs = System.currentTimeMillis() - start;
            assertTrue(submitMs < 4000, "round " + round + ": the request must not wait for a channel, took " + submitMs + " ms");
            Hit fast = receiver.await(mFast, id);
            assertTrue(fast.atMillis - start < 4000, "round " + round + ": the other channel must not wait for the stalled one, took "
                    + (fast.atMillis - start) + " ms");
            long mailAt = awaitMail(A1_MAIL, id);
            assertTrue(mailAt - start < 4000, "round " + round + ": the e-mail must not wait for the stalled channel, took "
                    + (mailAt - start) + " ms");
            if (round == 1) {
                receiver.await(mStall, id); // premise: the stalled channel received the first request and holds it
            } else {
                second = id;
                secondFast = fast;
            }
        }
        final String id2 = second;
        final long fastAt = secondFast.atMillis;
        assertTrue(receiver.hits(mStall, id2).stream().noneMatch(h -> h.atMillis <= fastAt),
                "premise: the stalled channel was still busy with the first request when the second reached the other channel");
    }

    /**
     * T-13-62: any 2xx is success: deliveries answered 200, 201, 202 and 204 are each sent once
     * (no retry), and the failure monitor stays quiet after these four deliveries.
     */
    @Test
    public void t_13_62_any2xxIsSuccessWithoutRetry() throws Exception {
        String m = marker("ok");
        receiver.script(m, Answer.status(200), Answer.status(201), Answer.status(202), Answer.status(204));
        install(channel("two-hundreds", m));
        List<String> ids = new ArrayList<>();
        for (int k = 0; k < 4; k++) {
            ids.add(submit());
        }
        String barrier = submit();
        receiver.await(m, barrier);
        for (String id : ids) {
            assertEquals(1, receiver.hits(m, id).size(), "a 2xx delivery is sent once: " + id);
        }
        assertEquals(5, receiver.hits(m).size(), "no retry of any 2xx");
        assertFalse(monitor().isActivated(), "2xx deliveries are successes; the monitor stays quiet");
    }

    /**
     * T-13-63: a 3xx is a failure and is never followed: three deliveries answered 302, 307 and
     * 308 with a Location on the same receiver each make one request to the webhook and none to
     * the Location, and the three failed deliveries put the channel on the monitor.
     */
    @Test
    public void t_13_63_redirectIsNotFollowedAndCountsAsFailure() throws Exception {
        String m = marker("redirect");
        String target = marker("target");
        for (int status : new int[] {302, 307, 308}) {
            receiver.script(m, Answer.status(status).header("Location", receiver.url(target)));
        }
        install(channel("redirected", m));
        List<String> ids = List.of(submit(), submit(), submit());
        eventually("the monitor shows the channel after three redirected deliveries", () -> monitor().isActivated());
        String barrier = submit();
        receiver.await(m, barrier);
        for (String id : ids) {
            assertEquals(1, receiver.hits(m, id).size(), "a 3xx is not retried: " + id);
        }
        assertTrue(receiver.hits(target).isEmpty(), "the redirect target must never be requested: " + receiver.hits(target));
    }

    /**
     * T-13-64: answered 500, 500, 200, a signed delivery is sent three times, each with the same
     * {@code X-Batch-Control-Delivery} and body {@code deliveryId} and a signature that verifies;
     * it then succeeds (the monitor stays quiet) and is not sent again.
     */
    @Test
    public void t_13_64_serverErrorIsRetriedTwiceWithTheSameDeliveryId() throws Exception {
        String m = marker("retry");
        String secret = "hmac" + marker("s");
        secretText("sig-hook", secret);
        receiver.script(m, Answer.status(500), Answer.status(500), Answer.status(200));
        GenericWebhookChannel c = channel("retried", m);
        c.setSigningCredentialsId("sig-hook");
        install(c);
        String id = submit();
        List<Hit> attempts = receiver.awaitWhere(m, h -> h.body().contains(id), 3);
        String barrier = submit();
        receiver.await(m, barrier);
        attempts = receiver.hits(m, id);
        assertEquals(3, attempts.size(), "500, 500, 200: exactly three attempts");
        String delivery = attempts.get(0).header("X-Batch-Control-Delivery");
        assertTrue(delivery != null && !delivery.isEmpty(), "the delivery id header is sent");
        for (Hit h : attempts) {
            assertEquals(delivery, h.header("X-Batch-Control-Delivery"), "a retry keeps X-Batch-Control-Delivery");
            assertEquals(delivery, h.json().get("deliveryId"), "a retry keeps the body's deliveryId");
            assertEquals(expectedSignature(secret, h.header("X-Batch-Control-Timestamp"), h.body), h.header("X-Batch-Control-Signature"),
                    "each attempt is signed over its own timestamp and body");
        }
        assertFalse(monitor().isActivated(), "the delivery succeeded on its third attempt");
    }

    /** T-13-65: answered 500, 502 and 503, a delivery is sent exactly three times (at most two retries), never a fourth. */
    @Test
    public void t_13_65_atMostTwoRetries() throws Exception {
        String m = marker("fivexx");
        receiver.script(m, Answer.status(500), Answer.status(502), Answer.status(503));
        install(channel("server-errors", m));
        String id = submit();
        receiver.awaitWhere(m, h -> h.body().contains(id), 3);
        String barrier = submit();
        receiver.await(m, barrier);
        assertEquals(3, receiver.hits(m, id).size(), "a delivery makes at most three attempts");
    }

    /** T-13-66: a 404 is not retried: one request, then the next delivery. */
    @Test
    public void t_13_66_clientErrorIsNotRetried() throws Exception {
        String m = marker("notfound");
        receiver.script(m, Answer.status(404));
        install(channel("gone", m));
        String id = submit();
        String barrier = submit();
        receiver.await(m, barrier);
        assertEquals(1, receiver.hits(m, id).size(), "a 404 is not retried");
    }

    /**
     * T-13-67: a 429 is retried after its {@code Retry-After}, not after the (50 ms) retry delay:
     * {@code Retry-After: 1} gives a gap of at least 0.9 s; an HTTP-date four seconds ahead of
     * the moment the 429 is served (whole seconds, so at least 3 s ahead, and at least 2 s even if
     * the delay is rounded down to whole seconds) gives a gap of at least 1.5 s;
     * {@code Retry-After: 120} with the cap set to 1 s is retried within 10 s. The date is computed
     * when the answer is served, not when it is scripted, so the time the first delivery takes to
     * arrive cannot shorten it (note 399).
     */
    @Test
    public void t_13_67_retryAfterIsHonouredAndCapped() throws Exception {
        String mSeconds = marker("seconds");
        String mDate = marker("date");
        String mCap = marker("cap");
        install(channel("seconds", mSeconds), channel("date", mDate), channel("cap", mCap));

        // default cap (30 s): the seconds form and the date form are honoured
        receiver.script(mSeconds, Answer.status(429).header("Retry-After", "1"));
        receiver.script(mDate, Answer.status(429).headerWhenServed("Retry-After",
                () -> DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(4))));
        String id = submit();
        List<Hit> seconds = receiver.awaitWhere(mSeconds, h -> h.body().contains(id), 2);
        long secondsGap = seconds.get(1).atMillis - seconds.get(0).atMillis;
        assertTrue(secondsGap >= 900, "Retry-After: 1 must be honoured (the retry delay is 50 ms here), gap " + secondsGap + " ms");
        List<Hit> date = receiver.awaitWhere(mDate, h -> h.body().contains(id), 2);
        long dateGap = date.get(1).atMillis - date.get(0).atMillis;
        assertTrue(dateGap >= 1500, "an HTTP-date Retry-After at least three seconds ahead when served must be honoured, gap "
                + dateGap + " ms");

        // cap set to 1 s (read at use time): Retry-After: 120 is cut to the cap
        tunables.set("retryAfterCapSeconds", "1");
        receiver.script(mCap, Answer.status(429).header("Retry-After", "120"));
        String capped = submit();
        List<Hit> cap = receiver.awaitWhere(mCap, h -> h.body().contains(capped), 2);
        long capGap = cap.get(1).atMillis - cap.get(0).atMillis;
        assertTrue(capGap < 10_000, "Retry-After is capped by retryAfterCapSeconds (1 s here), gap " + capGap + " ms");
    }

    /**
     * T-13-68 (changed by R3, note 400; was "retried twice"): a connection that closes after the
     * request was sent, without an answer, is an IOException after which the receiver may hold the
     * request, so it is not retried: three such deliveries make one attempt each (a fourth scripted
     * drop goes to the barrier), and the monitor names the channel with the failure kind
     * "connection failed". A delivery retried after a drop would take two drops more.
     */
    @Test
    public void t_13_68_droppedConnectionIsNotRetried() throws Exception {
        String m = marker("drop");
        receiver.script(m, Answer.drop(), Answer.drop(), Answer.drop(), Answer.drop());
        install(channel("dropped", m));
        List<String> ids = List.of(submit(), submit(), submit());
        String barrier = submit();
        receiver.await(m, barrier);
        for (String id : ids) {
            assertEquals(1, receiver.hits(m, id).size(), "R3: a delivery whose connection dropped after sending is not retried: " + id
                    + "; the receiver saw " + receiver.hits(m).size() + " requests");
        }
        eventually("three dropped deliveries put the channel on the monitor", () -> monitor().isActivated());
        String text = manageText();
        assertTrue(text.contains("dropped") && ChannelFixtures.lower(text).contains("connection failed"),
                "R3: the failure kind of a dropped connection is unchanged, 'connection failed': " + ApproverFormFixtures.excerpt(text));
    }

    /**
     * T-13-69 (changed by R3, note 400; was "retried twice"): a receiver that accepts the request
     * and does not answer within the request timeout (1 s here) is not retried: three such
     * deliveries make one attempt each (a fourth scripted stall goes to the barrier), and the
     * monitor names the channel with the failure kind "timed out".
     */
    @Test
    public void t_13_69_requestTimeoutIsNotRetried() throws Exception {
        tunables.set("requestTimeoutSeconds", "1");
        String m = marker("timeout");
        receiver.script(m, Answer.stalled(receiver.gate, 200), Answer.stalled(receiver.gate, 200), Answer.stalled(receiver.gate, 200),
                Answer.stalled(receiver.gate, 200));
        install(channel("slow", m));
        List<String> ids = List.of(submit(), submit(), submit());
        String barrier = submit();
        receiver.await(m, barrier);
        for (String id : ids) {
            assertEquals(1, receiver.hits(m, id).size(), "R3: a request timeout after connecting is not retried: " + id
                    + "; the receiver saw " + receiver.hits(m).size() + " requests");
        }
        eventually("three timed-out deliveries put the channel on the monitor", () -> monitor().isActivated());
        String text = manageText();
        assertTrue(text.contains("slow") && ChannelFixtures.lower(text).contains("timed out"),
                "R3: the failure kind of a request timeout is unchanged, 'timed out': " + ApproverFormFixtures.excerpt(text));
    }

    /**
     * T-13-122 (R3): a refused connection (nothing was sent) is still retried twice. The channel's
     * URL names a port with no listener; the retry delays are 2 s and 20 s. A second channel's
     * delivery of the same event marks when the first attempt was made. A receiver is bound to the
     * refused port 8 s after that, between the second attempt (about 2 s) and the third (about
     * 22 s). It receives the delivery once, at least 15 s after the mark, so it came after the
     * second delay: the first two attempts were refused and the third was made. The next delivery
     * (the barrier) also reaches it, so the first one's attempts are over. The margins (note 402)
     * hold if the two channels' first attempts are up to 6 s apart.
     */
    @Test
    public void t_13_122_refusedConnectionIsRetriedTwice() throws Exception {
        tunables.set("retryDelaysMillis", "2000,20000");
        int port = ChannelFixtures.closedPort();
        String mLate = marker("late");
        String mMark = marker("mark");
        secretText("refused-hook", "http://127.0.0.1:" + port + "/hooks/" + mLate);
        install(new GenericWebhookChannel("refused-ch", "refused-hook"), channel("mark-ch", mMark));
        String id = submit();
        Hit mark = receiver.await(mMark, id);
        long bindAt = mark.atMillis + 8000;
        Thread.sleep(Math.max(0, bindAt - System.currentTimeMillis())); // a scheduled moment between the 2nd and 3rd attempt, not an expiry
        try (ChannelFixtures.Receiver late = new ChannelFixtures.Receiver(port)) {
            Hit third = late.awaitWithin(mLate, id, 40_000); // the third attempt is due about 22 s after the first
            assertTrue(third.atMillis - mark.atMillis >= 15_000, "R3: the delivery must reach the late receiver at its third attempt (about"
                    + " 22 s after the first, after the 20 s delay), not earlier; it came after " + (third.atMillis - mark.atMillis) + " ms");
            String barrier = submit();
            late.await(mLate, barrier);
            assertEquals(1, late.hits(mLate, id).size(), "the third attempt succeeded and ended the delivery");
        }
    }

    /**
     * T-13-125 (R5): with {@code retryDelaysMillis} set to {@code 100,100,100,100} a delivery
     * answered 503 is made exactly three times (at most two retries, the extra entries ignored),
     * and a WARNING record names the property.
     */
    @Test
    public void t_13_125_extraRetryDelaysAreIgnored() throws Exception {
        tunables.set("retryDelaysMillis", "100,100,100,100");
        String m = marker("capped");
        receiver.script(m, Answer.status(503), Answer.status(503), Answer.status(503), Answer.status(503), Answer.status(503));
        install(channel("capped-retries", m));
        try (LogRecorder log = new LogRecorder().record("io.jenkins.plugins.batchcontrol", Level.ALL).capture(1000).quiet()) {
            String id = submit();
            receiver.awaitWhere(m, h -> h.body().contains(id), 3);
            String barrier = submit();
            receiver.await(m, barrier);
            assertEquals(3, receiver.hits(m, id).size(), "R5: at most two retries whatever the tunable lists");
            List<String> warnings = log.getRecords().stream().filter(r -> r.getLevel() == Level.WARNING).map(ChannelFixtures::flatten)
                    .filter(t -> t.contains("retryDelaysMillis")).collect(Collectors.toList());
            assertFalse(warnings.isEmpty(), "R5: the ignored entries are reported by a WARNING naming the property; records: "
                    + log.getRecords().stream().map(ChannelFixtures::flatten).collect(Collectors.toList()));
        }
    }

    /**
     * T-13-70: while a channel is failing (its last three deliveries failed), a delivery makes one
     * attempt only: after three 404s, a 500 is not retried.
     */
    @Test
    public void t_13_70_failingChannelMakesOneAttempt() throws Exception {
        String m = marker("failing");
        receiver.script(m, Answer.status(404), Answer.status(404), Answer.status(404), Answer.status(500));
        install(channel("failing", m));
        submit();
        submit();
        submit();
        eventually("the monitor shows the channel after three failed deliveries", () -> monitor().isActivated());
        String fourth = submit();
        String barrier = submit();
        receiver.await(m, barrier);
        assertEquals(1, receiver.hits(m, fourth).size(), "a failing channel makes one attempt without retries");
    }

    /**
     * T-13-71: with a Jenkins proxy configured, a channel whose URL names an unresolvable host is
     * delivered through the proxy (absolute request target, Jenkins User-Agent). Guard: a channel
     * on a no-proxy host goes directly to its receiver and never through the proxy.
     */
    @Test
    public void t_13_71_deliveryUsesTheJenkinsProxy() throws Exception {
        try (ChannelFixtures.Receiver proxy = new ChannelFixtures.Receiver()) {
            j.jenkins.setProxy(new ProxyConfiguration("127.0.0.1", proxy.port(), null, null, "127.0.0.1"));
            String mProxied = marker("proxied");
            String mDirect = marker("direct");
            secretText("proxied-hook", "http://hooks.example.invalid/hooks/" + mProxied);
            install(new GenericWebhookChannel("proxied", "proxied-hook"), channel("direct", mDirect));
            String id = submit();

            Hit viaProxy = proxy.await(mProxied, id);
            assertTrue(viaProxy.uri.startsWith("http://hooks.example.invalid/hooks/" + mProxied),
                    "the proxy receives the absolute target: " + viaProxy.uri);
            assertEquals(UserAgentURLConnectionDecorator.getUserAgent(), viaProxy.header("User-Agent"), "the Jenkins User-Agent is sent");
            receiver.await(mDirect, id);
            assertTrue(proxy.hits(mDirect).isEmpty(), "guard: a no-proxy host is reached directly");
        }
    }

    /**
     * T-13-133 (SPEC 13 criterion 5 "uses the Jenkins proxy"; spec-review-d89 SG-D89-01; the main
     * session's ruling and docs/DESIGN-RECORD-EXPORT.md section 7 as amended in 2d09e8f7: the
     * loopback bypass is record export's only, "D-88 channels keep the proxy for every URL"): the
     * Jenkins proxy names no no-proxy host (premise). A generic channel whose URL is
     * {@code http://127.0.0.1:<port>/hooks/...} is posted through that proxy: the proxy receives the
     * absolute loopback URL with the request, and the loopback receiver receives nothing for it.
     * Premise: the proxy is in use at all (a channel to {@code hooks.example.invalid} reaches it, as
     * in T-13-71). T-13-71 cannot tell the two behaviours apart, because it names 127.0.0.1 as a
     * no-proxy host; T-14-72 is the export twin, where the loopback URL is posted directly.
     */
    @Test
    public void t_13_133_loopbackChannelStillGoesThroughTheJenkinsProxy() throws Exception {
        try (ChannelFixtures.Receiver proxy = new ChannelFixtures.Receiver()) {
            j.jenkins.proxy = new ProxyConfiguration("127.0.0.1", proxy.port());
            String noProxy = j.jenkins.proxy.getNoProxyHost();
            assertTrue(noProxy == null || noProxy.isBlank(), "premise: no host is excluded from the Jenkins proxy: " + noProxy);
            String mProxied = marker("proxied");
            String mLoopback = marker("loopback");
            secretText("proxied-hook", "http://hooks.example.invalid/hooks/" + mProxied);
            install(new GenericWebhookChannel("proxied", "proxied-hook"), channel("loopback", mLoopback));
            String id = submit();

            proxy.await(mProxied, id); // premise: the Jenkins proxy is in use
            eventually("the loopback channel's delivery reaches the proxy or the receiver",
                    () -> !proxy.hits(mLoopback, id).isEmpty() || !receiver.hits(mLoopback, id).isEmpty());
            assertTrue(receiver.hits(mLoopback).isEmpty(),
                    "a D-88 channel to a loopback URL must not bypass the Jenkins proxy (SPEC 13 criterion 5): the receiver was"
                            + " reached directly: " + receiver.hits(mLoopback).stream().map(h -> h.uri).collect(Collectors.toList()));
            Hit viaProxy = proxy.await(mLoopback, id);
            assertTrue(viaProxy.uri.startsWith(receiver.url(mLoopback)),
                    "the proxy receives the absolute loopback URL: " + viaProxy.uri);
        } finally {
            j.jenkins.proxy = null;
        }
    }

    /**
     * T-13-72: with one channel's receiver stalled, its bounded queue (1000) fills: request creation
     * stays fast, a log record names the channel, the event and a request id of a dropped delivery,
     * and once released the channel delivers what it held (the one in flight and up to 1000 queued),
     * no more. The hold lasts until the release whatever the runner's speed (note 402): the
     * receiver has no cap and the request timeout is an hour; the drain is awaited while it makes
     * progress.
     */
    @Test
    public void t_13_72_channelQueueIsBoundedAndOverflowIsLogged() throws Exception {
        tunables.set("requestTimeoutSeconds", ChannelFixtures.HOLD_REQUEST_TIMEOUT_SECONDS);
        String m = marker("held");
        CountDownLatch release = new CountDownLatch(1);
        receiver.script(m, Answer.stalled(release, 200));
        install(channel("bounded-ch", m));
        List<String> ids = new ArrayList<>();
        Set<LogRecord> scanned = Collections.newSetFromMap(new IdentityHashMap<>());
        String dropRecord = null;
        long slowestMs = 0;
        try (LogRecorder log = new LogRecorder().record("io.jenkins.plugins.batchcontrol", Level.ALL).capture(20000).quiet()) {
            String first = createDirectly(0);
            ids.add(first);
            receiver.await(m, first); // the first delivery is in flight and held
            for (int k = 1; k <= 1600 && dropRecord == null; k++) {
                long start = System.nanoTime();
                ids.add(createDirectly(k));
                slowestMs = Math.max(slowestMs, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                if (k >= 1000 && k % 20 == 0) {
                    dropRecord = dropRecord(log.getRecords(), scanned, ids);
                }
            }
            if (dropRecord == null) {
                Thread.sleep(NotificationCapture.QUIET_PERIOD_MS); // let the dispatcher hand over the last events
                dropRecord = dropRecord(log.getRecords(), scanned, ids);
            }
        } finally {
            release.countDown();
        }
        assertTrue(slowestMs < 5000, "request creation must not wait for a full channel queue, slowest " + slowestMs + " ms");
        if (dropRecord == null) {
            fail("after " + ids.size() + " events to a stalled channel no drop naming bounded-ch, REQUEST_CREATED and a request id"
                    + " was logged: the channel queue is not bounded at 1000");
        }
        awaitWhileProgressing("the held deliveries drain", () -> receiver.hits(m).size(), 1000);
        int before = receiver.hits(m).size();
        Thread.sleep(NotificationCapture.QUIET_PERIOD_MS); // bounded wait: nothing beyond the queue may follow
        int delivered = receiver.hits(m).size();
        assertTrue(delivered >= 1000 && delivered <= 1001, "the channel delivers the one in flight and at most 1000 queued, got "
                + delivered + " (" + before + " before the quiet period) of " + ids.size() + " events");
    }

    /**
     * T-13-93 (contract amendment A5, security-41 S-41-05, P2): a channel whose receiver holds its
     * first delivery has three more queued when an administrator saves the Batch Control page
     * without it; once released, the channel's receiver gets only the delivery that was in flight.
     * Guards: the kept channel received all four events before the save and the next one after it.
     */
    @Test
    public void t_13_93_removingAChannelDropsItsQueuedDeliveries() throws Exception {
        tunables.set("requestTimeoutSeconds", ChannelFixtures.HOLD_REQUEST_TIMEOUT_SECONDS);
        String mRemoved = marker("removed");
        String mKept = marker("kept");
        CountDownLatch release = new CountDownLatch(1);
        receiver.script(mRemoved, Answer.stalled(release, 200));
        install(channel("removed-ch", mRemoved), channel("kept-ch", mKept));
        List<String> ids = new ArrayList<>();
        try {
            ids.add(submit());
            receiver.await(mRemoved, ids.get(0)); // in flight and held
            for (int k = 0; k < 3; k++) {
                ids.add(submit());
            }
            receiver.await(mKept, ids.get(3)); // every event was handed to both channels
            Page answer = ChannelFixtures.adminSaveWithChannels(j,
                    items -> items.stream().filter(i -> !"removed-ch".equals(i.optString("name"))).collect(Collectors.toList()));
            ChannelFixtures.assertSaved(answer, "premise: the administrator's save goes through");
            assertEquals(1, ChannelFixtures.storedChannels().size(), "premise: only kept-ch is left: " + ChannelFixtures.storedChannels());
        } finally {
            release.countDown();
        }
        String after = submit();
        receiver.await(mKept, after);
        Thread.sleep(NotificationCapture.QUIET_PERIOD_MS); // bounded wait: a surviving queue would post the next delivery at once
        List<String> received = new ArrayList<>();
        for (Hit h : receiver.hits(mRemoved)) {
            received.add(String.valueOf(h.json().get("requestId")));
        }
        assertEquals(List.of(ids.get(0)), received, "the removed channel delivers only what was in flight; queued: " + ids.subList(1, 4));
        for (String id : ids) {
            assertEquals(1, receiver.hits(mKept, id).size(), "guard: the kept channel received " + id);
        }
    }

    /**
     * T-13-119 (R2): flip-ch's receiver holds its first delivery and three more are queued when
     * an administrator saves the Batch Control page with flip-ch's credential changed (the name
     * kept). Once released, the old receiver has only the delivery that was in flight, and the new
     * receiver gets nothing that was queued before the save: only the next request. Guards: that
     * next request reaches the new receiver (the changed channel delivers), and the kept channel
     * received all five.
     */
    @Test
    public void t_13_119_changingAChannelDropsItsQueuedDeliveries() throws Exception {
        tunables.set("requestTimeoutSeconds", ChannelFixtures.HOLD_REQUEST_TIMEOUT_SECONDS);
        String mOld = marker("old");
        String mNew = marker("new");
        String mKept = marker("kept");
        CountDownLatch release = new CountDownLatch(1);
        receiver.script(mOld, Answer.stalled(release, 200));
        secretText("flip-new-hook", receiver.url(mNew));
        install(channel("flip-ch", mOld), channel("kept-ch", mKept));
        List<String> ids = new ArrayList<>();
        try {
            ids.add(submit());
            receiver.await(mOld, ids.get(0)); // in flight and held
            for (int k = 0; k < 3; k++) {
                ids.add(submit());
            }
            receiver.await(mKept, ids.get(3)); // every event was handed to both channels
            Page answer = ChannelFixtures.adminSaveWithChannels(j, items -> {
                for (net.sf.json.JSONObject i : items) {
                    if ("flip-ch".equals(i.optString("name"))) {
                        i.put("credentialsId", "flip-new-hook");
                    }
                }
                return items;
            });
            ChannelFixtures.assertSaved(answer, "premise: the administrator's save goes through");
            assertTrue(ChannelFixtures.storedChannels().get(0).contains("|name=flip-ch|credentialsId=flip-new-hook|"),
                    "premise: flip-ch keeps its name with the new credential: " + ChannelFixtures.storedChannels());
        } finally {
            release.countDown();
        }
        String after = submit();
        receiver.await(mNew, after);
        receiver.await(mKept, after);
        Thread.sleep(NotificationCapture.QUIET_PERIOD_MS); // bounded wait: a surviving queue would post at once after the release
        assertEquals(List.of(ids.get(0)), requestIds(mOld), "R2: the old receiver gets only what was in flight; queued: " + ids.subList(1, 4));
        assertEquals(List.of(after), requestIds(mNew), "R2: nothing queued before the save reaches the changed channel's new receiver");
        for (String id : ids) {
            assertEquals(1, receiver.hits(mKept, id).size(), "guard: the kept channel received " + id);
        }
    }

    /**
     * T-13-121 (R2): while gone-ch's receiver holds its first delivery, requests are created on
     * another thread during the whole administrator's save that removes gone-ch. Once released,
     * gone-ch's receiver has only the delivery that was in flight: no delivery queued for a channel
     * that is no longer configured is posted, including one handed over while the save ran (the
     * race is not forced; it is given the save's duration). Guards: requests were created while
     * the save ran, and the kept channel received every request.
     */
    @Test
    public void t_13_121_noDeliveryForARemovedChannelAfterTheSave() throws Exception {
        tunables.set("requestTimeoutSeconds", ChannelFixtures.HOLD_REQUEST_TIMEOUT_SECONDS);
        String mGone = marker("gone");
        String mKept = marker("kept");
        CountDownLatch release = new CountDownLatch(1);
        receiver.script(mGone, Answer.stalled(release, 200));
        install(channel("gone-ch", mGone), channel("kept-ch", mKept));
        String first = submit();
        receiver.await(mGone, first); // in flight and held
        List<String> created = Collections.synchronizedList(new ArrayList<>());
        List<Long> createdAt = Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        Thread creator = new Thread(() -> {
            for (int k = 0; k < 400 && !stop.get(); k++) {
                created.add(createDirectly(10_000 + k));
                createdAt.add(System.currentTimeMillis());
                try {
                    Thread.sleep(5); // pacing, so the requests spread over the save
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "T-13-121 request creator");
        long saveStart;
        long saveEnd;
        try {
            creator.start();
            saveStart = System.currentTimeMillis();
            Page answer = ChannelFixtures.adminSaveWithChannels(j,
                    items -> items.stream().filter(i -> !"gone-ch".equals(i.optString("name"))).collect(Collectors.toList()));
            saveEnd = System.currentTimeMillis();
            stop.set(true);
            creator.join(30_000);
            ChannelFixtures.assertSaved(answer, "premise: the administrator's save goes through");
            assertEquals(1, ChannelFixtures.storedChannels().size(), "premise: only kept-ch is left: " + ChannelFixtures.storedChannels());
        } finally {
            stop.set(true);
            release.countDown();
        }
        assertTrue(createdAt.stream().anyMatch(t -> t >= saveStart && t <= saveEnd), "premise: requests were created while the save ran");
        String barrier = submit();
        receiver.await(mKept, barrier);
        Thread.sleep(NotificationCapture.QUIET_PERIOD_MS); // bounded wait: a stray executor would post at once
        assertEquals(List.of(first), requestIds(mGone), "R2: a removed channel posts nothing but the delivery that was in flight ("
                + created.size() + " requests created around the save)");
        for (String id : new ArrayList<>(created)) {
            assertEquals(1, receiver.hits(mKept, id).size(), "guard: the kept channel received " + id);
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Waits until {@code count} reaches {@code target}; fails only if it stops growing for
     * {@link ChannelFixtures#DELIVERY_TIMEOUT_MS}, so a slow runner's drain is not cut off by a
     * fixed deadline (note 402).
     */
    private static void awaitWhileProgressing(String what, java.util.function.IntSupplier count, int target) throws InterruptedException {
        int last = count.getAsInt();
        long deadline = System.currentTimeMillis() + ChannelFixtures.DELIVERY_TIMEOUT_MS;
        while (last < target) {
            if (System.currentTimeMillis() > deadline) {
                fail(what + ": stuck at " + last + " of " + target + " for " + ChannelFixtures.DELIVERY_TIMEOUT_MS + " ms");
            }
            Thread.sleep(50); // polling with a deadline that moves only while the count grows
            int now = count.getAsInt();
            if (now > last) {
                last = now;
                deadline = System.currentTimeMillis() + ChannelFixtures.DELIVERY_TIMEOUT_MS;
            }
        }
    }

    /** The {@code requestId}s the receiver got for {@code m}, in arrival order. */
    private List<String> requestIds(String m) {
        List<String> out = new ArrayList<>();
        for (Hit h : receiver.hits(m)) {
            out.add(String.valueOf(h.json().get("requestId")));
        }
        return out;
    }

    /** What the administrator sees on {@code manage/}. */
    private String manageText() throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("admin");
        return wc.goTo("manage/").asNormalizedText();
    }

    /** A generic channel posting to {@code receiver.url(m)} through a new Secret text credential. */
    private GenericWebhookChannel channel(String name, String m) throws Exception {
        secretText(name + "-hook", receiver.url(m));
        return new GenericWebhookChannel(name, name + "-hook");
    }

    /** One run request by u1 (a distinct reason each time, D-88 note 359); returns its id. */
    private String submit() throws Exception {
        return submitRunOk(j, "u1", job, "batch run " + (++reasons), "a1");
    }

    private String createDirectly(int k) {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get().create(job, new LinkedHashMap<>(), "queued run " + k, "a1").getId();
        }
    }

    /** The first not yet scanned record that reports a dropped delivery of bounded-ch with the event and one of {@code ids}. */
    private static String dropRecord(List<LogRecord> records, Set<LogRecord> scanned, List<String> ids) {
        for (LogRecord r : records) {
            if (!scanned.add(r)) {
                continue;
            }
            String text = flatten(r);
            String lower = text.toLowerCase(Locale.ROOT);
            if (text.contains("bounded-ch") && text.contains("REQUEST_CREATED")
                    && (lower.contains("drop") || lower.contains("discard") || lower.contains("overflow") || lower.contains("full")
                    || lower.contains("capacity") || lower.contains("reject"))) {
                for (String id : ids) {
                    if (text.contains(id)) {
                        return text;
                    }
                }
            }
        }
        return null;
    }

    /** Waits (at most {@link ChannelFixtures#DELIVERY_TIMEOUT_MS}) until a mail for {@code id} reaches {@code address}; returns when it was seen. */
    private static long awaitMail(String address, String id) throws Exception {
        long deadline = System.currentTimeMillis() + ChannelFixtures.DELIVERY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (Message message : new ArrayList<>(Mailbox.get(address))) {
                Object content = message.getContent();
                if (content instanceof String && ((String) content).contains(id)) {
                    return System.currentTimeMillis();
                }
            }
            Thread.sleep(25); // polling for asynchronous delivery
        }
        fail("no mail for " + id + " reached " + address);
        return Long.MAX_VALUE;
    }
}
