package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ChannelFixtures.Str;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
 * by {@link ChannelPayloadTest} and {@link ChannelInjectionTest}.
 * Every check works on the parsed document (decoded string values), not on the raw body, so a JSON
 * encoder that writes {@code <} as {@code \u003c} cannot make a check pass by accident.
 *
 * <p>Written from the frozen D-88 contract and docs/DESIGN-CHAT-NOTIFICATIONS.md section 7 (the
 * Slack checks from its "Slack message layout", owner decision 2026-12-21, note 419); no src/main
 * knowledge.
 */
final class ChannelPayloads {

    /** U+2060 WORD JOINER (contract: follows every {@code <} of user text in a Teams card). */
    static final char WORD_JOINER = '\u2060';

    private ChannelPayloads() {
        // utility class
    }

    // ------------------------------------------------------------------ Slack (the status-colour card, note 419)
    //
    // docs/DESIGN-CHAT-NOTIFICATIONS.md section 7, "Slack message layout (owner decision, 2026-12-21)":
    // {"text": <fallback>, "blocks": [header, (mention section)], "attachments": [{"color", "blocks": [
    //   people rich_text, (notices context), (reason rich_text_quote), (details section), (actions button),
    //   id context]}], "unfurl_links": false, "unfurl_media": false}

    /** The status colours of the design's table. */
    static final String SLACK_YELLOW = "#ECB22E";
    static final String SLACK_GREEN = "#2EB67D";
    static final String SLACK_RED = "#E01E5A";
    static final String SLACK_GREY = "#868686";

    /** Status symbols of the design's table: U+23F3, U+2705, U+26D4, U+26AA, U+1F9EA. */
    static final String SLACK_HOURGLASS = "\u23F3";
    static final String SLACK_CHECK = "\u2705";
    static final String SLACK_NO_ENTRY = "\u26D4";
    static final String SLACK_WHITE_CIRCLE = "\u26AA";
    static final String SLACK_TEST_TUBE = new String(Character.toChars(0x1F9EA));

    /** The button: its {@code action_id} and its three fixed labels. */
    static final String SLACK_ACTION_ID = "batch-control-open";
    static final String SLACK_REVIEW = "Review request";
    static final String SLACK_VIEW = "View request";
    static final String SLACK_OPEN_BATCH_CONTROL = "Open Batch Control";

    /** The people line's separator element: a line break, so each pair is on its own line (design 7, 2026-12-22). */
    static final String SLACK_SEPARATOR = "\n";

    /** The test message's title (header after the symbol, and its whole fallback). */
    static final String SLACK_TEST_TITLE = "Test message from Batch Control";

    /** The parts a rich_text block may hold (each holding only text elements). */
    private static final Set<String> SLACK_RICH_TEXT_PARTS = Set.of("rich_text_section", "rich_text_quote");

    /**
     * The card's shape: a non-empty top-level {@code text}; a top-level {@code blocks} that starts
     * with the {@code header} and holds at most the mention section after it; exactly one
     * attachment with a {@code #RRGGBB} colour and non-empty {@code blocks}, none of them a header;
     * no {@code link_names} or {@code parse} key anywhere.
     */
    @SuppressWarnings("unchecked")
    static void slackStructure(Map<String, Object> p, String what) {
        String text = at(p, "text", String.class, what);
        assertFalse(text.isEmpty(), what + ": the fallback text must not be empty");
        List<Object> top = at(p, "blocks", List.class, what);
        assertTrue(top.size() == 1 || top.size() == 2, what + ": the top-level blocks hold the header and, with a group, the"
                + " mention section; was " + top);
        for (Object b : top) {
            assertTrue(b instanceof Map && ((Map<String, Object>) b).get("type") instanceof String, what + ": every block has a type: " + b);
        }
        assertEquals("header", ((Map<String, Object>) top.get(0)).get("type"), what + ": the first top-level block is the header"
                + " (design 7: top-level blocks are always present, so Slack does not show the fallback above the card)");
        if (top.size() == 2) {
            assertEquals("section", ((Map<String, Object>) top.get(1)).get("type"), what + ": the second top-level block can only be"
                    + " the mention section: " + top);
        }
        Map<String, Object> attachment = slackAttachment(p, what);
        String color = at(attachment, "color", String.class, what);
        assertTrue(color.matches("#[0-9A-Fa-f]{6}"), what + ": the attachment's colour is #RRGGBB, was " + color);
        List<Object> blocks = at(attachment, "blocks", List.class, what);
        assertFalse(blocks.isEmpty(), what + ": the attachment's blocks must not be empty");
        for (Object b : blocks) {
            assertTrue(b instanceof Map && ((Map<String, Object>) b).get("type") instanceof String, what + ": every block has a type: " + b);
            assertFalse("header".equals(((Map<String, Object>) b).get("type")), what + ": the attachment holds no header (it is the"
                    + " first top-level block): " + blocks);
        }
        List<String> keys = keys(p);
        assertFalse(keys.contains("link_names"), what + ": link_names must never be sent");
        assertFalse(keys.contains("parse"), what + ": parse must never be sent");
    }

    /** The top-level {@code blocks}. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> slackTopBlocks(Map<String, Object> p, String what) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object b : at(p, "blocks", List.class, what)) {
            assertTrue(b instanceof Map, what + ": every top-level block is an object: " + b);
            out.add((Map<String, Object>) b);
        }
        return out;
    }

    /** The header's {@code text} object (asserted to be plain_text): the first top-level block. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> slackHeaderText(Map<String, Object> p, String what) {
        List<Map<String, Object>> top = slackTopBlocks(p, what);
        assertFalse(top.isEmpty(), what + ": the top-level blocks must hold the header");
        assertEquals("header", top.get(0).get("type"), what + ": the first top-level block is the header: " + top);
        Map<String, Object> text = at(top.get(0), "text", Map.class, what);
        assertEquals("plain_text", text.get("type"), what + ": the header's text is plain_text: " + text);
        return text;
    }

    /** The header line: the {@code text} of the header's plain_text. */
    static String slackHeader(Map<String, Object> p, String what) {
        return at(slackHeaderText(p, what), "text", String.class, what);
    }

    /** The one attachment. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> slackAttachment(Map<String, Object> p, String what) {
        List<Object> attachments = at(p, "attachments", List.class, what);
        assertEquals(1, attachments.size(), what + ": one attachment: " + attachments);
        assertTrue(attachments.get(0) instanceof Map, what + ": the attachment is an object: " + attachments.get(0));
        return (Map<String, Object>) attachments.get(0);
    }

    /** The attachment's {@code color}. */
    static String slackColor(Map<String, Object> p, String what) {
        return at(slackAttachment(p, what), "color", String.class, what);
    }

    /** The attachment's blocks. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> slackCardBlocks(Map<String, Object> p, String what) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object b : at(slackAttachment(p, what), "blocks", List.class, what)) {
            assertTrue(b instanceof Map, what + ": every attachment block is an object: " + b);
            out.add((Map<String, Object>) b);
        }
        return out;
    }

    /** The types of the attachment's blocks, in order. */
    static List<String> slackCardTypes(Map<String, Object> p, String what) {
        return slackCardBlocks(p, what).stream().map(b -> String.valueOf(b.get("type"))).collect(Collectors.toList());
    }

    /**
     * The people line: the first attachment block is a {@code rich_text} with exactly one
     * {@code rich_text_section}; returns that section's elements, each asserted to be a
     * {@code text} element.
     */
    static List<Map<String, Object>> slackPeopleLine(Map<String, Object> p, String what) {
        List<Map<String, Object>> blocks = slackCardBlocks(p, what);
        assertFalse(blocks.isEmpty(), what + ": the attachment must hold the people line");
        return richTextPart(blocks.get(0), "rich_text_section", what + " (people line)");
    }

    /**
     * The elements of the reason quote: the {@code rich_text} attachment block whose one element is
     * a {@code rich_text_quote}; null when the attachment has none.
     */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> slackReasonQuote(Map<String, Object> p, String what) {
        List<Map<String, Object>> found = null;
        for (Map<String, Object> b : slackCardBlocks(p, what)) {
            Object elements = b.get("elements");
            if ("rich_text".equals(b.get("type")) && elements instanceof List && !((List<Object>) elements).isEmpty()
                    && ((List<Object>) elements).get(0) instanceof Map
                    && "rich_text_quote".equals(((Map<String, Object>) ((List<Object>) elements).get(0)).get("type"))) {
                assertTrue(found == null, what + ": one reason quote at most: " + slackCardBlocks(p, what));
                found = richTextPart(b, "rich_text_quote", what + " (reason quote)");
            }
        }
        return found;
    }

    /** The elements of the one {@code partType} element of a rich_text block, each asserted to be a text element. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> richTextPart(Map<String, Object> block, String partType, String what) {
        assertEquals("rich_text", block.get("type"), what + ": a rich_text block: " + block);
        List<Object> parts = at(block, "elements", List.class, what);
        assertEquals(1, parts.size(), what + ": the rich_text holds exactly one " + partType + ": " + parts);
        assertTrue(parts.get(0) instanceof Map && partType.equals(((Map<String, Object>) parts.get(0)).get("type")),
                what + ": the rich_text's element is a " + partType + ": " + parts);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object e : at((Map<String, Object>) parts.get(0), "elements", List.class, what)) {
            assertTrue(e instanceof Map && "text".equals(((Map<String, Object>) e).get("type"))
                    && ((Map<String, Object>) e).get("text") instanceof String, what + ": every element is a text element: " + e);
            out.add((Map<String, Object>) e);
        }
        return out;
    }

    /** The {@code text} of each element. */
    static List<String> texts(List<Map<String, Object>> elements) {
        return elements.stream().map(e -> String.valueOf(e.get("text"))).collect(Collectors.toList());
    }

    /** Whether a rich_text text element is bold ({@code "style": {"bold": true}}). */
    @SuppressWarnings("unchecked")
    static boolean isBold(Map<String, Object> element) {
        Object style = element.get("style");
        return style instanceof Map && Boolean.TRUE.equals(((Map<String, Object>) style).get("bold"));
    }

    /**
     * A people line of label/value pairs joined by separator elements: five elements (two pairs)
     * or eight (three); each label bold, each value not, each separator
     * {@link #SLACK_SEPARATOR}. Returns the texts.
     */
    static List<String> slackPeopleLineShape(List<Map<String, Object>> people, String what) {
        List<String> t = texts(people);
        assertTrue(people.size() == 5 || people.size() == 8, what + ": the people line is label, value, then separator, label, value"
                + " once or twice: " + t);
        for (int k = 0; k < people.size(); k += 3) {
            assertTrue(isBold(people.get(k)), what + ": the label at " + k + " is bold: " + people);
            assertFalse(isBold(people.get(k + 1)), what + ": the value at " + (k + 1) + " is not bold: " + people);
            if (k + 2 < people.size()) {
                assertEquals(SLACK_SEPARATOR, t.get(k + 2), what + ": the separator element is a line break");
            }
        }
        return t;
    }

    /** The {@code button} elements of the attachment's {@code actions} blocks; asserts that no button sits anywhere else. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> slackButtons(Map<String, Object> p) {
        String what = "Slack buttons";
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> b : slackCardBlocks(p, what)) {
            if ("actions".equals(b.get("type"))) {
                for (Object e : at(b, "elements", List.class, what)) {
                    if (e instanceof Map && "button".equals(((Map<String, Object>) e).get("type"))) {
                        out.add((Map<String, Object>) e);
                    }
                }
            }
        }
        long anywhere = objects(p).stream().filter(o -> "button".equals(o.get("type"))).count();
        assertEquals(anywhere, out.size(), "Slack: a button may sit only in the attachment's actions block");
        return out;
    }

    /** The {@code url} of each button. */
    static List<String> slackButtonUrls(Map<String, Object> p) {
        return slackButtons(p).stream().map(b -> String.valueOf(b.get("url"))).collect(Collectors.toList());
    }

    /** The one button: exactly one {@code actions} block in the attachment holding exactly one button, with a plain_text label. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> slackButton(Map<String, Object> p, String what) {
        List<Map<String, Object>> actions = slackCardBlocks(p, what).stream().filter(b -> "actions".equals(b.get("type")))
                .collect(Collectors.toList());
        assertEquals(1, actions.size(), what + ": one actions block: " + slackCardTypes(p, what));
        List<Object> elements = at(actions.get(0), "elements", List.class, what);
        assertEquals(1, elements.size(), what + ": the actions block holds one element: " + elements);
        assertTrue(elements.get(0) instanceof Map && "button".equals(((Map<String, Object>) elements.get(0)).get("type")),
                what + ": the element is a button: " + elements);
        Map<String, Object> button = (Map<String, Object>) elements.get(0);
        Map<String, Object> label = at(button, "text", Map.class, what);
        assertEquals("plain_text", label.get("type"), what + ": the button's text is plain_text: " + label);
        return button;
    }

    /** The button's label. */
    @SuppressWarnings("unchecked")
    static String slackButtonLabel(Map<String, Object> button) {
        return String.valueOf(((Map<String, Object>) button.get("text")).get("text"));
    }

    /** The id line: the last attachment block is a {@code context} with exactly one plain_text element; returns its text. */
    @SuppressWarnings("unchecked")
    static String slackIdContext(Map<String, Object> p, String what) {
        List<Map<String, Object>> blocks = slackCardBlocks(p, what);
        Map<String, Object> last = blocks.get(blocks.size() - 1);
        assertEquals("context", last.get("type"), what + ": the last attachment block is the id context: " + slackCardTypes(p, what));
        List<Object> elements = at(last, "elements", List.class, what);
        assertEquals(1, elements.size(), what + ": the id context holds one element: " + elements);
        assertTrue(elements.get(0) instanceof Map && "plain_text".equals(((Map<String, Object>) elements.get(0)).get("type")),
                what + ": the id context's element is plain_text: " + elements);
        return at((Map<String, Object>) elements.get(0), "text", String.class, what);
    }

    // ---- the fallback text

    /**
     * The fallback {@code text} the design prescribes (owner decision 2026-12-21, plugin words
     * only): {@code <channel title>: <request kind> <first 8 characters of the id>}, escaped; the
     * test message's is {@value #SLACK_TEST_TITLE} ({@code channelTitle} null). The wording is
     * stated here only.
     */
    static String expectedSlackFallback(String channelTitle, String kindLabel, String requestId) {
        if (channelTitle == null) {
            return SLACK_TEST_TITLE;
        }
        return slackEscape(channelTitle + ": " + kindLabel + " " + requestId.substring(0, 8));
    }

    /** The top-level {@code text} is {@link #expectedSlackFallback}. */
    static void assertSlackFallback(Map<String, Object> p, String channelTitle, String kindLabel, String requestId, String what) {
        assertEquals(expectedSlackFallback(channelTitle, kindLabel, requestId), p.get("text"), what + ": the fallback text (design 7)");
    }

    /** {@code & < >} escaped as Slack wants them. */
    static String slackEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * Security review 41 and design 7: the top-level fallback {@code text} (which a notification
     * shows) holds plugin words only; none of {@code userValues} (job, display names, reason) may
     * be in it, raw or escaped.
     */
    static void slackFallbackHoldsNoUserText(Map<String, Object> p, List<String> userValues, String what) {
        String text = at(p, "text", String.class, what);
        for (String v : userValues) {
            assertFalse(text.contains(v) || text.contains(slackEscape(v)), what + ": the fallback text holds plugin words only, found"
                    + " user text (" + v + ") in: " + text);
        }
    }

    // ---- the security invariants (criterion 4)

    /**
     * Every occurrence of {@code value} is the {@code text} of a {@code plain_text} object or of a
     * {@code text} element of a {@code rich_text_section} or {@code rich_text_quote} in a
     * {@code rich_text} block (design 7); the top-level fallback is not a slot (it holds plugin
     * words only); and there is at least one occurrence.
     */
    static void slackOnlyInTextSlots(Map<String, Object> p, String value, String what) {
        int found = 0;
        for (Str s : containing(strings(p), value)) {
            assertTrue(isSlackTextSlot(s), what + ": user text (" + value + ") may appear only in plain_text objects and rich_text text"
                    + " elements, found at " + s.path + ": " + s.value);
            found++;
        }
        assertTrue(found > 0, what + ": the message must name " + value + " in its blocks; strings: " + strings(p));
    }

    @SuppressWarnings("unchecked")
    private static boolean isSlackTextSlot(Str s) {
        Map<String, Object> parent = s.parent();
        if (!"text".equals(s.key) || parent == null || s.ancestors.size() == 1) {
            return false;
        }
        if ("plain_text".equals(parent.get("type"))) {
            return true;
        }
        if (!"text".equals(parent.get("type"))) {
            return false;
        }
        Object inner = s.ancestor(1);
        Object part = s.ancestor(2);
        Object outer = s.ancestor(3);
        Object block = s.ancestor(4);
        return inner instanceof List && part instanceof Map && SLACK_RICH_TEXT_PARTS.contains(((Map<String, Object>) part).get("type"))
                && ((Map<String, Object>) part).get("elements") == inner
                && outer instanceof List && block instanceof Map && "rich_text".equals(((Map<String, Object>) block).get("type"))
                && ((Map<String, Object>) block).get("elements") == outer;
    }

    /**
     * Every {@code rich_text} block holds only {@code rich_text_section} and {@code rich_text_quote}
     * parts, and those hold only {@code text} elements with the keys {@code type}, {@code text} and
     * {@code style}: never a {@code link}, {@code user}, {@code usergroup}, {@code broadcast},
     * {@code channel} or {@code emoji} element (design 7).
     */
    @SuppressWarnings("unchecked")
    static void slackRichTextOnlyText(Map<String, Object> p, String what) {
        for (Map<String, Object> o : objects(p)) {
            if (!"rich_text".equals(o.get("type"))) {
                continue;
            }
            List<Object> parts = at(o, "elements", List.class, what);
            assertFalse(parts.isEmpty(), what + ": a rich_text block holds a part: " + o);
            for (Object part : parts) {
                assertTrue(part instanceof Map && SLACK_RICH_TEXT_PARTS.contains(((Map<String, Object>) part).get("type")),
                        what + ": a rich_text block may hold only rich_text_section and rich_text_quote: " + part);
                for (Object e : at((Map<String, Object>) part, "elements", List.class, what)) {
                    assertTrue(e instanceof Map && "text".equals(((Map<String, Object>) e).get("type"))
                            && ((Map<String, Object>) e).get("text") instanceof String,
                            what + ": rich_text may hold only text elements (no link, user, usergroup, broadcast, channel or emoji): " + e);
                    assertTrue(Set.of("type", "text", "style").containsAll(((Map<String, Object>) e).keySet()),
                            what + ": a rich_text text element carries only type, text and style: " + e);
                }
            }
        }
    }

    /** No {@code <!} in any string except the configured {@code <!subteam^ID>} (null: no mention configured). */
    static void slackNoBroadcast(Map<String, Object> p, String mentionGroupId, String what) {
        for (Str s : strings(p)) {
            String rest = mentionGroupId == null ? s.value : s.value.replace("<!subteam^" + mentionGroupId + ">", "");
            assertFalse(rest.contains("<!"), what + ": the only <! sequence may be the configured group mention; found at "
                    + s.path + ": " + s.value);
        }
    }

    /**
     * The mention (design 7): with a group, the top-level blocks are exactly the header and a
     * {@code section} whose {@code text} is the mrkdwn {@code <!subteam^ID>}; without one, only the
     * header. Either way that section's text is the only mrkdwn object of the payload.
     */
    @SuppressWarnings("unchecked")
    static void slackMention(Map<String, Object> p, String mentionGroupId, String what) {
        List<Map<String, Object>> top = slackTopBlocks(p, what);
        Map<String, Object> mention = null;
        if (mentionGroupId == null) {
            assertEquals(1, top.size(), what + ": without a group the top-level blocks hold only the header: " + top);
        } else {
            assertEquals(2, top.size(), what + ": with a group the top-level blocks are the header and the mention: " + top);
            assertEquals("section", top.get(1).get("type"), what + ": the mention is a section: " + top.get(1));
            mention = at(top.get(1), "text", Map.class, what);
            assertEquals("mrkdwn", mention.get("type"), what + ": the mention section's text is mrkdwn: " + mention);
            assertEquals("<!subteam^" + mentionGroupId + ">", mention.get("text"), what + ": the mention is the configured group");
        }
        for (Map<String, Object> o : objects(p)) {
            if ("mrkdwn".equals(o.get("type"))) {
                assertTrue(o == mention, what + ": the only mrkdwn object may be the mention section's text, found " + o);
            }
        }
    }

    /** The top-level fallback escapes {@code & < >}: no {@code <} or {@code >} at all, and no bare {@code &}. */
    static void slackFallbackEscaped(Map<String, Object> p, String what) {
        String text = at(p, "text", String.class, what);
        assertFalse(text.contains("<") || text.contains(">"), what + ": the fallback text must escape < and >: " + text);
        assertFalse(Pattern.compile("&(?!amp;|lt;|gt;)").matcher(text).find(), what + ": the fallback text must escape &: " + text);
    }

    /**
     * The link is the button (design 7): at most one button; each string that holds {@code ://},
     * the configured Jenkins URL or a request or grant page path is a button's {@code url}; that
     * url starts with the configured URL and carries no U+2060; the button's {@code action_id} is
     * {@value #SLACK_ACTION_ID}.
     */
    static void slackOnlyLinkIsTheButton(Map<String, Object> p, String what) {
        List<Map<String, Object>> buttons = slackButtons(p);
        assertTrue(buttons.size() <= 1, what + ": one button at most: " + buttons);
        for (Str s : strings(p)) {
            boolean link = s.value.contains("://") || s.value.contains(CONFIGURED_URL) || s.value.contains("batch-control/requests/")
                    || s.value.contains("batch-control/grants/");
            if (!link) {
                continue;
            }
            Map<String, Object> parent = s.parent();
            assertTrue("url".equals(s.key) && parent != null && "button".equals(parent.get("type")),
                    what + ": the only link may be the button's url, found at " + s.path + ": " + s.value);
        }
        for (Map<String, Object> b : buttons) {
            String url = String.valueOf(b.get("url"));
            assertTrue(url.startsWith(CONFIGURED_URL) && url.indexOf(WORD_JOINER) < 0, what + ": the button's url is built from the"
                    + " configured Jenkins URL: " + url);
            assertEquals(SLACK_ACTION_ID, b.get("action_id"), what + ": the button's action_id");
        }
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

    /**
     * {@code {"cardsV2":[{"cardId":"batch-control","card":{...}}]}}, no top-level text, a header with a
     * title and no subtitle (design 7, "Teams and Google Chat layout"). Returns the card.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> chatCard(Map<String, Object> p, String what) {
        assertFalse(p.containsKey("text"), what + ": no top-level text may be sent (where <users/all> would ping)");
        List<Object> cards = at(p, "cardsV2", List.class, what);
        assertEquals(1, cards.size(), what + ": one card");
        Map<String, Object> entry = (Map<String, Object>) cards.get(0);
        assertEquals("batch-control", entry.get("cardId"), what + ": cardId");
        Map<String, Object> card = at(entry, "card", Map.class, what);
        Map<String, Object> header = at(card, "header", Map.class, what);
        assertFalse(at(header, "title", String.class, what).isEmpty(), what + ": the header has a title");
        assertFalse(header.containsKey("subtitle"), what + ": the header has no subtitle: " + header);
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

    /**
     * {@code value} appears, and only in the platform's user-text slot (Slack plain_text or rich_text
     * text element, Teams TextRun, Google Chat decoratedText).
     */
    static void inUserText(String platform, Map<String, Object> p, String value, String what) {
        switch (platform) {
            case "Slack":
                slackOnlyInTextSlots(p, value, what);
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
     * excepted (a notification line; since note 419 it holds plugin words only).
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
            String rest = s.value.replace("<br>", "").replace("<b>", "").replace("</b>", "");
            assertFalse(rest.contains("<") || rest.contains(">"), what + ": apart from <br>, <b> and </b>, decoratedText.text must stay"
                    + " HTML-escaped, at " + s.path + ": " + showBreaks(s.value));
        }
    }

    // ------------------------------------------------------------------ Teams and Google Chat cards (note 424)
    //
    // docs/DESIGN-CHAT-NOTIFICATIONS.md section 7, "Teams and Google Chat layout (owner decision, 2026-12-22)".

    /** The Teams status words of the design: the band's container style and the title run's colour. */
    static final String TEAMS_WARNING = "warning";
    static final String TEAMS_GOOD = "good";
    static final String TEAMS_ATTENTION = "attention";

    /** The first body element of a Teams card: the status band, a bleeding Container. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> teamsBand(Map<String, Object> card, String what) {
        Object first = at(card, "body", List.class, what).get(0);
        assertTrue(first instanceof Map && "Container".equals(((Map<String, Object>) first).get("type")),
                what + ": the card opens with the status band (a Container): " + first);
        Map<String, Object> band = (Map<String, Object>) first;
        assertEquals(Boolean.TRUE, band.get("bleed"), what + ": the band bleeds to the card's edges: " + band);
        return band;
    }

    /** The TextRuns of each RichTextBlock under {@code node}, one list per block, in order. */
    @SuppressWarnings("unchecked")
    static List<List<Map<String, Object>>> teamsBlocks(Object node) {
        List<List<Map<String, Object>>> out = new ArrayList<>();
        for (Map<String, Object> o : objects(node)) {
            if ("RichTextBlock".equals(o.get("type"))) {
                List<Map<String, Object>> runs = new ArrayList<>();
                for (Object inline : (List<Object>) o.get("inlines")) {
                    runs.add((Map<String, Object>) inline);
                }
                out.add(runs);
            }
        }
        return out;
    }

    /** The texts of each RichTextBlock under {@code node}, concatenated per block, in order. */
    static List<String> teamsLines(Object node) {
        return teamsBlocks(node).stream().map(runs -> runs.stream().map(r -> String.valueOf(r.get("text")))
                .collect(Collectors.joining())).collect(Collectors.toList());
    }

    /** The one {@code Action.OpenUrl} of a Teams card. */
    static Map<String, Object> teamsAction(Map<String, Object> p, String what) {
        List<Map<String, Object>> open = teamsOpenUrls(p);
        assertEquals(1, open.size(), what + ": one Action.OpenUrl: " + open);
        return open.get(0);
    }

    /** The header title of a Google Chat card. */
    @SuppressWarnings("unchecked")
    static String chatHeaderTitle(Map<String, Object> p, String what) {
        return String.valueOf(((Map<String, Object>) chatCard(p, what).get("header")).get("title"));
    }

    /** The {@code decoratedText.text} values of a Google Chat card, in order. */
    static List<String> chatTexts(Map<String, Object> p) {
        return chatDecoratedTexts(p).stream().map(s -> s.value).collect(Collectors.toList());
    }

    /** The texts of the buttons in a Google Chat card's {@code buttonList}s. */
    static List<String> chatButtonTexts(Map<String, Object> p) {
        return strings(p).stream().filter(s -> "text".equals(s.key) && s.path.contains(".buttonList."))
                .map(s -> s.value).collect(Collectors.toList());
    }

    /** {@code value} with its line breaks written as {@code \r} and {@code \n}, for a readable failure message. */
    static String showBreaks(String value) {
        return value.replace("\r", "\\r").replace("\n", "\\n");
    }
}
