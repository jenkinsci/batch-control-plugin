package io.jenkins.plugins.batchcontrol;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Hit;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationChannel;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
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
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.assertSuccess;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.cancelRunRequest;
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
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.GENERIC_KEYS;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatCard;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatFixedLabels;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatOnlyInDecoratedText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatOpenLinks;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackFallbackEscaped;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackLinks;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackMrkdwnClean;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackNoBroadcast;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackOnlyInPlainText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackStructure;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsCard;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsOnlyInTextRuns;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsOpenUrls;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.textValues;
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
 * T-13-51 .. T-13-56 (note 383).
 *
 * <p>Users have display names that differ from their ids ({@code u1} "Una Requester", {@code a1}
 * "Alma Approver", {@code a2} "Abel Approver", {@code nb} "Nora NoBuild"), so a row can tell a
 * rendered display name (chat platforms) from an id (generic webhook). The configured Jenkins URL
 * is {@value ChannelFixtures#CONFIGURED_URL}.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88) and D-38a, docs/DESIGN-CHAT-NOTIFICATIONS.md sections
 * 6 and 7 and the frozen D-88 contract; no src/main knowledge.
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
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1", "a2"));
        User.getById("u1", true).setFullName("Una Requester");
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
     * T-13-28: Slack receives a POST of JSON {@code {"text": <fallback>, "blocks": [...]}} without
     * {@code link_names} or {@code parse}; the job, requester and approvers are named only in
     * {@code plain_text} objects; mrkdwn holds no user text; no {@code <!} anywhere (no group
     * configured); the fallback is escaped; the link is the mrkdwn {@code <url|Open request>}
     * built on the configured Jenkins URL.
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
            slackOnlyInPlainText(p, name, "Slack");
        }
        slackMrkdwnClean(p, NAMES, null, "Slack");
        slackNoBroadcast(p, null, "Slack");
        slackFallbackEscaped(p, null, "Slack");
        List<String> links = slackLinks(p);
        assertTrue(links.stream().anyMatch(l -> l.contains("<" + CONFIGURED_URL) && l.contains("batch-control/requests/" + id)),
                "Slack: the link is a mrkdwn <url|Open request> on the configured Jenkins URL; links: " + links);
    }

    /**
     * T-13-29: Teams receives the Workflows message with one Adaptive Card 1.4 attachment; the job,
     * requester and approvers appear only as TextRun text inside a RichTextBlock; no msteams key;
     * the link is an {@code Action.OpenUrl} titled {@code Open in Jenkins} on the configured URL.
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
        assertTrue(open.stream().anyMatch(a -> "Open in Jenkins".equals(a.get("title")) && String.valueOf(a.get("url")).startsWith(CONFIGURED_URL)
                && String.valueOf(a.get("url")).contains("batch-control/requests/" + id)),
                "Teams: the link is an Action.OpenUrl titled Open in Jenkins on the configured URL; actions: " + open);
    }

    /**
     * T-13-30: Google Chat receives {@code cardsV2} with card id {@code batch-control}, no
     * top-level text, the fixed header title {@code Batch Control}; user text only in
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
     * display name and, on APPROVED, the decider.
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

        // the chat platforms: the second delivery for the approved request is its APPROVED message
        Map<String, Object> slack = receiver.awaitWhere(mSlack, h -> h.body().contains(approved), 2).get(1).json();
        Map<String, Object> teams = receiver.awaitWhere(mTeams, h -> h.body().contains(approved), 2).get(1).json();
        Map<String, Object> chat = receiver.awaitWhere(mChat, h -> h.body().contains(approved), 2).get(1).json();
        for (String name : NAMES) {
            slackOnlyInPlainText(slack, name, "Slack APPROVED");
            teamsOnlyInTextRuns(teams, name, "Teams APPROVED");
            chatOnlyInDecoratedText(chat, name, "Google Chat APPROVED");
        }
    }

    /**
     * T-13-52 (D-38a): a request by {@code nb}, who lacks Item/Build, carries the notice "The
     * requester does not have Build permission on this job." in the generic {@code notices} and in
     * a Slack plain_text. Twin: u1's request (u1 holds Build) carries no notice.
     */
    @Test
    public void t_13_52_noticesAreCarried() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        String withNotice = submitRunOk(j, "nb", job, "nb's batch", "a1");
        String without = submitRunOk(j, "u1", job, "u1's batch", "a1");

        Map<String, Object> generic = receiver.await(mGeneric, withNotice).json();
        List<?> notices = at(generic, "notices", List.class, "generic");
        assertTrue(notices.stream().anyMatch(n -> String.valueOf(n).contains(BUILD_NOTICE)), "generic notices must carry the D-38a notice: " + notices);
        slackOnlyInPlainText(receiver.await(mSlack, withNotice).json(), BUILD_NOTICE, "Slack");

        Map<String, Object> genericTwin = receiver.await(mGeneric, without).json();
        assertTrue(at(genericTwin, "notices", List.class, "generic").isEmpty(), "twin: no notice for a requester with Build");
        assertFalse(receiver.await(mSlack, without).body().contains("does not have Build permission"), "twin: Slack carries no notice");
    }

    /**
     * T-13-53: with a configured Jenkins URL every platform links to the request on that URL
     * (Slack mrkdwn, Teams Action.OpenUrl, Google Chat openLink, generic {@code url}); a change
     * request links to {@code batch-control/grants/<id>}.
     */
    @Test
    public void t_13_53_linkUsesTheConfiguredUrl() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        String link = CONFIGURED_URL + "batch-control/requests/" + id;
        assertTrue(slackLinks(receiver.await(mSlack, id).json()).stream().anyMatch(l -> l.contains("<" + link)), "Slack link to " + link);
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
     * payload holds "://" (Teams' $schema excepted), Slack has no Open request, Teams no
     * Action.OpenUrl, Google Chat no openLink, and the generic {@code url} is null.
     */
    @Test
    public void t_13_54_noLinkWithoutAConfiguredUrl() throws Exception {
        JenkinsLocationConfiguration.get().setUrl(null);
        install(new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        for (String m : new String[] {mSlack, mTeams, mChat, mGeneric}) {
            Map<String, Object> p = receiver.await(m, id).json();
            for (String v : textValues(p)) {
                assertFalse(v.contains("://"), "without a configured Jenkins URL the link is left out; found " + v);
            }
        }
        assertTrue(slackLinks(receiver.await(mSlack, id).json()).isEmpty(), "Slack: no Open request link");
        assertTrue(teamsOpenUrls(receiver.await(mTeams, id).json()).isEmpty(), "Teams: no Action.OpenUrl");
        assertTrue(chatOpenLinks(receiver.await(mChat, id).json()).isEmpty(), "Google Chat: no openLink");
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

    // ---------------------------------------------------------------- helpers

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
