package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import io.jenkins.plugins.batchcontrol.ops.ExportBridge;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.ExportJson;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jenkins.model.Jenkins;

/**
 * D-89: posts a batch to a webhook target (docs/DESIGN-RECORD-EXPORT.md sections 6 and 7) through
 * D-88's poster: the Jenkins proxy, no redirects, the same timeouts. The body is
 * {@code {schema: 1, source, target, events}}; the headers name the event and the delivery, and
 * sign {@code timestamp + "." + body} with HMAC-SHA256. Any 2xx is the acknowledgement.
 */
final class WebhookWriter implements BatchWriter {

    static final String EVENT_HEADER = "X-Batch-Control-Event";
    static final String DELIVERY_HEADER = "X-Batch-Control-Delivery";
    static final String TIMESTAMP_HEADER = "X-Batch-Control-Timestamp";
    static final String SIGNATURE_HEADER = "X-Batch-Control-Signature";

    private final WebhookExportTarget target;

    WebhookWriter(WebhookExportTarget target) {
        this.target = target;
    }

    @Override
    public Result deliver(List<Map<String, Object>> events) {
        return send(target.getName(), target.getCredentialsId(), target.getSigningCredentialsId(), events, "export");
    }

    /** The body of a batch. */
    static String body(String targetName, List<Map<String, Object>> events) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schema", 1L);
        Map<String, Object> source = new LinkedHashMap<>();
        Jenkins jenkins = Jenkins.get();
        source.put("instanceId", jenkins.getLegacyInstanceId());
        source.put("rootUrl", jenkins.getRootUrl());
        body.put("source", source);
        body.put("target", targetName);
        body.put("events", events);
        return ExportJson.write(body);
    }

    /** What one POST came to: acknowledged or not, {@code HTTP <status>} or a fixed failure kind, a 429's delay. */
    record Sent(boolean ok, String description, @CheckForNull Long retryAfterMillis) {
    }

    /** Signs and posts one batch; {@code eventKind} is {@code export} or {@code export-test}. */
    static Result send(String targetName, @CheckForNull String urlCredentialsId, @CheckForNull String signingCredentialsId,
                       List<Map<String, Object>> events, String eventKind) {
        Sent sent = post(targetName, urlCredentialsId, signingCredentialsId, events, eventKind);
        return sent.ok() ? Result.OK : new Result(sent.description(), sent.retryAfterMillis(), false);
    }

    static Sent post(String targetName, @CheckForNull String urlCredentialsId, @CheckForNull String signingCredentialsId,
                     List<Map<String, Object>> events, String eventKind) {
        URI uri;
        String secret;
        try {
            uri = ExportBridge.webhookUri(urlCredentialsId);
            secret = ExportBridge.secretText(signingCredentialsId);
        } catch (ExportBridge.Problem e) {
            return new Sent(false, e.getMessage(), null);
        }
        if (!allowed(uri)) {
            return new Sent(false, ExportBridge.unsupportedUrl(), null);
        }
        byte[] body = body(targetName, events).getBytes(StandardCharsets.UTF_8);
        String timestamp = Long.toString(BatchClock.now().getEpochSecond());
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(EVENT_HEADER, eventKind);
        headers.put(DELIVERY_HEADER, UUID.randomUUID().toString());
        headers.put(TIMESTAMP_HEADER, timestamp);
        headers.put(SIGNATURE_HEADER, "sha256=" + hmac(secret, timestamp, body));
        ExportBridge.Answer answer = ExportBridge.postOnce(uri, body, headers, "Record export target " + targetName);
        return new Sent(answer.success(), answer.description(), answer.status() == 429 ? answer.retryAfterMillis() : null);
    }

    /** {@code https}, or {@code http} to a loopback address (design section 8). */
    static boolean allowed(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        return scheme.equals("https") || (scheme.equals("http") && ExportTarget.isLoopback(uri.getHost()));
    }

    static String hmac(String secret, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(body);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    @Override
    public void close() {
        // stateless: every batch is one request
    }
}
