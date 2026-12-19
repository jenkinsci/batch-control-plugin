package io.jenkins.plugins.batchcontrol;

import com.cloudbees.plugins.credentials.CredentialsScope;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.util.FormValidation;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Answer;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.FormJsonTap;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Hit;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.Page;
import org.htmlunit.WebResponse;
import org.htmlunit.html.HtmlForm;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.excerpt;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.CONFIG_PAGE;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.answered;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.assertJsonPost;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.assertSaved;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.channelItems;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.closedPort;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.events;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.formClient;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.getQuery;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.inputWithValue;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.lower;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.postQuery;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.q;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.settingsForm;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.storedChannels;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.submitSettings;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.usernamePassword;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.withChannels;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 13, second D-88 criterion: "only Overall/Administer can add, change or remove a channel
 * or list credentials for it; a save by a BatchControl/Manage holder without Administer leaves the
 * list unchanged. The test button requires POST and Administer, sends a fixed sample, and shows
 * only the HTTP status." Plus the contract's D-52 record for a channel change and the
 * {@code mentionGroupId} check. Matrix rows T-13-33 .. T-13-45 (note 397). The D-88 UX follow-up
 * adds the credential list's labels (UX-6, T-13-110 .. T-13-112) and the order of the credential
 * checks (UX-7, T-13-113, T-13-114); the code-review fixes add the partial submission (R1,
 * T-13-118) and the per-type URLs after the descriptor refactor (R6, T-13-126). Note 400.
 *
 * <p>Actors: {@code admin} (Overall/Administer), {@code manager} (Overall/Read, Item/Read,
 * BatchControl/Manage: enough to open and save the Batch Control page, SPEC 6), {@code reader}
 * (Overall/Read only), {@code u1} and {@code a1} for a pending request.
 *
 * <p>The system store holds three Secret text credentials ({@code hook-a}, {@code hook-b} and the
 * signing secret {@code sig-a}) and one username/password credential ({@code userpass}) whose
 * password is a receiver URL, so a type confusion would show as a request.
 *
 * <p>Crafted saves keep the rendered form and replace only {@code notificationChannels} in the
 * submitted {@code json} field ({@link ChannelFixtures.FormJsonTap}); the administrator's identical
 * crafted save is the guard that proves the crafted field reaches the server.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88) and D-52, docs/DESIGN-CHAT-NOTIFICATIONS.md sections
 * 5 and 9 and the frozen D-88 contract; no src/main knowledge.
 */
@WithJenkins
public class ChannelConfigurationSecurityTest {

    static final String SLACK = "io.jenkins.plugins.batchcontrol.ops.SlackChannel";
    static final String TEAMS = "io.jenkins.plugins.batchcontrol.ops.TeamsChannel";
    static final String CHAT = "io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel";
    static final String GENERIC = "io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel";
    static final String[] TYPES = {SLACK, TEAMS, CHAT, GENERIC};

    private JenkinsRule j;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();
    private String markerA;
    private String markerB;
    private String markerU;
    private String sigSecret;
    private FreeStyleProject job;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        tunables.fast();
        receiver = new ChannelFixtures.Receiver();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.MANAGE).everywhere().to("manager")
                .grant(Jenkins.READ).everywhere().to("reader")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1"));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setApprovers(Arrays.asList("a1"));
        cfg.save();

        markerA = marker("a");
        markerB = marker("b");
        markerU = marker("u");
        sigSecret = "sigsecret" + marker("s");
        secretText("hook-a", receiver.url(markerA));
        secretText("hook-b", receiver.url(markerB));
        secretText("sig-a", sigSecret);
        usernamePassword("userpass", "someone", receiver.url(markerU));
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

    // ================================================================== credential lists

    /**
     * T-13-33: {@code fillCredentialsIdItems} of each channel type lists, for an administrator,
     * exactly the Secret text credentials of the system store (not the username/password one);
     * for a BatchControl/Manage holder and for an Overall/Read holder it lists only the current
     * value. The method is POST only: an administrator's GET lists nothing.
     */
    @Test
    public void t_13_33_credentialListIsForAdministratorsOnly() throws Exception {
        for (String type : TYPES) {
            String path = "descriptorByName/" + type + "/fillCredentialsIdItems";
            WebResponse admin = postQuery(j, "admin", path, "credentialsId=hook-a");
            assertEquals(200, admin.getStatusCode(), type + ": premise: the administrator's list is served");
            assertEquals(Set.of("hook-a", "hook-b", "sig-a"), listBoxValues(admin, type),
                    type + ": Administer lists every Secret text credential of the system store and nothing else");
            for (String user : new String[] {"manager", "reader"}) {
                WebResponse other = postQuery(j, user, path, "credentialsId=hook-a");
                assertEquals(200, other.getStatusCode(), type + ": " + user + " gets the current value back");
                assertEquals(Set.of("hook-a"), listBoxValues(other, type),
                        type + ": without Administer only the current value may be listed (" + user + ")");
            }
            WebResponse get = getQuery(j, "admin", path, "credentialsId=hook-a");
            assertTrue(get.getStatusCode() >= 400, type + ": the list is @POST; a GET must be refused, got " + get.getStatusCode());
            assertFalse(get.getContentAsString().contains("hook-b"), type + ": a GET must not list credentials");
        }
    }

    /** T-13-34: the generic webhook's {@code fillSigningCredentialsIdItems} follows the same rule as T-13-33. */
    @Test
    public void t_13_34_signingCredentialListIsForAdministratorsOnly() throws Exception {
        String path = "descriptorByName/" + GENERIC + "/fillSigningCredentialsIdItems";
        WebResponse admin = postQuery(j, "admin", path, "signingCredentialsId=sig-a");
        assertEquals(200, admin.getStatusCode(), "premise: the administrator's list is served");
        assertEquals(Set.of("hook-a", "hook-b", "sig-a"), listBoxValues(admin, "signing"),
                "Administer lists every Secret text credential of the system store and nothing else");
        for (String user : new String[] {"manager", "reader"}) {
            WebResponse other = postQuery(j, user, path, "signingCredentialsId=sig-a");
            assertEquals(200, other.getStatusCode(), user + " gets the current value back");
            assertEquals(Set.of("sig-a"), listBoxValues(other, "signing"), "without Administer only the current value (" + user + ")");
        }
        WebResponse get = getQuery(j, "admin", path, "signingCredentialsId=sig-a");
        assertTrue(get.getStatusCode() >= 400, "the list is @POST; a GET must be refused, got " + get.getStatusCode());
    }

    // ================================================================== the test button

    /** T-13-35: a GET of {@code testChannel} (each type, administrator) is refused with 405 and sends nothing. */
    @Test
    @Tag("core")
    public void t_13_35_testButtonRefusesGet() throws Exception {
        for (String type : TYPES) {
            WebResponse get = getQuery(j, "admin", testPath(type), "credentialsId=hook-a");
            assertEquals(405, get.getStatusCode(), type + ": the test button requires POST; got " + get.getStatusCode());
            assertFalse(visible(get.getContentAsString()).contains("HTTP 200"), type + ": a GET must not show a result");
        }
        assertTrue(receiver.all().isEmpty(), "a refused GET must send nothing, the receiver saw " + receiver.all());
    }

    /**
     * T-13-36: a crumbed POST of {@code testChannel} by the Manage holder and by an Overall/Read
     * holder is refused with 403 for every type and sends nothing. Guard: the administrator's
     * identical POST is served and reaches the receiver.
     */
    @Test
    @Tag("core")
    public void t_13_36_testButtonRequiresAdminister() throws Exception {
        for (String type : TYPES) {
            for (String user : new String[] {"manager", "reader"}) {
                WebResponse r = postQuery(j, user, testPath(type), "credentialsId=hook-a");
                assertEquals(403, r.getStatusCode(), type + ": " + user + " must be refused with 403, got " + r.getStatusCode());
                assertFalse(visible(r.getContentAsString()).contains("HTTP 200"), type + ": " + user + " must not get a result");
            }
        }
        assertTrue(receiver.all().isEmpty(), "a refused test must send nothing, the receiver saw " + receiver.all());

        WebResponse admin = postQuery(j, "admin", testPath(GENERIC), "credentialsId=hook-a");
        assertEquals(200, admin.getStatusCode(), "guard: the administrator's identical POST is served");
        assertEquals(1, receiver.hits(markerA).size(), "guard: the administrator's test reaches the receiver");
    }

    /**
     * T-13-37: the administrator's test of each type sends exactly one POST of JSON to the
     * credential's URL, carrying a fixed sample (none of a pending request's data), and answers
     * {@code ok} with {@code HTTP 200}; the result never shows the receiver's response body (a
     * second marker), the URL, its path or its port. A 404 answer is an {@code error} with
     * {@code HTTP 404}, again without the body.
     */
    @Test
    public void t_13_37_testButtonShowsOnlyTheStatus() throws Exception {
        String bodyMarker = marker("respbody");
        receiver.answerByDefault(markerA, Answer.status(200).body("RESPONSE " + bodyMarker));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.save();
        String realReason = "RSNREAL" + marker("r");
        String pending = submitRunOk(j, "u1", job, realReason, "a1");

        for (String type : TYPES) {
            int before = receiver.hits(markerA).size();
            WebResponse r = postQuery(j, "admin", testPath(type), "credentialsId=hook-a"
                    + (SLACK.equals(type) ? "&mentionGroupId=" : "") + (GENERIC.equals(type) ? "&signingCredentialsId=" : ""));
            assertEquals(200, r.getStatusCode(), type + ": the administrator's test is served");
            String html = r.getContentAsString();
            assertEquals("ok", validationKind(r), type + ": a 2xx answer is ok: " + excerpt(html));
            assertTrue(visible(html).contains("HTTP 200"), type + ": the result names the status: " + excerpt(html));
            assertNoLeak(html, type, bodyMarker);

            List<Hit> hits = receiver.hits(markerA);
            assertEquals(before + 1, hits.size(), type + ": the test sends exactly one message");
            Hit sample = hits.get(hits.size() - 1);
            assertJsonPost(sample, type + " test message");
            assertFalse(sample.body().contains(pending), type + ": the sample must carry no real request id");
            assertFalse(sample.body().contains(realReason), type + ": the sample must carry no real request data");
        }

        receiver.answerByDefault(markerA, Answer.status(404).body("NOT FOUND " + bodyMarker));
        for (String type : new String[] {SLACK, GENERIC}) {
            WebResponse nf = postQuery(j, "admin", testPath(type), "credentialsId=hook-a");
            assertEquals("error", validationKind(nf), type + ": a 404 answer is an error: " + excerpt(nf.getContentAsString()));
            assertTrue(visible(nf.getContentAsString()).contains("HTTP 404"), type + ": the result names the status");
            assertNoLeak(nf.getContentAsString(), type, bodyMarker);
        }
    }

    /**
     * T-13-38: the test button's failures are an {@code error} naming a fixed failure kind and
     * nothing else: a missing credential ({@code credential not found}), a username/password
     * credential ({@code not a Secret text credential}, never used as a URL), an {@code ftp:} URL
     * ({@code unsupported URL}), a refused connection ({@code connection failed}) and a receiver
     * that never answers within the request timeout ({@code timed out}). No result shows the URL,
     * the marker or an exception.
     */
    @Test
    public void t_13_38_testButtonNamesTheFailureKind() throws Exception {
        tunables.set("requestTimeoutSeconds", "1");
        String ftpMarker = marker("ftp");
        String closedMarker = marker("closed");
        String stallMarker = marker("stall");
        secretText("ftp-hook", "ftp://127.0.0.1:" + receiver.port() + "/hooks/" + ftpMarker);
        secretText("closed-hook", "http://127.0.0.1:" + closedPort() + "/hooks/" + closedMarker);
        secretText("stall-hook", receiver.url(stallMarker));
        receiver.stallForever(stallMarker);

        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("no-such-cred", "credential not found");
        cases.put("userpass", "not a Secret text credential");
        cases.put("ftp-hook", "unsupported URL");
        cases.put("closed-hook", "connection failed");
        cases.put("stall-hook", "timed out");
        for (Map.Entry<String, String> c : cases.entrySet()) {
            WebResponse r = postQuery(j, "admin", testPath(GENERIC), "credentialsId=" + q(c.getKey()));
            String html = r.getContentAsString();
            assertEquals("error", validationKind(r), c.getKey() + ": the result must be an error: " + excerpt(html));
            assertTrue(lower(visible(html)).contains(lower(c.getValue())), c.getKey() + ": the result must name the failure kind '"
                    + c.getValue() + "': " + excerpt(visible(html)));
            for (String secret : new String[] {ftpMarker, closedMarker, stallMarker, markerU, "/hooks/"}) {
                assertFalse(html.contains(secret), c.getKey() + ": the result must never show the URL (" + secret + ")");
            }
            assertFalse(visible(html).contains("Exception"), c.getKey() + ": the result must not show an exception: " + excerpt(html));
        }
        assertTrue(receiver.hits(markerU).isEmpty(), "a username/password credential must never be used as a webhook URL");
        assertTrue(receiver.hits(ftpMarker).isEmpty(), "an ftp: URL must not be fetched");
        for (String type : TYPES) {
            WebResponse r = postQuery(j, "admin", testPath(type), "credentialsId=no-such-cred");
            assertEquals("error", validationKind(r), type + ": a missing credential is an error");
            assertTrue(lower(visible(r.getContentAsString())).contains("credential not found"), type + ": names the failure kind");
        }
    }

    /**
     * T-13-39: a 202 from Teams (Workflows accepts before it renders) is ok and says that the
     * message was accepted by Teams, with the status. Guard: the generic webhook's 202 result
     * does not speak of Teams.
     */
    @Test
    public void t_13_39_teamsTestSaysAcceptedByTeams() throws Exception {
        receiver.answerByDefault(markerA, Answer.status(202));
        WebResponse teams = postQuery(j, "admin", testPath(TEAMS), "credentialsId=hook-a");
        String text = visible(teams.getContentAsString());
        assertEquals("ok", validationKind(teams), "any 2xx is ok: " + excerpt(text));
        assertTrue(text.contains("HTTP 202"), "the result names the status: " + excerpt(text));
        assertTrue(lower(text).contains("accepted") && text.contains("Teams"), "a Teams 2xx says the message was accepted by Teams: "
                + excerpt(text));
        WebResponse generic = postQuery(j, "admin", testPath(GENERIC), "credentialsId=hook-a");
        assertEquals("ok", validationKind(generic), "guard: the generic 202 is ok too");
        assertFalse(visible(generic.getContentAsString()).contains("Teams"), "guard: only the Teams result speaks of Teams");
    }

    // ================================================================== saves of the configuration page

    /**
     * T-13-40: the Manage holder saves the rendered Batch Control page with the pending timeout
     * changed to 48. The save goes through (the timeout is stored), and the stored channel list
     * is exactly as before.
     */
    @Test
    public void t_13_40_manageHolderSaveOfTheRenderedPageKeepsTheList() throws Exception {
        installFourChannels();
        List<String> before = storedChannels();
        JenkinsRule.WebClient wc = formClient(j, "manager");
        HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
        UsabilityFixtures.setField(form, "pendingTimeoutHours", "48");
        Page answer = submitSettings(j, form);
        assertSaved(answer, "premise: the manager's save goes through");
        assertEquals(48, BatchControlGlobalConfiguration.get().getPendingTimeoutHours(), "premise: the manager's save was stored");
        assertEquals(before, storedChannels(), "a save by a BatchControl/Manage holder without Administer must keep the channel list");
    }

    /**
     * T-13-41: the Manage holder's crafted saves (the rendered form with {@code notificationChannels}
     * replaced) cannot remove every channel, point a channel at another credential, or add a
     * channel: the stored list stays exactly as before after each. Guard: the administrator's
     * identical crafted removal empties the list.
     */
    @Test
    @Tag("core")
    public void t_13_41_manageHolderCannotAddChangeOrRemoveAChannel() throws Exception {
        installFourChannels();
        List<String> before = storedChannels();
        List<JSONObject> items = adminFormChannels();
        assertEquals(before, storedChannels(), "premise: the administrator's unchanged save kept the list");

        Map<String, UnaryOperator<JSONObject>> attempts = new LinkedHashMap<>();
        attempts.put("remove every channel", f -> withChannels(f, new ArrayList<>()));
        attempts.put("point a channel at another credential", f -> {
            List<JSONObject> copy = copies(items);
            copy.get(0).put("credentialsId", "hook-b");
            copy.get(0).put("folder", "");
            return withChannels(f, copy);
        });
        attempts.put("add a channel", f -> {
            List<JSONObject> copy = copies(items);
            JSONObject extra = JSONObject.fromObject(items.get(items.size() - 1).toString());
            extra.put("name", "intruder");
            extra.put("credentialsId", "hook-b");
            copy.add(extra);
            return withChannels(f, copy);
        });
        for (Map.Entry<String, UnaryOperator<JSONObject>> attempt : attempts.entrySet()) {
            FormJsonTap tap = crafted("manager", attempt.getValue());
            assertFalse(tap.sent.isEmpty(), "premise: the crafted document was sent (" + attempt.getKey() + ")");
            assertEquals(before, storedChannels(), "a Manage holder must not " + attempt.getKey());
        }

        crafted("admin", f -> withChannels(f, new ArrayList<>()));
        assertTrue(storedChannels().isEmpty(), "guard: the administrator's identical crafted removal must empty the list");
    }

    /**
     * T-13-42: the administrator's unchanged saves of the Batch Control page and of
     * {@code manage/configure} keep the channel list exactly (including a channel with every
     * default) and write no CONFIG_CHANGE record (D-52: a save that changes nothing writes
     * nothing). Premise: the Batch Control page's form document carries every channel by name
     * (channels are configured on that page).
     */
    @Test
    public void t_13_42_administratorUnchangedSaveRoundTripsTheList() throws Exception {
        installFourChannels();
        List<String> before = storedChannels();
        int records = configChanges().size();

        List<JSONObject> items = adminFormChannels();
        String names = items.stream().map(i -> String.valueOf(i.opt("name"))).collect(Collectors.joining(","));
        for (String name : new String[] {"ops-slack", "ops-teams", "ops-chat", "ops-generic"}) {
            assertTrue(names.contains(name), "premise: the Batch Control page carries channel " + name + "; items: " + items);
        }
        assertEquals(before, storedChannels(), "the administrator's unchanged save of " + CONFIG_PAGE + " must keep the list exactly");

        JenkinsRule.WebClient wc = formClient(j, "admin");
        Page answer = submitSettings(j, settingsForm(j, wc, "manage/configure"));
        assertSaved(answer, "premise: the system configuration save goes through");
        assertEquals(before, storedChannels(), "the administrator's unchanged save of manage/configure must keep the list exactly");
        assertEquals(records, configChanges().size(), "unchanged saves must write no CONFIG_CHANGE record: " + configChanges());
    }

    /**
     * T-13-43 (D-52): the administrator changes the Slack channel's folder from {@code payments}
     * to {@code payments-ops} on the page. The change is stored, and exactly one CONFIG_CHANGE
     * record by the administrator names {@code notificationChannels}, the channel, its credential
     * id and the new folder, and never the webhook URL or the signing secret.
     */
    @Test
    public void t_13_43_channelChangeIsRecordedWithoutSecrets() throws Exception {
        installFourChannels();
        int records = configChanges().size();
        JenkinsRule.WebClient wc = formClient(j, "admin");
        HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
        inputWithValue(form, "folder", "payments").setValue("payments-ops");
        Page answer = submitSettings(j, form);
        assertSaved(answer, "premise: the administrator's save goes through");
        assertTrue(storedChannels().get(0).contains("folder=payments-ops"), "premise: the new folder is stored: " + storedChannels());

        List<ChangeRecord> after = configChanges();
        assertEquals(records + 1, after.size(), "one save that changes the channel list writes one CONFIG_CHANGE record");
        ChangeRecord record = after.get(after.size() - 1);
        assertEquals("admin", record.getUser(), "the record names the user");
        String text = record.getDetail() + " " + record.getTarget() + " " + record.getDiff();
        for (String expected : new String[] {"notificationChannels", "ops-slack", "hook-a", "payments-ops"}) {
            assertTrue(text.contains(expected), "the record must name " + expected + ": " + excerpt(text));
        }
        for (String secret : new String[] {markerA, markerB, sigSecret, "/hooks/"}) {
            assertFalse(text.contains(secret), "the record must never carry the webhook URL or the signing secret (" + secret + ")");
        }
    }

    /**
     * T-13-44: {@code SlackChannel.DescriptorImpl#doCheckMentionGroupId}: empty is ok; {@code S}
     * followed by 1 to 19 upper-case letters or digits is ok; anything else is an error.
     */
    @Test
    public void t_13_44_mentionGroupIdCheck() {
        SlackChannel.DescriptorImpl d = j.jenkins.getDescriptorByType(SlackChannel.DescriptorImpl.class);
        for (String ok : new String[] {"", "S0614TZR7", "S1", "S" + "A".repeat(19)}) {
            assertEquals(FormValidation.Kind.OK, d.doCheckMentionGroupId(ok).kind, "'" + ok + "' must be accepted");
        }
        for (String bad : new String[] {"S", "s0614TZR7", "S0614tzr7", "U0614TZR7", "S0614TZR7>", "<!channel>",
                "S0614TZR7|x", "S06-14", "S" + "A".repeat(20), "<!subteam^S0614TZR7>"}) {
            assertEquals(FormValidation.Kind.ERROR, d.doCheckMentionGroupId(bad).kind, "'" + bad + "' must be refused");
        }
    }

    /**
     * T-13-45: the administrator saves the Slack channel with {@code mentionGroupId}
     * {@code S1><!channel>}: the save is refused (HTTP 4xx) and the stored list is unchanged.
     * Guard: the same edit with the valid {@code S0614TZR8} is stored.
     */
    @Test
    public void t_13_45_invalidMentionGroupIdIsRefusedOnSave() throws Exception {
        installFourChannels();
        List<String> before = storedChannels();
        JenkinsRule.WebClient wc = formClient(j, "admin");
        HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
        inputWithValue(form, "mentionGroupId", "S0614TZR7").setValue("S1><!channel>");
        Page answer = submitSettings(j, form);
        assertTrue(answer.getWebResponse().getStatusCode() >= 400, () -> "an invalid mentionGroupId must be refused; the save answered "
                + answered(answer));
        assertEquals(before, storedChannels(), "nothing may be stored from a refused save");

        JenkinsRule.WebClient again = formClient(j, "admin");
        HtmlForm valid = settingsForm(j, again, CONFIG_PAGE);
        inputWithValue(valid, "mentionGroupId", "S0614TZR7").setValue("S0614TZR8");
        Page ok = submitSettings(j, valid);
        assertSaved(ok, "guard: a valid id is saved");
        assertTrue(storedChannels().get(0).contains("mentionGroupId=S0614TZR8"), "guard: the field is bound by the page: "
                + storedChannels());
    }

    // ================================================================== review regressions (note 398)

    /**
     * T-13-91 (contract amendment A4, security-41 S-41-04): POST {@code checkCredentialsId} on each
     * type warns an administrator, with "System" in the text, about a GLOBAL-scoped credential
     * ({@code hook-a}) and is ok for a SYSTEM-scoped one; a Manage holder and a reader get ok for
     * the GLOBAL one; a GET is refused.
     */
    @Test
    public void t_13_91_credentialScopeCheck() throws Exception {
        secretText("sys-hook", receiver.url(markerA), CredentialsScope.SYSTEM);
        for (String type : TYPES) {
            assertScopeCheck("descriptorByName/" + type + "/checkCredentialsId", "hook-a", "sys-hook", type);
        }
    }

    /** T-13-92 (A4): the same for the generic type's {@code checkSigningCredentialsId} ({@code sig-a} is GLOBAL). */
    @Test
    public void t_13_92_signingCredentialScopeCheck() throws Exception {
        secretText("sys-sig", sigSecret, CredentialsScope.SYSTEM);
        assertScopeCheck("descriptorByName/" + GENERIC + "/checkSigningCredentialsId", "sig-a", "sys-sig", "generic signing");
    }

    /**
     * T-13-95 (contract amendment A6, security-41 S-41-06): with Jenkins users
     * {@code sample-requester} and {@code sample-approver} that have distinctive full names, the
     * test button's sample on each type never carries those full names. Guard: the sample names
     * the fixed ids literally.
     */
    @Test
    public void t_13_95_testSampleDoesNotResolveUsers() throws Exception {
        hudson.model.User.getById("sample-requester", true).setFullName("SAMPLEFULLREQ Rita Real");
        hudson.model.User.getById("sample-approver", true).setFullName("SAMPLEFULLAPP Arno Real");
        for (String type : TYPES) {
            int before = receiver.hits(markerA).size();
            WebResponse r = postQuery(j, "admin", testPath(type), "credentialsId=hook-a");
            assertEquals("ok", validationKind(r), type + ": premise: the test succeeds: " + excerpt(r.getContentAsString()));
            List<Hit> hits = receiver.await(markerA, before + 1);
            String body = hits.get(before).body();
            assertFalse(body.contains("SAMPLEFULL"), type + ": the sample must not resolve its ids to Jenkins users' names: " + body);
            assertTrue(body.contains("sample-requester") && body.contains("sample-approver"),
                    type + ": guard: the sample shows its fixed ids literally: " + body);
        }
    }

    /**
     * T-13-98 (contract amendment A9): a Secret text credential holding an empty string is the
     * failure kind "empty credential" on the test button: as the webhook URL on each type, and as
     * the generic type's signing secret (then nothing is posted). Guard: the same generic test
     * with a non-empty signing secret answers ok and posts once.
     */
    @Test
    public void t_13_98_emptyCredentialIsNamedByTheTestButton() throws Exception {
        secretText("empty-hook", "");
        secretText("empty-sig", "");
        for (String type : TYPES) {
            WebResponse r = postQuery(j, "admin", testPath(type), "credentialsId=empty-hook");
            assertEquals("error", validationKind(r), type + ": an empty webhook URL is an error: " + excerpt(r.getContentAsString()));
            assertTrue(lower(visible(r.getContentAsString())).contains("empty credential"),
                    type + ": the result names the failure kind 'empty credential': " + excerpt(visible(r.getContentAsString())));
        }
        int before = receiver.hits(markerA).size();
        WebResponse unsigned = postQuery(j, "admin", testPath(GENERIC), "credentialsId=hook-a&signingCredentialsId=empty-sig");
        assertEquals("error", validationKind(unsigned), "an empty signing secret is an error: " + excerpt(unsigned.getContentAsString()));
        assertTrue(lower(visible(unsigned.getContentAsString())).contains("empty credential"),
                "the result names 'empty credential' for the signing secret: " + excerpt(visible(unsigned.getContentAsString())));
        assertEquals(before, receiver.hits(markerA).size(), "nothing is posted with an empty signing secret");

        WebResponse signed = postQuery(j, "admin", testPath(GENERIC), "credentialsId=hook-a&signingCredentialsId=sig-a");
        assertEquals("ok", validationKind(signed), "guard: a non-empty signing secret tests ok: " + excerpt(signed.getContentAsString()));
        assertEquals(before + 1, receiver.hits(markerA).size(), "guard: the signed test posts once");
    }

    /** Admin: GLOBAL warns (with "System"), SYSTEM is ok; manager and reader: ok; GET refused. */
    private void assertScopeCheck(String path, String globalId, String systemId, String what) throws Exception {
        WebResponse global = postQuery(j, "admin", path, "value=" + q(globalId));
        assertEquals(200, global.getStatusCode(), what + ": the check answers");
        assertEquals("warning", validationKind(global), what + ": a GLOBAL-scoped credential warns the administrator: "
                + excerpt(global.getContentAsString()));
        assertTrue(visible(global.getContentAsString()).contains("System"), what + ": the warning points at the System scope: "
                + excerpt(visible(global.getContentAsString())));

        WebResponse system = postQuery(j, "admin", path, "value=" + q(systemId));
        assertEquals(200, system.getStatusCode(), what + ": the check answers (SYSTEM)");
        assertOk(system, what + ": a SYSTEM-scoped credential");

        for (String user : new String[] {"manager", "reader"}) {
            WebResponse other = postQuery(j, user, path, "value=" + q(globalId));
            assertEquals(200, other.getStatusCode(), what + ": " + user + " gets an answer");
            assertOk(other, what + ": without Administer the check says nothing (" + user + ")");
        }
        WebResponse get = getQuery(j, "admin", path, "value=" + q(globalId));
        assertTrue(get.getStatusCode() >= 400, what + ": the check is @POST; a GET must be refused, got " + get.getStatusCode());
    }

    /** An ok answer: no warning or error, and no word about the scope. */
    private static void assertOk(WebResponse r, String what) {
        String kind = validationKind(r);
        assertTrue(kind.isEmpty() || "ok".equals(kind), what + " must be ok, was " + kind + ": " + excerpt(r.getContentAsString()));
        assertFalse(visible(r.getContentAsString()).contains("System"), what + " must not warn about the scope: "
                + excerpt(visible(r.getContentAsString())));
    }

    // ================================================================== UX-6: one name for a credential

    /**
     * T-13-110 (UX-6): with Secret text credentials described "D-88 test &lt;id&gt;" (hook-a, hook-b,
     * sig-a) and two whose description is empty ({@code plain-hook}) or blank
     * ({@code blank-hook}), an administrator's {@code fillCredentialsIdItems} on each type (current
     * value hook-a) and the generic {@code fillSigningCredentialsIdItems} (current value sig-a)
     * label each option {@code <id> (<description>)}, or {@code <id>} without a description; the
     * value is the id, once per credential. Guard: the values are exactly the Secret text
     * credentials (T-13-33), so the username/password one is still left out.
     */
    @Test
    public void t_13_110_credentialOptionsAreLabelledByIdAndDescription() throws Exception {
        describedExtras();
        Map<String, String> expected = new LinkedHashMap<>();
        for (String id : new String[] {"hook-a", "hook-b", "sig-a"}) {
            expected.put(id, id + " (D-88 test " + id + ")");
        }
        expected.put("plain-hook", "plain-hook");
        expected.put("blank-hook", "blank-hook");
        for (String type : TYPES) {
            List<Map<String, Object>> options = options(postQuery(j, "admin", "descriptorByName/" + type + "/fillCredentialsIdItems",
                    "credentialsId=hook-a"), type);
            assertEquals(expected, labels(options), type + ": UX-6 labels for an administrator");
            assertEquals(expected.size(), nonEmpty(options).size(), type + ": each credential is offered once: " + options);
        }
        List<Map<String, Object>> signing = options(postQuery(j, "admin", "descriptorByName/" + GENERIC + "/fillSigningCredentialsIdItems",
                "signingCredentialsId=sig-a"), "signing");
        assertEquals(expected, labels(signing), "generic signing: UX-6 labels for an administrator");
        assertEquals(expected.size(), nonEmpty(signing).size(), "generic signing: each credential is offered once: " + signing);
    }

    /**
     * T-13-111 (UX-6): an administrator's list for a stored id that names no credential
     * ({@code gone-hook}; {@code gone-sig} for the signing list) has as its first option that id,
     * labelled {@code gone-hook (not found)} and selected, followed by the T-13-110 options.
     * Guard: for a stored id that exists (hook-a) and for none, no option says "(not found)".
     */
    @Test
    public void t_13_111_storedIdThatIsGoneIsTheFirstOption() throws Exception {
        for (String type : TYPES) {
            String path = "descriptorByName/" + type + "/fillCredentialsIdItems";
            assertGoneFirst(options(postQuery(j, "admin", path, "credentialsId=gone-hook"), type), "gone-hook", type);
            for (String current : new String[] {"hook-a", ""}) {
                List<Map<String, Object>> options = options(postQuery(j, "admin", path, "credentialsId=" + q(current)), type);
                assertTrue(options.stream().noneMatch(o -> String.valueOf(o.get("name")).contains("(not found)")),
                        type + ": guard: nothing is 'not found' for the stored id '" + current + "': " + options);
                assertEquals(Set.of("hook-a", "hook-b", "sig-a"), nonEmpty(options).keySet(), type + ": guard: the list itself ('" + current + "')");
            }
        }
        String signingPath = "descriptorByName/" + GENERIC + "/fillSigningCredentialsIdItems";
        assertGoneFirst(options(postQuery(j, "admin", signingPath, "signingCredentialsId=gone-sig"), "signing"), "gone-sig", "signing");
        List<Map<String, Object>> existing = options(postQuery(j, "admin", signingPath, "signingCredentialsId=sig-a"), "signing");
        assertTrue(existing.stream().noneMatch(o -> String.valueOf(o.get("name")).contains("(not found)")),
                "signing: guard: nothing is 'not found' for an existing id: " + existing);
    }

    /**
     * T-13-112 (UX-6, P0): without Overall/Administer nothing changes. The Manage holder's and the
     * reader's lists on each type (and the generic signing list) hold only the current value, for
     * an id that exists (hook-a) and one that does not (gone-hook): no other credential id, no
     * description ("D-88 test") and no "(not found)". The two answers are the same apart from the
     * id, so the list does not tell a non-administrator whether a credential exists.
     */
    @Test
    public void t_13_112_nonAdministratorStillGetsOnlyTheCurrentValue() throws Exception {
        describedExtras();
        for (String user : new String[] {"manager", "reader"}) {
            for (String type : TYPES) {
                assertOnlyCurrent(user, "descriptorByName/" + type + "/fillCredentialsIdItems", "credentialsId", "hook-a", "gone-hook", type);
            }
            assertOnlyCurrent(user, "descriptorByName/" + GENERIC + "/fillSigningCredentialsIdItems", "signingCredentialsId", "sig-a",
                    "gone-sig", "generic signing");
        }
    }

    // ================================================================== UX-7: a missing credential is flagged

    /**
     * T-13-113 (UX-7): POST {@code checkCredentialsId} on each type, in the contract's order. For an
     * administrator: blank (empty or spaces) is ok; an id with no credential is a warning
     * containing "not found"; the username/password credential (GLOBAL scope, not Secret text) is
     * a warning containing "not a Secret text credential" (the type check comes before the scope
     * check); a GLOBAL Secret text is the "System" warning (A4, unchanged); a SYSTEM Secret text is
     * ok. A Manage holder and a reader get ok for every one of them (the permission comes first,
     * so the check does not tell them whether a credential exists).
     */
    @Test
    public void t_13_113_credentialCheckFlagsAMissingOrWrongCredential() throws Exception {
        secretText("sys-hook", receiver.url(markerA), CredentialsScope.SYSTEM);
        for (String type : TYPES) {
            assertCheckOrder("descriptorByName/" + type + "/checkCredentialsId", "hook-a", "sys-hook", type);
        }
    }

    /** T-13-114 (UX-7): the same order for the generic type's {@code checkSigningCredentialsId} (sig-a is GLOBAL). */
    @Test
    public void t_13_114_signingCredentialCheckFlagsAMissingOrWrongCredential() throws Exception {
        secretText("sys-sig", sigSecret, CredentialsScope.SYSTEM);
        assertCheckOrder("descriptorByName/" + GENERIC + "/checkSigningCredentialsId", "sig-a", "sys-sig", "generic signing");
    }

    // ================================================================== R1: a partial submission keeps the channels

    /**
     * T-13-118 (R1): the rendered Batch Control page carries {@code notificationChannelsShown} in
     * the same JSON object as the other settings (premise). An administrator's submission without
     * {@code notificationChannels} and without {@code notificationChannelsShown} (and with
     * {@code pendingTimeoutHours} 49) keeps the stored channels exactly, and the timeout is stored.
     * Guards: with a list of one channel the list is replaced by it; with
     * {@code notificationChannelsShown} and no list the channels are cleared (the page sends no
     * list once the last channel is deleted). {@code notificationChannelsShown} is never stored.
     */
    @Test
    public void t_13_118_submissionWithoutTheListKeepsTheChannels() throws Exception {
        installFourChannels();
        List<String> before = storedChannels();
        AtomicReference<String> shown = new AtomicReference<>();
        crafted("admin", f -> {
            JSONObject holder = ChannelFixtures.holderOf(f, "notificationChannelsShown");
            shown.set(holder == null ? null : String.valueOf(holder.get("notificationChannelsShown"))
                    + (holder == ChannelFixtures.holderOf(f, "pendingTimeoutHours") ? "" : " (not beside pendingTimeoutHours)"));
            ChannelFixtures.removeKey(f, "notificationChannels");
            ChannelFixtures.removeKey(f, "notificationChannelsShown");
            ChannelFixtures.holderOf(f, "pendingTimeoutHours").put("pendingTimeoutHours", 49);
            return f;
        });
        assertEquals(49, BatchControlGlobalConfiguration.get().getPendingTimeoutHours(), "premise: the partial submission was saved");
        assertEquals(before, storedChannels(), "R1: a submission that carries neither key keeps the stored channels");
        assertEquals("true", shown.get(), "R1: the rendered page carries notificationChannelsShown=true beside the other settings");

        crafted("admin", f -> withChannels(f, new ArrayList<>(channelItems(f).subList(1, 2))));
        assertEquals(List.of(before.get(1)), storedChannels(), "guard: a submitted list replaces the stored one");

        AtomicReference<Boolean> shownAgain = new AtomicReference<>();
        crafted("admin", f -> {
            shownAgain.set(ChannelFixtures.holderOf(f, "notificationChannelsShown") != null);
            ChannelFixtures.removeKey(f, "notificationChannels");
            return f;
        });
        assertEquals(Boolean.TRUE, shownAgain.get(), "premise: the page with one channel carries notificationChannelsShown");
        assertTrue(storedChannels().isEmpty(), "guard: with notificationChannelsShown and no list the channels are cleared: " + storedChannels());
        String xml = new String(java.nio.file.Files.readAllBytes(ChannelFixtures.configFile(j).toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(xml.contains("notificationChannelsShown"), "R1: notificationChannelsShown is never stored: " + excerpt(xml));
    }

    // ================================================================== R6: the per-type URLs after the refactor

    /**
     * T-13-126 (R6, guard): after the shared web methods moved to the channel descriptors' common
     * base, every concrete type still answers under {@code descriptorByName/<FQCN>/}: POST
     * {@code fillCredentialsIdItems} is a list box of the Secret text credentials, POST
     * {@code checkCredentialsId} warns about the GLOBAL hook-a, POST {@code testChannel} reaches the
     * receiver once and is ok; the generic type's signing variants answer too; a GET of the fill
     * and check URLs is refused and a GET of {@code testChannel} is 405 (T-13-33, T-13-35, T-13-91,
     * T-13-92 per type).
     */
    @Test
    public void t_13_126_perTypeUrlsStillAnswer() throws Exception {
        for (String type : TYPES) {
            String base = "descriptorByName/" + type + "/";
            WebResponse fill = postQuery(j, "admin", base + "fillCredentialsIdItems", "credentialsId=hook-a");
            assertEquals(200, fill.getStatusCode(), type + ": fillCredentialsIdItems answers");
            assertEquals(Set.of("hook-a", "hook-b", "sig-a"), listBoxValues(fill, type), type + ": the Secret text credentials");
            WebResponse check = postQuery(j, "admin", base + "checkCredentialsId", "value=hook-a");
            assertEquals(200, check.getStatusCode(), type + ": checkCredentialsId answers");
            assertEquals("warning", validationKind(check), type + ": the GLOBAL hook-a warns: " + excerpt(check.getContentAsString()));
            int before = receiver.hits(markerA).size();
            WebResponse test = postQuery(j, "admin", base + "testChannel", "credentialsId=hook-a");
            assertEquals("ok", validationKind(test), type + ": testChannel answers ok: " + excerpt(test.getContentAsString()));
            assertEquals(before + 1, receiver.hits(markerA).size(), type + ": testChannel posts once");
            for (String get : new String[] {"fillCredentialsIdItems", "checkCredentialsId"}) {
                WebResponse r = getQuery(j, "admin", base + get, "credentialsId=hook-a&value=hook-a");
                assertTrue(r.getStatusCode() >= 400, type + ": a GET of " + get + " is refused, got " + r.getStatusCode());
            }
            assertEquals(405, getQuery(j, "admin", base + "testChannel", "credentialsId=hook-a").getStatusCode(),
                    type + ": a GET of testChannel is 405");
        }
        String base = "descriptorByName/" + GENERIC + "/";
        WebResponse signingFill = postQuery(j, "admin", base + "fillSigningCredentialsIdItems", "signingCredentialsId=sig-a");
        assertEquals(Set.of("hook-a", "hook-b", "sig-a"), listBoxValues(signingFill, "signing"), "generic: the signing list answers");
        WebResponse signingCheck = postQuery(j, "admin", base + "checkSigningCredentialsId", "value=sig-a");
        assertEquals("warning", validationKind(signingCheck), "generic: the signing check answers: " + excerpt(signingCheck.getContentAsString()));
    }

    // ---------------------------------------------------------------- UX-6 / UX-7 helpers

    /** Two Secret text credentials whose description is empty and blank. */
    private void describedExtras() throws Exception {
        ChannelFixtures.secretText("plain-hook", receiver.url(markerA), CredentialsScope.GLOBAL, "");
        ChannelFixtures.secretText("blank-hook", receiver.url(markerA), CredentialsScope.GLOBAL, "   ");
    }

    /** The options of a ListBoxModel answer, in order. */
    private static List<Map<String, Object>> options(WebResponse response, String what) {
        assertEquals(200, response.getStatusCode(), what + ": the list is served");
        return optionsOf(response.getContentAsString(), what);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> optionsOf(String body, String what) {
        Map<String, Object> json = ChannelFixtures.Json.object(body);
        List<Object> values = ChannelFixtures.at(json, "values", List.class, what + " list box");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object v : values) {
            out.add((Map<String, Object>) v);
        }
        return out;
    }

    /** value -> label of the options with a non-empty value. */
    private static Map<String, String> nonEmpty(List<Map<String, Object>> options) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> o : options) {
            Object value = o.get("value");
            if (value != null && !String.valueOf(value).isEmpty()) {
                out.put(String.valueOf(value), String.valueOf(o.get("name")));
            }
        }
        return out;
    }

    /** value -> label, sorted by value, of the options with a non-empty value. */
    private static Map<String, String> labels(List<Map<String, Object>> options) {
        return new java.util.TreeMap<>(nonEmpty(options));
    }

    private static void assertGoneFirst(List<Map<String, Object>> options, String gone, String what) {
        assertFalse(options.isEmpty(), what + ": the list is not empty");
        Map<String, Object> first = options.get(0);
        assertEquals(gone, first.get("value"), what + ": the stored id that names no credential is the first option: " + options);
        assertEquals(gone + " (not found)", first.get("name"), what + ": it is labelled '<id> (not found)'");
        assertEquals(Boolean.TRUE, first.get("selected"), what + ": and selected");
        assertEquals(1, options.stream().filter(o -> gone.equals(o.get("value"))).count(), what + ": the gone id is offered once");
        Map<String, String> rest = new java.util.TreeMap<>(nonEmpty(options));
        rest.remove(gone);
        assertEquals(new java.util.TreeMap<>(Map.of("hook-a", "hook-a (D-88 test hook-a)", "hook-b", "hook-b (D-88 test hook-b)",
                "sig-a", "sig-a (D-88 test sig-a)")), rest, what + ": the credentials follow with their UX-6 labels");
    }

    private void assertOnlyCurrent(String user, String path, String parameter, String existing, String gone, String what) throws Exception {
        WebResponse existingAnswer = postQuery(j, user, path, parameter + "=" + q(existing));
        WebResponse goneAnswer = postQuery(j, user, path, parameter + "=" + q(gone));
        assertEquals(200, existingAnswer.getStatusCode(), what + ": " + user + " gets an answer (" + existing + ")");
        assertEquals(200, goneAnswer.getStatusCode(), what + ": " + user + " gets an answer (" + gone + ")");
        String withExisting = existingAnswer.getContentAsString();
        String withGone = goneAnswer.getContentAsString();
        for (Map.Entry<String, String> answer : Map.of(existing, withExisting, gone, withGone).entrySet()) {
            String body = answer.getValue();
            assertEquals(Set.of(answer.getKey()), nonEmpty(optionsOf(body, what)).keySet(),
                    what + ": " + user + " gets only the current value " + answer.getKey());
            for (String leak : new String[] {"D-88 test", "(not found)", "hook-b", "plain-hook", "blank-hook", "userpass"}) {
                assertFalse(body.contains(leak), what + ": " + user + " must not see '" + leak + "' (current " + answer.getKey() + "): "
                        + body);
            }
        }
        assertEquals(withExisting.replace(existing, "<id>"), withGone.replace(gone, "<id>"),
                what + ": " + user + "'s answer must not tell an existing credential from a missing one");
    }

    /** Admin: blank ok, gone "not found", userpass "not a Secret text credential", GLOBAL "System", SYSTEM ok; others: ok. */
    private void assertCheckOrder(String path, String globalId, String systemId, String what) throws Exception {
        for (String blank : new String[] {"", "   "}) {
            assertOk(postQuery(j, "admin", path, "value=" + q(blank)), what + ": a blank id ('" + blank + "')");
        }
        WebResponse gone = postQuery(j, "admin", path, "value=gone-hook");
        assertEquals("warning", validationKind(gone), what + ": an id with no credential warns: " + excerpt(gone.getContentAsString()));
        assertTrue(lower(visible(gone.getContentAsString())).contains("not found"), what + ": the warning says 'not found': "
                + excerpt(visible(gone.getContentAsString())));
        WebResponse wrong = postQuery(j, "admin", path, "value=userpass");
        assertEquals("warning", validationKind(wrong), what + ": a credential of another type warns: " + excerpt(wrong.getContentAsString()));
        assertTrue(lower(visible(wrong.getContentAsString())).contains("not a secret text credential"),
                what + ": the warning says 'not a Secret text credential' (before the scope check): "
                + excerpt(visible(wrong.getContentAsString())));
        WebResponse global = postQuery(j, "admin", path, "value=" + q(globalId));
        assertEquals("warning", validationKind(global), what + ": a GLOBAL Secret text warns (A4)");
        assertTrue(visible(global.getContentAsString()).contains("System"), what + ": the A4 warning points at the System scope");
        assertFalse(lower(visible(global.getContentAsString())).contains("not found"), what + ": an existing credential is not 'not found'");
        assertOk(postQuery(j, "admin", path, "value=" + q(systemId)), what + ": a SYSTEM Secret text");
        for (String user : new String[] {"manager", "reader"}) {
            for (String id : new String[] {"gone-hook", "userpass", globalId}) {
                WebResponse r = postQuery(j, user, path, "value=" + q(id));
                assertOk(r, what + ": without Administer the check says nothing (" + user + ", " + id + ")");
                String text = lower(visible(r.getContentAsString()));
                assertFalse(text.contains("not found") || text.contains("secret text"), what + ": " + user + " learns nothing about "
                        + id + ": " + excerpt(text));
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String testPath(String type) {
        return "descriptorByName/" + type + "/testChannel";
    }

    private void assertNoLeak(String html, String what, String bodyMarker) {
        assertFalse(html.contains(bodyMarker), what + ": the result must never show the receiver's response body");
        assertFalse(html.contains(markerA), what + ": the result must never show the webhook URL");
        assertFalse(html.contains("/hooks/"), what + ": the result must never show the URL's path");
        assertFalse(html.contains("127.0.0.1:" + receiver.port()), what + ": the result must never show the URL's host and port");
    }

    /** The values of a ListBoxModel answer, without the empty "none" entry. */
    @SuppressWarnings("unchecked")
    private static Set<String> listBoxValues(WebResponse response, String what) {
        Map<String, Object> json = ChannelFixtures.Json.object(response.getContentAsString());
        List<Object> values = ChannelFixtures.at(json, "values", List.class, what + " list box");
        Set<String> out = new LinkedHashSet<>();
        for (Object v : values) {
            Object value = ((Map<String, Object>) v).get("value");
            if (value != null && !String.valueOf(value).isEmpty()) {
                out.add(String.valueOf(value));
            }
        }
        return out;
    }

    /** Slack (non-default values), Teams (every default), Google Chat and a signed generic webhook. */
    private void installFourChannels() throws Exception {
        SlackChannel slack = new SlackChannel("ops-slack", "hook-a");
        slack.setFolder("payments");
        slack.setMentionGroupId("S0614TZR7");
        slack.setIncludeReason(true);
        slack.setEvents(events(NotificationEvent.REQUEST_CREATED, NotificationEvent.APPROVED));
        TeamsChannel teams = new TeamsChannel("ops-teams", "hook-a");
        GoogleChatChannel chat = new GoogleChatChannel("ops-chat", "hook-b");
        chat.setEvents(events(NotificationEvent.GRANT_EXPIRING));
        GenericWebhookChannel generic = new GenericWebhookChannel("ops-generic", "hook-b");
        generic.setSigningCredentialsId("sig-a");
        generic.setFolder("ops/nightly");
        install(slack, teams, chat, generic);
    }

    /** The administrator saves the Batch Control page unchanged; returns the channel items of the submitted document. */
    private List<JSONObject> adminFormChannels() throws Exception {
        JenkinsRule.WebClient wc = formClient(j, "admin");
        FormJsonTap tap = new FormJsonTap(wc);
        Page answer = submitSettings(j, settingsForm(j, wc, CONFIG_PAGE));
        assertSaved(answer, "premise: the administrator's unchanged save goes through");
        assertFalse(tap.sent.isEmpty(), "premise: the page submits a form document");
        List<JSONObject> items = channelItems(tap.sent.get(tap.sent.size() - 1));
        assertEquals(4, items.size(), "premise: the administrator's page carries the four channels: " + tap.sent);
        return items;
    }

    /** {@code user} saves the rendered Batch Control page with its form document rewritten. */
    private FormJsonTap crafted(String user, UnaryOperator<JSONObject> rewrite) throws Exception {
        JenkinsRule.WebClient wc = formClient(j, user);
        FormJsonTap tap = new FormJsonTap(wc);
        tap.rewrite = rewrite;
        Page answer = submitSettings(j, settingsForm(j, wc, CONFIG_PAGE));
        if (answer.getWebResponse().getStatusCode() >= 400) {
            // diagnostics only (the callers assert the stored state; a Manage holder's crafted save may be refused): note 403
            System.err.println("crafted(" + user + "): " + answered(answer));
        }
        return tap;
    }

    private static List<JSONObject> copies(List<JSONObject> items) {
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject item : items) {
            out.add(JSONObject.fromObject(item.toString()));
        }
        return out;
    }

    private static List<ChangeRecord> configChanges() {
        return FileStore.get().listChangeRecords(YearMonth.now(BatchClock.clock())).stream()
                .filter(r -> r.getType() != null && "CONFIG_CHANGE".equals(r.getType().name()))
                .collect(Collectors.toList());
    }
}
