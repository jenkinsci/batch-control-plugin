package io.jenkins.plugins.batchcontrol.ops;

import hudson.Extension;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundConstructor;

/**
 * A Microsoft Teams Workflows webhook ("post to a channel when a webhook request is received",
 * D-88). The message is an Adaptive Card 1.4 in a {@code message} attachment whose
 * {@code contentUrl} is sent as an explicit JSON {@code null}, as Microsoft's webhook schema requires.
 *
 * <p>Neutralisation (D-88 section 7): all text, user-controlled or not, is a {@code TextRun} inside a
 * {@code RichTextBlock}, which Teams does not parse as Markdown; there is no {@code TextBlock}. No
 * mention entities are sent (no {@code msteams} key), and every {@code <} is followed by a WORD
 * JOINER (U+2060), because Workflows turns a plain {@code <at>...</at>} into a real mention (Office
 * 365 Connector issue #416). User text also loses its bidirectional controls and has its URLs,
 * domains and addresses broken ({@link ChannelMessage#chatText}). The link is an {@code Action.OpenUrl} titled
 * with what to do ({@code Review request}, {@code View request}, {@code Open Batch Control}).
 * Workflows answers 202 before it renders the card; a card error shows only in the flow's run
 * history.
 */
public class TeamsChannel extends NotificationChannel {

    static final String CARD_CONTENT_TYPE = "application/vnd.microsoft.card.adaptive";
    static final String CARD_SCHEMA = "http://adaptivecards.io/schemas/adaptive-card.json";

    /** Longest text run (Teams has a payload limit of about 28 KB). */
    static final int MAX_TEXT = 3000;

    @DataBoundConstructor
    public TeamsChannel(String name, String credentialsId) {
        super(name, credentialsId);
    }

    @Override
    String typeSymbol() {
        return "teams";
    }

    @Override
    String testAccepted(int status) {
        return "HTTP " + status + ": the test message was accepted by Teams. Whether the card was posted shows only"
                + " in the flow's run history.";
    }

    /**
     * The status band card (design 7, owner decision 2026-12-22): a band tinted by the event's state
     * holding the event and the job, one line per role, the notices, the reason and details with
     * {@code includeReason}, the short id, and one action whose title says what to do.
     */
    @Override
    String body(ChannelMessage message) {
        ChannelMessage.Status status = message.status();
        boolean test = message.getEvent() == null;

        JSONArray band = new JSONArray();
        JSONObject title = run(status.symbol + " " + message.getTitle(), "Bolder", null);
        title.put("color", status.tone == ChannelMessage.Tone.GREY ? "default" : toneWord(status.tone));
        band.add(richText(title));
        if (!test) {
            band.add(richText(run(message.subject(), "Bolder", "Medium")));
        }
        JSONArray body = new JSONArray();
        body.add(container(band, status.tone == ChannelMessage.Tone.GREY ? "emphasis" : toneWord(status.tone), true));

        for (ChannelMessage.Field role : message.roles()) {
            body.add(richText(run(role.label() + " ", "Bolder", null), run(role.value(), null, null)));
        }
        for (String notice : message.notices()) {
            JSONObject run = run(notice, null, null);
            run.put("italic", true);
            body.add(richText(run));
        }
        String reason = message.reason();
        if (reason != null) {
            JSONArray quote = new JSONArray();
            quote.add(richText(run("Reason: ", "Bolder", null), run(reason, null, null)));
            body.add(container(quote, "emphasis", false));
        }
        List<String> details = message.details();
        if (!details.isEmpty()) {
            body.add(richText(run(String.join("\n", details), null, null)));
        }
        JSONObject id = run(message.idLine(), null, "Small");
        id.put("isSubtle", true);
        body.add(richText(id));

        JSONArray actions = new JSONArray();
        String url = message.url();
        if (url != null) {
            JSONObject open = new JSONObject();
            open.put("type", "Action.OpenUrl");
            open.put("title", status.button);
            open.put("url", url);
            if (status.primary) {
                open.put("style", "positive");
            }
            actions.add(open);
        }

        JSONObject card = new JSONObject();
        card.put("type", "AdaptiveCard");
        card.put("$schema", CARD_SCHEMA);
        card.put("version", "1.4");
        card.put("body", body);
        card.put("actions", actions);

        JSONObject attachment = new JSONObject();
        attachment.put("contentType", CARD_CONTENT_TYPE);
        // PC-1: Microsoft's webhook schema (AdaptiveCardItemSchema) lists contentUrl as required, "always null".
        // A plain null would drop the key in json-lib, so the explicit JSON null is put.
        attachment.put("contentUrl", JSONNull.getInstance());
        attachment.put("content", card);
        JSONArray attachments = new JSONArray();
        attachments.add(attachment);

        JSONObject payload = new JSONObject();
        payload.put("type", "message");
        payload.put("attachments", attachments);
        return payload.toString();
    }

    /** The Adaptive Card colour and container word of a card's colour family (WARNING, GOOD, ATTENTION). */
    private static String toneWord(ChannelMessage.Tone tone) {
        switch (tone) {
            case WARNING:
                return "warning";
            case GOOD:
                return "good";
            default:
                return "attention";
        }
    }

    /** A {@code Container} with a style; {@code bleed} takes it to the card's edges. */
    private static JSONObject container(JSONArray items, String style, boolean bleed) {
        JSONObject container = new JSONObject();
        container.put("type", "Container");
        container.put("style", style);
        if (bleed) {
            container.put("bleed", true);
        }
        container.put("items", items);
        return container;
    }

    private static JSONObject richText(JSONObject... runs) {
        JSONArray inlines = new JSONArray();
        for (JSONObject run : runs) {
            inlines.add(run);
        }
        JSONObject block = new JSONObject();
        block.put("type", "RichTextBlock");
        block.put("inlines", inlines);
        return block;
    }

    /** A {@code TextRun}: capped to {@value #MAX_TEXT} before every {@code <} gets its U+2060 (D-88 A8). */
    private static JSONObject run(String text, String weight, String size) {
        JSONObject run = new JSONObject();
        run.put("type", "TextRun");
        run.put("text", ChannelMessage.cap(text, MAX_TEXT, ChannelMessage::breakAngles));
        if (weight != null) {
            run.put("weight", weight);
        }
        if (size != null) {
            run.put("size", size);
        }
        return run;
    }

    /** The Microsoft Teams channel type; its test button is {@link WebhookOnlyDescriptor#doTestChannel}. */
    @Extension
    @Symbol("teams")
    public static class DescriptorImpl extends WebhookOnlyDescriptor {

        @Override
        public String getDisplayName() {
            return "Microsoft Teams (Workflows)";
        }

        @Override
        NotificationChannel testChannel(String credentialsId) {
            return new TeamsChannel("test", credentialsId);
        }
    }
}
