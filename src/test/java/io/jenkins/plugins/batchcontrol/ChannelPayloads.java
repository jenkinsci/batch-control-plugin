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
import static org.junit.jupiter.api.Assertions.assertNull;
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

    // ------------------------------------------------------------------ shared by the review regressions (note 398)

    /** The three chat formats, by the label their rows use. */
    static final List<String> CHAT_PLATFORMS = List.of("Slack", "Teams", "Google Chat");

    /** {@code value} appears, and only in the platform's user-text slot (Slack plain_text, Teams TextRun, Google Chat decoratedText). */
    static void inUserText(String platform, Map<String, Object> p, String value, String what) {
        switch (platform) {
            case "Slack":
                slackOnlyInPlainText(p, value, what);
                break;
            case "Teams":
                teamsOnlyInTextRuns(p, value, what);
                break;
            case "Google Chat":
                chatOnlyInDecoratedText(p, value, what);
                break;
            default:
                throw new IllegalArgumentException(platform);
        }
    }

    /**
     * How often {@code value} occurs in the payload's strings, the Slack top-level fallback
     * excepted (it repeats the blocks for notifications).
     */
    static int occurrences(Map<String, Object> p, String value) {
        int n = 0;
        for (Str s : strings(p)) {
            if (s.ancestors.size() == 1 && "text".equals(s.key)) {
                continue;
            }
            for (int k = s.value.indexOf(value); k >= 0; k = s.value.indexOf(value, k + value.length())) {
                n++;
            }
        }
        return n;
    }

    /** The Jenkins link (the configured URL up to a space, a pipe, a bracket or a quote). */
    private static final Pattern JENKINS_LINK = Pattern.compile(Pattern.quote(CONFIGURED_URL) + "[^\\s|<>\"]*");
    private static final Pattern DOT_LINK = Pattern.compile("[\\p{L}\\p{N}]\\.\\p{L}");
    private static final Pattern AT_LINK = Pattern.compile("[\\p{L}\\p{N}]@[\\p{L}\\p{N}]");

    /**
     * Contract amendment A2: apart from the Jenkins link (and the Teams {@code $schema}), no string
     * holds {@code ://}; no string carrying one of {@code userTokens} holds a letter or digit, a
     * {@code .} and a letter, or a letter or digit, an {@code @} and a letter or digit, without
     * U+2060 between them.
     */
    static void noAutoLink(Map<String, Object> p, List<String> userTokens, String what) {
        for (Str s : strings(p)) {
            if ("$schema".equals(s.key)) {
                continue;
            }
            String rest = JENKINS_LINK.matcher(s.value).replaceAll("");
            assertFalse(rest.contains("://"), what + ": the only :// may be the Jenkins link, found at " + s.path + ": " + s.value);
            if (userTokens.stream().noneMatch(s.value::contains)) {
                continue;
            }
            assertFalse(DOT_LINK.matcher(rest).find(), what + ": user text must carry U+2060 after a '.' between a letter or digit and a"
                    + " letter (A2), at " + s.path + ": " + s.value);
            assertFalse(AT_LINK.matcher(rest).find(), what + ": user text must carry U+2060 after an '@' between letters or digits (A2),"
                    + " at " + s.path + ": " + s.value);
        }
    }

    /** Contract amendment A3: the bidirectional controls removed from chat payloads. */
    static final String BIDI = "\u200E\u200F\u061C\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069";

    static boolean hasBidi(String s) {
        for (int k = 0; k < s.length(); k++) {
            if (BIDI.indexOf(s.charAt(k)) >= 0) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ payload conformance (note 406)

    /** PC-2: the Google Chat {@code fallbackText} is this prefix followed by the channel title. */
    static final String CHAT_FALLBACK_PREFIX = "Batch Control: ";

    /**
     * PC-1: {@code attachments[0]} of a Teams message carries the key {@code contentUrl} with the
     * JSON value null (Microsoft's AdaptiveCardItemSchema: "Required: yes \u2014 Value should always be
     * null"). The strict reader maps only the literal {@code null} to Java null, so an absent key,
     * the string {@code "null"} and an empty string all fail.
     */
    @SuppressWarnings("unchecked")
    static void teamsContentUrlNull(Map<String, Object> p, String what) {
        List<Object> attachments = at(p, "attachments", List.class, what);
        assertFalse(attachments.isEmpty(), what + ": premise: the message has an attachment");
        assertTrue(attachments.get(0) instanceof Map, what + ": attachments[0] must be an object: " + attachments.get(0));
        Map<String, Object> attachment = (Map<String, Object>) attachments.get(0);
        assertTrue(attachment.containsKey("contentUrl"), what + ": attachments[0] must carry the key contentUrl (PC-1: the Teams"
                + " webhook schema requires it); its keys are " + attachment.keySet());
        Object value = attachment.get("contentUrl");
        assertNull(value, what + ": attachments[0].contentUrl must be the JSON null (PC-1), was "
                + (value instanceof String ? "the string \"" + value + "\"" : String.valueOf(value)));
    }

    /**
     * PC-2: the top-level {@code fallbackText} of a Google Chat body, asserted to be a string; and,
     * as D-88 requires, no top-level {@code text} beside it.
     */
    static String chatFallbackText(Map<String, Object> p, String what) {
        assertFalse(p.containsKey("text"), what + ": still no top-level text (D-88: <users/all> would ping there)");
        assertTrue(p.containsKey("fallbackText"), what + ": the body must carry a top-level fallbackText (PC-2); its top-level"
                + " keys are " + p.keySet());
        return at(p, "fallbackText", String.class, what);
    }

    /** The {@code decoratedText.text} strings of a Google Chat body. */
    @SuppressWarnings("unchecked")
    static List<Str> chatDecoratedTexts(Map<String, Object> p) {
        List<Str> out = new ArrayList<>();
        for (Str s : strings(p)) {
            Map<String, Object> parent = s.parent();
            Object holder = s.ancestor(1);
            if ("text".equals(s.key) && parent != null && holder instanceof Map
                    && ((Map<String, Object>) holder).get("decoratedText") == parent) {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * PC-3: no {@code decoratedText.text} of a Google Chat body holds a raw line break ({@code \n}
     * or {@code \r}); once every {@code <br>} is taken out, none holds {@code <} or {@code >} (the
     * HTML escaping still covers everything else). Premise: the body has decoratedText widgets.
     */
    static void chatNoRawLineBreaks(Map<String, Object> p, String what) {
        List<Str> texts = chatDecoratedTexts(p);
        assertFalse(texts.isEmpty(), what + ": premise: the card has decoratedText widgets; strings: " + strings(p));
        for (Str s : texts) {
            assertFalse(s.value.indexOf('\n') >= 0 || s.value.indexOf('\r') >= 0, what + ": no line break may be left in"
                    + " decoratedText.text (PC-3: each is sent as <br>), at " + s.path + ": " + showBreaks(s.value));
            String rest = s.value.replace("<br>", "");
            assertFalse(rest.contains("<") || rest.contains(">"), what + ": apart from <br>, decoratedText.text must stay"
                    + " HTML-escaped, at " + s.path + ": " + showBreaks(s.value));
        }
    }

    /** {@code value} with its line breaks written as {@code \r} and {@code \n}, for a readable failure message. */
    static String showBreaks(String value) {
        return value.replace("\r", "\\r").replace("\n", "\\n");
    }
}
