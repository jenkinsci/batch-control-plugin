package io.jenkins.plugins.batchcontrol.ops;

import hudson.Extension;
import hudson.Util;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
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
 * A Slack incoming webhook (D-88). The message is Block Kit with a top-level {@code text} fallback
 * for notifications.
 *
 * <p>Neutralisation (D-88 section 7): every user-controlled value (job or scope, display names,
 * reason, details, notices) is placed only in {@code plain_text} objects, which Slack never parses
 * for mentions, links or formatting, with {@code emoji} off, and with a WORD JOINER (U+2060) after
 * every {@code <} so no {@code <!...>} sequence can appear even there. Before that the text loses
 * its bidirectional controls and has its URLs, domains and addresses broken
 * ({@link ChannelMessage#chatText}), and link unfurling is off. The fallback text holds fixed
 * plugin words and the request id only, with {@code &}, {@code <} and {@code >} escaped.
 * {@code link_names} and {@code parse} are never sent. The only markup is plugin-made: the link
 * {@code <url|Open request>} from the configured Jenkins URL, and {@code <!subteam^ID>} for the
 * optional user group, whose id is accepted only as {@code S} followed by uppercase letters and
 * digits.
 */
public class SlackChannel extends NotificationChannel {

    private static final Logger LOGGER = Logger.getLogger(SlackChannel.class.getName());

    /** A Slack user group id: {@code S} and up to 19 uppercase letters and digits. */
    static final Pattern MENTION_GROUP_ID = Pattern.compile("^S[A-Z0-9]{1,19}$");

    /** Block Kit limits: header text, a section field, a section text, a context element. */
    static final int MAX_HEADER = 150;
    static final int MAX_FIELD = 2000;
    static final int MAX_SECTION = 3000;
    static final int MAX_FIELDS = 10;
    static final int MAX_CONTEXT_ELEMENTS = 10;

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
     * Sets the user group to mention. A value that is not a user group id is not stored (logged), so
     * nothing but a valid id can ever reach the message markup; the form refuses it before saving.
     */
    @DataBoundSetter
    public void setMentionGroupId(String mentionGroupId) {
        String id = Util.fixEmptyAndTrim(mentionGroupId);
        if (id != null && !isValidMentionGroupId(id)) {
            LOGGER.log(Level.WARNING, "Ignoring the Slack user group id of channel ''{0}'': it must be S followed by"
                    + " up to 19 uppercase letters and digits", getName());
            id = null;
        }
        this.mentionGroupId = id;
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

    @Override
    String body(ChannelMessage message) {
        JSONArray blocks = new JSONArray();

        JSONObject header = new JSONObject();
        header.put("type", "header");
        header.put("text", plainText(message.getTitle(), MAX_HEADER));
        blocks.add(header);

        if (mentionGroupId != null && isValidMentionGroupId(mentionGroupId)) {
            blocks.add(mrkdwnSection("<!subteam^" + mentionGroupId + ">"));
        }

        JSONArray fields = new JSONArray();
        for (ChannelMessage.Field field : message.fields()) {
            if (fields.size() < MAX_FIELDS) {
                fields.add(plainText(field.label() + ": " + field.value(), MAX_FIELD));
            }
        }
        JSONObject facts = new JSONObject();
        facts.put("type", "section");
        facts.put("fields", fields);
        blocks.add(facts);

        List<String> notices = message.notices();
        if (!notices.isEmpty()) {
            JSONArray elements = new JSONArray();
            for (String notice : notices) {
                if (elements.size() < MAX_CONTEXT_ELEMENTS) {
                    elements.add(plainText(notice, MAX_FIELD));
                }
            }
            JSONObject context = new JSONObject();
            context.put("type", "context");
            context.put("elements", elements);
            blocks.add(context);
        }

        String reason = message.reason();
        if (reason != null) {
            blocks.add(plainSection("Reason:\n" + reason));
        }
        List<String> details = message.details();
        if (!details.isEmpty()) {
            blocks.add(plainSection(String.join("\n", details)));
        }

        String url = message.url();
        if (url != null) {
            blocks.add(mrkdwnSection("<" + linkTarget(url) + "|Open request>"));
        }

        JSONObject payload = new JSONObject();
        payload.put("text", escape("[Batch Control] " + message.getTitle() + ": "
                + ChannelMessage.kindLabel(message.getNotification()) + " " + message.getNotification().getRequestId()));
        payload.put("blocks", blocks);
        // D-88 A7: Slack fetches nothing behind a link in the message.
        payload.put("unfurl_links", false);
        payload.put("unfurl_media", false);
        return payload.toString();
    }

    /**
     * A {@code plain_text} object: emoji off, capped to {@code max} before every {@code <} gets its
     * U+2060 (D-88 A8), so the result never exceeds the Block Kit limit.
     */
    static JSONObject plainText(String text, int max) {
        JSONObject object = new JSONObject();
        object.put("type", "plain_text");
        object.put("text", ChannelMessage.cap(text, max, SlackChannel::breakAngles));
        object.put("emoji", false);
        return object;
    }

    private static JSONObject plainSection(String text) {
        JSONObject section = new JSONObject();
        section.put("type", "section");
        section.put("text", plainText(text, MAX_SECTION));
        return section;
    }

    /** A section of plugin-made {@code mrkdwn} (the link or the group mention); never user text. */
    private static JSONObject mrkdwnSection(String markup) {
        JSONObject text = new JSONObject();
        text.put("type", "mrkdwn");
        text.put("text", markup);
        JSONObject section = new JSONObject();
        section.put("type", "section");
        section.put("text", text);
        return section;
    }

    /** Every {@code <} followed by a WORD JOINER, so the text holds no {@code <!}, {@code <@} or {@code <#}. */
    static String breakAngles(String text) {
        return text == null ? "" : text.replace("<", "<⁠");
    }

    /** Slack's escaping of control characters in text: {@code &}, {@code <}, {@code >}. */
    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** The link inside {@code <...|label>}: escaped, and a {@code |} cannot end the target early. */
    static String linkTarget(String url) {
        return escape(url).replace("|", "%7C");
    }

    /** The Slack channel type. */
    @Extension
    @Symbol("slack")
    public static class DescriptorImpl extends NotificationChannelDescriptor {

        @Override
        public String getDisplayName() {
            return "Slack";
        }

        /**
         * The Secret text credentials to choose from: all of the system store's for an
         * {@code Overall/Administer} holder, only the current value for anyone else.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            boolean administer = Jenkins.get().hasPermission(Jenkins.ADMINISTER);
            return secretTextItems(administer, credentialsId);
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
