package io.jenkins.plugins.batchcontrol;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Hit;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.assertSuccess;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.cancelRunRequest;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.changeRunApprovers;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.decideRun;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitGrantOk;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.BUILD_NOTICE;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.CONFIGURED_URL;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.assertJsonPost;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.at;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.containing;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.strings;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.CHAT_FALLBACK_PREFIX;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.TEAMS_ATTENTION;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.TEAMS_GOOD;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.TEAMS_WARNING;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatButtonTexts;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatHeaderTitle;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatTexts;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsAction;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsBand;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsBlocks;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsLines;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.objects;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.CHAT_PLATFORMS;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.GENERIC_KEYS;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_ACTION_ID;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_CHECK;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_GREEN;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_GREY;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_HOURGLASS;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_NO_ENTRY;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_OPEN_BATCH_CONTROL;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_RED;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_REVIEW;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_SEPARATOR;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_TEST_TITLE;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_TEST_TUBE;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_VIEW;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_WHITE_CIRCLE;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.SLACK_YELLOW;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.assertSlackFallback;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatCard;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatDecoratedTexts;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatFallbackText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatFixedLabels;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatNoRawLineBreaks;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatOnlyInDecoratedText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatOpenLinks;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.inUserText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.isBold;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.occurrences;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.showBreaks;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackAttachment;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackButton;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackButtonLabel;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackButtonUrls;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackButtons;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackCardTypes;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackColor;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackFallbackEscaped;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackFallbackHoldsNoUserText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackHeader;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackHeaderText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackIdContext;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackMention;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackNoBroadcast;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackOnlyInTextSlots;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackOnlyLinkIsTheButton;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackPeopleLine;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackPeopleLineShape;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackReasonQuote;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackRichTextOnlyText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackStructure;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsCard;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsContentUrlNull;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsOnlyInTextRuns;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsOpenUrls;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.textValues;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.texts;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 13, D-88: what each channel type posts. The golden structure of the Slack, Teams,
 * Google Chat and generic payloads (first criterion and the contract's "Payloads"), the generic
 * signature, and the content rules of the third criterion: the message names the job or scope,
 * the requester, the designated approvers, the decider or canceller, the D-38a notices and the
 * link; the reason and details only with {@code includeReason}. Matrix rows T-13-28 .. T-13-32 and
 * T-13-51 .. T-13-56 (note 397). The payload conformance rows T-13-127 .. T-13-132 (note 406) pin
 * the published formats: the Teams {@code contentUrl} null (PC-1), the Google Chat
 * {@code fallbackText} of plugin strings only (PC-2) and {@code <br>} for line breaks in card text,
 * after the escaping (PC-3). The Slack card rows T-13-134 .. T-13-140 (note 419) pin the layout the
 * owner chose on 2026-12-21 (design 7, "Slack message layout").
 *
 * <p>Users have display names that differ from their ids ({@code u1} "Una Requester", {@code a1}
 * "Alma Approver", {@code a2} "Abel Approver", {@code nb} "Nora NoBuild"), so a row can tell a
 * rendered display name (chat platforms) from an id (generic webhook). The configured Jenkins URL
 * is {@value ChannelFixtures#CONFIGURED_URL}.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88) and D-38a, docs/DESIGN-CHAT-NOTIFICATIONS.md sections
 * 6 and 7, the frozen D-88 contract and the frozen payload conformance contract (2026-12-19); no
 * src/main knowledge.
 */
@WithJenkins
public class ChannelPayloadTest {

    private static final List<String> NAMES = List.of("batch-x", "Una Requester", "Alma Approver", "Abel Approver");

    private JenkinsRule j;
    private FreeStyleProject job;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();
    private String mSlack;
    private String mTeams;
    private String mChat;
    private String mGeneric;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        tunables.fast();
        receiver = new ChannelFixtures.Receiver();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST,
                        BatchControlPermissions.REQUEST_GRANT).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.REQUEST).everywhere().to("nb")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1", "a2")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.MANAGE).everywhere().to("m1"));
        User.getById("u1", true).setFullName("Una Requester");
        User.getById("m1", true).setFullName("Mira Manager");
        User.getById("a1", true).setFullName("Alma Approver");
        User.getById("a2", true).setFullName("Abel Approver");
        User.getById("nb", true).setFullName("Nora NoBuild");
        JenkinsLocationConfiguration.get().setUrl(CONFIGURED_URL);

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(Arrays.asList("a1", "a2"));
        cfg.save();
        j.jenkins.createProject(Folder.class, "team");
        job = j.createFreeStyleProject("batch-x");
        setBatchControl(job, new BatchControlJobProperty(true));

        mSlack = marker("slack");
        mTeams = marker("teams");
        mChat = marker("chat");
        mGeneric = marker("generic");
        secretText("slack-hook", receiver.url(mSlack));
        secretText("teams-hook", receiver.url(mTeams));
        secretText("chat-hook", receiver.url(mChat));
        secretText("generic-hook", receiver.url(mGeneric));
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
        tunables.restore();
    }

    // ================================================================== golden structure

    /**
     * T-13-28: Slack receives a POST of JSON in the card layout of design 7 (note 419): a top-level
     * {@code text} fallback, top-level {@code blocks} starting with the header, one attachment with
     * a colour and its blocks; no {@code link_names} or {@code parse}. The job, requester and
     * approvers are named only in {@code plain_text} objects and rich_text {@code text} elements,
     * never in the fallback; rich_text holds only text elements; no mrkdwn and no {@code <!}
     * anywhere (no group configured); the fallback is escaped; the link is the one button, whose
     * {@code url} is built on the configured Jenkins URL, and no other string carries a URL.
     */
    @Test
    public void t_13_28_slackPayloadStructure() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1", "a2");
        Hit hit = receiver.await(mSlack, id);
        assertJsonPost(hit, "Slack");
        Map<String, Object> p = hit.json();
        slackStructure(p, "Slack");
        for (String name : NAMES) {
            slackOnlyInTextSlots(p, name, "Slack");
        }
        slackFallbackHoldsNoUserText(p, NAMES, "Slack");
        slackRichTextOnlyText(p, "Slack");
        slackMention(p, null, "Slack");
        slackNoBroadcast(p, null, "Slack");
        slackFallbackEscaped(p, "Slack");
        slackOnlyLinkIsTheButton(p, "Slack");
        List<String> links = slackButtonUrls(p);
        assertEquals(1, links.size(), "Slack: one button carries the link; buttons: " + slackButtons(p));
        assertTrue(links.get(0).startsWith(CONFIGURED_URL + "batch-control/requests/" + id),
                "Slack: the button's url is the request page on the configured Jenkins URL: " + links);
    }

    /**
     * T-13-29: Teams receives the Workflows message with one Adaptive Card 1.4 attachment; the job,
     * requester and approvers appear only as TextRun text inside a RichTextBlock; no msteams key;
     * the link is an {@code Action.OpenUrl} titled {@code Review request} (a decision is awaited;
     * design 7, note 424) on the configured URL.
     */
    @Test
    public void t_13_29_teamsPayloadStructure() throws Exception {
        install(new TeamsChannel("ops-teams", "teams-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1", "a2");
        Hit hit = receiver.await(mTeams, id);
        assertJsonPost(hit, "Teams");
        Map<String, Object> p = hit.json();
        teamsCard(p, "Teams");
        for (String name : NAMES) {
            teamsOnlyInTextRuns(p, name, "Teams");
        }
        List<Map<String, Object>> open = teamsOpenUrls(p);
        assertTrue(open.stream().anyMatch(a -> SLACK_REVIEW.equals(a.get("title")) && String.valueOf(a.get("url")).startsWith(CONFIGURED_URL)
                && String.valueOf(a.get("url")).contains("batch-control/requests/" + id)),
                "Teams: the link is an Action.OpenUrl titled Review request on the configured URL; actions: " + open);
    }

    /**
     * T-13-30: Google Chat receives {@code cardsV2} with card id {@code batch-control}, no
     * top-level text, a header title without subtitle; user text only in
     * {@code decoratedText.text}, never in a topLabel or the header; the link is a
     * {@code buttonList} button whose {@code onClick.openLink.url} is on the configured URL.
     */
    @Test
    public void t_13_30_googleChatPayloadStructure() throws Exception {
        install(new GoogleChatChannel("ops-chat", "chat-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1", "a2");
        Hit hit = receiver.await(mChat, id);
        assertJsonPost(hit, "Google Chat");
        Map<String, Object> p = hit.json();
        chatCard(p, "Google Chat");
        for (String name : NAMES) {
            chatOnlyInDecoratedText(p, name, "Google Chat");
        }
        chatFixedLabels(p, NAMES, "Google Chat");
        List<String> links = chatOpenLinks(p);
        assertTrue(links.stream().anyMatch(u -> u.startsWith(CONFIGURED_URL) && u.contains("batch-control/requests/" + id)),
                "Google Chat: the link is an openLink button on the configured URL; links: " + links);
    }

    /**
     * T-13-31: the generic webhook receives exactly the fourteen schema-1 keys with ids (not
     * display names), {@code X-Batch-Control-Event} naming the event and
     * {@code X-Batch-Control-Delivery} equal to {@code deliveryId}; unsigned, so no timestamp or
     * signature header. The APPROVED delivery names a2 as actor and has its own delivery id.
     */
    @Test
    public void t_13_31_genericPayloadStructure() throws Exception {
        install(new GenericWebhookChannel("ops-generic", "generic-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1", "a2");
        Hit created = receiver.await(mGeneric, id);
        assertJsonPost(created, "generic");
        Map<String, Object> p = created.json();
        assertEquals(new LinkedHashSet<>(GENERIC_KEYS), p.keySet(), "generic: exactly the schema-1 keys (no reason/details without includeReason)");
        assertEquals(1L, p.get("schema"), "schema version 1");
        String deliveryId = at(p, "deliveryId", String.class, "generic");
        assertFalse(deliveryId.isEmpty(), "deliveryId must not be empty");
        assertEquals(deliveryId, created.header("X-Batch-Control-Delivery"), "X-Batch-Control-Delivery is the deliveryId");
        assertEquals("REQUEST_CREATED", p.get("event"));
        assertEquals("REQUEST_CREATED", created.header("X-Batch-Control-Event"));
        assertFalse(at(p, "title", String.class, "generic").isEmpty(), "title is the event title");
        assertEquals("RUN", p.get("kind"));
        assertNull(p.get("action"), "action is null for a run request");
        assertEquals(id, p.get("requestId"));
        assertEquals("batch-x", p.get("subject"));
        assertEquals("u1", p.get("requester"), "the generic webhook carries ids");
        assertEquals(Set.of("a1", "a2"), new HashSet<>(at(p, "approvers", List.class, "generic")), "the designated approvers, as ids");
        assertEquals(2, at(p, "approvers", List.class, "generic").size());
        assertNull(p.get("actor"), "nobody decided yet");
        assertTrue(at(p, "notices", List.class, "generic").isEmpty(), "no D-38a notice for a requester with Build");
        String url = at(p, "url", String.class, "generic");
        assertTrue(url.startsWith(CONFIGURED_URL) && url.contains("batch-control/requests/" + id), "url on the configured URL: " + url);
        String sentAt = at(p, "sentAt", String.class, "generic");
        assertTrue(sentAt.endsWith("Z"), "sentAt is ISO-8601 UTC: " + sentAt);
        assertNotNull(Instant.parse(sentAt), "sentAt parses as an instant");
        assertNull(created.header("X-Batch-Control-Timestamp"), "unsigned: no timestamp header");
        assertNull(created.header("X-Batch-Control-Signature"), "unsigned: no signature header");
        for (String display : new String[] {"Una Requester", "Alma Approver", "Abel Approver"}) {
            assertFalse(created.body().contains(display), "the generic webhook carries ids, not display names (" + display + ")");
        }

        assertSuccess(decideRun(j, "a2", id, "approve", "ok"), "fixture: a2 approves");
        Hit approved = receiver.awaitWhere(mGeneric, h -> "APPROVED".equals(h.header("X-Batch-Control-Event")), 1).get(0);
        Map<String, Object> a = approved.json();
        assertEquals("APPROVED", a.get("event"));
        assertEquals(id, a.get("requestId"));
        assertEquals("a2", a.get("actor"), "the decider is the actor");
        assertEquals(Set.of("a1", "a2"), new HashSet<>(at(a, "approvers", List.class, "generic")),
                "APPROVED still names the designated set (not the recipients)");
        assertNotEquals(deliveryId, a.get("deliveryId"), "each delivery has its own id");
        assertEquals(a.get("deliveryId"), approved.header("X-Batch-Control-Delivery"));
        j.waitUntilNoActivity();
    }

    /**
     * T-13-32: a generic channel with a signing credential sends {@code X-Batch-Control-Timestamp}
     * (Unix seconds) and {@code X-Batch-Control-Signature: sha256=<lowercase hex>} that verifies as
     * HMAC-SHA256(secret, timestamp + "." + body) over the body as received; the secret never
     * appears in the body. Guard: an unsigned channel's delivery of the same event has neither header.
     */
    @Test
    public void t_13_32_genericSignatureVerifies() throws Exception {
        String secret = "hmac" + marker("secret");
        String mUnsigned = marker("unsigned");
        secretText("sig-hook", secret);
        secretText("unsigned-hook", receiver.url(mUnsigned));
        GenericWebhookChannel signed = new GenericWebhookChannel("signed", "generic-hook");
        signed.setSigningCredentialsId("sig-hook");
        install(signed, new GenericWebhookChannel("unsigned", "unsigned-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");

        Hit hit = receiver.await(mGeneric, id);
        String timestamp = hit.header("X-Batch-Control-Timestamp");
        assertNotNull(timestamp, "a signed delivery carries X-Batch-Control-Timestamp");
        assertTrue(timestamp.matches("[0-9]{9,11}"), "the timestamp is Unix seconds: " + timestamp);
        assertEquals(expectedSignature(secret, timestamp, hit.body), hit.header("X-Batch-Control-Signature"),
                "X-Batch-Control-Signature must be sha256=<lowercase hex HMAC-SHA256(secret, timestamp.body)>");
        assertFalse(hit.body().contains(secret), "the signing secret never appears in the payload");

        Hit unsigned = receiver.await(mUnsigned, id);
        assertNull(unsigned.header("X-Batch-Control-Timestamp"), "guard: an unsigned channel sends no timestamp");
        assertNull(unsigned.header("X-Batch-Control-Signature"), "guard: an unsigned channel sends no signature");
    }

    // ================================================================== content

    /**
     * T-13-51: the generic webhook names requester and designated approvers on every event and the
     * decider or canceller as actor: APPROVED by a2 (actor a2), REJECTED by a1 (actor a1),
     * CANCELLED by the requester (actor u1); the chat platforms name requester and approvers by
     * display name on REQUEST_CREATED and, on APPROVED, the job, the requester and the decider but
     * not the other designated approver (D-88a, note 424).
     */
    @Test
    public void t_13_51_messageNamesRequesterApproversAndDecider() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        String approved = submitRunOk(j, "u1", job, "first batch", "a1", "a2");
        assertSuccess(decideRun(j, "a2", approved, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();
        String rejected = submitRunOk(j, "u1", job, "second batch", "a1", "a2");
        assertSuccess(decideRun(j, "a1", rejected, "reject", "no"), "fixture: a1 rejects");
        String cancelled = submitRunOk(j, "u1", job, "third batch", "a1");
        cancelRunRequest("u1", cancelled);

        assertActor("APPROVED", approved, "a2", Set.of("a1", "a2"));
        assertActor("REJECTED", rejected, "a1", Set.of("a1", "a2"));
        assertActor("CANCELLED", cancelled, "u1", Set.of("a1"));

        // the chat platforms: the first delivery is REQUEST_CREATED, the second the APPROVED message
        List<Hit> slack = receiver.awaitWhere(mSlack, h -> h.body().contains(approved), 2);
        List<Hit> teams = receiver.awaitWhere(mTeams, h -> h.body().contains(approved), 2);
        List<Hit> chat = receiver.awaitWhere(mChat, h -> h.body().contains(approved), 2);
        for (String name : NAMES) {
            slackOnlyInTextSlots(slack.get(0).json(), name, "Slack REQUEST_CREATED");
            teamsOnlyInTextRuns(teams.get(0).json(), name, "Teams REQUEST_CREATED");
            chatOnlyInDecoratedText(chat.get(0).json(), name, "Google Chat REQUEST_CREATED");
        }
        for (String name : List.of("batch-x", "Una Requester", "Abel Approver")) {
            slackOnlyInTextSlots(slack.get(1).json(), name, "Slack APPROVED");
            teamsOnlyInTextRuns(teams.get(1).json(), name, "Teams APPROVED");
            chatOnlyInDecoratedText(chat.get(1).json(), name, "Google Chat APPROVED");
        }
        for (List<Hit> hits : List.of(slack, teams, chat)) {
            assertFalse(hits.get(1).body().contains("Alma Approver"), "APPROVED: the approver who did not decide is not named"
                    + " (D-88a): " + hits.get(1).body());
        }
    }

    /**
     * T-13-52 (D-38a): a request by {@code nb}, who lacks Item/Build, carries the notice "The
     * requester does not have Build permission on this job." in the generic {@code notices} and in
     * a Slack plain_text (the notices context, design 7). Twin: u1's request (u1 holds Build)
     * carries no notice.
     */
    @Test
    public void t_13_52_noticesAreCarried() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        String withNotice = submitRunOk(j, "nb", job, "nb's batch", "a1");
        String without = submitRunOk(j, "u1", job, "u1's batch", "a1");

        Map<String, Object> generic = receiver.await(mGeneric, withNotice).json();
        List<?> notices = at(generic, "notices", List.class, "generic");
        assertTrue(notices.stream().anyMatch(n -> String.valueOf(n).contains(BUILD_NOTICE)), "generic notices must carry the D-38a notice: " + notices);
        slackOnlyInTextSlots(receiver.await(mSlack, withNotice).json(), BUILD_NOTICE, "Slack");

        Map<String, Object> genericTwin = receiver.await(mGeneric, without).json();
        assertTrue(at(genericTwin, "notices", List.class, "generic").isEmpty(), "twin: no notice for a requester with Build");
        assertFalse(receiver.await(mSlack, without).body().contains("does not have Build permission"), "twin: Slack carries no notice");
    }

    /**
     * T-13-53: with a configured Jenkins URL every platform links to the request on that URL
     * (Slack button, Teams Action.OpenUrl, Google Chat openLink, generic {@code url}); a change
     * request links to {@code batch-control/grants/<id>}.
     */
    @Test
    public void t_13_53_linkUsesTheConfiguredUrl() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        String link = CONFIGURED_URL + "batch-control/requests/" + id;
        assertTrue(slackButtonUrls(receiver.await(mSlack, id).json()).stream().anyMatch(u -> u.startsWith(link)), "Slack link to " + link);
        assertTrue(teamsOpenUrls(receiver.await(mTeams, id).json()).stream().anyMatch(a -> String.valueOf(a.get("url")).startsWith(link)),
                "Teams link to " + link);
        assertTrue(chatOpenLinks(receiver.await(mChat, id).json()).stream().anyMatch(u -> u.startsWith(link)), "Google Chat link to " + link);
        assertTrue(String.valueOf(receiver.await(mGeneric, id).json().get("url")).startsWith(link), "generic url " + link);

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setChangeControlEnabled(true);
        cfg.save();
        String g = submitGrantOk(j, "u1", "batch-x", Arrays.asList("CONFIGURE"), 30, "fix the cron expression", null, "a1");
        assertTrue(String.valueOf(receiver.await(mGeneric, g).json().get("url")).startsWith(CONFIGURED_URL + "batch-control/grants/" + g),
                "a change request links to its grant request page");
    }

    /**
     * T-13-54: without a configured Jenkins URL no platform carries a link: no string of any
     * payload holds "://" (Teams' $schema excepted), Slack has no button and no actions block,
     * Teams no Action.OpenUrl, Google Chat no openLink, and the generic {@code url} is null. The
     * Slack card keeps the full request id only in its button's url (design 7, note 419), so
     * without a URL its message is found by the id's first 8 characters, which its id context
     * names.
     */
    @Test
    public void t_13_54_noLinkWithoutAConfiguredUrl() throws Exception {
        JenkinsLocationConfiguration.get().setUrl(null);
        install(new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        String shortId = id.substring(0, 8);
        for (String m : new String[] {mSlack, mTeams, mChat, mGeneric}) {
            // without a link the chat cards hold the short id only (design 7)
            Map<String, Object> p = receiver.await(m, m.equals(mGeneric) ? id : shortId).json();
            for (String v : textValues(p)) {
                assertFalse(v.contains("://"), "without a configured Jenkins URL the link is left out; found " + v);
            }
        }
        Map<String, Object> slack = receiver.await(mSlack, shortId).json();
        assertTrue(slackIdContext(slack, "Slack").endsWith(" " + shortId), "Slack: premise: the message is the request's (its id context)");
        assertTrue(slackButtons(slack).isEmpty(), "Slack: no button");
        assertFalse(slackCardTypes(slack, "Slack").contains("actions"), "Slack: no actions block: " + slackCardTypes(slack, "Slack"));
        assertTrue(teamsOpenUrls(receiver.await(mTeams, shortId).json()).isEmpty(), "Teams: no Action.OpenUrl");
        assertTrue(chatOpenLinks(receiver.await(mChat, shortId).json()).isEmpty(), "Google Chat: no openLink");
        Map<String, Object> generic = receiver.await(mGeneric, id).json();
        assertTrue(generic.containsKey("url") && generic.get("url") == null, "generic: url is present and null");
    }

    /**
     * T-13-55: with {@code includeReason} false (default) a change request's reason and its detail
     * lines (here the name restriction {@code zqdetail-7}) appear nowhere in any platform's
     * payload, and the generic document has no {@code reason} or {@code details} key. Premise:
     * each payload names the scope.
     */
    @Test
    public void t_13_55_reasonAndDetailsLeftOutByDefault() throws Exception {
        String reason = "RSNOFF" + marker("r") + " ticket 4711 customer acme";
        String g = grantRequestToAllPlatforms(false, reason);
        for (String m : new String[] {mSlack, mTeams, mChat, mGeneric}) {
            Hit hit = receiver.await(m, g);
            assertTrue(textValues(hit.json()).stream().anyMatch(v -> v.contains("team")), "premise: the payload names the scope: " + hit);
            assertFalse(hit.body().contains("RSNOFF"), "the reason must not be sent without includeReason: " + hit);
            assertFalse(hit.body().contains("zqdetail"), "the details must not be sent without includeReason: " + hit);
            assertTrue(containing(strings(hit.json()), "RSNOFF").isEmpty() && containing(strings(hit.json()), "zqdetail").isEmpty(),
                    "no decoded string may carry the reason or details: " + hit);
        }
        Map<String, Object> generic = receiver.await(mGeneric, g).json();
        assertFalse(generic.containsKey("reason"), "generic: no reason key without includeReason");
        assertFalse(generic.containsKey("details"), "generic: no details key without includeReason");
    }

    /**
     * T-13-56 (twin of T-13-55): with {@code includeReason} true every platform carries the reason
     * and the name restriction; the generic {@code reason} is the text verbatim and {@code details}
     * names the restriction.
     */
    @Test
    public void t_13_56_reasonAndDetailsWithIncludeReason() throws Exception {
        String reason = "RSNOFF" + marker("r") + " ticket 4711 customer acme";
        String g = grantRequestToAllPlatforms(true, reason);
        for (String m : new String[] {mSlack, mTeams, mChat, mGeneric}) {
            Hit hit = receiver.await(m, g);
            assertFalse(containing(strings(hit.json()), reason.substring(0, 20)).isEmpty(), "the reason must be sent with includeReason: " + hit);
            assertFalse(containing(strings(hit.json()), "zqdetail-7").isEmpty(), "the details must be sent with includeReason: " + hit);
        }
        Map<String, Object> generic = receiver.await(mGeneric, g).json();
        assertEquals(reason, generic.get("reason"), "generic: the reason verbatim");
        List<?> details = at(generic, "details", List.class, "generic");
        assertTrue(details.stream().anyMatch(d -> String.valueOf(d).contains("zqdetail-7")), "generic: details name the restriction: " + details);
    }

    // ================================================================== review regressions (note 398)

    /**
     * T-13-78 (spec-review-d88 M-2): on Slack, Teams and Google Chat the APPROVED message names the
     * decider. Only a designated approver may decide (SPEC item 3), so the decider a2 is also listed
     * among the approvers; the decider field shows as a2's name occurring more often than a1's in
     * the APPROVED message. Guard: in the REQUEST_CREATED message, which has no actor, both names
     * occur equally often.
     */
    @Test
    public void t_13_78_chatPlatformsNameTheDecider() throws Exception {
        installChatPlatforms();
        String id = submitRunOk(j, "u1", job, "decided batch", "a1", "a2");
        assertSuccess(decideRun(j, "a2", id, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();
        assertDeciderNamed(id, "Abel Approver", "Alma Approver", "APPROVED");
    }

    /** T-13-79 (M-2): the same for REJECTED, decided by a1. */
    @Test
    public void t_13_79_chatPlatformsNameTheRejecter() throws Exception {
        installChatPlatforms();
        String id = submitRunOk(j, "u1", job, "rejected batch", "a1", "a2");
        assertSuccess(decideRun(j, "a1", id, "reject", "no"), "fixture: a1 rejects");
        assertDeciderNamed(id, "Alma Approver", "Abel Approver", "REJECTED");
    }

    /**
     * T-13-80 (M-2): a BatchControl/Manage holder {@code m1} ("Mira Manager"), who is neither the
     * requester nor a designated approver, cancels u1's request: the CANCELLED message of each chat
     * platform names m1 in its user-text slot. Guard: the REQUEST_CREATED message of the same
     * request, which has no actor, does not name m1.
     */
    @Test
    public void t_13_80_chatPlatformsNameTheCanceller() throws Exception {
        installChatPlatforms();
        String id = submitRunOk(j, "u1", job, "cancelled batch", "a1");
        try (ACLContext ignored = ACL.as2(User.getById("m1", true).impersonate2())) {
            RunRequestService.get().cancel(id);
        }
        assertEquals(RequestStatus.CANCELLED, RunRequestService.get().load(id).getStatus(), "premise: m1 cancelled the request");
        String[] markers = {mSlack, mTeams, mChat};
        for (int k = 0; k < markers.length; k++) {
            String platform = CHAT_PLATFORMS.get(k);
            List<Hit> hits = receiver.awaitWhere(markers[k], h -> h.body().contains(id), 2);
            Map<String, Object> created = hits.get(0).json();
            Map<String, Object> cancelled = hits.get(1).json();
            inUserText(platform, cancelled, "Mira Manager", platform + " CANCELLED: the canceller is named");
            assertEquals(0, occurrences(created, "Mira Manager"), platform + " REQUEST_CREATED: guard: nobody cancelled yet, m1 is not named");
            assertTrue(strings(created).stream().noneMatch(s -> s.value.contains("Mira Manager")),
                    platform + " REQUEST_CREATED: guard: m1 is named nowhere, the fallback included");
        }
    }

    /**
     * T-13-81 (spec-review-d88 M-3, D-38a): nb's request (nb lacks Item/Build) carries the notice
     * in a Teams TextRun. Negative twin: u1's request carries no notice.
     */
    @Test
    public void t_13_81_teamsCarriesTheNotices() throws Exception {
        install(new TeamsChannel("ops-teams", "teams-hook"));
        String withNotice = submitRunOk(j, "nb", job, "nb's batch", "a1");
        String without = submitRunOk(j, "u1", job, "u1's batch", "a1");
        teamsOnlyInTextRuns(receiver.await(mTeams, withNotice).json(), BUILD_NOTICE, "Teams");
        assertFalse(receiver.await(mTeams, without).body().contains("does not have Build permission"), "twin: Teams carries no notice");
    }

    /** T-13-82 (M-3): the same on Google Chat, in decoratedText; negative twin for u1. */
    @Test
    public void t_13_82_googleChatCarriesTheNotices() throws Exception {
        install(new GoogleChatChannel("ops-chat", "chat-hook"));
        String withNotice = submitRunOk(j, "nb", job, "nb's batch", "a1");
        String without = submitRunOk(j, "u1", job, "u1's batch", "a1");
        chatOnlyInDecoratedText(receiver.await(mChat, withNotice).json(), BUILD_NOTICE, "Google Chat");
        assertFalse(receiver.await(mChat, without).body().contains("does not have Build permission"), "twin: Google Chat carries no notice");
    }

    /**
     * T-13-96 (contract amendment A7, security-41 S-41-07): a Slack delivery and the Slack test
     * button's sample both carry {@code "unfurl_links": false} and {@code "unfurl_media": false}.
     * Premise: each is a Slack payload (text and blocks).
     */
    @Test
    public void t_13_96_slackTurnsUnfurlingOff() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        Map<String, Object> delivery = receiver.await(mSlack, id).json();

        int before = receiver.hits(mSlack).size();
        WebResponse test = ChannelFixtures.postQuery(j, "admin", "descriptorByName/" + ChannelFixtures.SLACK_TYPE + "/testChannel",
                "credentialsId=slack-hook");
        assertEquals(200, test.getStatusCode(), "premise: the administrator's test runs");
        List<Hit> after = receiver.await(mSlack, before + 1);
        Map<String, Object> sample = after.get(before).json();

        for (Map.Entry<String, Map<String, Object>> e : Map.of("delivery", delivery, "test sample", sample).entrySet()) {
            slackStructure(e.getValue(), "Slack " + e.getKey());
            assertEquals(Boolean.FALSE, e.getValue().get("unfurl_links"), "Slack " + e.getKey() + ": unfurl_links must be false");
            assertEquals(Boolean.FALSE, e.getValue().get("unfurl_media"), "Slack " + e.getKey() + ": unfurl_media must be false");
        }
    }

    /**
     * T-13-97 (contract amendment A8, security-41 S-41-09, P2): reasons of just under the SPEC 4
     * limit of 4,000 characters, made of {@code a&} with six different offsets, are capped on
     * Google Chat before they are escaped: no decoratedText holding the reason has an {@code &}
     * that does not start a complete entity (so none ends in a partial one). Guard: each was capped
     * (it carries the visible ellipsis, and unescaped it is shorter than the reason).
     */
    @Test
    public void t_13_97_googleChatCapsBeforeEscaping() throws Exception {
        GoogleChatChannel chat = new GoogleChatChannel("ops-chat", "chat-hook");
        chat.setIncludeReason(true);
        install(chat);
        java.util.regex.Pattern broken = java.util.regex.Pattern.compile("&(?!amp;|lt;|gt;|quot;|#[0-9]+;|#x[0-9a-fA-F]+;)");
        for (int offset = 0; offset < 6; offset++) {
            String reason = "RSNCAP" + offset + " " + "x".repeat(offset) + "a&".repeat(1990);
            assertTrue(reason.length() <= 4000, "premise: SPEC 4 accepts reasons of at most 4,000 characters");
            String id;
            try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
                id = RunRequestService.get().create(job, new java.util.LinkedHashMap<>(), reason, "a1").getId();
            }
            Map<String, Object> p = receiver.await(mChat, id).json();
            List<ChannelFixtures.Str> carrying = containing(strings(p), "RSNCAP" + offset);
            assertFalse(carrying.isEmpty(), "premise: the reason is sent (includeReason): " + strings(p).size() + " strings");
            for (ChannelFixtures.Str s : carrying) {
                java.util.regex.Matcher m = broken.matcher(s.value);
                boolean cut = m.find();
                assertFalse(cut, "offset " + offset + ": a capped field must not cut an entity, at " + s.path + " index "
                        + (cut ? m.start() : -1) + ", ending: ..." + s.value.substring(Math.max(0, s.value.length() - 40)));
                assertTrue(s.value.contains("\u2026"), "offset " + offset + ": guard: the reason was capped with a visible ellipsis");
                String unescaped = s.value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&");
                assertTrue(unescaped.length() < reason.length(), "offset " + offset + ": guard: the field was capped, unescaped length "
                        + unescaped.length() + " of " + reason.length());
            }
        }
    }

    // ================================================================== payload conformance (note 406)

    /**
     * T-13-127 (PC-1): every Teams delivery carries {@code "contentUrl": null} in
     * {@code attachments[0]}: the REQUEST_CREATED and the APPROVED message of one request each have
     * the key, with the JSON value null. Guard: each is still the Workflows message with one
     * Adaptive Card 1.4 attachment, and that attachment has exactly the keys {@code contentType},
     * {@code contentUrl} and {@code content} (nothing else in the envelope changes).
     */
    @Test
    public void t_13_127_teamsDeliveriesSendContentUrlNull() throws Exception {
        install(new TeamsChannel("ops-teams", "teams-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1", "a2");
        receiver.await(mTeams, id);
        assertSuccess(decideRun(j, "a2", id, "approve", "ok"), "fixture: a2 approves");
        List<Hit> hits = receiver.awaitWhere(mTeams, h -> h.body().contains(id), 2);
        String[] events = {"REQUEST_CREATED", "APPROVED"};
        for (int k = 0; k < events.length; k++) {
            String what = "Teams " + events[k];
            Map<String, Object> p = hits.get(k).json();
            teamsCard(p, what);
            teamsContentUrlNull(p, what);
            assertTeamsAttachmentKeys(p, what);
        }
        j.waitUntilNoActivity();
    }

    /**
     * T-13-128 (PC-1): the administrator's Teams "Send test message" posts one sample whose
     * {@code attachments[0]} carries {@code contentUrl} with the JSON value null. Guard: as
     * T-13-127 (the Workflows message, one Adaptive Card 1.4, exactly the three attachment keys).
     */
    @Test
    public void t_13_128_teamsTestMessageSendsContentUrlNull() throws Exception {
        String what = "Teams test message";
        Map<String, Object> sample = testMessage(ChannelFixtures.TEAMS_TYPE, mTeams, "teams-hook");
        teamsCard(sample, what);
        teamsContentUrlNull(sample, what);
        assertTeamsAttachmentKeys(sample, what);
    }

    /**
     * T-13-129 (PC-2, criterion 4): every Google Chat body has a top-level {@code fallbackText} of
     * exactly {@code Batch Control: <channel title>} and still no top-level {@code text}:
     * REQUEST_CREATED, APPROVERS_CHANGED and CANCELLED of one request. User-controlled text that
     * carries {@code <users/all>} and a URL (the reason, the display names of u1, a1 and a2, and
     * the job's display name; the job's own name carries a host name, as Jenkins refuses {@code <},
     * {@code >}, {@code /} and {@code :} in item names) never reaches it, nor does the request id.
     * Guards: the card's header title ends with the same channel title; each body names the job,
     * the requester, the approver (CANCELLED: the canceller instead, D-88a) and the reason, in
     * decoratedText only, so the user text was there to leak.
     */
    @Test
    public void t_13_129_googleChatFallbackTextHoldsPluginStringsOnly() throws Exception {
        User.getById("u1", true).setFullName("PCREQ" + PC_HOSTILE + "u");
        User.getById("a1", true).setFullName("PCAPA" + PC_HOSTILE + "a");
        User.getById("a2", true).setFullName("PCAPB" + PC_HOSTILE + "b");
        FreeStyleProject hostile = j.createFreeStyleProject("PCJOB-www.evil.example");
        hostile.setDisplayName("PCJOBDN" + PC_HOSTILE + "j");
        setBatchControl(hostile, new BatchControlJobProperty(true));
        GoogleChatChannel chat = new GoogleChatChannel("ops-chat", "chat-hook");
        chat.setIncludeReason(true);
        install(chat);

        String id = submitRunOk(j, "u1", hostile, "PCRSN" + PC_HOSTILE + "r", "a1");
        Map<String, Object> created = receiver.await(mChat, id).json();
        assertSuccess(changeRunApprovers(j, "u1", id, "a2"), "fixture: u1 routes the request to a2");
        Map<String, Object> routed = receiver.awaitWhere(mChat, h -> h.body().contains(id), 2).get(1).json();
        cancelRunRequest("u1", id);
        assertEquals(RequestStatus.CANCELLED, RunRequestService.get().load(id).getStatus(), "premise: u1 cancelled the request");
        Map<String, Object> cancelled = receiver.awaitWhere(mChat, h -> h.body().contains(id), 3).get(2).json();

        assertChatFallback(created, "REQUEST_CREATED", ChannelUxTest.CHANNEL_REQUEST_CREATED, id,
                List.of("PCJOB", "PCREQ", "PCAPA", "PCRSN"));
        assertChatFallback(routed, "APPROVERS_CHANGED", ChannelUxTest.CHANNEL_APPROVERS_CHANGED, id,
                List.of("PCJOB", "PCREQ", "PCAPB", "PCRSN"));
        assertChatFallback(cancelled, "CANCELLED", NotificationEvent.CANCELLED.getChannelTitle(), id,
                List.of("PCJOB", "PCREQ", "PCRSN"));
    }

    /**
     * T-13-130 (PC-2, PC-3): the administrator's Google Chat "Send test message" posts one sample
     * whose {@code fallbackText} is exactly {@code Batch Control: Test message from Batch Control},
     * the title its header shows after the symbol, with no top-level {@code text}; it holds
     * neither of the sample's ids nor a URL; no decoratedText.text holds a raw line break. Guard:
     * the sample names {@code sample-requester} and {@code sample-approver} (T-13-95), so they
     * were there to leak.
     */
    @Test
    public void t_13_130_googleChatTestMessageFallbackText() throws Exception {
        String what = "Google Chat test message";
        Map<String, Object> sample = testMessage(ChannelFixtures.CHAT_TYPE, mChat, "chat-hook");
        assertEquals(SLACK_TEST_TUBE + " " + SLACK_TEST_TITLE, chatHeaderTitle(sample, what), what + ": premise: the header title");
        for (String id : new String[] {"sample-requester", "sample-approver"}) {
            assertFalse(containing(strings(sample), id).isEmpty(), what + ": guard: the sample names " + id + "; strings: "
                    + strings(sample));
        }

        String fallback = chatFallbackText(sample, what);
        for (String forbidden : new String[] {"sample-requester", "sample-approver", "://"}) {
            assertFalse(fallback.contains(forbidden), what + ": fallbackText holds plugin strings only, found '" + forbidden
                    + "' in: " + fallback);
        }
        assertEquals(CHAT_FALLBACK_PREFIX + SLACK_TEST_TITLE, fallback, what + ": fallbackText is 'Batch Control: ' and the test card's title");
        chatNoRawLineBreaks(sample, what);
    }

    /**
     * T-13-131 (PC-3): a reason with the three kinds of line break, {@code \n}, {@code \r\n} and
     * {@code \r}, reaches Google Chat with each turned into one {@code <br>}: the decoratedText
     * carrying it holds {@code PCLINE one<br>two<br>three<br>four}. No decoratedText.text of the
     * body holds {@code \n} or {@code \r}, and apart from {@code <br>} none holds {@code <} or
     * {@code >}. Premise: the generic {@code reason} of the same request is the text verbatim, so
     * the request kept the three line breaks.
     */
    @Test
    public void t_13_131_googleChatLineBreaksBecomeBr() throws Exception {
        installChatAndGenericWithReason();
        String reason = "PCLINE one\ntwo\r\nthree\rfour";
        String id = createThroughService(reason);
        assertEquals(reason, receiver.await(mGeneric, id).json().get("reason"),
                "premise: the request keeps its three line breaks (the generic reason is verbatim)");

        String what = "Google Chat";
        Map<String, Object> p = receiver.await(mChat, id).json();
        chatCard(p, what);
        chatOnlyInDecoratedText(p, "PCLINE", what);
        for (ChannelFixtures.Str s : containing(chatDecoratedTexts(p), "PCLINE")) {
            assertTrue(s.value.contains("PCLINE one<br>two<br>three<br>four"), what + ": each line break (\\n, \\r\\n, \\r) of the"
                    + " reason must be one <br> (PC-3), at " + s.path + ": " + showBreaks(s.value));
        }
        chatNoRawLineBreaks(p, what);
    }

    /**
     * T-13-132 (PC-3, criterion 4): the line breaks become {@code <br>} after the HTML escaping, so
     * a {@code <br>} the requester typed still arrives escaped: the reason
     * {@code PCBR before<br>after\nnext} reaches Google Chat as
     * {@code PCBR before&lt;br&gt;after<br>next}. This fails if the conversion is missing, and if
     * it runs before the escaping (then the line break arrives as {@code &lt;br&gt;}). No
     * decoratedText.text holds {@code \n} or {@code \r}. Premise: the generic {@code reason} is the
     * text verbatim.
     */
    @Test
    public void t_13_132_googleChatTypedBrStaysEscaped() throws Exception {
        installChatAndGenericWithReason();
        String reason = "PCBR before<br>after\nnext";
        String id = createThroughService(reason);
        assertEquals(reason, receiver.await(mGeneric, id).json().get("reason"), "premise: the generic reason is verbatim");

        String what = "Google Chat";
        Map<String, Object> p = receiver.await(mChat, id).json();
        chatCard(p, what);
        chatOnlyInDecoratedText(p, "PCBR", what);
        for (ChannelFixtures.Str s : containing(chatDecoratedTexts(p), "PCBR")) {
            assertTrue(s.value.contains("PCBR before&lt;br&gt;after<br>next"), what + ": a typed <br> must arrive escaped and only"
                    + " the line break may become <br> (PC-3: converted after the escaping), at " + s.path + ": " + showBreaks(s.value));
        }
        chatNoRawLineBreaks(p, what);
    }

    // ================================================================== the Slack card (design 7, owner decision 2026-12-21; note 419)

    /**
     * T-13-134: each Slack card carries its event's status colour, its symbol before the channel
     * title in the header ({@code <symbol> <channel title>: batch-x}, plain_text with
     * {@code emoji} false) and one button with {@code action_id} {@code batch-control-open} that
     * opens the request page: REQUEST_CREATED {@code #ECB22E} U+23F3 with {@code Review request}
     * and {@code style} {@code primary}; APPROVED {@code #2EB67D} U+2705, REJECTED
     * {@code #E01E5A} U+26D4 and CANCELLED (an end event) {@code #868686} U+26AA, each with
     * {@code View request} and no {@code style} key. The second Slack message of a request is its
     * decision (one queue per channel, as T-13-51).
     */
    @Test
    public void t_13_134_slackColourSymbolAndButtonPerEvent() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"));
        String approved = submitRunOk(j, "u1", job, "first batch", "a1", "a2");
        assertSuccess(decideRun(j, "a2", approved, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();
        String rejected = submitRunOk(j, "u1", job, "second batch", "a1", "a2");
        assertSuccess(decideRun(j, "a1", rejected, "reject", "no"), "fixture: a1 rejects");
        String cancelled = submitRunOk(j, "u1", job, "third batch", "a1");
        cancelRunRequest("u1", cancelled);

        assertSlackCard(slackMessage(approved, 0), NotificationEvent.REQUEST_CREATED, SLACK_YELLOW, SLACK_HOURGLASS, SLACK_REVIEW,
                "primary", approved);
        assertSlackCard(slackMessage(approved, 1), NotificationEvent.APPROVED, SLACK_GREEN, SLACK_CHECK, SLACK_VIEW, null, approved);
        assertSlackCard(slackMessage(rejected, 1), NotificationEvent.REJECTED, SLACK_RED, SLACK_NO_ENTRY, SLACK_VIEW, null, rejected);
        assertSlackCard(slackMessage(cancelled, 1), NotificationEvent.CANCELLED, SLACK_GREY, SLACK_WHITE_CIRCLE, SLACK_VIEW, null,
                cancelled);
    }

    /**
     * T-13-135: the administrator's Slack "Send test message" is a grey card: colour
     * {@code #868686}; header {@code <U+1F9EA> Test message from Batch Control} with {@code emoji}
     * false; fallback {@code Test message from Batch Control}; one button {@code Open Batch
     * Control} without {@code style}, {@code action_id} {@code batch-control-open}, whose url is
     * {@code <configured URL>batch-control/}; id line {@code Run request TEST}.
     */
    @Test
    public void t_13_135_slackTestMessageCard() throws Exception {
        String what = "Slack test message";
        Map<String, Object> p = testMessage(ChannelFixtures.SLACK_TYPE, mSlack, "slack-hook");
        slackStructure(p, what);
        assertEquals(SLACK_GREY, slackColor(p, what), what + ": the status colour");
        Map<String, Object> header = slackHeaderText(p, what);
        assertEquals(SLACK_TEST_TUBE + " " + SLACK_TEST_TITLE, header.get("text"), what + ": the header");
        assertEquals(Boolean.FALSE, header.get("emoji"), what + ": the header keeps emoji false");
        assertSlackFallback(p, null, null, null, what);
        Map<String, Object> button = slackButton(p, what);
        assertEquals(SLACK_OPEN_BATCH_CONTROL, slackButtonLabel(button), what + ": the button's label");
        assertFalse(button.containsKey("style"), what + ": the button has no style: " + button);
        assertEquals(SLACK_ACTION_ID, button.get("action_id"), what + ": the button's action_id");
        String url = String.valueOf(button.get("url"));
        assertEquals(CONFIGURED_URL + "batch-control/", url, what + ": the button opens the Batch Control page");
        assertEquals("Run request TEST", slackIdContext(p, what), what + ": the id line");
    }

    /**
     * T-13-136: the last attachment block is a {@code context} with one plain_text
     * {@code Run request <first 8 characters of the id>}. Guard: the full id occurs in one string
     * only, the button's url, so the id line is the short form and not a copy of the id.
     */
    @Test
    public void t_13_136_slackIdLineShowsTheShortId() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        Map<String, Object> p = receiver.await(mSlack, id).json();
        assertEquals("Run request " + id.substring(0, 8), slackIdContext(p, "Slack"), "Slack: the id line");
        List<ChannelFixtures.Str> full = containing(strings(p), id);
        assertEquals(1, full.size(), "Slack: guard: the full id occurs once: " + full);
        ChannelFixtures.Str s = full.get(0);
        assertTrue("url".equals(s.key) && s.parent() != null && "button".equals(s.parent().get("type")),
                "Slack: guard: the full id is only in the button's url: " + s);
    }

    /**
     * T-13-137: the people line (the first attachment block: a {@code rich_text} with one
     * {@code rich_text_section}) is {@code text} elements, the labels bold and the values not.
     * Without an actor (REQUEST_CREATED): {@code Requested by }, {@code Una Requester}, the
     * separator {@code "\n"} (each pair on its own line), {@code Approvers }, and Alma Approver and Abel Approver
     * joined with {@code ", "}. Twin, with an actor (APPROVED by a2): {@code Approved by },
     * {@code Abel Approver}, the separator, {@code Requested by }, {@code Una Requester} and no
     * approvers (D-88a, note 424).
     */
    @Test
    public void t_13_137_slackPeopleLineWithAndWithoutAnActor() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1", "a2");
        assertSuccess(decideRun(j, "a2", id, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();

        String what = "Slack REQUEST_CREATED";
        List<String> created = slackPeopleLineShape(slackPeopleLine(slackMessage(id, 0), what), what);
        assertEquals(5, created.size(), what + ": no actor, so two pairs: " + created);
        assertEquals(List.of("Requested by ", "Una Requester", SLACK_SEPARATOR, "Approvers "), created.subList(0, 4),
                what + ": the people line without an actor");
        String approvers = created.get(4);
        assertTrue(Set.of("Alma Approver, Abel Approver", "Abel Approver, Alma Approver").contains(approvers),
                what + ": the designated approvers joined with \", \": " + approvers);

        what = "Slack APPROVED";
        assertEquals(List.of("Approved by ", "Abel Approver", SLACK_SEPARATOR, "Requested by ", "Una Requester"),
                slackPeopleLineShape(slackPeopleLine(slackMessage(id, 1), what), what),
                what + ": the people line with an actor names the decider and the requester, not the approvers");
    }

    /**
     * T-13-138: with {@code includeReason} the attachment's blocks are {@code rich_text} (people),
     * {@code rich_text} (the reason), {@code actions}, {@code context}, the second holding one
     * {@code rich_text_quote} of {@code Reason: } (bold) and the reason (not bold). Twin: a channel
     * without includeReason on the same request sends {@code rich_text}, {@code actions},
     * {@code context}, no {@code rich_text_quote}, and the reason nowhere.
     */
    @Test
    public void t_13_138_slackReasonQuoteOnlyWithIncludeReason() throws Exception {
        String mPlain = marker("plain");
        secretText("plain-hook", receiver.url(mPlain));
        SlackChannel reasoned = new SlackChannel("ops-slack", "slack-hook");
        reasoned.setIncludeReason(true);
        install(reasoned, new SlackChannel("ops-plain", "plain-hook"));
        String reason = "RSNQUOTE month-end close";
        String id = submitRunOk(j, "u1", job, reason, "a1");

        String what = "Slack with includeReason";
        Map<String, Object> with = receiver.await(mSlack, id).json();
        assertEquals(List.of("rich_text", "rich_text", "actions", "context"), slackCardTypes(with, what), what + ": the blocks");
        List<Map<String, Object>> quote = slackReasonQuote(with, what);
        assertNotNull(quote, what + ": the reason is quoted");
        assertEquals(List.of("Reason: ", reason), texts(quote), what + ": the quote is the label and the reason");
        assertTrue(isBold(quote.get(0)) && !isBold(quote.get(1)), what + ": the label is bold, the reason not: " + quote);

        what = "Slack without includeReason";
        Map<String, Object> without = receiver.await(mPlain, id).json();
        assertEquals(List.of("rich_text", "actions", "context"), slackCardTypes(without, what), what + ": twin: no reason block");
        assertNull(slackReasonQuote(without, what), what + ": twin: no rich_text_quote");
        assertTrue(containing(strings(without), "RSNQUOTE").isEmpty(), what + ": twin: the reason is nowhere");
    }

    /**
     * T-13-139: the header is the first top-level block and the attachment holds none; with
     * {@code mentionGroupId} S0614TZR7 the top-level blocks are exactly the header and a
     * {@code section} whose mrkdwn {@code text} is {@code <!subteam^S0614TZR7>}, the payload's
     * only mrkdwn. Twin: a channel without a group, on the same request, has only the header at
     * the top, no mrkdwn and no {@code <!}. Guard: the two attachments are equal, so the mention
     * changes nothing else.
     */
    @Test
    public void t_13_139_slackHeaderOnTopAndMentionOnlyWhenConfigured() throws Exception {
        String mPlain = marker("plain");
        secretText("plain-hook", receiver.url(mPlain));
        SlackChannel mentioned = new SlackChannel("ops-slack", "slack-hook");
        mentioned.setMentionGroupId("S0614TZR7");
        install(mentioned, new SlackChannel("ops-plain", "plain-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        Map<String, Object> with = receiver.await(mSlack, id).json();
        Map<String, Object> without = receiver.await(mPlain, id).json();

        for (Map.Entry<String, Map<String, Object>> e : Map.of("Slack with a group", with, "Slack without a group", without).entrySet()) {
            slackStructure(e.getValue(), e.getKey());
            assertTrue(slackHeader(e.getValue(), e.getKey()).endsWith(": batch-x"), e.getKey() + ": the top-level header names the job");
            assertEquals(1, ChannelFixtures.objects(e.getValue()).stream().filter(o -> "header".equals(o.get("type"))).count(),
                    e.getKey() + ": one header in the whole payload (moved out of the attachment, not copied)");
        }
        slackMention(with, "S0614TZR7", "Slack with a group");
        slackMention(without, null, "Slack without a group");
        slackNoBroadcast(without, null, "Slack without a group");
        assertEquals(slackAttachment(without, "Slack without a group"), slackAttachment(with, "Slack with a group"),
                "guard: the mention leaves the attachment as it is");
    }

    /**
     * T-13-140 (owner decision 2026-12-21; security-41): the top-level {@code text} is plugin words
     * only, {@code <channel title>: Run request <first 8 characters of the id>}: REQUEST_CREATED
     * {@code New request awaiting a decision: Run request <8>}, APPROVED with its channel title.
     * Guard: the job, the requester, the approvers, the decider and the reason are in neither
     * fallback, raw or escaped, while each card names the requester and REQUEST_CREATED quotes the
     * reason (includeReason), so the user text was there to leak. The wording is stated in
     * {@code ChannelPayloads.expectedSlackFallback} only.
     */
    @Test
    public void t_13_140_slackFallbackHoldsPluginWordsOnly() throws Exception {
        SlackChannel slack = new SlackChannel("ops-slack", "slack-hook");
        slack.setIncludeReason(true);
        install(slack);
        String reason = "RSNFALLBACK month-end close";
        String id = submitRunOk(j, "u1", job, reason, "a1", "a2");
        assertSuccess(decideRun(j, "a2", id, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();
        Map<String, Object> created = slackMessage(id, 0);
        Map<String, Object> approved = slackMessage(id, 1);

        assertSlackFallback(created, ChannelUxTest.CHANNEL_REQUEST_CREATED, "Run request", id, "Slack REQUEST_CREATED");
        assertSlackFallback(approved, NotificationEvent.APPROVED.getChannelTitle(), "Run request", id, "Slack APPROVED");
        List<String> userText = new java.util.ArrayList<>(NAMES);
        userText.add("RSNFALLBACK");
        for (Map.Entry<String, Map<String, Object>> e : Map.of("Slack REQUEST_CREATED", created, "Slack APPROVED", approved).entrySet()) {
            slackFallbackHoldsNoUserText(e.getValue(), userText, e.getKey());
            slackFallbackEscaped(e.getValue(), e.getKey());
            slackOnlyInTextSlots(e.getValue(), "Una Requester", e.getKey() + " (premise: the card names the requester)");
        }
        slackOnlyInTextSlots(created, "RSNFALLBACK", "Slack REQUEST_CREATED (premise: the card quotes the reason)");
    }

    // ================================================================== Teams and Google Chat cards (design 7, owner decision 2026-12-22; note 424)

    /**
     * T-13-141: each Teams card opens with a bleeding status band ({@code Container}): its
     * {@code style} and the title run's {@code color} are {@code warning} for REQUEST_CREATED,
     * {@code good} for APPROVED, {@code attention} for REJECTED, and {@code emphasis} and
     * {@code default} for CANCELLED; the band's lines are {@code <symbol> <channel title>} (bold)
     * and {@code batch-x} (bold, medium). Below it, one line per role, the label bold and the value
     * not: REQUEST_CREATED {@code Requested by Una Requester}, {@code Approvers <a1, a2>}; APPROVED
     * {@code Approved by Abel Approver}, {@code Requested by Una Requester}, no approvers (D-88a);
     * then {@code Run request <8>} (subtle, small) as the last line. The one {@code Action.OpenUrl}
     * is {@code Review request} with {@code style} {@code positive} while a decision is awaited,
     * {@code View request} without style after it. Guard: the full id is only in the action's url.
     */
    @Test
    public void t_13_141_teamsStatusBandCard() throws Exception {
        install(new TeamsChannel("ops-teams", "teams-hook"));
        String approved = submitRunOk(j, "u1", job, "first batch", "a1", "a2");
        assertSuccess(decideRun(j, "a2", approved, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();
        String rejected = submitRunOk(j, "u1", job, "second batch", "a1", "a2");
        assertSuccess(decideRun(j, "a1", rejected, "reject", "no"), "fixture: a1 rejects");
        String cancelled = submitRunOk(j, "u1", job, "third batch", "a1");
        cancelRunRequest("u1", cancelled);

        String what = "Teams REQUEST_CREATED";
        Map<String, Object> created = message(mTeams, approved, 0);
        List<String> people = assertTeamsCard(created, NotificationEvent.REQUEST_CREATED, TEAMS_WARNING, TEAMS_WARNING,
                SLACK_HOURGLASS, SLACK_REVIEW, "positive", approved);
        assertEquals(2, people.size(), what + ": no actor, so two roles: " + people);
        assertEquals("Requested by Una Requester", people.get(0), what + ": the requester line");
        assertTrue(Set.of("Approvers Alma Approver, Abel Approver", "Approvers Abel Approver, Alma Approver").contains(people.get(1)),
                what + ": the approvers line: " + people.get(1));

        assertEquals(List.of("Approved by Abel Approver", "Requested by Una Requester"), assertTeamsCard(message(mTeams, approved, 1),
                NotificationEvent.APPROVED, TEAMS_GOOD, TEAMS_GOOD, SLACK_CHECK, SLACK_VIEW, null, approved),
                "Teams APPROVED: the decider and the requester, not the approvers (D-88a)");
        assertEquals(List.of("Rejected by Alma Approver", "Requested by Una Requester"), assertTeamsCard(message(mTeams, rejected, 1),
                NotificationEvent.REJECTED, TEAMS_ATTENTION, TEAMS_ATTENTION, SLACK_NO_ENTRY, SLACK_VIEW, null, rejected),
                "Teams REJECTED: the decider and the requester");
        assertEquals(List.of("Cancelled by Una Requester", "Requested by Una Requester"), assertTeamsCard(message(mTeams, cancelled, 1),
                NotificationEvent.CANCELLED, "emphasis", "default", SLACK_WHITE_CIRCLE, SLACK_VIEW, null, cancelled),
                "Teams CANCELLED: the canceller and the requester");
    }

    /**
     * T-13-142: each Google Chat card's header title is {@code <symbol> <channel title>}; its
     * decoratedText widgets are, in order, {@code <b>batch-x</b>}, the roles ({@code <b>label</b>
     * value}, joined with {@code <br>}) and {@code Run request <8>}; one button, {@code Review
     * request} while a decision is awaited and {@code View request} after it, on the request page.
     * REQUEST_CREATED names the requester and the approvers; APPROVED and REJECTED the decider and
     * the requester, not the approvers (D-88a).
     */
    @Test
    public void t_13_142_googleChatEventHeaderCard() throws Exception {
        install(new GoogleChatChannel("ops-chat", "chat-hook"));
        String approved = submitRunOk(j, "u1", job, "first batch", "a1", "a2");
        assertSuccess(decideRun(j, "a2", approved, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();
        String rejected = submitRunOk(j, "u1", job, "second batch", "a1");
        assertSuccess(decideRun(j, "a1", rejected, "reject", "no"), "fixture: a1 rejects");

        String what = "Google Chat REQUEST_CREATED";
        Map<String, Object> created = message(mChat, approved, 0);
        String people = assertChatCard(created, NotificationEvent.REQUEST_CREATED, SLACK_HOURGLASS, SLACK_REVIEW, approved);
        assertTrue(Set.of("<b>Requested by</b> Una Requester<br><b>Approvers</b> Alma Approver, Abel Approver",
                "<b>Requested by</b> Una Requester<br><b>Approvers</b> Abel Approver, Alma Approver").contains(people),
                what + ": the roles: " + people);
        assertEquals("<b>Approved by</b> Abel Approver<br><b>Requested by</b> Una Requester",
                assertChatCard(message(mChat, approved, 1), NotificationEvent.APPROVED, SLACK_CHECK, SLACK_VIEW, approved),
                "Google Chat APPROVED: the decider and the requester, not the approvers (D-88a)");
        assertEquals("<b>Rejected by</b> Alma Approver<br><b>Requested by</b> Una Requester",
                assertChatCard(message(mChat, rejected, 1), NotificationEvent.REJECTED, SLACK_NO_ENTRY, SLACK_VIEW, rejected),
                "Google Chat REJECTED: the decider and the requester");
    }

    /**
     * T-13-143: the administrator's "Send test message" on Teams is a grey card: the band's
     * {@code style} {@code emphasis} holds the one line {@code <U+1F9EA> Test message from Batch
     * Control} (no job); the action is {@code Open Batch Control} without style, on
     * {@code <configured URL>batch-control/}; the last line is {@code Run request TEST}. On Google
     * Chat the header title is the same line, no widget names the sample job, the only button is
     * {@code Open Batch Control} and the last widget is {@code Run request TEST}. Guard: both
     * samples name {@code sample-requester}.
     */
    @Test
    public void t_13_143_teamsAndGoogleChatTestMessageCards() throws Exception {
        String what = "Teams test message";
        Map<String, Object> teams = testMessage(ChannelFixtures.TEAMS_TYPE, mTeams, "teams-hook");
        Map<String, Object> band = teamsBand(teamsCard(teams, what), what);
        assertEquals("emphasis", band.get("style"), what + ": the band is grey");
        assertEquals(List.of(SLACK_TEST_TUBE + " " + SLACK_TEST_TITLE), teamsLines(band), what + ": the band holds the title only");
        Map<String, Object> action = teamsAction(teams, what);
        assertEquals(SLACK_OPEN_BATCH_CONTROL, action.get("title"), what + ": the action's title");
        assertFalse(action.containsKey("style"), what + ": the action has no style: " + action);
        assertEquals(CONFIGURED_URL + "batch-control/", action.get("url"), what + ": the action opens the Batch Control page");
        List<String> lines = teamsLines(teamsCard(teams, what).get("body"));
        assertEquals("Run request TEST", lines.get(lines.size() - 1), what + ": the id line is last");
        assertFalse(containing(strings(teams), "sample-requester").isEmpty(), what + ": guard: the sample names its requester");

        what = "Google Chat test message";
        Map<String, Object> chat = testMessage(ChannelFixtures.CHAT_TYPE, mChat, "chat-hook");
        assertEquals(SLACK_TEST_TUBE + " " + SLACK_TEST_TITLE, chatHeaderTitle(chat, what), what + ": the header title");
        assertTrue(containing(strings(chat), "sample-job").isEmpty(), what + ": the test card names no job: " + strings(chat));
        assertEquals(List.of(SLACK_OPEN_BATCH_CONTROL), chatButtonTexts(chat), what + ": the one button");
        assertEquals(List.of(CONFIGURED_URL + "batch-control/"), chatOpenLinks(chat), what + ": the button opens the Batch Control page");
        List<String> texts = chatTexts(chat);
        assertEquals("Run request TEST", texts.get(texts.size() - 1), what + ": the id line is last");
        assertFalse(containing(strings(chat), "sample-requester").isEmpty(), what + ": guard: the sample names its requester");
    }

    /**
     * T-13-144: with {@code includeReason} the Teams card holds a {@code Container} with
     * {@code style} {@code emphasis} whose one line is {@code Reason: <reason>} ({@code Reason: }
     * bold), and the Google Chat card a decoratedText {@code <b>Reason:</b> <reason>}. Twin: the
     * same request on channels without includeReason names the reason nowhere.
     */
    @Test
    public void t_13_144_teamsAndGoogleChatReasonOnlyWithIncludeReason() throws Exception {
        String mTeamsPlain = marker("teams-plain");
        String mChatPlain = marker("chat-plain");
        secretText("teams-plain-hook", receiver.url(mTeamsPlain));
        secretText("chat-plain-hook", receiver.url(mChatPlain));
        TeamsChannel teams = new TeamsChannel("ops-teams", "teams-hook");
        teams.setIncludeReason(true);
        GoogleChatChannel chat = new GoogleChatChannel("ops-chat", "chat-hook");
        chat.setIncludeReason(true);
        install(teams, chat, new TeamsChannel("teams-plain", "teams-plain-hook"), new GoogleChatChannel("chat-plain", "chat-plain-hook"));
        String reason = "RSNCARD month-end close";
        String id = submitRunOk(j, "u1", job, reason, "a1");

        String what = "Teams with includeReason";
        Map<String, Object> withTeams = receiver.await(mTeams, id).json();
        List<Map<String, Object>> quotes = objects(teamsCard(withTeams, what).get("body")).stream()
                .filter(o -> "Container".equals(o.get("type")) && "emphasis".equals(o.get("style"))).collect(Collectors.toList());
        assertEquals(1, quotes.size(), what + ": one emphasis container (the band of a pending request is warning)");
        assertEquals(List.of("Reason: " + reason), teamsLines(quotes.get(0)), what + ": the quote");
        Map<String, Object> label = teamsBlocks(quotes.get(0)).get(0).get(0);
        assertEquals("Bolder", label.get("weight"), what + ": the label is bold: " + label);
        assertTrue(chatTexts(receiver.await(mChat, id).json()).contains("<b>Reason:</b> " + reason),
                "Google Chat with includeReason: the reason widget");

        assertTrue(containing(strings(receiver.await(mTeamsPlain, id).json()), "RSNCARD").isEmpty(), "Teams twin: no reason");
        assertTrue(containing(strings(receiver.await(mChatPlain, id).json()), "RSNCARD").isEmpty(), "Google Chat twin: no reason");
    }

    // ---------------------------------------------------------------- helpers

    /** The {@code k}-th message on {@code m} for request {@code id} (0: REQUEST_CREATED; one queue per channel keeps the order). */
    private Map<String, Object> message(String m, String id, int k) throws Exception {
        return receiver.awaitWhere(m, h -> h.body().contains(id), k + 1).get(k).json();
    }

    /**
     * The Teams card of {@code event} on batch-x: the band's style and title colour, its lines
     * {@code <symbol> <channel title>} (bold) and {@code batch-x} (bold, medium); the role lines
     * with bold labels; the id line last (subtle, small); the one action with {@code title}, the
     * {@code style} (null: no style key) and the request page. Returns the role lines.
     */
    @SuppressWarnings("unchecked")
    private static List<String> assertTeamsCard(Map<String, Object> p, NotificationEvent event, String style, String color,
            String symbol, String title, String actionStyle, String id) {
        String what = "Teams " + event;
        Map<String, Object> card = teamsCard(p, what);
        Map<String, Object> band = teamsBand(card, what);
        assertEquals(style, band.get("style"), what + ": the band's style");
        assertEquals(List.of(symbol + " " + event.getChannelTitle(), "batch-x"), teamsLines(band), what + ": the band's lines");
        List<List<Map<String, Object>>> bandBlocks = teamsBlocks(band);
        Map<String, Object> titleRun = bandBlocks.get(0).get(0);
        assertEquals("Bolder", titleRun.get("weight"), what + ": the title is bold");
        assertEquals(color, titleRun.get("color"), what + ": the title's colour");
        Map<String, Object> jobRun = bandBlocks.get(1).get(0);
        assertEquals("Bolder", jobRun.get("weight"), what + ": the job is bold");
        assertEquals("Medium", jobRun.get("size"), what + ": the job is medium");

        List<Object> body = (List<Object>) card.get("body");
        List<List<Map<String, Object>>> rest = teamsBlocks(body.subList(1, body.size()));
        List<String> lines = teamsLines(body.subList(1, body.size()));
        assertEquals("Run request " + id.substring(0, 8), lines.get(lines.size() - 1), what + ": the id line is last");
        Map<String, Object> idRun = rest.get(rest.size() - 1).get(0);
        assertEquals(Boolean.TRUE, idRun.get("isSubtle"), what + ": the id line is subtle");
        assertEquals("Small", idRun.get("size"), what + ": the id line is small");
        for (List<Map<String, Object>> runs : rest.subList(0, rest.size() - 1)) {
            assertEquals(2, runs.size(), what + ": a role line is a label and a value: " + runs);
            assertEquals("Bolder", runs.get(0).get("weight"), what + ": the label is bold: " + runs);
            assertFalse(runs.get(1).containsKey("weight"), what + ": the value is not bold: " + runs);
        }

        Map<String, Object> action = teamsAction(p, what);
        assertEquals(title, action.get("title"), what + ": the action's title");
        if (actionStyle == null) {
            assertFalse(action.containsKey("style"), what + ": the action has no style: " + action);
        } else {
            assertEquals(actionStyle, action.get("style"), what + ": the action's style");
        }
        assertTrue(String.valueOf(action.get("url")).startsWith(CONFIGURED_URL + "batch-control/requests/" + id),
                what + ": the action opens the request page: " + action);
        assertEquals(1, containing(strings(p), id).size(), what + ": guard: the full id is only in the action's url");
        return lines.subList(0, lines.size() - 1);
    }

    /**
     * The Google Chat card of {@code event} on batch-x: the header title; the widgets
     * {@code <b>batch-x</b>}, the roles and the id line, in that order; the one button with
     * {@code label} on the request page. Returns the roles widget.
     */
    private static String assertChatCard(Map<String, Object> p, NotificationEvent event, String symbol, String label, String id) {
        String what = "Google Chat " + event;
        assertEquals(symbol + " " + event.getChannelTitle(), chatHeaderTitle(p, what), what + ": the header title");
        List<String> texts = chatTexts(p);
        assertEquals(3, texts.size(), what + ": the job, the roles and the id line: " + texts);
        assertEquals("<b>batch-x</b>", texts.get(0), what + ": the job");
        assertEquals("Run request " + id.substring(0, 8), texts.get(2), what + ": the id line");
        assertEquals(List.of(label), chatButtonTexts(p), what + ": the one button");
        List<String> links = chatOpenLinks(p);
        assertTrue(links.size() == 1 && links.get(0).startsWith(CONFIGURED_URL + "batch-control/requests/" + id),
                what + ": the button opens the request page: " + links);
        chatNoRawLineBreaks(p, what);
        return texts.get(1);
    }

    /** The {@code k}-th Slack message for request {@code id} (0: REQUEST_CREATED; one queue per channel keeps the order). */
    private Map<String, Object> slackMessage(String id, int k) throws Exception {
        return receiver.awaitWhere(mSlack, h -> h.body().contains(id), k + 1).get(k).json();
    }

    /**
     * The Slack card of {@code event} on batch-x: the colour; the header {@code <symbol> <channel
     * title>: batch-x}, plain_text with {@code emoji} false; one button with {@code label}, the
     * action id, the {@code style} (null: no style key) and the request page of {@code id} as url.
     */
    private static void assertSlackCard(Map<String, Object> p, NotificationEvent event, String colour, String symbol, String label,
            String style, String id) {
        String what = "Slack " + event;
        slackStructure(p, what);
        assertEquals(colour, slackColor(p, what), what + ": the status colour (design 7)");
        Map<String, Object> header = slackHeaderText(p, what);
        assertEquals(symbol + " " + event.getChannelTitle() + ": batch-x", header.get("text"), what + ": the header is the symbol,"
                + " the channel title and the job");
        assertEquals(Boolean.FALSE, header.get("emoji"), what + ": the header keeps emoji false (design 7)");
        Map<String, Object> button = slackButton(p, what);
        assertEquals(label, slackButtonLabel(button), what + ": the button's label");
        assertEquals(SLACK_ACTION_ID, button.get("action_id"), what + ": the button's action_id");
        if (style == null) {
            assertFalse(button.containsKey("style"), what + ": the button has no style: " + button);
        } else {
            assertEquals(style, button.get("style"), what + ": the button's style");
        }
        assertTrue(String.valueOf(button.get("url")).startsWith(CONFIGURED_URL + "batch-control/requests/" + id),
                what + ": the button opens the request page: " + button.get("url"));
    }

    /** User-controlled text of the PC-2 row: a mention that would ping everyone, then a URL (its last segment follows). */
    private static final String PC_HOSTILE = " <users/all> https://evil.example/";

    /** {@code attachments[0]} of a Teams message has exactly the keys contentType, contentUrl and content. */
    @SuppressWarnings("unchecked")
    private static void assertTeamsAttachmentKeys(Map<String, Object> p, String what) {
        Map<String, Object> attachment = (Map<String, Object>) at(p, "attachments", List.class, what).get(0);
        assertEquals(Set.of("contentType", "contentUrl", "content"), new HashSet<>(attachment.keySet()),
                what + ": guard: attachments[0] has exactly contentType, contentUrl and content");
    }

    /**
     * The administrator's "Send test message" of {@code type} with {@code credentialsId}: answered
     * 200 and posted once to {@code m}. Returns the posted sample.
     */
    private Map<String, Object> testMessage(String type, String m, String credentialsId) throws Exception {
        int before = receiver.hits(m).size();
        WebResponse test = ChannelFixtures.postQuery(j, "admin", "descriptorByName/" + type + "/testChannel",
                "credentialsId=" + credentialsId);
        assertEquals(200, test.getStatusCode(), "premise: the administrator's test of " + type + " is served");
        List<Hit> after = receiver.await(m, before + 1);
        assertEquals(before + 1, after.size(), "premise: the test of " + type + " sends exactly one message");
        Hit hit = after.get(before);
        assertJsonPost(hit, type + " test message");
        return hit.json();
    }

    /**
     * PC-2 on one Google Chat body: premises first (the card, and each user token named in
     * decoratedText only), then the fallbackText: no user token, mention, URL or request id in it,
     * exactly {@code Batch Control: <title>}, and the header title ends with that title.
     */
    @SuppressWarnings("unchecked")
    private static void assertChatFallback(Map<String, Object> p, String event, String title, String id, List<String> tokens) {
        String what = "Google Chat " + event;
        Map<String, Object> card = chatCard(p, what);
        for (String token : tokens) {
            chatOnlyInDecoratedText(p, token, what + " (premise: the user text is in the body)");
        }
        chatFixedLabels(p, tokens, what);

        String fallback = chatFallbackText(p, what);
        List<String> forbidden = new java.util.ArrayList<>(tokens);
        forbidden.addAll(List.of("PCJOBDN", "users", "://", "evil", id));
        for (String f : forbidden) {
            assertFalse(fallback.contains(f), what + ": fallbackText holds plugin strings only (PC-2), found '" + f + "' in: " + fallback);
        }
        assertEquals(CHAT_FALLBACK_PREFIX + title, fallback, what + ": fallbackText is exactly 'Batch Control: <channel title>'");
        String header = String.valueOf(((Map<String, Object>) card.get("header")).get("title"));
        assertTrue(header.endsWith(" " + title), what + ": guard: the header title is the symbol and the same title: " + header);
    }

    /** A Google Chat and a generic channel, both with includeReason. */
    private void installChatAndGenericWithReason() throws Exception {
        GoogleChatChannel chat = new GoogleChatChannel("ops-chat", "chat-hook");
        chat.setIncludeReason(true);
        GenericWebhookChannel generic = new GenericWebhookChannel("ops-generic", "generic-hook");
        generic.setIncludeReason(true);
        install(chat, generic);
    }

    /** u1 creates a run request on {@code job} for [a1] through the service, so the reason is passed as is. */
    private String createThroughService(String reason) throws Exception {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get().create(job, new java.util.LinkedHashMap<>(), reason, "a1").getId();
        }
    }

    /** Slack, Teams and Google Chat channels on their own receivers. */
    private void installChatPlatforms() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"));
    }

    /**
     * On each chat platform the second message for {@code id} ({@code event}) names {@code decider}
     * more often than {@code other} (the decider field adds one), while the REQUEST_CREATED message
     * names both equally often (guard: no actor yet).
     */
    private void assertDeciderNamed(String id, String decider, String other, String event) throws Exception {
        String[] markers = {mSlack, mTeams, mChat};
        for (int k = 0; k < markers.length; k++) {
            String platform = CHAT_PLATFORMS.get(k);
            List<Hit> hits = receiver.awaitWhere(markers[k], h -> h.body().contains(id), 2);
            Map<String, Object> created = hits.get(0).json();
            Map<String, Object> decided = hits.get(1).json();
            inUserText(platform, decided, decider, platform + " " + event);
            int deciderCreated = occurrences(created, decider);
            int otherCreated = occurrences(created, other);
            assertTrue(otherCreated > 0, platform + " REQUEST_CREATED: premise: both designated approvers are named");
            assertEquals(otherCreated, deciderCreated, platform + " REQUEST_CREATED: guard: without an actor the two approvers are"
                    + " named equally often");
            int deciderDecided = occurrences(decided, decider);
            int otherDecided = occurrences(decided, other);
            assertTrue(deciderDecided > otherDecided, platform + " " + event + ": the message must name the decider " + decider
                    + " as such (" + deciderDecided + " occurrences against " + otherDecided + " for the other approver); strings: "
                    + strings(decided));
        }
    }


    private void assertActor(String event, String id, String actor, Set<String> approvers) throws Exception {
        Hit hit = receiver.awaitWhere(mGeneric, h -> event.equals(h.header("X-Batch-Control-Event")) && id.equals(h.json().get("requestId")), 1).get(0);
        Map<String, Object> p = hit.json();
        assertEquals(actor, p.get("actor"), event + ": the actor is the decider or canceller");
        assertEquals("u1", p.get("requester"), event + ": the requester is named");
        assertEquals(approvers, new HashSet<>(at(p, "approvers", List.class, event)), event + ": the designated approvers are named");
        assertEquals("batch-x", p.get("subject"), event + ": the job is named");
    }

    /** Change control on; u1 files a [CREATE] 30-minute request on folder {@code team} restricted to {@code zqdetail-7}. */
    private String grantRequestToAllPlatforms(boolean includeReason, String reason) throws Exception {
        NotificationChannel[] channels = {new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"), new GenericWebhookChannel("ops-generic", "generic-hook")};
        for (NotificationChannel c : channels) {
            if (includeReason) {
                c.setIncludeReason(true);
            }
        }
        install(channels);
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setChangeControlEnabled(true);
        cfg.save();
        return submitGrantOk(j, "u1", "team", Arrays.asList("CREATE"), 30, reason, "zqdetail-7", "a1");
    }

    /** sha256=<lowercase hex HMAC-SHA256(secret, timestamp + "." + body)>. */
    static String expectedSignature(String secret, String timestamp, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
        mac.update(body);
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal());
    }
}
