package io.jenkins.plugins.batchcontrol.ops;

import hudson.Extension;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.POST;

/**
 * A Google Chat incoming webhook (D-88). The message is a {@code cardsV2} card.
 *
 * <p>Neutralisation (D-88 section 7): card text accepts an HTML subset, so every user-controlled
 * value goes only into a {@code decoratedText.text} with {@code &}, {@code <}, {@code >} and
 * {@code "} HTML-escaped, after its bidirectional controls are removed and its URLs, domains and
 * addresses broken ({@link ChannelMessage#chatText}). The header title is the fixed {@code Batch Control}, the subtitle the
 * plugin's event title, and every {@code topLabel} a fixed label. There is no top-level
 * {@code text} (where {@code <users/all>} would ping everyone). The link is a button with
 * {@code onClick.openLink}.
 */
public class GoogleChatChannel extends NotificationChannel {

    static final String CARD_ID = "batch-control";
    static final String HEADER_TITLE = "Batch Control";

    /** Longest widget text. */
    static final int MAX_TEXT = 3000;

    @DataBoundConstructor
    public GoogleChatChannel(String name, String credentialsId) {
        super(name, credentialsId);
    }

    @Override
    String typeSymbol() {
        return "googleChat";
    }

    @Override
    String body(ChannelMessage message) {
        JSONArray widgets = new JSONArray();
        for (ChannelMessage.Field field : message.fields()) {
            widgets.add(decoratedText(field.label(), field.value()));
        }
        for (String notice : message.notices()) {
            widgets.add(decoratedText("Notice", notice));
        }
        String reason = message.reason();
        if (reason != null) {
            widgets.add(decoratedText("Reason", reason));
        }
        List<String> details = message.details();
        if (!details.isEmpty()) {
            widgets.add(decoratedText("Details", String.join("\n", details)));
        }
        String url = message.url();
        if (url != null) {
            JSONObject openLink = new JSONObject();
            openLink.put("url", url);
            JSONObject onClick = new JSONObject();
            onClick.put("openLink", openLink);
            JSONObject button = new JSONObject();
            button.put("text", "Open request");
            button.put("onClick", onClick);
            JSONArray buttons = new JSONArray();
            buttons.add(button);
            JSONObject buttonList = new JSONObject();
            buttonList.put("buttons", buttons);
            JSONObject widget = new JSONObject();
            widget.put("buttonList", buttonList);
            widgets.add(widget);
        }

        JSONObject section = new JSONObject();
        section.put("widgets", widgets);
        JSONArray sections = new JSONArray();
        sections.add(section);

        JSONObject header = new JSONObject();
        header.put("title", HEADER_TITLE);
        header.put("subtitle", message.getTitle());

        JSONObject card = new JSONObject();
        card.put("header", header);
        card.put("sections", sections);

        JSONObject entry = new JSONObject();
        entry.put("cardId", CARD_ID);
        entry.put("card", card);
        JSONArray cards = new JSONArray();
        cards.add(entry);

        JSONObject payload = new JSONObject();
        payload.put("cardsV2", cards);
        return payload.toString();
    }

    /** A {@code decoratedText} widget: a fixed label and the value HTML-escaped, wrapped. */
    private static JSONObject decoratedText(String label, String value) {
        JSONObject text = new JSONObject();
        text.put("topLabel", label);
        // D-88 A8: capped before escaping, so a field never ends inside an entity.
        text.put("text", ChannelMessage.cap(value, MAX_TEXT, GoogleChatChannel::escape));
        text.put("wrapText", true);
        JSONObject widget = new JSONObject();
        widget.put("decoratedText", text);
        return widget;
    }

    /** HTML escaping of {@code &}, {@code <}, {@code >} and {@code "}. */
    static String escape(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** The Google Chat channel type. */
    @Extension
    @Symbol("googleChat")
    public static class DescriptorImpl extends NotificationChannelDescriptor {

        @Override
        public String getDisplayName() {
            return "Google Chat";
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

        /**
         * "Send test message": posts a fixed sample through the chosen credential once and says only
         * {@code HTTP <status>} or a fixed failure kind.
         */
        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doTestChannel(@QueryParameter String credentialsId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return ChannelNotifier.sendTest(new GoogleChatChannel("test", credentialsId));
        }
    }
}
