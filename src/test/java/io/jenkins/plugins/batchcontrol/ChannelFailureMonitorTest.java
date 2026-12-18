package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Answer;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import jenkins.model.Jenkins;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.monitor;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.usernamePassword;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 13, fifth D-88 criterion, last clause: "a channel whose last three deliveries failed
 * is shown on an administrative monitor until it succeeds" (contract: {@code ChannelFailureMonitor};
 * the message names the channel and the last HTTP status or failure kind, never the URL; a
 * credential that no longer exists or has the wrong type, and a URL that is not http or https,
 * count as failed deliveries). Matrix rows T-13-73 .. T-13-75 (note 388); code-review fix R2 adds
 * T-13-120 (a changed channel leaves the monitor, note 391).
 *
 * <p>The monitor is observed through {@code isActivated()} and through what an administrator sees
 * on {@code manage/}.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/DESIGN-CHAT-NOTIFICATIONS.md section 8 and the
 * frozen D-88 contract; no src/main knowledge.
 */
@WithJenkins
public class ChannelFailureMonitorTest {

    private JenkinsRule j;
    private FreeStyleProject job;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();
    private int reasons;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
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
    }

    /**
     * T-13-73: answered 404, 404 and 404, the channel is not on the monitor after two failed
     * deliveries and is after the third; {@code manage/} then names the channel and the status,
     * not the healthy channel, and never the URL; the next successful delivery clears it. The
     * third delivery is held until the row releases it, whatever the runner's speed: the request
     * timeout is an hour, so it cannot time out (and count as the third failure, "timed out")
     * while the row reads {@code manage/} (note 393).
     */
    @Test
    public void t_13_73_threeFailedDeliveriesShowTheChannelUntilASuccess() throws Exception {
        tunables.set("requestTimeoutSeconds", ChannelFixtures.HOLD_REQUEST_TIMEOUT_SECONDS);
        String mFlaky = marker("flaky");
        String mHealthy = marker("healthy");
        CountDownLatch third = new CountDownLatch(1);
        receiver.script(mFlaky, Answer.status(404), Answer.status(404), Answer.stalled(third, 404));
        secretText("flaky-hook", receiver.url(mFlaky));
        secretText("healthy-hook", receiver.url(mHealthy));
        install(new GenericWebhookChannel("flaky-ch", "flaky-hook"), new GenericWebhookChannel("healthy-ch", "healthy-hook"));

        submit();
        submit();
        String held = submit();
        receiver.await(mFlaky, held); // the first two deliveries (404, no retry) are over; the third is held
        assertFalse(monitor().isActivated(), "two failed deliveries must not put the channel on the monitor yet");
        assertFalse(manageText().contains("flaky-ch"), "manage/ must not name the channel after two failed deliveries");

        third.countDown();
        eventually("the third failed delivery puts the channel on the monitor", () -> monitor().isActivated());
        HtmlPage manage = manage();
        String text = manage.asNormalizedText();
        String html = manage.getWebResponse().getContentAsString();
        assertTrue(text.contains("flaky-ch"), "manage/ must name the failing channel: " + ApproverFormFixtures.excerpt(text));
        assertTrue(text.contains("404"), "manage/ must name the last HTTP status: " + ApproverFormFixtures.excerpt(text));
        assertFalse(text.contains("healthy-ch"), "manage/ must not name a channel that delivers");
        assertNoUrl(html, mFlaky);

        String after = submit();
        receiver.await(mFlaky, after); // answered 200 (the script is used up)
        eventually("a successful delivery clears the monitor", () -> !monitor().isActivated());
        assertFalse(manageText().contains("flaky-ch"), "manage/ must no longer name the channel after a success");
    }

    /**
     * T-13-74: a channel whose credential no longer exists and a channel whose credential is a
     * username/password (not Secret text) count as failing: after three deliveries both are named
     * on the monitor with their failure kinds, "credential not found" and "not a Secret text
     * credential" (note 389: tightened from the word "credential", which the monitor's advice
     * sentence alone satisfied), and nothing is ever sent to the URL held in the wrong-type
     * credential's password. Guard: a healthy channel received the three events.
     */
    @Test
    public void t_13_74_missingOrWrongTypeCredentialFeedsTheMonitor() throws Exception {
        String mWrong = marker("wrongtype");
        String mHealthy = marker("healthy");
        usernamePassword("userpass-hook", "someone", receiver.url(mWrong));
        secretText("healthy-hook", receiver.url(mHealthy));
        install(new GenericWebhookChannel("missing-ch", "no-such-credential"), new GenericWebhookChannel("userpass-ch", "userpass-hook"),
                new GenericWebhookChannel("healthy-ch", "healthy-hook"));

        String last = null;
        for (int k = 0; k < 3; k++) {
            last = submit();
        }
        receiver.await(mHealthy, last);
        assertEquals(3, receiver.hits(mHealthy).size(), "guard: the healthy channel received the three events");
        eventually("both credential failures are shown on manage/", () -> {
            String t = manageTextUnchecked();
            return t.contains("missing-ch") && t.contains("userpass-ch");
        });
        assertTrue(monitor().isActivated(), "a credential failure activates the monitor");
        String text = manageText();
        for (String kind : new String[] {"credential not found", "not a secret text credential"}) {
            assertTrue(text.toLowerCase(Locale.ROOT).contains(kind), "manage/ must name the failure kind '" + kind + "': "
                    + ApproverFormFixtures.excerpt(text));
        }
        assertFalse(text.contains("healthy-ch"), "manage/ must not name a channel that delivers");
        assertTrue(receiver.hits(mWrong).isEmpty(), "a username/password credential is never used as a webhook URL: " + receiver.hits(mWrong));
        assertNoUrl(manage().getWebResponse().getContentAsString(), mWrong);
    }

    /**
     * T-13-75: a credential whose URL is not http or https ({@code ftp:}, {@code file:}) counts as a
     * failed delivery: after three deliveries both channels are named on the monitor with the
     * failure kind "unsupported URL" (note 389), and nothing reaches the receiver behind the ftp
     * URL's host and port.
     */
    @Test
    public void t_13_75_unsupportedSchemeFeedsTheMonitor() throws Exception {
        String mFtp = marker("ftp");
        String mFile = marker("file");
        String mHealthy = marker("healthy");
        secretText("ftp-hook", "ftp://127.0.0.1:" + receiver.port() + "/hooks/" + mFtp);
        secretText("file-hook", "file:///tmp/hooks/" + mFile);
        secretText("healthy-hook", receiver.url(mHealthy));
        install(new GenericWebhookChannel("ftp-ch", "ftp-hook"), new GenericWebhookChannel("file-ch", "file-hook"),
                new GenericWebhookChannel("healthy-ch", "healthy-hook"));

        String last = null;
        for (int k = 0; k < 3; k++) {
            last = submit();
        }
        receiver.await(mHealthy, last);
        eventually("both unsupported URLs are shown on manage/", () -> {
            String t = manageTextUnchecked();
            return t.contains("ftp-ch") && t.contains("file-ch");
        });
        assertTrue(monitor().isActivated(), "an unsupported URL activates the monitor");
        String text = manageText();
        assertTrue(text.toLowerCase(Locale.ROOT).contains("unsupported url"), "manage/ must name the failure kind 'unsupported URL': "
                + ApproverFormFixtures.excerpt(text));
        assertTrue(receiver.hits(mFtp).isEmpty(), "an ftp URL is never requested: " + receiver.hits(mFtp));
        String html = manage().getWebResponse().getContentAsString();
        assertNoUrl(html, mFtp);
        assertNoUrl(html, mFile);
    }

    /**
     * T-13-94 (contract amendment A5, P2): a channel on the monitor (404 three times) stays there
     * through an administrator's unchanged save of the Batch Control page (guard) and leaves it
     * when a save removes the channel: the monitor is no longer activated and {@code manage/} no
     * longer names it.
     */
    @Test
    public void t_13_94_removingAChannelClearsItsMonitorEntry() throws Exception {
        String mFlaky = marker("flaky");
        receiver.answerByDefault(mFlaky, Answer.status(404));
        secretText("flaky-hook", receiver.url(mFlaky));
        secretText("healthy-hook", receiver.url(marker("healthy")));
        install(new GenericWebhookChannel("flaky-ch", "flaky-hook"), new GenericWebhookChannel("healthy-ch", "healthy-hook"));
        for (int k = 0; k < 3; k++) {
            submit();
        }
        eventually("three failed deliveries put the channel on the monitor", () -> monitor().isActivated());

        assertTrue(ChannelFixtures.adminSaveWithChannels(j, items -> items).getWebResponse().getStatusCode() < 400,
                "premise: the unchanged save goes through");
        assertTrue(monitor().isActivated(), "guard: an unchanged save keeps the failing channel on the monitor");
        assertTrue(manageText().contains("flaky-ch"), "guard: manage/ still names the failing channel");

        assertTrue(ChannelFixtures.adminSaveWithChannels(j, items -> items.stream()
                .filter(i -> !"flaky-ch".equals(i.optString("name"))).collect(java.util.stream.Collectors.toList()))
                .getWebResponse().getStatusCode() < 400, "premise: the save without the channel goes through");
        assertEquals(1, ChannelFixtures.storedChannels().size(), "premise: only healthy-ch is left");
        eventually("removing the channel clears its monitor entry", () -> !monitor().isActivated());
        assertFalse(manageText().contains("flaky-ch"), "manage/ must no longer name the removed channel");
    }

    /**
     * T-13-120 (R2): a channel on the monitor (404 three times) stays there through an
     * administrator's unchanged save (guard) and leaves it when a save changes its settings while
     * keeping its name (its folder becomes {@code elsewhere}, so no later delivery can clear it):
     * the monitor is no longer activated and {@code manage/} no longer names it.
     */
    @Test
    public void t_13_120_changingAChannelClearsItsMonitorEntry() throws Exception {
        String mFlaky = marker("flaky");
        receiver.answerByDefault(mFlaky, Answer.status(404));
        secretText("flaky-hook", receiver.url(mFlaky));
        secretText("healthy-hook", receiver.url(marker("healthy")));
        install(new GenericWebhookChannel("flaky-ch", "flaky-hook"), new GenericWebhookChannel("healthy-ch", "healthy-hook"));
        for (int k = 0; k < 3; k++) {
            submit();
        }
        eventually("three failed deliveries put the channel on the monitor", () -> monitor().isActivated());

        assertTrue(ChannelFixtures.adminSaveWithChannels(j, items -> items).getWebResponse().getStatusCode() < 400,
                "premise: the unchanged save goes through");
        assertTrue(monitor().isActivated(), "guard: an unchanged save keeps the failing channel on the monitor");
        assertTrue(manageText().contains("flaky-ch"), "guard: manage/ still names the failing channel");

        assertTrue(ChannelFixtures.adminSaveWithChannels(j, items -> {
            for (net.sf.json.JSONObject i : items) {
                if ("flaky-ch".equals(i.optString("name"))) {
                    i.put("folder", "elsewhere");
                }
            }
            return items;
        }).getWebResponse().getStatusCode() < 400, "premise: the save with the new folder goes through");
        assertTrue(ChannelFixtures.storedChannels().get(0).contains("|name=flaky-ch|") && ChannelFixtures.storedChannels().get(0)
                .contains("|folder=elsewhere|"), "premise: flaky-ch keeps its name with the new folder: " + ChannelFixtures.storedChannels());
        eventually("changing the channel's settings clears its monitor entry", () -> !monitor().isActivated());
        assertFalse(manageText().contains("flaky-ch"), "R2: manage/ must no longer name the changed channel");
    }

    /**
     * T-13-99 (contract amendment A9): a channel whose Secret text is empty counts as failing:
     * after three deliveries {@code manage/} names it with the failure kind "empty credential".
     * Guard: a healthy channel received the three events.
     */
    @Test
    public void t_13_99_emptyCredentialFeedsTheMonitor() throws Exception {
        String mHealthy = marker("healthy");
        secretText("empty-hook", "");
        secretText("healthy-hook", receiver.url(mHealthy));
        install(new GenericWebhookChannel("empty-ch", "empty-hook"), new GenericWebhookChannel("healthy-ch", "healthy-hook"));
        String last = null;
        for (int k = 0; k < 3; k++) {
            last = submit();
        }
        receiver.await(mHealthy, last);
        assertEquals(3, receiver.hits(mHealthy).size(), "guard: the healthy channel received the three events");
        eventually("the empty credential is shown on manage/", () -> manageTextUnchecked().contains("empty-ch"));
        String text = manageText();
        assertTrue(text.toLowerCase(Locale.ROOT).contains("empty credential"), "manage/ must name the failure kind 'empty credential': "
                + ApproverFormFixtures.excerpt(text));
        assertFalse(text.contains("healthy-ch"), "manage/ must not name a channel that delivers");
    }

    // ---------------------------------------------------------------- helpers

    private String submit() throws Exception {
        return submitRunOk(j, "u1", job, "batch run " + (++reasons), "a1");
    }

    private HtmlPage manage() throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("admin");
        HtmlPage page = wc.goTo("manage/");
        assertEquals(200, page.getWebResponse().getStatusCode(), "fixture: the administrator opens manage/");
        return page;
    }

    private String manageText() throws Exception {
        return manage().asNormalizedText();
    }

    private String manageTextUnchecked() {
        try {
            return manageText();
        } catch (Exception e) {
            throw new AssertionError("fixture: manage/ must open", e);
        }
    }

    private void assertNoUrl(String html, String m) {
        assertFalse(html.contains(m), "the monitor must never show the webhook URL (its marker)");
        assertFalse(html.contains("/hooks/"), "the monitor must never show the URL's path");
        assertFalse(html.contains("127.0.0.1:" + receiver.port()), "the monitor must never show the URL's host and port");
    }
}
