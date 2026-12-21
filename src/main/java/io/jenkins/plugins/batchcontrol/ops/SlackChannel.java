package io.jenkins.plugins.batchcontrol.ops;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Extension;
import hudson.Util;
import hudson.util.FormValidation;
import java.util.List;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.POST;

/**
 * A Slack incoming webhook (D-88). The message is a status-colour card of Block Kit blocks with a
 * top-level {@code text} fallback for notifications (design 7, owner decision 2026-12-21).
 *
 * <p>Neutralisation (D-88 section 7): every user-controlled value (job or scope, display names,
 * reason, details, notices) is placed only in {@code plain_text} objects, with {@code emoji} off,
 * or in {@code text} elements of {@code rich_text} blocks. Slack parses neither for mentions, links
 * or formatting. A WORD JOINER (U+2060) follows every {@code <} so no {@code <!...>} sequence can
 * appear even there. Before that the text loses its bidirectional controls and has its URLs,
 * domains and addresses broken ({@link ChannelMessage#chatText}), and link unfurling is off. The
 * fallback text holds fixed plugin words and the short request id only, with {@code &}, {@code <}
 * and {@code >} escaped. {@code link_names} and {@code parse} are never sent. The only markup is
 * plugin-made: {@code <!subteam^ID>} for the optional user group, whose id is accepted only as
 * {@code S} followed by uppercase letters and digits. The link is a button whose url is built from
 * the configured Jenkins URL.
 */
public class SlackChannel extends NotificationChannel {

    /** A Slack user group id: {@code S} and up to 19 uppercase letters and digits. */
    static final Pattern MENTION_GROUP_ID = Pattern.compile("^S[A-Z0-9]{1,19}$");

    /** Block Kit limits: header text, a people value or context element, a section text, a button label. */
    static final int MAX_HEADER = 150;
    static final int MAX_FIELD = 2000;
    static final int MAX_SECTION = 3000;
    static final int MAX_BUTTON = 75;
    static final int MAX_CONTEXT_ELEMENTS = 10;

    /** The button's {@code action_id}; an incoming webhook has no handler, so a click only opens the url. */
    static final String ACTION_ID = "batch-control-open";

    /** Between the people line's pairs: each pair on its own line, so a narrow window wraps inside a pair only. */
    static final String SEPARATOR = "\n";

    /** Characters of the request id shown on the card. */
    static final int SHORT_ID = 8;

    private String mentionGroupId;

    @DataBoundConstructor
    public SlackChannel(String name, String credentialsId) {
        super(name, credentialsId);
    }

    /** The Slack user group id ({@code S...}) mentioned in every message, or {@code null}. */
    public String getMentionGroupId() {
        return mentionGroupId;
    }

    /**
     * Sets the user group to mention, trimmed. A value that is not a user group id is kept as given
     * so that the configuration can refuse it with the channel and the value named (R4): the form
     * save, JCasC and {@code setNotificationChannels} all reject such a channel list. The message
     * markup is still built only from a valid id ({@link #body}).
     */
    @DataBoundSetter
    public void setMentionGroupId(String mentionGroupId) {
        this.mentionGroupId = Util.fixEmptyAndTrim(mentionGroupId);
    }

    /** Whether {@code id} is a Slack user group id ({@code ^S[A-Z0-9]{1,19}$}). */
    @Restricted(NoExternalUse.class)
    public static boolean isValidMentionGroupId(String id) {
        return id != null && MENTION_GROUP_ID.matcher(id).matches();
    }

    @Override
    String typeSymbol() {
        return "slack";
    }

    @Override
    void describeTypeSettings(StringBuilder text) {
        text.append(", mentionGroupId=").append(mentionGroupId == null ? "" : mentionGroupId);
    }

    /**
     * The status-colour card (design 7, owner decision 2026-12-21): the header and the optional
     * group mention as top-level blocks, so Slack shows them instead of the fallback text, and the
     * rest in one attachment whose colour says pending, approved, rejected or ended.
     */
    @Override
    String body(ChannelMessage message) {
        Notification n = message.getNotification();
        Status status = Status.of(message.getEvent());
        boolean test = message.getEvent() == null;

        JSONArray top = new JSONArray();
        JSONObject header = new JSONObject();
        header.put("type", "header");
        header.put("text", plainText(status.symbol + " " + message.getTitle() + (test ? "" : ": " + message.subject()),
                MAX_HEADER));
        top.add(header);
        if (mentionGroupId != null && isValidMentionGroupId(mentionGroupId)) {
            top.add(mrkdwnSection("<!subteam^" + mentionGroupId + ">"));
        }

        JSONArray card = new JSONArray();
        JSONArray people = new JSONArray();
        if (message.actor() != null) {
            addPair(people, ChannelMessage.actorLabel(message.getEvent()), message.actor());
        }
        addPair(people, "Requested by", message.requester());
        addPair(people, "Approvers", message.approvers());
        if (!people.isEmpty()) {
            card.add(richText("rich_text_section", people));
        }

        List<String> notices = message.notices();
        if (!notices.isEmpty()) {
            JSONArray elements = new JSONArray();
            for (String notice : notices) {
                if (elements.size() < MAX_CONTEXT_ELEMENTS) {
                    elements.add(plainText(notice, MAX_FIELD));
                }
            }
            card.add(context(elements));
        }

        String reason = message.reason();
        if (reason != null) {
            JSONArray quote = new JSONArray();
            quote.add(textElement("Reason: ", true));
            quote.add(textElement(ChannelMessage.cap(reason, MAX_SECTION, ChannelMessage::breakAngles), false));
            card.add(richText("rich_text_quote", quote));
        }
        List<String> details = message.details();
        if (!details.isEmpty()) {
            card.add(plainSection(String.join("\n", details)));
        }

        String url = message.url();
        if (url != null) {
            JSONObject button = new JSONObject();
            button.put("type", "button");
            button.put("text", plainText(status.button, MAX_BUTTON));
            button.put("url", url);
            button.put("action_id", ACTION_ID);
            if (status.primary) {
                button.put("style", "primary");
            }
            JSONArray elements = new JSONArray();
            elements.add(button);
            JSONObject actions = new JSONObject();
            actions.put("type", "actions");
            actions.put("elements", elements);
            card.add(actions);
        }

        String shortId = ChannelMessage.kindLabel(n) + " " + shortId(n.getRequestId());
        JSONArray idLine = new JSONArray();
        idLine.add(plainText(shortId, MAX_FIELD));
        card.add(context(idLine));

        JSONObject attachment = new JSONObject();
        attachment.put("color", status.color);
        attachment.put("blocks", card);
        JSONArray attachments = new JSONArray();
        attachments.add(attachment);

        JSONObject payload = new JSONObject();
        // Security review 41: plugin words and the short id only, never user text.
        payload.put("text", escape(test ? message.getTitle() : message.getTitle() + ": " + shortId));
        payload.put("blocks", top);
        payload.put("attachments", attachments);
        // D-88 A7: Slack fetches nothing behind a link in the message.
        payload.put("unfurl_links", false);
        payload.put("unfurl_media", false);
        return payload.toString();
    }

    /** The colour, symbol and button of an event's card (design 7); the test message is grey. */
    private enum Status {
        PENDING("#ECB22E", "⏳", "Review request", true),
        WINDOW_ENDING("#ECB22E", "⏳", "View request", false),
        APPROVED("#2EB67D", "✅", "View request", false),
        REJECTED("#E01E5A", "⛔", "View request", false),
        CANCELLED("#868686", "⚪", "View request", false),
        EXPIRED("#868686", "⌛", "View request", false),
        INVALIDATED("#868686", "⚠", "View request", false),
        TEST("#868686", new String(Character.toChars(0x1F9EA)), "Open Batch Control", false);

        final String color;
        final String symbol;
        final String button;
        final boolean primary;

        Status(String color, String symbol, String button, boolean primary) {
            this.color = color;
            this.symbol = symbol;
            this.button = button;
            this.primary = primary;
        }

        static Status of(@CheckForNull NotificationEvent event) {
            if (event == null) {
                return TEST;
            }
            switch (event) {
                case REQUEST_CREATED:
                case APPROVERS_CHANGED:
                case EXPIRING:
                    return PENDING;
                case GRANT_EXPIRING:
                    return WINDOW_ENDING;
                case APPROVED:
                    return APPROVED;
                case REJECTED:
                    return REJECTED;
                case CANCELLED:
                    return CANCELLED;
                case EXPIRED:
                    return EXPIRED;
                default:
                    return INVALIDATED;
            }
        }
    }

    /** A bold label and its value, after a separator when the line already holds a pair; nothing when the value is empty. */
    private static void addPair(JSONArray people, String label, @CheckForNull String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (!people.isEmpty()) {
            people.add(textElement(SEPARATOR, false));
        }
        people.add(textElement(label + " ", true));
        people.add(textElement(ChannelMessage.cap(value, MAX_FIELD, ChannelMessage::breakAngles), false));
    }

    /**
     * A {@code text} element of a {@code rich_text} block. Slack shows its text literally: mentions
     * and links are element types of their own, which the plugin never sends. The caller has capped
     * the text and put U+2060 after every {@code <}, as for {@code plain_text}.
     */
    private static JSONObject textElement(String text, boolean bold) {
        JSONObject element = new JSONObject();
        element.put("type", "text");
        element.put("text", text);
        if (bold) {
            JSONObject style = new JSONObject();
            style.put("bold", true);
            element.put("style", style);
        }
        return element;
    }

    /** A {@code rich_text} block with one part ({@code rich_text_section} or {@code rich_text_quote}). */
    private static JSONObject richText(String part, JSONArray elements) {
        JSONObject inner = new JSONObject();
        inner.put("type", part);
        inner.put("elements", elements);
        JSONArray parts = new JSONArray();
        parts.add(inner);
        JSONObject block = new JSONObject();
        block.put("type", "rich_text");
        block.put("elements", parts);
        return block;
    }

    private static JSONObject context(JSONArray elements) {
        JSONObject context = new JSONObject();
        context.put("type", "context");
        context.put("elements", elements);
        return context;
    }

    /** The first 8 characters of a request id; the full id stays in the button's link. */
    static String shortId(String id) {
        return id.length() <= SHORT_ID ? id : id.substring(0, SHORT_ID);
    }

    /**
     * A {@code plain_text} object: emoji off, capped to {@code max} before every {@code <} gets its
     * U+2060 (D-88 A8), so the result never exceeds the Block Kit limit.
     */
    static JSONObject plainText(String text, int max) {
        JSONObject object = new JSONObject();
        object.put("type", "plain_text");
        object.put("text", ChannelMessage.cap(text, max, ChannelMessage::breakAngles));
        object.put("emoji", false);
        return object;
    }

    private static JSONObject plainSection(String text) {
        JSONObject section = new JSONObject();
        section.put("type", "section");
        section.put("text", plainText(text, MAX_SECTION));
        return section;
    }

    /** A section of plugin-made {@code mrkdwn} (the group mention); never user text. */
    private static JSONObject mrkdwnSection(String markup) {
        JSONObject text = new JSONObject();
        text.put("type", "mrkdwn");
        text.put("text", markup);
        JSONObject section = new JSONObject();
        section.put("type", "section");
        section.put("text", text);
        return section;
    }

    /** Slack's escaping of control characters in text: {@code &}, {@code <}, {@code >}. */
    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** The Slack channel type. */
    @Extension
    @Symbol("slack")
    public static class DescriptorImpl extends NotificationChannelDescriptor {

        @Override
        public String getDisplayName() {
            return "Slack";
        }

        /** The user group id: empty, or {@code S} followed by up to 19 uppercase letters and digits. */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckMentionGroupId(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            return mentionGroupIdValidation(value);
        }

        /** The form check of a user group id (no permission test; callers make theirs). */
        static FormValidation mentionGroupIdValidation(String value) {
            String id = Util.fixEmptyAndTrim(value);
            if (id == null || isValidMentionGroupId(id)) {
                return FormValidation.ok();
            }
            return FormValidation.error("A Slack user group id starts with S followed by up to 19 uppercase letters"
                    + " and digits, for example S0614TZR7.");
        }

        /**
         * "Send test message": posts a fixed sample through the chosen credential once and says only
         * {@code HTTP <status>} or a fixed failure kind.
         */
        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doTestChannel(@QueryParameter String credentialsId,
                                            @QueryParameter String mentionGroupId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            String id = Util.fixEmptyAndTrim(mentionGroupId);
            if (id != null && !isValidMentionGroupId(id)) {
                return mentionGroupIdValidation(id);
            }
            SlackChannel channel = new SlackChannel("test", credentialsId);
            channel.setMentionGroupId(id);
            return ChannelNotifier.sendTest(channel);
        }
    }
}
