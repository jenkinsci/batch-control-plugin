package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import io.jenkins.plugins.batchcontrol.ops.export.ExportBehindMonitor;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import java.util.List;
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
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.configChanges;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.manageText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Delivery timing of a failing target (SPEC item 14, D-89 criterion 4: "a batch ... the webhook
 * does not answer with 2xx, is sent again"; design section 7: the backoff, "A 429 honours
 * Retry-After, up to the backoff cap", "Retry now ... cuts the wait short" and the warning after
 * three failed batches in a row or an oldest unsent event older than one hour). Matrix rows T-14-29,
 * T-14-30 and T-14-31 (note 408).
 *
 * <p>The class runs with a 60 s backoff ({@code retryDelaysMillis=60000}), so every second attempt
 * within a row's time is caused by {@code Retry-After} or by Retry now, never by the backoff. The
 * row that needs the one-hour warning sets {@code behindWarningMinutes} for itself; the knobs are
 * read when used (Expected API).
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 7 and 8 and the
 * frozen D-89 contract (sections 3, 4 and 6); no src/main knowledge.
 */
@WithJenkins
public class ExportRetryTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private final ExportFixtures.Tunables rowTunables = new ExportFixtures.Tunables();

    @BeforeAll
    public static void knobs() {
        CLASS_TUNABLES.fast().exporter("retryDelaysMillis", "60000");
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
        ChannelFixtures.secretText("sig", "export-signing-secret");
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
        rowTunables.restore();
    }

    /**
     * T-14-29 (design section 7): the receiver answers the first batch with 429 and
     * {@code Retry-After: 2}, then 204. The same batch is posted again at least 1.9 s after the first
     * attempt and well before the 60 s backoff (under 30 s), and is then acknowledged.
     */
    @Test
    public void t_14_29_tooManyRequestsHonoursRetryAfter() throws Exception {
        String m = ChannelFixtures.marker("busy");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "busy-run");
        receiver.script(429);
        receiver.retryAfter("2");
        install(webhook("busy", "hook", "sig"));

        List<ExportFixtures.Delivery> two = receiver.awaitDeliveries(m, 2, 40_000);
        long gap = two.get(1).atMillis - two.get(0).atMillis;
        assertEquals(429, two.get(0).status, "premise: the first batch was answered 429");
        assertTrue(gap >= 1_900, "Retry-After: 2 must be honoured; the second attempt came after " + gap + " ms");
        assertTrue(gap < 30_000, "Retry-After replaces the 60 s backoff (up to the cap); the second attempt came after " + gap + " ms");
        assertEquals(ids(two.get(0)), ids(two.get(1)), "the same batch is posted again");
        receiver.awaitAcknowledged(m, "the batch after Retry-After", run(runId));
    }

    /**
     * T-14-30 (design section 8 "Retry now"; criterion 8 for the permission side, T-14-47): the
     * receiver answers 503; after the first failed batch no second attempt comes within 3 s (the
     * 60 s backoff holds). The receiver is then fixed and the administrator POSTs
     * {@code exportRetry?target=<name>}: the batch is posted again within 10 s and acknowledged, the
     * target is DELIVERING, and no CONFIG_CHANGE record is written ("It changes nothing else and is
     * not recorded"). Before the target exists the administrator opens a job page once, untimed, so
     * the 10 s are Retry now's and not the web layer's cold start, which the POST would otherwise
     * carry as the row's first HTTP request (note 411).
     */
    @Test
    public void t_14_30_retryNowSendsThePendingBatchAtOnce() throws Exception {
        String m = ChannelFixtures.marker("now");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String runId = build(j, "now-run");
        WebResponse page = ChannelFixtures.getQuery(j, "admin", "job/now-run/", null);
        assertEquals(200, page.getStatusCode(), "premise: the administrator opens a job page (the untimed warm-up of the web layer, note 411)");
        receiver.answer(503);
        install(webhook("retry-now", "hook", "sig"));
        receiver.awaitDeliveries(m, 1);
        awaitKind("retry-now", ExportStatus.Kind.NOT_DELIVERED);
        Thread.sleep(3_000); // bounded: shows the 60 s backoff holds before Retry now
        assertEquals(1, receiver.to(m).size(), "guard: without Retry now the next attempt waits for the backoff: " + receiver.summary(m));

        int records = configChanges().size();
        receiver.answer(204);
        long pressed = System.currentTimeMillis();
        WebResponse retry = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportRetry", "target=retry-now");
        assertTrue(retry.getStatusCode() < 400, "the administrator's Retry now is accepted (a redirect back), got " + retry.getStatusCode());
        receiver.awaitAcknowledged(m, "the batch sent by Retry now", run(runId));
        long took = receiver.to(m).get(1).atMillis - pressed;
        System.out.println("T-14-30 timing: Retry now posted the batch again " + took + " ms after the press");
        assertTrue(took < 10_000, "Retry now sends at once, not after the backoff; it took " + took + " ms");
        awaitCaughtUp("retry-now");
        assertEquals(ExportStatus.Kind.DELIVERING, status("retry-now").getKind(), describe(status("retry-now")));
        assertEquals(records, configChanges().size(), "Retry now is not recorded");
    }

    /**
     * T-14-31 (design section 7 "Warning"; contract {@code ExportBehindMonitor}): with the receiver
     * answering 503, Manage Jenkins does not name the target after one and after two failed batches
     * in a row (each further attempt made by Retry now), and names it, with "HTTP 503", after the
     * third; {@code ExportBehindMonitor} is then activated. Second part: with
     * {@code behindWarningMinutes=0} a target whose single failed batch is unsent is named at once
     * (the oldest unsent event is older than the limit). Guard: the first part's two-failure state
     * named neither target.
     */
    @Test
    public void t_14_31_threeFailuresInARowAreShownOnManageJenkins() throws Exception {
        String m = ChannelFixtures.marker("behind");
        ChannelFixtures.secretText("hook", receiver.url(m));
        build(j, "behind-run");
        receiver.answer(503);
        install(webhook("lag-target", "hook", "sig"));
        ExportBehindMonitor monitor = ExtensionList.lookupSingleton(ExportBehindMonitor.class);
        for (int failures = 1; failures <= 3; failures++) {
            if (failures > 1) {
                WebResponse retry = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportRetry", "target=lag-target");
                assertTrue(retry.getStatusCode() < 400, "fixture: Retry now, got " + retry.getStatusCode());
            }
            int expected = failures;
            receiver.awaitDeliveries(m, expected);
            eventually("failure " + expected + " is counted", () -> status("lag-target").getFailuresInARow() >= expected);
            if (failures < 3) {
                assertFalse(monitor.isActivated(), "after " + failures + " failed batches the target is not behind yet: "
                        + describe(status("lag-target")));
                assertFalse(manageText(j).contains("lag-target"), "after " + failures + " failures Manage Jenkins names no target");
            }
        }
        assertTrue(monitor.isActivated(), "after three failed batches in a row the monitor is activated: " + describe(status("lag-target")));
        String page = manageText(j);
        assertTrue(page.contains("lag-target") && page.contains("HTTP 503"), "Manage Jenkins names the target and its last failure: " + page);

        install();
        rowTunables.exporter("behindWarningMinutes", "0");
        String mAged = ChannelFixtures.marker("aged");
        ChannelFixtures.secretText("aged-hook", receiver.url(mAged));
        install(webhook("aged-target", "aged-hook", "sig"));
        receiver.awaitDeliveries(mAged, 1);
        eventually("the single failure is counted", () -> status("aged-target").getFailuresInARow() == 1);
        eventually("an oldest unsent event older than the limit is shown", () -> {
            try {
                return manageText(j).contains("aged-target");
            } catch (Exception e) {
                return false;
            }
        });
        assertTrue(monitor.isActivated(), "the monitor is activated by the age of the oldest unsent event");
    }

    private static List<String> ids(ExportFixtures.Delivery d) {
        return d.events().stream().map(ExportFixtures::eventId).collect(Collectors.toList());
    }
}
