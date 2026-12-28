package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Hit;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Str;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationChannel;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.assertSuccess;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.decideRun;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.CONFIGURED_URL;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.INJECTION;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.assertJsonPost;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.at;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.containing;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.strings;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.WORD_JOINER;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatCard;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatFixedLabels;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatOnlyInDecoratedText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatOpenLinks;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackButtonUrls;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackFallbackEscaped;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackFallbackHoldsNoUserText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackMention;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackNoBroadcast;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackOnlyInTextSlots;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackOnlyLinkIsTheButton;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackRichTextOnlyText;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.slackStructure;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsCard;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsNoMentionMarkup;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsOnlyInTextRuns;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.teamsOpenUrls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 13, fourth D-88 criterion: "user-controlled text (reason, item names, display names)
 * cannot produce a mention, a link or formatting in any channel's rendering." One row per
 * platform (design section 9, point 4). Matrix rows T-13-57 .. T-13-60 (note 397).
 *
 * <p>The reason and the display names of the requester and both approvers each start with a token
 * and continue with {@value ChannelFixtures#INJECTION}; the job is named
 * {@value #JOB} (underscores and tildes are Slack mrkdwn formatting). Every channel includes the
 * reason, so all of it reaches the payload. Each row checks the REQUEST_CREATED message and the
 * APPROVED message (which names the decider).
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/DESIGN-CHAT-NOTIFICATIONS.md sections 7 and 9
 * and the frozen D-88 contract; no src/main knowledge.
 */
@WithJenkins
public class ChannelInjectionTest {

    static final String JOB = "INJJOB_ital_~strike~";
    static final String REASON = "RSNTOKEN " + INJECTION;
    static final List<String> TOKENS = List.of("RSNTOKEN", "DNUTOKEN", "DNATOKEN", "DNBTOKEN", "INJJOB");
    /** The tokens followed by {@link ChannelFixtures#INJECTION} (the job name carries no markup characters). */
    static final List<String> MARKUP_TOKENS = List.of("RSNTOKEN", "DNUTOKEN", "DNATOKEN", "DNBTOKEN");
    static final String GROUP = "S0614TZR7";

    private JenkinsRule j;
    private FreeStyleProject job;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        tunables.fast();
        receiver = new ChannelFixtures.Receiver();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1", "a2"));
        User.getById("u1", true).setFullName("DNUTOKEN " + INJECTION);
        User.getById("a1", true).setFullName("DNATOKEN " + INJECTION);
        User.getById("a2", true).setFullName("DNBTOKEN " + INJECTION);
        JenkinsLocationConfiguration.get().setUrl(CONFIGURED_URL);
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(Arrays.asList("a1", "a2"));
        cfg.save();
        job = j.createFreeStyleProject(JOB);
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
     * T-13-57 (Slack): user text appears only in plain_text objects and rich_text text elements,
     * never in the fallback; rich_text holds only text elements (no link, user, usergroup or
     * broadcast element); the only mrkdwn is the top-level mention section, and the only
     * {@code <!} in any string is the configured {@code <!subteam^S0614TZR7>} (present); the
     * fallback escapes {@code & < >}; the only link is the button; no {@code link_names} or
     * {@code parse}. Guard: a second Slack channel without a group has no mention section and no
     * {@code <!} at all. The premise that each message names the job, the requester and both
     * approvers is checked after the injection checks.
     */
    @Test
    public void t_13_57_slackRendersUserTextInert() throws Exception {
        String m = marker("slack");
        String mPlain = marker("plain");
        secretText("slack-hook", receiver.url(m));
        secretText("plain-hook", receiver.url(mPlain));
        SlackChannel mention = new SlackChannel("slack-mention", "slack-hook");
        mention.setMentionGroupId(GROUP);
        install(reasoned(mention), reasoned(new SlackChannel("slack-plain", "plain-hook")));
        String id = createAndApprove();

        List<Hit> slackHits = twoMessages(m, id);
        for (Hit hit : slackHits) {
            assertJsonPost(hit, "Slack");
            Map<String, Object> p = hit.json();
            slackStructure(p, "Slack");
            for (String token : tokensPresent(p)) {
                slackOnlyInTextSlots(p, token, "Slack");
            }
            slackFallbackHoldsNoUserText(p, TOKENS, "Slack");
            slackRichTextOnlyText(p, "Slack");
            slackMention(p, GROUP, "Slack");
            slackNoBroadcast(p, GROUP, "Slack");
            slackFallbackEscaped(p, "Slack");
            slackOnlyLinkIsTheButton(p, "Slack");
            assertTrue(strings(p).stream().anyMatch(s -> s.value.contains("<!subteam^" + GROUP + ">")),
                    "Slack: the configured group is mentioned as <!subteam^" + GROUP + ">: " + strings(p));
            requireNamed(p, hit == slackHits.get(1));
        }
        for (Hit hit : twoMessages(mPlain, id)) {
            slackMention(hit.json(), null, "Slack without a group");
            slackNoBroadcast(hit.json(), null, "Slack without a group");
        }
    }

    /**
     * T-13-58 (Teams): user text appears only as TextRun text inside a RichTextBlock; every
     * {@code <} of user text is followed by U+2060 and no string holds {@code <at}; no msteams key;
     * the only action is the Jenkins link.
     */
    @Test
    public void t_13_58_teamsRendersUserTextInert() throws Exception {
        String m = marker("teams");
        secretText("teams-hook", receiver.url(m));
        install(reasoned(new TeamsChannel("teams", "teams-hook")));
        String id = createAndApprove();

        List<Hit> hits = twoMessages(m, id);
        for (Hit hit : hits) {
            assertJsonPost(hit, "Teams");
            Map<String, Object> p = hit.json();
            teamsCard(p, "Teams");
            for (String token : tokensOf(p, hit == hits.get(1))) {
                teamsOnlyInTextRuns(p, token, "Teams");
            }
            teamsNoMentionMarkup(p, TOKENS, "Teams");
            for (Map<String, Object> action : teamsOpenUrls(p)) {
                assertTrue(String.valueOf(action.get("url")).startsWith(CONFIGURED_URL), "Teams: the only link is Jenkins': " + action);
            }
        }
    }

    /**
     * T-13-59 (Google Chat): no top-level text; user text appears only in decoratedText.text and
     * is HTML-escaped there ({@code & < > "}); topLabels and the header hold no user text; the only
     * link is the Jenkins one.
     */
    @Test
    public void t_13_59_googleChatRendersUserTextInert() throws Exception {
        String m = marker("chat");
        secretText("chat-hook", receiver.url(m));
        install(reasoned(new GoogleChatChannel("chat", "chat-hook")));
        String id = createAndApprove();

        List<Hit> hits = twoMessages(m, id);
        for (Hit hit : hits) {
            assertJsonPost(hit, "Google Chat");
            Map<String, Object> p = hit.json();
            chatCard(p, "Google Chat");
            for (String token : tokensOf(p, hit == hits.get(1))) {
                chatOnlyInDecoratedText(p, token, "Google Chat");
            }
            chatFixedLabels(p, TOKENS, "Google Chat");
            for (Str s : strings(p)) {
                if (MARKUP_TOKENS.stream().noneMatch(s.value::contains)) {
                    continue; // only strings that carry the injected markup (reason, display names)
                }
                String v = s.value;
                for (String raw : new String[] {"<!channel>", "<users/all>", "<at>", "</div>", "\"q\"", " & "}) {
                    assertFalse(v.contains(raw), "Google Chat: user text must be HTML-escaped (" + raw + ") at " + s.path + ": " + v);
                }
                for (String escaped : new String[] {"&lt;users/all&gt;", "&lt;at&gt;x&lt;/at&gt;", "&amp;amp;", "&lt;/div&gt;", " &amp; "}) {
                    assertTrue(v.contains(escaped), "Google Chat: expected " + escaped + " at " + s.path + ": " + v);
                }
                assertTrue(v.contains("&quot;q&quot;") || v.contains("&#34;q&#34;") || v.contains("&#x22;q&#x22;"),
                        "Google Chat: the quote must be escaped at " + s.path + ": " + v);
            }
            for (String url : chatOpenLinks(p)) {
                assertTrue(url.startsWith(CONFIGURED_URL), "Google Chat: the only link is Jenkins': " + url);
            }
        }
    }

    /**
     * T-13-60 (generic): the receiver gets data, not markup: the reason arrives as the exact JSON
     * string typed, the subject is the job's full name exactly, requester and approvers are ids
     * (no display name, so none of the display-name markup), and the APPROVED actor is {@code a2}.
     */
    @Test
    public void t_13_60_genericCarriesPlainValues() throws Exception {
        String m = marker("generic");
        secretText("generic-hook", receiver.url(m));
        install(reasoned(new GenericWebhookChannel("generic", "generic-hook")));
        String id = createAndApprove();

        List<Hit> hits = twoMessages(m, id);
        for (Hit hit : hits) {
            assertJsonPost(hit, "generic");
            Map<String, Object> p = hit.json();
            assertEquals(REASON, p.get("reason"), "generic: the reason is the exact text typed");
            assertEquals(JOB, p.get("subject"), "generic: the subject is the job's full name exactly");
            assertEquals("u1", p.get("requester"), "generic: the requester is an id");
            assertEquals(Set.of("a1", "a2"), new HashSet<>(at(p, "approvers", List.class, "generic")), "generic: approver ids");
            for (String token : new String[] {"DNUTOKEN", "DNATOKEN", "DNBTOKEN"}) {
                assertFalse(hit.body().contains(token), "generic: ids, never display names (" + token + ")");
            }
        }
        assertEquals("a2", hits.get(1).json().get("actor"), "generic: the APPROVED actor is the decider's id");
    }

    // ================================================================== review regressions (note 398)

    /** Link-like user text (contract amendment A2, security-41 S-41-01). */
    static final String LINKS = "https://evil.example/x www.evil.example evil.example a@b.example";
    /** The same after A2: U+2060 inside {@code ://}, after a {@code .} between a letter or digit and a letter, after a word {@code @}. */
    static final String LINKS_NEUTRALISED =
            "https:\u2060//evil.\u2060example/x www.\u2060evil.\u2060example evil.\u2060example a@\u2060b.\u2060example";
    static final List<String> LINK_TOKENS = List.of("DNLTOKEN", "RSNLTOKEN", "DNATOKEN", "DNBTOKEN", "INJJOB");

    /**
     * T-13-86 (A2, Slack): with the requester's display name and the reason ending in
     * {@value #LINKS}, no Slack string carries {@code ://} except the Jenkins link, and no string
     * of user text carries a {@code .} or {@code @} link sequence without U+2060. Guards: the
     * requester's name and the reason arrive in the text slots (plain_text, rich_text text
     * elements) with exactly the A2 insertions; the button's url still points at the configured
     * Jenkins URL, without U+2060 (note 419).
     */
    @Test
    public void t_13_86_slackNeutralisesLinksInUserText() throws Exception {
        Map<String, Object> p = linkPayload(new SlackChannel("slack", "link-hook"), "Slack");
        slackStructure(p, "Slack");
        assertTrue(slackButtonUrls(p).stream().anyMatch(u -> u.startsWith(CONFIGURED_URL) && u.indexOf(WORD_JOINER) < 0),
                "Slack: guard: the Jenkins link is intact: " + slackButtonUrls(p));
    }

    /** T-13-87 (A2, Teams): the same for Teams; the Action.OpenUrl still points at the configured URL. */
    @Test
    public void t_13_87_teamsNeutralisesLinksInUserText() throws Exception {
        Map<String, Object> p = linkPayload(new TeamsChannel("teams", "link-hook"), "Teams");
        teamsCard(p, "Teams");
        assertTrue(teamsOpenUrls(p).stream().anyMatch(a -> String.valueOf(a.get("url")).startsWith(CONFIGURED_URL)
                && !String.valueOf(a.get("url")).contains("\u2060")), "Teams: guard: the Jenkins link is intact");
    }

    /** T-13-88 (A2, Google Chat): the same for Google Chat; the openLink still points at the configured URL. */
    @Test
    public void t_13_88_googleChatNeutralisesLinksInUserText() throws Exception {
        Map<String, Object> p = linkPayload(new GoogleChatChannel("chat", "link-hook"), "Google Chat");
        chatCard(p, "Google Chat");
        assertTrue(chatOpenLinks(p).stream().anyMatch(u -> u.startsWith(CONFIGURED_URL) && !u.contains("\u2060")),
                "Google Chat: guard: the Jenkins link is intact");
    }

    /**
     * T-13-89 (A2 guard row): the generic webhook keeps the raw values: the reason is exactly the
     * text typed, links included, and no string of the document holds U+2060.
     */
    @Test
    public void t_13_89_genericKeepsLinkTextRaw() throws Exception {
        User.getById("u1", true).setFullName("DNLTOKEN " + LINKS);
        String m = marker("generic");
        secretText("link-hook", receiver.url(m));
        install(reasoned(new GenericWebhookChannel("generic", "link-hook")));
        String reason = "RSNLTOKEN " + LINKS;
        String id = submitRunOk(j, "u1", job, reason, "a1", "a2");
        Map<String, Object> p = receiver.await(m, id).json();
        assertEquals(reason, p.get("reason"), "generic: the reason is the raw text, links included");
        assertTrue(strings(p).stream().noneMatch(s -> s.value.contains("\u2060")), "generic: no U+2060 is inserted anywhere");
    }

    /**
     * T-13-90 (contract amendment A3, security-41 S-41-02): bidirectional controls in the
     * requester's display name and in the reason are removed from the Slack, Teams and Google Chat
     * payloads: no string holds U+200E, U+200F, U+061C, U+202A..U+202E or U+2066..U+2069, and the
     * text arrives with the controls taken out ({@code DNBIDI XYZ}, {@code RSNBIDI pqrs}). Guard:
     * the generic webhook's reason keeps them (U+202E present).
     */
    @Test
    public void t_13_90_bidiControlsAreRemovedFromChatPayloads() throws Exception {
        User.getById("u1", true).setFullName("DNBIDI X\u202EY\u2066Z\u200F");
        String reason = "RSNBIDI p\u202Eq\u2067r\u061Cs\u202A";
        String mSlack = marker("slack");
        String mTeams = marker("teams");
        String mChat = marker("chat");
        String mGeneric = marker("generic");
        secretText("slack-bidi", receiver.url(mSlack));
        secretText("teams-bidi", receiver.url(mTeams));
        secretText("chat-bidi", receiver.url(mChat));
        secretText("generic-bidi", receiver.url(mGeneric));
        install(reasoned(new SlackChannel("slack", "slack-bidi")), reasoned(new TeamsChannel("teams", "teams-bidi")),
                reasoned(new GoogleChatChannel("chat", "chat-bidi")), reasoned(new GenericWebhookChannel("generic", "generic-bidi")));
        String id = submitRunOk(j, "u1", job, reason, "a1", "a2");

        String[] markers = {mSlack, mTeams, mChat};
        for (int k = 0; k < markers.length; k++) {
            String platform = ChannelPayloads.CHAT_PLATFORMS.get(k);
            Map<String, Object> p = receiver.await(markers[k], id).json();
            for (Str s : strings(p)) {
                assertFalse(ChannelPayloads.hasBidi(s.value), platform + ": no bidirectional control may reach the payload, at " + s.path);
            }
            ChannelPayloads.inUserText(platform, p, "DNBIDI XYZ", platform + ": guard: the name arrives without its controls");
            ChannelPayloads.inUserText(platform, p, "RSNBIDI pqrs", platform + ": guard: the reason arrives without its controls");
        }
        assertEquals(reason, receiver.await(mGeneric, id).json().get("reason"), "generic: guard: the raw reason keeps its controls");
        assertTrue(ChannelPayloads.hasBidi(reason), "premise: the reason carries bidirectional controls");
    }

    /**
     * Sets u1's display name to {@code DNLTOKEN} + {@value #LINKS}, installs {@code channel} with the
     * reason on {@code link-hook}, files a request with the reason {@code RSNLTOKEN} + the same
     * text, and checks the payload against A2; returns it.
     */
    private Map<String, Object> linkPayload(NotificationChannel channel, String platform) throws Exception {
        User.getById("u1", true).setFullName("DNLTOKEN " + LINKS);
        String m = marker("links");
        secretText("link-hook", receiver.url(m));
        install(reasoned(channel));
        String id = submitRunOk(j, "u1", job, "RSNLTOKEN " + LINKS, "a1", "a2");
        Hit hit = receiver.await(m, id);
        assertJsonPost(hit, platform);
        Map<String, Object> p = hit.json();
        ChannelPayloads.noAutoLink(p, LINK_TOKENS, platform);
        ChannelPayloads.inUserText(platform, p, "DNLTOKEN " + LINKS_NEUTRALISED,
                platform + ": guard: the requester's name arrives, with exactly the A2 insertions");
        ChannelPayloads.inUserText(platform, p, "RSNLTOKEN " + LINKS_NEUTRALISED,
                platform + ": guard: the reason arrives, with exactly the A2 insertions");
        return p;
    }

    // ---------------------------------------------------------------- helpers

    private static NotificationChannel reasoned(NotificationChannel c) {
        c.setIncludeReason(true);
        return c;
    }

    /** u1 submits with [a1, a2] and the injected reason; a2 approves. */
    private String createAndApprove() throws Exception {
        String id = submitRunOk(j, "u1", job, REASON, "a1", "a2");
        assertSuccess(decideRun(j, "a2", id, "approve", "ok"), "fixture: a2 approves");
        j.waitUntilNoActivity();
        return id;
    }

    /** The REQUEST_CREATED and APPROVED messages for {@code id} (in delivery order). */
    private List<Hit> twoMessages(String m, String id) throws InterruptedException {
        List<Hit> hits = receiver.awaitWhere(m, h -> h.body().contains(id), 2);
        assertEquals(2, hits.size(), "premise: two messages for the request (created, approved)");
        assertFalse(containing(strings(hits.get(0).json()), "RSNTOKEN").isEmpty(),
                "premise: with includeReason the REQUEST_CREATED message carries the reason: " + hits.get(0));
        return hits;
    }

    /** The tokens this payload carries; each payload must carry the job and every display name it names. */
    private static List<String> tokensOf(Map<String, Object> p, boolean approved) {
        requireNamed(p, approved);
        return tokensPresent(p);
    }

    /** The tokens this payload carries. */
    private static List<String> tokensPresent(Map<String, Object> p) {
        return TOKENS.stream().filter(t -> !containing(strings(p), t).isEmpty()).toList();
    }

    /**
     * Premise (SPEC 13 criterion 3, D-88a): the payload names the job, the requester and both
     * approvers; the APPROVED one the job, the requester and the decider a2 (DNBTOKEN) only.
     */
    private static void requireNamed(Map<String, Object> p, boolean approved) {
        List<String> present = tokensPresent(p);
        List<String> required = approved ? List.of("INJJOB", "DNUTOKEN", "DNBTOKEN") : List.of("INJJOB", "DNUTOKEN", "DNATOKEN", "DNBTOKEN");
        for (String token : required) {
            assertTrue(present.contains(token), "premise: the message names " + token + " (job, requester, approvers or decider);"
                    + " strings: " + strings(p));
        }
    }
}
