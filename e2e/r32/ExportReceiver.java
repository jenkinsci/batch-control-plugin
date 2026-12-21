/*
 * e2e-24 (D-89 record export, unit r32-export): the webhook receiver of a record export target. compose.export.yml runs
 * it as the service export-receiver from the e2e image itself (`java ExportReceiver.java`, the JDK's source launcher),
 * so no other image is pulled. Two servers:
 *
 *   https://export-receiver:8443/export/...   the deliveries, over TLS with the stack's own certificate
 *                           (export-receiver.p12 from r32/certs.sh, signed by the stack's CA, which only the Jenkins
 *                           controller's trust store holds). Each POST is recorded (time, path, every header, the raw
 *                           body as base64, the sender's address) and its signature checked: X-Batch-Control-Signature
 *                           must be "sha256=" + hex(HMAC-SHA256(secret, X-Batch-Control-Timestamp + "." + body)) with
 *                           the secret set through /_ctl/secret. A request whose signature does not verify is answered
 *                           401; one that verifies gets the next code of the queue (/_ctl/queue), else the default code
 *                           (204). A 429 carries Retry-After with the queued number of seconds.
 *   http://<published 127.0.0.1 port>:8001/_ctl/...   the driver's control calls:
 *       GET  /_ctl/health                     200 "ok"
 *       GET  /_ctl/log                        {"requests": [...]}: every recorded delivery with "verified" and "answered"
 *       POST /_ctl/secret?value=<text>        the secret the signatures are checked with
 *       POST /_ctl/queue?codes=503,204&retryAfter=7   the codes the next verified deliveries get, in order
 *       POST /_ctl/default?code=204           the code once the queue is empty
 *       POST /_ctl/reset                      forget the log and the queue (the secret and the default stay)
 *
 * Test fixture only; it trusts its input. Nothing it answers holds a body Jenkins could show.
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

public class ExportReceiver {
    static final Object LOCK = new Object();
    static final List<String> LOG = new ArrayList<>();
    static final Deque<int[]> QUEUE = new ArrayDeque<>();
    static String secret = "";
    static int defaultCode = 204;
    static long seq;

    public static void main(String[] args) throws Exception {
        String keystore = System.getProperty("keystore", "/var/export-certs/export-receiver.p12");
        char[] password = "changeit".toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keystore)) {
            ks.load(in, password);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, password);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);

        HttpsServer https = HttpsServer.create(new InetSocketAddress(8443), 100);
        https.setHttpsConfigurator(new HttpsConfigurator(ssl));
        https.createContext("/export/", ExportReceiver::delivery);
        https.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        https.start();

        HttpServer control = HttpServer.create(new InetSocketAddress(8001), 50);
        control.createContext("/_ctl/", ExportReceiver::control);
        control.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        control.start();
        System.out.println("export receiver: https on 8443, control on 8001");
    }

    static void delivery(HttpExchange x) throws IOException {
        byte[] body = x.getRequestBody().readAllBytes();
        String timestamp = x.getRequestHeaders().getFirst("X-Batch-Control-Timestamp");
        String signature = x.getRequestHeaders().getFirst("X-Batch-Control-Signature");
        int code;
        int retryAfter = -1;
        boolean verified;
        String id;
        synchronized (LOCK) {
            verified = timestamp != null && signature != null && !secret.isEmpty()
                    && MessageDigest.isEqual(("sha256=" + hmac(secret, timestamp, body)).getBytes(StandardCharsets.UTF_8),
                    signature.getBytes(StandardCharsets.UTF_8));
            if (!verified) {
                code = 401;
            } else if (!QUEUE.isEmpty()) {
                int[] next = QUEUE.removeFirst();
                code = next[0];
                retryAfter = next[1];
            } else {
                code = defaultCode;
            }
            StringBuilder headers = new StringBuilder("[");
            for (Map.Entry<String, List<String>> h : x.getRequestHeaders().entrySet()) {
                for (String v : h.getValue()) {
                    if (headers.length() > 1) {
                        headers.append(',');
                    }
                    headers.append('[').append(json(h.getKey())).append(',').append(json(v)).append(']');
                }
            }
            headers.append(']');
            id = Long.toString(++seq);
            LOG.add("{\"seq\":" + id + ",\"t\":" + System.currentTimeMillis() + ",\"method\":" + json(x.getRequestMethod())
                    + ",\"path\":" + json(x.getRequestURI().getRawPath()) + ",\"remote\":"
                    + json(String.valueOf(x.getRemoteAddress().getAddress().getHostAddress())) + ",\"headers\":" + headers
                    + ",\"verified\":" + verified + ",\"answered\":" + code + ",\"retry_after\":" + retryAfter
                    + ",\"body_b64\":" + json(Base64.getEncoder().encodeToString(body)) + "}");
        }
        if (code == 429 && retryAfter >= 0) {
            x.getResponseHeaders().set("Retry-After", Integer.toString(retryAfter));
        }
        x.getResponseHeaders().set("Connection", "close");
        x.sendResponseHeaders(code, -1);
        x.close();
    }

    static void control(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath();
        Map<String, String> q = query(x.getRequestURI().getRawQuery());
        String answer;
        int code = 200;
        synchronized (LOCK) {
            switch (path) {
                case "/_ctl/health" -> answer = "ok";
                case "/_ctl/log" -> answer = "{\"requests\":[" + String.join(",", LOG) + "]}";
                case "/_ctl/secret" -> {
                    secret = q.getOrDefault("value", "");
                    answer = "secret set (" + secret.length() + " characters)";
                }
                case "/_ctl/queue" -> {
                    int retryAfter = Integer.parseInt(q.getOrDefault("retryAfter", "-1"));
                    for (String c : q.getOrDefault("codes", "").split(",")) {
                        if (!c.isBlank()) {
                            QUEUE.addLast(new int[] {Integer.parseInt(c.trim()), retryAfter});
                        }
                    }
                    answer = "queued " + QUEUE.size();
                }
                case "/_ctl/default" -> {
                    defaultCode = Integer.parseInt(q.getOrDefault("code", "204"));
                    answer = "default " + defaultCode;
                }
                case "/_ctl/reset" -> {
                    LOG.clear();
                    QUEUE.clear();
                    answer = "reset";
                }
                default -> {
                    code = 404;
                    answer = "unknown";
                }
            }
        }
        byte[] out = answer.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", path.equals("/_ctl/log") ? "application/json" : "text/plain");
        x.sendResponseHeaders(code, out.length);
        try (OutputStream os = x.getResponseBody()) {
            os.write(out);
        }
    }

    static String hmac(String key, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(body);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, String> query(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(k, v);
        }
        return out;
    }

    static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.append('"').toString();
    }
}
