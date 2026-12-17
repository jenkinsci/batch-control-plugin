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
 * dropped and logged). Matrix rows T-13-61 .. T-13-72 (note 383).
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
     * T-13-61: one channel's receiver stalls past the request timeout (10 s here, three attempts).
     * Two requests submitted one after the other each return in under 4 s, and for each the other
     * channel's delivery and the approver's e-mail arrive within 4 s of the submission, while
     * the stalled channel still holds the first request. A request that waited for the stalled
     * channel would take at least 10 s; a shared delivery thread would hold the second request's
     * deliveries behind the stalled one for 30 s. A first submission before any channel exists
     * takes the web client's and the mail's start-up cost out of the measured rounds (note 384:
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
     * arrive cannot shorten it (note 385).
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
     * T-13-68: a connection that closes without an answer (an IOException) is retried: three
     * attempts, then the next delivery.
     */
    @Test
    public void t_13_68_connectionFailureIsRetriedTwice() throws Exception {
        String m = marker("drop");
        receiver.script(m, Answer.drop(), Answer.drop(), Answer.drop());
        install(channel("dropped", m));
        String id = submit();
        String barrier = submit();
        receiver.await(m, barrier);
        assertEquals(3, receiver.hits(m, id).size(), "a connection failure is retried twice");
    }

    /** T-13-69: a receiver that does not answer within the request timeout (1 s here) is retried: three attempts. */
    @Test
    public void t_13_69_timeoutIsRetriedTwice() throws Exception {
        tunables.set("requestTimeoutSeconds", "1");
        String m = marker("timeout");
        receiver.script(m, Answer.stalled(receiver.gate, 200), Answer.stalled(receiver.gate, 200), Answer.stalled(receiver.gate, 200));
        install(channel("slow", m));
        String id = submit();
        String barrier = submit();
        receiver.await(m, barrier);
        assertEquals(3, receiver.hits(m, id).size(), "a timed-out request is retried twice");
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
     * T-13-72: with one channel's receiver stalled, its bounded queue (1000) fills: request creation
     * stays fast, a log record names the channel, the event and a request id of a dropped delivery,
     * and once released the channel delivers what it held (the one in flight and up to 1000 queued),
     * no more.
     */
    @Test
    public void t_13_72_channelQueueIsBoundedAndOverflowIsLogged() throws Exception {
        tunables.set("requestTimeoutSeconds", "300");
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
        eventually("the held deliveries drain", () -> receiver.hits(m).size() >= 1000);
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
        tunables.set("requestTimeoutSeconds", "120");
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
            assertTrue(answer.getWebResponse().getStatusCode() < 400, "premise: the administrator's save goes through");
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

    // ---------------------------------------------------------------- helpers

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
