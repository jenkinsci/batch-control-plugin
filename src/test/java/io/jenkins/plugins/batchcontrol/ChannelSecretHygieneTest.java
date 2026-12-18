package io.jenkins.plugins.batchcontrol;

import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Answer;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import jenkins.model.Jenkins;
import org.htmlunit.Page;
import org.htmlunit.html.HtmlForm;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.CONFIG_PAGE;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.assertSaved;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.closedPort;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.filesContaining;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.flatten;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.formClient;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.inputWithValue;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.monitor;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.settingsForm;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.storedChannels;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.submitSettings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 13, second D-88 criterion: "the webhook URL is held only in a Secret text credential
 * and is never logged, written to a record or shown in a result" (with the contract's log rule:
 * channel name, event, request id, status, scheme and host only; never the path, token, secret,
 * payload or response body). Matrix rows T-13-76 and T-13-77 (note 388). The record and the test
 * button's result are rows T-13-43 and T-13-37/38; the monitor is rows T-13-73 .. T-13-75.
 *
 * <p>Every URL path ends in a random marker, so the scan of every plugin log record and every
 * JENKINS_HOME file is a plain search. The failure paths are driven on purpose: some
 * {@code java.net} exceptions put the URI in their message.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/DESIGN-CHAT-NOTIFICATIONS.md sections 8 and 9
 * and the frozen D-88 contract; no src/main knowledge.
 */
@WithJenkins
public class ChannelSecretHygieneTest {

    private JenkinsRule j;
    private FreeStyleProject job;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();
    private final List<String> markers = new ArrayList<>();
    private String sigSecret;
    private String responseBody;
    private int reasons;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        tunables.fast().set("requestTimeoutSeconds", "1");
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
        sigSecret = "hmac" + marker("sig");
        responseBody = "RESPBODY" + marker("body");
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
        tunables.restore();
    }

    /**
     * T-13-76: across a success on every channel type (the generic one signed), a 404 and a 500
     * that answer with a body, a refused connection, a timeout and an ftp URL, no record of the
     * plugin's loggers, at any level, holds a URL marker, the path {@code /hooks/}, the signing
     * secret or the response body (message, parameters and the thrown chain included). Guard: a
     * record names the 404 channel and its status.
     */
    @Test
    @Tag("core")
    public void t_13_76_noLogRecordCarriesTheUrlOrASecret() throws Exception {
        List<LogRecord> records;
        try (LogRecorder log = new LogRecorder().record("io.jenkins.plugins.batchcontrol", Level.ALL).capture(50000).quiet()) {
            installEveryPath();
            String last = null;
            for (int k = 0; k < 3; k++) {
                last = submit();
            }
            for (String okMarker : markers.subList(0, 4)) {
                receiver.await(okMarker, last);
            }
            eventually("every failing channel is on the monitor (three deliveries each handled)", () -> {
                String t = manageText();
                return t.contains("nf-ch") && t.contains("err-ch") && t.contains("refused-ch") && t.contains("slow-ch")
                        && t.contains("ftp-ch");
            });
            records = new ArrayList<>(log.getRecords());
        }
        assertTrue(monitor().isActivated(), "premise: the failing channels are on the monitor");
        boolean namesFailure = false;
        for (LogRecord r : records) {
            String text = flatten(r);
            assertNoSecret(text, "log record " + r.getLoggerName() + " " + r.getLevel());
            namesFailure |= text.contains("nf-ch") && text.contains("404");
        }
        assertTrue(namesFailure, "guard: a log record names the failing channel and its HTTP status; " + records.size() + " records");
    }

    /**
     * T-13-77: after deliveries on every path and an administrator's form save that changes the
     * channel list (a CONFIG_CHANGE record), no file under JENKINS_HOME holds a URL marker or the
     * signing secret in clear. Premise: the credential store does hold the URL (it resolves to the
     * marker). Guard: some file names the channel's credential id (the channel list is saved).
     */
    @Test
    public void t_13_77_noFileCarriesTheUrlOrTheSigningSecret() throws Exception {
        installEveryPath();
        String last = null;
        for (int k = 0; k < 3; k++) {
            last = submit();
        }
        for (String okMarker : markers.subList(0, 4)) {
            receiver.await(okMarker, last);
        }
        eventually("the failing channels are on the monitor", () -> monitor().isActivated());

        JenkinsRule.WebClient wc = formClient(j, "admin");
        HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
        inputWithValue(form, "folder", "payments").setValue("payments-ops");
        Page answer = submitSettings(j, form);
        assertSaved(answer, "premise: the administrator's save goes through");
        assertTrue(storedChannels().stream().anyMatch(c -> c.contains("folder=payments-ops")), "premise: the change is stored");

        StringCredentials stored = (StringCredentials) SystemCredentialsProvider.getInstance().getCredentials().stream()
                .filter(c -> c instanceof StringCredentials && "ok-generic-hook".equals(((StringCredentials) c).getId()))
                .findFirst().orElseThrow();
        assertTrue(stored.getSecret().getPlainText().contains(markers.get(3)), "premise: the credential holds the webhook URL");

        List<String> needles = new ArrayList<>(markers);
        needles.add(sigSecret);
        needles.add(responseBody);
        List<String> leaks = filesContaining(j.jenkins.getRootDir(), needles.toArray(new String[0]));
        assertEquals(List.of(), leaks, "no JENKINS_HOME file may hold the webhook URL, the signing secret or a response body in clear");
        assertFalse(filesContaining(j.jenkins.getRootDir(), "ok-generic-hook").isEmpty(),
                "guard: the saved channel list names its credential id");
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Installs one channel per path: four that succeed (Slack, Teams, Google Chat and a signed
     * generic channel with the reason, markers 0 to 3), then 404 and 500 with a response body, a
     * refused connection, a timeout (1 s here) and an ftp URL. A last channel has the folder
     * {@code payments}; the job is outside it, so it receives nothing: it is there for the form
     * save of T-13-77.
     */
    private void installEveryPath() throws Exception {
        String mSlack = marker("okslack");
        String mTeams = marker("okteams");
        String mChat = marker("okchat");
        String mGeneric = marker("okgeneric");
        String mNotFound = marker("notfound");
        String mError = marker("error");
        String mRefused = marker("refused");
        String mSlow = marker("slow");
        String mFtp = marker("ftp");
        markers.addAll(List.of(mSlack, mTeams, mChat, mGeneric, mNotFound, mError, mRefused, mSlow, mFtp));
        receiver.answerByDefault(mNotFound, Answer.status(404).body(responseBody));
        receiver.answerByDefault(mError, Answer.status(500).body(responseBody));
        receiver.stallForever(mSlow);
        secretText("ok-slack-hook", receiver.url(mSlack));
        secretText("ok-teams-hook", receiver.url(mTeams));
        secretText("ok-chat-hook", receiver.url(mChat));
        secretText("ok-generic-hook", receiver.url(mGeneric));
        secretText("sig-hook", sigSecret);
        secretText("nf-hook", receiver.url(mNotFound));
        secretText("err-hook", receiver.url(mError));
        secretText("refused-hook", "http://127.0.0.1:" + closedPort() + "/hooks/" + mRefused);
        secretText("slow-hook", receiver.url(mSlow));
        secretText("ftp-hook", "ftp://127.0.0.1:" + receiver.port() + "/hooks/" + mFtp);
        SlackChannel slack = new SlackChannel("ok-slack", "ok-slack-hook");
        GenericWebhookChannel generic = new GenericWebhookChannel("ok-generic", "ok-generic-hook");
        generic.setSigningCredentialsId("sig-hook");
        generic.setIncludeReason(true);
        GenericWebhookChannel withFolder = new GenericWebhookChannel("folder-ch", "ok-generic-hook");
        withFolder.setFolder("payments");
        install(slack, new TeamsChannel("ok-teams", "ok-teams-hook"), new GoogleChatChannel("ok-chat", "ok-chat-hook"), generic,
                new GenericWebhookChannel("nf-ch", "nf-hook"), new GenericWebhookChannel("err-ch", "err-hook"),
                new GenericWebhookChannel("refused-ch", "refused-hook"), new GenericWebhookChannel("slow-ch", "slow-hook"),
                new GenericWebhookChannel("ftp-ch", "ftp-hook"), withFolder);
    }

    private String submit() throws Exception {
        return submitRunOk(j, "u1", job, "batch run " + (++reasons), "a1");
    }

    private String manageText() {
        try {
            JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("admin");
            return wc.goTo("manage/").asNormalizedText();
        } catch (Exception e) {
            throw new AssertionError("fixture: manage/ must open", e);
        }
    }

    private void assertNoSecret(String text, String what) {
        for (String m : markers) {
            assertFalse(text.contains(m), what + " must never carry the webhook URL (marker " + m + "): " + text);
        }
        assertFalse(text.contains("/hooks/"), what + " must never carry the URL's path: " + text);
        assertFalse(text.contains(sigSecret), what + " must never carry the signing secret: " + text);
        assertFalse(text.contains(responseBody), what + " must never carry a response body: " + text);
    }
}
