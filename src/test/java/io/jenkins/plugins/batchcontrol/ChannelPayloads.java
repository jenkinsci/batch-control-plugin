package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ChannelFixtures.Str;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.jenkins.plugins.batchcontrol.ChannelFixtures.CONFIGURED_URL;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.at;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.containing;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.keys;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.objects;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.strings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The per-platform payload checks of the D-88 contract ("Payloads (what a receiver sees)"), shared
 * by {@link ChannelPayloadTest} and {@link ChannelInjectionTest}. Every check works on the parsed
 * document (decoded string values), not on the raw body, so a JSON encoder that writes {@code <}
 * as {@code <} cannot make a check pass by accident.
 *
 * <p>Written from the frozen D-88 contract and docs/DESIGN-CHAT-NOTIFICATIONS.md section 7; no
 * src/main knowledge.
 */
final class ChannelPayloads {

    /** U+2060 WORD JOINER (contract: follows every {@code <} of user text in a Teams card). */
    static final char WORD_JOINER = '\u2060';

    private ChannelPayloads() {
        // utility class
    }

    // ------------------------------------------------------------------ Slack

    /** {@code {"text": <fallback>, "blocks": [...]}} without {@code link_names} or {@code parse} anywhere. */
    @SuppressWarnings("unchecked")
    static void slackStructure(Map<String, Object> p, String what) {
        String text = at(p, "text", String.class, what);
        assertFalse(text.isEmpty(), what + ": the fallback text must not be empty");
        List<Object> blocks = at(p, "blocks", List.class, what);
        assertFalse(blocks.isEmpty(), what + ": blocks must not be empty");
        for (Object b : blocks) {
            assertTrue(b instanceof Map && ((Map<String, Object>) b).get("type") instanceof String, what + ": every block has a type: " + b);
        }
        List<String> keys = keys(p);
        assertFalse(keys.contains("link_names"), what + ": link_names must never be sent");
        assertFalse(keys.contains("parse"), what + ": parse must never be sent");
    }

    /**
     * Every occurrence of {@code value} outside the top-level fallback is the {@code text} of a
     * {@code plain_text} object, and there is at least one such occurrence.
     */
    static void slackOnlyInPlainText(Map<String, Object> p, String value, String what) {
        int inBlocks = 0;
        for (Str s : containing(strings(p), value)) {
            if (s.ancestors.size() == 1 && "text".equals(s.key)) {
                continue; // the top-level fallback text (escaped; slackFallbackEscaped)
            }
            Map<String, Object> parent = s.parent();
            assertTrue("text".equals(s.key) && parent != null && "plain_text".equals(parent.get("type")),
                    what + ": user text (" + value + ") may appear only in plain_text objects, found at " + s.path + ": " + s.value);
            inBlocks++;
        }
        assertTrue(inBlocks > 0, what + ": the message must name " + value + " in its blocks; strings: " + strings(p));
    }

    /** No {@code <!} in any string except the configured {@code <!subteam^ID>} (null: no mention configured). */
    static void slackNoBroadcast(Map<String, Object> p, String mentionGroupId, String what) {
        for (Str s : strings(p)) {
            String rest = mentionGroupId == null ? s.value : s.value.replace("<!subteam^" + mentionGroupId + ">", "");
            assertFalse(rest.contains("<!"), what + ": the only <! sequence may be the configured group mention; found at "
                    + s.path + ": " + s.value);
        }
    }

    /** The top-level fallback escapes {@code & < >}: apart from the mention and the Jenkins link, no {@code <}, {@code >} or bare {@code &}. */
    static void slackFallbackEscaped(Map<String, Object> p, String mentionGroupId, String what) {
        String text = (String) p.get("text");
        String rest = stripAllowedSlackMarkup(text, mentionGroupId);
        assertFalse(rest.contains("<") || rest.contains(">"), what + ": the fallback text must escape < and >: " + text);
        assertFalse(Pattern.compile("&(?!amp;|lt;|gt;)").matcher(rest).find(), what + ": the fallback text must escape &: " + text);
    }

    /** No mrkdwn text carries user text, and its only {@code <} sequences are the mention and the Jenkins link. */
    static void slackMrkdwnClean(Map<String, Object> p, List<String> userValues, String mentionGroupId, String what) {
        for (Map<String, Object> o : objects(p)) {
            if ("mrkdwn".equals(o.get("type")) && o.get("text") instanceof String) {
                String t = (String) o.get("text");
                for (String v : userValues) {
                    assertFalse(t.contains(v), what + ": user text (" + v + ") must never be in a mrkdwn object: " + t);
                }
                assertFalse(stripAllowedSlackMarkup(t, mentionGroupId).contains("<"),
                        what + ": mrkdwn may hold only the group mention and the Jenkins link: " + t);
            }
        }
    }

    /** The mrkdwn texts that carry the {@code Open request} link. */
    static List<String> slackLinks(Map<String, Object> p) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> o : objects(p)) {
            if ("mrkdwn".equals(o.get("type")) && o.get("text") instanceof String && ((String) o.get("text")).contains("|Open request>")) {
                out.add((String) o.get("text"));
            }
        }
        return out;
    }

    private static String stripAllowedSlackMarkup(String text, String mentionGroupId) {
        String rest = mentionGroupId == null ? text : text.replace("<!subteam^" + mentionGroupId + ">", "");
        return rest.replaceAll("<" + Pattern.quote(CONFIGURED_URL) + "[^<>]*>", "");
    }

    // ------------------------------------------------------------------ Microsoft Teams

    /** The Workflows message with one Adaptive Card 1.4 attachment; no {@code msteams} key anywhere. Returns the card. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> teamsCard(Map<String, Object> p, String what) {
        assertEquals("message", p.get("type"), what + ": type must be message");
        List<Object> attachments = at(p, "attachments", List.class, what);
        assertEquals(1, attachments.size(), what + ": one attachment");
        Map<String, Object> attachment = (Map<String, Object>) attachments.get(0);
        assertEquals("application/vnd.microsoft.card.adaptive", attachment.get("contentType"), what + ": contentType");
        Map<String, Object> card = at(attachment, "content", Map.class, what);
        assertEquals("AdaptiveCard", card.get("type"), what + ": content.type");
        assertEquals("http://adaptivecards.io/schemas/adaptive-card.json", card.get("$schema"), what + ": content.$schema");
        assertEquals("1.4", card.get("version"), what + ": content.version");
        assertFalse(at(card, "body", List.class, what).isEmpty(), what + ": the card body must not be empty");
        for (String k : keys(p)) {
            assertFalse("msteams".equals(k.toLowerCase(Locale.ROOT)), what + ": no msteams/msTeams key may be sent (no mention entities)");
        }
        return card;
    }

    /** Every occurrence of {@code value} is {@code TextRun.text} inside a {@code RichTextBlock}'s inlines; at least one. */
    @SuppressWarnings("unchecked")
    static void teamsOnlyInTextRuns(Map<String, Object> p, String value, String what) {
        List<Str> found = containing(strings(p), value);
        assertFalse(found.isEmpty(), what + ": the card must name " + value + "; strings: " + strings(p));
        for (Str s : found) {
            Map<String, Object> parent = s.parent();
            Object inlines = s.ancestor(1);
            Object block = s.ancestor(2);
            boolean ok = "text".equals(s.key) && parent != null && "TextRun".equals(parent.get("type"))
                    && inlines instanceof List && block instanceof Map
                    && "RichTextBlock".equals(((Map<String, Object>) block).get("type"))
                    && ((Map<String, Object>) block).get("inlines") == inlines;
            assertTrue(ok, what + ": user text (" + value + ") may appear only as TextRun.text inside a RichTextBlock, found at "
                    + s.path + ": " + s.value);
        }
    }

    /** In every string carrying user text each {@code <} is followed by U+2060, and no string anywhere holds {@code <at}. */
    static void teamsNoMentionMarkup(Map<String, Object> p, List<String> userValues, String what) {
        for (Str s : strings(p)) {
            assertFalse(s.value.contains("<at"), what + ": no <at> may reach the card (Workflows would mention), found at " + s.path
                    + ": " + s.value);
            if (userValues.stream().noneMatch(s.value::contains)) {
                continue;
            }
            for (int k = s.value.indexOf('<'); k >= 0; k = s.value.indexOf('<', k + 1)) {
                assertTrue(k + 1 < s.value.length() && s.value.charAt(k + 1) == WORD_JOINER,
                        what + ": every < in user text must be followed by U+2060, at " + s.path + ": " + s.value);
            }
        }
    }

    /** The card's {@code Action.OpenUrl} objects. */
    static List<Map<String, Object>> teamsOpenUrls(Map<String, Object> p) {
        return objects(p).stream().filter(o -> "Action.OpenUrl".equals(o.get("type"))).collect(Collectors.toList());
    }

    // ------------------------------------------------------------------ Google Chat

    /** {@code {"cardsV2":[{"cardId":"batch-control","card":{...}}]}}, no top-level text, header title fixed. Returns the card. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> chatCard(Map<String, Object> p, String what) {
        assertFalse(p.containsKey("text"), what + ": no top-level text may be sent (where <users/all> would ping)");
        List<Object> cards = at(p, "cardsV2", List.class, what);
        assertEquals(1, cards.size(), what + ": one card");
        Map<String, Object> entry = (Map<String, Object>) cards.get(0);
        assertEquals("batch-control", entry.get("cardId"), what + ": cardId");
        Map<String, Object> card = at(entry, "card", Map.class, what);
        Map<String, Object> header = at(card, "header", Map.class, what);
        assertEquals("Batch Control", header.get("title"), what + ": the header title is fixed");
        assertFalse(at(header, "subtitle", String.class, what).isEmpty(), what + ": the header subtitle is the event title");
        return card;
    }

    /** Every occurrence of {@code value} is {@code decoratedText.text}; never a topLabel, the subtitle or a button; at least one. */
    @SuppressWarnings("unchecked")
    static void chatOnlyInDecoratedText(Map<String, Object> p, String value, String what) {
        List<Str> found = containing(strings(p), value);
        assertFalse(found.isEmpty(), what + ": the card must name " + value + "; strings: " + strings(p));
        for (Str s : found) {
            Map<String, Object> parent = s.parent();
            Object holder = s.ancestor(1);
            boolean ok = "text".equals(s.key) && parent != null && holder instanceof Map
                    && ((Map<String, Object>) holder).get("decoratedText") == parent;
            assertTrue(ok, what + ": user text (" + value + ") may appear only in decoratedText.text, found at " + s.path + ": " + s.value);
        }
    }

    /** No user text in a topLabel or the header (fixed plugin strings). */
    static void chatFixedLabels(Map<String, Object> p, List<String> userValues, String what) {
        for (Str s : strings(p)) {
            if ("topLabel".equals(s.key) || s.path.contains(".header.")) {
                for (String v : userValues) {
                    assertFalse(s.value.contains(v), what + ": " + s.path + " must be a fixed plugin string, holds user text: " + s.value);
                }
            }
        }
    }

    /** The {@code onClick.openLink.url} values of buttons in a {@code buttonList}. */
    static List<String> chatOpenLinks(Map<String, Object> p) {
        return strings(p).stream()
                .filter(s -> "url".equals(s.key) && s.path.contains(".buttonList.") && s.path.endsWith(".onClick.openLink.url"))
                .map(s -> s.value).collect(Collectors.toList());
    }

    // ------------------------------------------------------------------ generic

    /** The fourteen keys of schema 1 (contract); {@code reason} and {@code details} come only with includeReason. */
    static final List<String> GENERIC_KEYS = List.of("schema", "deliveryId", "event", "title", "kind", "action", "requestId",
            "subject", "requester", "approvers", "actor", "notices", "url", "sentAt");

    /** All strings of the payload except the Teams {@code $schema} URL. */
    static List<String> textValues(Map<String, Object> p) {
        return strings(p).stream().filter(s -> !"$schema".equals(s.key)).map(s -> s.value).collect(Collectors.toList());
    }
}
