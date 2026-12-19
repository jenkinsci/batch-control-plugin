package io.jenkins.plugins.batchcontrol.ops;

import hudson.Extension;
import java.util.List;
import java.util.regex.Pattern;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundConstructor;

/**
 * A Google Chat incoming webhook (D-88). The message is a {@code cardsV2} card.
 *
 * <p>Neutralisation (D-88 section 7): card text accepts an HTML subset, so every user-controlled
 * value goes only into a {@code decoratedText.text} with {@code &}, {@code <}, {@code >} and
 * {@code "} HTML-escaped, after its bidirectional controls are removed and its URLs, domains and
 * addresses broken ({@link ChannelMessage#chatText}); its line breaks then become {@code <br>}. The header title is the
 * fixed {@code Batch Control}, the subtitle the plugin's event title, and every {@code topLabel} a fixed label. There
 * is no top-level {@code text} (where {@code <users/all>} would ping everyone); the top-level {@code fallbackText}, used
 * for mobile notifications, is {@code Batch Control: <event title>}, plugin strings only. The link is a button with
 * {@code onClick.openLink}.
 */
public class GoogleChatChannel extends NotificationChannel {

    static final String CARD_ID = "batch-control";
    static final String HEADER_TITLE = "Batch Control";

    /** Longest widget text. */
    static final int MAX_TEXT = 3000;

    /** A line break in card text: {@code \r\n}, {@code \r} or {@code \n} (PC-3). */
    private static final Pattern LINE_BREAK = Pattern.compile("\r\n|\r|\n");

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
        // PC-2: the mobile notification text. Plugin strings only (the event title is fixed), never user text.
        payload.put("fallbackText", fallbackText(message));
        payload.put("cardsV2", cards);
        return payload.toString();
    }

    /** {@code Batch Control: <channel title>}, the same title the header subtitle shows. */
    static String fallbackText(ChannelMessage message) {
        return HEADER_TITLE + ": " + message.getTitle();
    }

    /** A {@code decoratedText} widget: a fixed label and the value as card text ({@link #cardText}), wrapped. */
    private static JSONObject decoratedText(String label, String value) {
        JSONObject text = new JSONObject();
        text.put("topLabel", label);
        // D-88 A8: capped before escaping, so a field never ends inside an entity or a <br>.
        text.put("text", ChannelMessage.cap(value, MAX_TEXT, GoogleChatChannel::cardText));
        text.put("wrapText", true);
        JSONObject widget = new JSONObject();
        widget.put("decoratedText", text);
        return widget;
    }

    /**
     * The value as card text: HTML-escaped ({@link #escape}), then every line break ({@code \r\n},
     * {@code \n} or {@code \r}) turned into {@code <br>}, the line break Google documents for card text
     * (PC-3). The order matters: a {@code <br>} the user typed is escaped first and stays text.
     */
    static String cardText(String text) {
        return LINE_BREAK.matcher(escape(text)).replaceAll("<br>");
    }

    /** HTML escaping of {@code &}, {@code <}, {@code >} and {@code "}. */
    static String escape(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** The Google Chat channel type; its test button is {@link WebhookOnlyDescriptor#doTestChannel}. */
    @Extension
    @Symbol("googleChat")
    public static class DescriptorImpl extends WebhookOnlyDescriptor {

        @Override
        public String getDisplayName() {
            return "Google Chat";
        }

        @Override
        NotificationChannel testChannel(String credentialsId) {
            return new GoogleChatChannel("test", credentialsId);
        }
    }
}
