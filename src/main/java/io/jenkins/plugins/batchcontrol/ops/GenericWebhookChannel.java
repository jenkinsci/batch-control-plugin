package io.jenkins.plugins.batchcontrol.ops;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Extension;
import hudson.Util;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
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
 * A generic JSON webhook (D-88): a fixed document of schema version 1 for any receiver, typically a
 * relay to another tool. The receiver gets data, not markup: user ids rather than display names,
 * and values as JSON strings encoded by the JSON library. With a signing credential every delivery
 * carries {@code X-Batch-Control-Timestamp} (Unix seconds) and
 * {@code X-Batch-Control-Signature: sha256=<hex HMAC-SHA256(secret, timestamp + "." + body)>}, so a
 * receiver can check the sender and refuse a replay.
 */
public class GenericWebhookChannel extends NotificationChannel {

    static final int SCHEMA = 1;
    static final String HEADER_EVENT = "X-Batch-Control-Event";
    static final String HEADER_DELIVERY = "X-Batch-Control-Delivery";
    static final String HEADER_TIMESTAMP = "X-Batch-Control-Timestamp";
    static final String HEADER_SIGNATURE = "X-Batch-Control-Signature";

    private String signingCredentialsId;

    @DataBoundConstructor
    public GenericWebhookChannel(String name, String credentialsId) {
        super(name, credentialsId);
    }

    /** The id of the Secret text credential whose value signs each delivery, or {@code null} (unsigned). */
    public String getSigningCredentialsId() {
        return signingCredentialsId;
    }

    @DataBoundSetter
    public void setSigningCredentialsId(String signingCredentialsId) {
        this.signingCredentialsId = Util.fixEmptyAndTrim(signingCredentialsId);
    }

    @Override
    String typeSymbol() {
        return "genericWebhook";
    }

    @Override
    void describeExtra(StringBuilder text) {
        text.append(", signingCredentialsId=").append(signingCredentialsId == null ? "" : signingCredentialsId);
    }

    @Override
    String body(ChannelMessage message) {
        Notification n = message.getNotification();
        JSONObject payload = new JSONObject();
        payload.put("schema", SCHEMA);
        payload.put("deliveryId", message.getDeliveryId());
        payload.put("event", message.getEventName());
        payload.put("title", message.getTitle());
        payload.put("kind", n.getKind());
        payload.put("action", orNull(n.getAction()));
        payload.put("requestId", n.getRequestId());
        payload.put("subject", orNull(n.getSubject()));
        payload.put("requester", orNull(n.getRequester()));
        JSONArray approvers = new JSONArray();
        approvers.addAll(n.getApprovers());
        payload.put("approvers", approvers);
        payload.put("actor", orNull(n.getActor()));
        JSONArray notices = new JSONArray();
        notices.addAll(n.getNotices());
        payload.put("notices", notices);
        payload.put("url", orNull(n.getUrl()));
        payload.put("sentAt", DateTimeFormatter.ISO_INSTANT.format(message.getSentAt()));
        if (message.isIncludeReason()) {
            payload.put("reason", orNull(n.getReason()));
            JSONArray details = new JSONArray();
            details.addAll(n.getDetails());
            payload.put("details", details);
        }
        return payload.toString();
    }

    private static Object orNull(@CheckForNull String value) {
        return value == null ? JSONNull.getInstance() : value;
    }

    /**
     * The event and delivery headers, and with a signing credential the timestamp and signature. The
     * signing credential is resolved now, in the system context ({@link ChannelCredentials}); when
     * it cannot be resolved the delivery fails rather than going out unsigned.
     */
    @Override
    Map<String, String> headers(ChannelMessage message, String body) throws DeliveryFailure {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HEADER_EVENT, message.getEventName());
        headers.put(HEADER_DELIVERY, message.getDeliveryId());
        if (signingCredentialsId != null) {
            String secret = ChannelCredentials.secretText(signingCredentialsId);
            String timestamp = Long.toString(BatchClock.now().getEpochSecond());
            headers.put(HEADER_TIMESTAMP, timestamp);
            headers.put(HEADER_SIGNATURE, "sha256=" + hmacSha256Hex(secret, timestamp + "." + body));
        }
        return headers;
    }

    /** The warning of {@code doCheckSigningCredentialsId} for a Global credential (D-88 A4). */
    static final String GLOBAL_SIGNING_WARNING = "This credential has scope Global, so any job can read the signing"
            + " secret and sign deliveries of its own. Use a credential with scope System.";

    /**
     * Lowercase hex HMAC-SHA256 of {@code data} (UTF-8) with {@code secret} (UTF-8) as the key. The
     * secret is never empty here: {@link ChannelCredentials#secretText} refuses an empty one as
     * {@link DeliveryFailure#EMPTY_CREDENTIAL} (D-88 A9).
     */
    static String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            // HmacSHA256 is a required JDK algorithm, so this does not happen.
            throw new IllegalStateException("Cannot compute the HMAC-SHA256 signature: " + e.getClass().getName());
        }
    }

    /** The generic webhook channel type. */
    @Extension
    @Symbol("genericWebhook")
    public static class DescriptorImpl extends NotificationChannelDescriptor {

        @Override
        public String getDisplayName() {
            return "Generic JSON webhook";
        }

        /**
         * The Secret text credentials to choose from for the URL: all of the system store's for an
         * {@code Overall/Administer} holder, only the current value for anyone else.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            boolean administer = Jenkins.get().hasPermission(Jenkins.ADMINISTER);
            return secretTextItems(administer, credentialsId);
        }

        /** As {@link #doFillCredentialsIdItems} for the signing secret. */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillSigningCredentialsIdItems(@QueryParameter String signingCredentialsId) {
            boolean administer = Jenkins.get().hasPermission(Jenkins.ADMINISTER);
            return secretTextItems(administer, signingCredentialsId);
        }

        /**
         * D-88 A4: warns when the signing secret's credential has scope Global, which any job can
         * bind and read (and then sign forged deliveries). Read-only; OK without a message for anyone
         * who lacks {@code Overall/Administer}.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckSigningCredentialsId(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            return scopeValidation(value, GLOBAL_SIGNING_WARNING);
        }

        /**
         * "Send test message": posts a fixed sample through the chosen credential once, signed when a
         * signing credential is chosen, and says only {@code HTTP <status>} or a fixed failure kind.
         */
        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doTestChannel(@QueryParameter String credentialsId,
                                            @QueryParameter String signingCredentialsId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            GenericWebhookChannel channel = new GenericWebhookChannel("test", credentialsId);
            channel.setSigningCredentialsId(signingCredentialsId);
            return ChannelNotifier.sendTest(channel);
        }
    }
}
