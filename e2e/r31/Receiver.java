/*
 * e2e-31 (D-88 chat and webhook channels): the mock webhook receiver. r31/channels.py starts it as its own container on
 * the Jenkins container's compose network (network alias r31-receiver), from the e2e image itself (`java Receiver.java`,
 * the JDK's source launcher), so no other image is pulled. One plain HTTP/1.1 server on port 8000:
 *
 *   any path under /hook/   a webhook delivery: recorded (method, path, every header, the raw body as base64, the
 *                           sender's address, the time) and answered with the status of the longest matching rule
 *                           (default 200) and a fixed body that holds RESPONSE_MARK, which Jenkins must never show
 *   GET  /_ctl/log          {"requests": [...], "connections": [...]}: every recorded delivery, and every accepted TCP
 *                           connection with its remote address (so "no connection at all" can be shown, not only "no
 *                           request")
 *   POST /_ctl/rule?prefix=/hook/x&code=500    answer `code` for paths starting with the prefix (code 0 removes it)
 *   POST /_ctl/rule?prefix=/hook/x&code=200&hold=60000    the same, but record the delivery and then hold the answer
 *                           for `hold` ms (a receiver that accepted the request and does not answer: the sender's
 *                           request timeout runs out first) or until /_ctl/release
 *   POST /_ctl/release      answer every held delivery now (with its rule's code)
 *   POST /_ctl/reset        forget the log, the connections and the rules; release every held delivery
 *   GET  /_ctl/health       200 "ok"
 *
 * One request per connection (the answer says Connection: close). Content-Length and chunked request bodies are read.
 * Nothing here is configurable from Jenkins' side: the control paths are reached by the driver through the published
 * port. Test fixture only; it trusts its input.
 */

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public class Receiver {
    static final String RESPONSE_MARK = "E2E31-RESPONSE-BODY";
    static final List<String> REQUESTS = new ArrayList<>();
    static final List<String> CONNECTIONS = new ArrayList<>();
    static final Map<String, Integer> RULES = new ConcurrentHashMap<>();
    static final Map<String, Long> HOLDS = new ConcurrentHashMap<>();
    static final Object RELEASE = new Object();
    static long releases;
    static final AtomicLong SEQ = new AtomicLong();

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8000;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(port), 200);
            System.out.println("r31 receiver listening on " + port);
            while (true) {
                Socket socket = server.accept();
                String remote = socket.getInetAddress().getHostAddress();
                synchronized (CONNECTIONS) {
                    CONNECTIONS.add("{\"t\":" + System.currentTimeMillis() + ",\"remote\":" + json(remote) + "}");
                }
                pool.submit(() -> serve(socket, remote));
            }
        }
    }

    static void serve(Socket socket, String remote) {
        try (socket) {
            socket.setSoTimeout(30_000);
            InputStream in = socket.getInputStream();
            String head = readHead(in);
            if (head == null || head.isEmpty()) {
                return;
            }
            String[] lines = head.split("\r\n");
            String[] start = lines[0].split(" ");
            String method = start[0];
            String target = start.length > 1 ? start[1] : "/";
            List<String[]> headers = new ArrayList<>();
            long length = 0;
            boolean chunked = false;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = lines[i].substring(0, colon).trim();
                String value = lines[i].substring(colon + 1).trim();
                headers.add(new String[] {name, value});
                if (name.equalsIgnoreCase("Content-Length")) {
                    length = Long.parseLong(value);
                } else if (name.equalsIgnoreCase("Transfer-Encoding") && value.toLowerCase().contains("chunked")) {
                    chunked = true;
                }
            }
            byte[] body = chunked ? readChunked(in) : in.readNBytes((int) length);
            String path = target;
            int q = target.indexOf('?');
            String query = q >= 0 ? target.substring(q + 1) : "";
            if (q >= 0) {
                path = target.substring(0, q);
            }
            OutputStream out = socket.getOutputStream();
            if (path.startsWith("/_ctl/")) {
                control(out, method, path, query);
                return;
            }
            long seq = SEQ.incrementAndGet();
            StringBuilder hs = new StringBuilder("[");
            for (String[] h : headers) {
                if (hs.length() > 1) {
                    hs.append(',');
                }
                hs.append('[').append(json(h[0])).append(',').append(json(h[1])).append(']');
            }
            hs.append(']');
            String record = "{\"seq\":" + seq + ",\"t\":" + System.currentTimeMillis() + ",\"remote\":" + json(remote)
                    + ",\"method\":" + json(method) + ",\"path\":" + json(path) + ",\"query\":" + json(query)
                    + ",\"headers\":" + hs + ",\"body_b64\":" + json(Base64.getEncoder().encodeToString(body)) + "}";
            synchronized (REQUESTS) {
                REQUESTS.add(record);
            }
            int code = 200;
            int best = -1;
            String matched = null;
            for (Map.Entry<String, Integer> rule : RULES.entrySet()) {
                if (path.startsWith(rule.getKey()) && rule.getKey().length() > best) {
                    best = rule.getKey().length();
                    code = rule.getValue();
                    matched = rule.getKey();
                }
            }
            Long hold = matched == null ? null : HOLDS.get(matched);
            if (hold != null && hold > 0) {
                hold(hold);
            }
            respond(out, code, "text/plain; charset=utf-8", (RESPONSE_MARK + " seq " + seq + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            System.out.println("r31 receiver: " + e);
        }
    }

    static void control(OutputStream out, String method, String path, String query) throws IOException {
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        switch (path) {
            case "/_ctl/health" -> respond(out, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
            case "/_ctl/log" -> {
                String requests;
                String connections;
                synchronized (REQUESTS) {
                    requests = String.join(",", REQUESTS);
                }
                synchronized (CONNECTIONS) {
                    connections = String.join(",", CONNECTIONS);
                }
                respond(out, 200, "application/json", ("{\"requests\":[" + requests + "],\"connections\":["
                        + connections + "]}").getBytes(StandardCharsets.UTF_8));
            }
            case "/_ctl/rule" -> {
                if (!"POST".equals(method)) {
                    respond(out, 405, "text/plain", new byte[0]);
                    return;
                }
                String prefix = params.getOrDefault("prefix", "/hook/");
                int code = Integer.parseInt(params.getOrDefault("code", "0"));
                long hold = Long.parseLong(params.getOrDefault("hold", "0"));
                if (code == 0) {
                    RULES.remove(prefix);
                    HOLDS.remove(prefix);
                } else {
                    RULES.put(prefix, code);
                    if (hold > 0) {
                        HOLDS.put(prefix, hold);
                    } else {
                        HOLDS.remove(prefix);
                    }
                }
                respond(out, 200, "text/plain", ("rules " + RULES + " holds " + HOLDS).getBytes(StandardCharsets.UTF_8));
            }
            case "/_ctl/release" -> {
                if (!"POST".equals(method)) {
                    respond(out, 405, "text/plain", new byte[0]);
                    return;
                }
                release();
                respond(out, 200, "text/plain", "released".getBytes(StandardCharsets.UTF_8));
            }
            case "/_ctl/reset" -> {
                if (!"POST".equals(method)) {
                    respond(out, 405, "text/plain", new byte[0]);
                    return;
                }
                synchronized (REQUESTS) {
                    REQUESTS.clear();
                }
                synchronized (CONNECTIONS) {
                    CONNECTIONS.clear();
                }
                RULES.clear();
                HOLDS.clear();
                release();
                respond(out, 200, "text/plain", "reset".getBytes(StandardCharsets.UTF_8));
            }
            default -> respond(out, 404, "text/plain", new byte[0]);
        }
    }

    /** Waits up to `millis` ms, or until the next /_ctl/release or /_ctl/reset (a virtual thread: cheap). */
    static void hold(long millis) {
        long deadline = System.currentTimeMillis() + millis;
        synchronized (RELEASE) {
            long seen = releases;
            long left;
            while (releases == seen && (left = deadline - System.currentTimeMillis()) > 0) {
                try {
                    RELEASE.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    static void release() {
        synchronized (RELEASE) {
            releases++;
            RELEASE.notifyAll();
        }
    }

    static void respond(OutputStream out, int code, String type, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + code + " " + reason(code) + "\r\nContent-Type: " + type + "\r\nContent-Length: "
                + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    static String reason(int code) {
        return switch (code) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 202 -> "Accepted";
            case 204 -> "No Content";
            case 400 -> "Bad Request";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 503 -> "Service Unavailable";
            default -> "Status";
        };
    }

    /** The request line and headers, up to the blank line, as ISO-8859-1 text without the final CRLFCRLF. */
    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                return head.size() == 0 ? null : head.toString(StandardCharsets.ISO_8859_1);
            }
            head.write(b);
            state = (b == '\r' && (state == 0 || state == 2)) ? state + 1 : (b == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
            if (state == 4) {
                byte[] all = head.toByteArray();
                return new String(all, 0, all.length - 4, StandardCharsets.ISO_8859_1);
            }
            if (head.size() > 65536) {
                throw new IOException("request head too long");
            }
        }
    }

    static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        while (true) {
            String size = readLine(in);
            int semi = size.indexOf(';');
            int n = Integer.parseInt((semi >= 0 ? size.substring(0, semi) : size).trim(), 16);
            if (n == 0) {
                while (!readLine(in).isEmpty()) {
                    // trailers
                }
                return body.toByteArray();
            }
            body.write(in.readNBytes(n));
            readLine(in);
        }
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0 && b != '\n') {
            if (b != '\r') {
                line.write(b);
            }
        }
        return line.toString(StandardCharsets.ISO_8859_1);
    }

    static String json(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20 || c > 0x7e) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
