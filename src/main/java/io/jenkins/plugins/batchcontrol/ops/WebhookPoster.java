package io.jenkins.plugins.batchcontrol.ops;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.ProxyConfiguration;
import hudson.init.Terminator;
import hudson.util.DaemonThreadFactory;
import hudson.util.NamingThreadFactory;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.util.SystemProperties;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Posts channel messages over HTTP (D-88 section 8) and runs each channel's deliveries on its own
 * thread.
 *
 * <ul>
 *   <li>Each channel (keyed by its name) has a single-thread executor with a bounded queue
 *       ({@value #QUEUE_CAPACITY}; overflow is dropped and logged by the caller), separate from the
 *       e-mail and from every other channel, so a slow or failing endpoint delays only its own
 *       messages, which stay in order. An idle thread ends after a minute. All are shut down by
 *       {@link #shutdown()}.</li>
 *   <li>The client is built from {@link ProxyConfiguration#newHttpClientBuilder()} with redirects
 *       explicitly off ({@link ProxyConfiguration#newHttpClient()} would follow them), and requests
 *       from {@link ProxyConfiguration#newHttpRequestBuilder(URI)}, so the Jenkins proxy, its
 *       no-proxy hosts and the Jenkins User-Agent apply.</li>
 *   <li>Any 2xx is success; a 3xx is a failure. The response body is never read: the stream is
 *       closed as soon as the status is known.</li>
 *   <li>Up to two retries (by default after 2 s and 10 s) on a connection failure, a timeout, 429
 *       (honouring {@code Retry-After} in seconds or as an HTTP-date, capped) and 5xx; no retry on
 *       any other status.</li>
 *   <li>Nothing logged here holds the URL's path or query, a header value, the payload or the
 *       response body; the URL appears at most as scheme and host, and an exception as its class
 *       and a message with the URL removed.</li>
 * </ul>
 *
 * <p>Tunables, read through {@link SystemProperties} each time they are used:
 * {@code io.jenkins.plugins.batchcontrol.ops.WebhookPoster.connectTimeoutSeconds} (5),
 * {@code .requestTimeoutSeconds} (10), {@code .retryDelaysMillis} ({@code "2000,10000"}, one entry per
 * retry) and {@code .retryAfterCapSeconds} (30).
 */
@Restricted(NoExternalUse.class)
public final class WebhookPoster {

    private static final Logger LOGGER = Logger.getLogger(WebhookPoster.class.getName());

    private static final String PROPERTY_PREFIX = WebhookPoster.class.getName() + ".";
    static final String CONNECT_TIMEOUT_SECONDS = PROPERTY_PREFIX + "connectTimeoutSeconds";
    static final String REQUEST_TIMEOUT_SECONDS = PROPERTY_PREFIX + "requestTimeoutSeconds";
    static final String RETRY_DELAYS_MILLIS = PROPERTY_PREFIX + "retryDelaysMillis";
    static final String RETRY_AFTER_CAP_SECONDS = PROPERTY_PREFIX + "retryAfterCapSeconds";

    static final int DEFAULT_CONNECT_TIMEOUT_SECONDS = 5;
    static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 10;
    static final String DEFAULT_RETRY_DELAYS_MILLIS = "2000,10000";
    static final int DEFAULT_RETRY_AFTER_CAP_SECONDS = 30;

    /** Pending deliveries per channel beyond this are dropped and logged. */
    static final int QUEUE_CAPACITY = 1000;

    static final String CONTENT_TYPE = "application/json; charset=utf-8";

    /** The executor of each channel, by channel name. Guarded by {@code WebhookPoster.class}. */
    private static final Map<String, ThreadPoolExecutor> EXECUTORS = new HashMap<>();

    private WebhookPoster() {
    }

    // ------------------------------------------------------------------ executors

    /**
     * Queues {@code delivery} on the channel's own thread.
     *
     * @return {@code false} when the channel's queue is full or shutting down; the caller logs the
     *         dropped delivery
     */
    static boolean submit(String channelName, Runnable delivery) {
        ThreadPoolExecutor executor;
        synchronized (WebhookPoster.class) {
            executor = EXECUTORS.computeIfAbsent(channelName, WebhookPoster::newExecutor);
        }
        try {
            executor.execute(delivery);
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    /**
     * D-88 A5: the channel {@code channelName} was removed or renamed. Its executor stops accepting
     * work and is forgotten (a later channel of that name gets a new one), its queued deliveries are
     * dropped, and a delivery already in flight is left to finish.
     *
     * @return how many queued deliveries were dropped
     */
    static int retire(String channelName) {
        ThreadPoolExecutor executor;
        synchronized (WebhookPoster.class) {
            executor = EXECUTORS.remove(channelName);
        }
        if (executor == null) {
            return 0;
        }
        // shutdown() first, so nothing new is queued after the queue is drained.
        executor.shutdown();
        List<Runnable> dropped = new ArrayList<>();
        executor.getQueue().drainTo(dropped);
        return dropped.size();
    }

    private static ThreadPoolExecutor newExecutor(String channelName) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                new NamingThreadFactory(new DaemonThreadFactory(), "BatchControlChannel " + ChannelMessage.oneLine(channelName)),
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /**
     * Stops every channel thread when Jenkins shuts down: no new work is accepted, pending
     * deliveries are discarded, and a running one is interrupted (a retry wait ends at once). The
     * next Jenkins session in the same JVM (tests) gets fresh executors.
     */
    @Terminator
    public static void shutdown() {
        List<ThreadPoolExecutor> executors;
        synchronized (WebhookPoster.class) {
            executors = new ArrayList<>(EXECUTORS.values());
            EXECUTORS.clear();
        }
        int dropped = 0;
        for (ThreadPoolExecutor executor : executors) {
            dropped += executor.shutdownNow().size();
        }
        if (dropped > 0) {
            int count = dropped;
            LOGGER.info(() -> "Jenkins is shutting down; " + count + " pending channel deliveries dropped");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            for (ThreadPoolExecutor executor : executors) {
                long left = deadline - System.nanoTime();
                if (left <= 0 || !executor.awaitTermination(left, TimeUnit.NANOSECONDS)) {
                    LOGGER.warning("A channel delivery thread did not stop within 5 seconds of shutdown");
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ posting

    /** What one delivery (all its attempts) came to. */
    record Outcome(boolean success, int status, String description) {

        static Outcome ofStatus(int status) {
            return new Outcome(status >= 200 && status < 300, status, "HTTP " + status);
        }

        static Outcome ofFailure(String kind) {
            return new Outcome(false, -1, kind);
        }
    }

    /**
     * Posts {@code body} to {@code uri}, retrying as described above.
     *
     * @param retries     whether failed attempts are retried (false while the channel is failing,
     *                    and for the test button)
     * @param logContext  what log lines name: channel, event and request id, never a secret
     * @return the outcome of the last attempt; never throws for an HTTP or I/O failure
     */
    static Outcome post(URI uri, String body, Map<String, String> headers, boolean retries, String logContext) {
        List<Long> delays = retries ? retryDelaysMillis() : List.of();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        HttpClient client;
        try {
            client = ProxyConfiguration.newHttpClientBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(positive(CONNECT_TIMEOUT_SECONDS, DEFAULT_CONNECT_TIMEOUT_SECONDS)))
                    .build();
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not create the HTTP client for {0}: {1}",
                    new Object[] {logContext, e.getClass().getName()});
            return Outcome.ofFailure(DeliveryFailure.CONNECTION_FAILED);
        }
        try {
            int attempt = 0;
            while (true) {
                Attempt result = attempt(client, uri, bytes, headers, logContext);
                if (result.outcome.success() || !result.retryable || attempt >= delays.size()) {
                    return result.outcome;
                }
                long delay = result.retryAfterMillis != null
                        ? Math.min(result.retryAfterMillis, TimeUnit.SECONDS.toMillis(
                                nonNegative(RETRY_AFTER_CAP_SECONDS, DEFAULT_RETRY_AFTER_CAP_SECONDS)))
                        : delays.get(attempt);
                attempt++;
                LOGGER.log(Level.FINE, "{0} to {1}: {2}; retry {3} in {4} ms", new Object[] {
                    logContext, where(uri), result.outcome.description(), attempt, delay});
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return result.outcome; // shutting down
                    }
                }
            }
        } finally {
            client.shutdownNow();
        }
    }

    /** One attempt's outcome, whether it may be retried, and the server's Retry-After for a 429. */
    private record Attempt(Outcome outcome, boolean retryable, @CheckForNull Long retryAfterMillis) {
    }

    private static Attempt attempt(HttpClient client, URI uri, byte[] body, Map<String, String> headers,
                                   String logContext) {
        HttpRequest request;
        try {
            HttpRequest.Builder builder = ProxyConfiguration.newHttpRequestBuilder(uri)
                    .timeout(Duration.ofSeconds(positive(REQUEST_TIMEOUT_SECONDS, DEFAULT_REQUEST_TIMEOUT_SECONDS)))
                    .header("Content-Type", CONTENT_TYPE);
            for (Map.Entry<String, String> header : headers.entrySet()) {
                builder.header(header.getKey(), header.getValue());
            }
            request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        } catch (IllegalArgumentException e) {
            // The message may quote the URL; only the class is logged.
            LOGGER.log(Level.WARNING, "{0}: the webhook URL of {1} cannot be used ({2})",
                    new Object[] {logContext, where(uri), e.getClass().getName()});
            return new Attempt(Outcome.ofFailure(DeliveryFailure.UNSUPPORTED_URL), false, null);
        }
        try {
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            // The body is discarded unread: closing the stream before reading cancels it.
            closeQuietly(response.body());
            int status = response.statusCode();
            Outcome outcome = Outcome.ofStatus(status);
            if (outcome.success()) {
                return new Attempt(outcome, false, null);
            }
            if (status == 429) {
                return new Attempt(outcome, true,
                        retryAfterMillis(response.headers().firstValue("Retry-After").orElse(null)));
            }
            return new Attempt(outcome, status >= 500 && status < 600, null);
        } catch (HttpTimeoutException e) {
            logException(logContext, uri, e);
            return new Attempt(Outcome.ofFailure(DeliveryFailure.TIMED_OUT), true, null);
        } catch (IOException e) {
            logException(logContext, uri, e);
            return new Attempt(Outcome.ofFailure(DeliveryFailure.CONNECTION_FAILED), true, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Attempt(Outcome.ofFailure(DeliveryFailure.CONNECTION_FAILED), false, null);
        } catch (RuntimeException e) {
            logException(logContext, uri, e);
            return new Attempt(Outcome.ofFailure(DeliveryFailure.CONNECTION_FAILED), false, null);
        }
    }

    private static void closeQuietly(@CheckForNull InputStream body) {
        if (body == null) {
            return;
        }
        try {
            body.close();
        } catch (IOException e) {
            LOGGER.log(Level.FINEST, "Could not close a webhook response body", e.getClass().getName());
        }
    }

    private static void logException(String logContext, URI uri, Exception e) {
        LOGGER.log(Level.FINE, "{0} to {1}: {2}: {3}", new Object[] {
            logContext, where(uri), e.getClass().getName(), redact(e.getMessage(), uri)});
    }

    // ------------------------------------------------------------------ Retry-After and tunables

    /**
     * The delay a {@code Retry-After} header asks for, in milliseconds: delta seconds or an HTTP-date
     * (measured from {@link BatchClock#now()}); {@code null} when absent or unreadable. The cap is
     * applied by the caller.
     */
    @CheckForNull
    static Long retryAfterMillis(@CheckForNull String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        String text = value.trim();
        try {
            long seconds = Long.parseLong(text);
            return seconds < 0 ? null : TimeUnit.SECONDS.toMillis(Math.min(seconds, Integer.MAX_VALUE));
        } catch (NumberFormatException e) {
            // not delta seconds; try the HTTP-date form below
        }
        try {
            Instant at = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0L, Duration.between(BatchClock.now(), at).toMillis());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** The retry delays: one entry per retry, in milliseconds; an unreadable value means the default. */
    static List<Long> retryDelaysMillis() {
        String text = SystemProperties.getString(RETRY_DELAYS_MILLIS, DEFAULT_RETRY_DELAYS_MILLIS);
        List<Long> delays = parseDelays(text);
        return delays == null ? parseDelays(DEFAULT_RETRY_DELAYS_MILLIS) : delays;
    }

    @CheckForNull
    private static List<Long> parseDelays(String text) {
        List<Long> delays = new ArrayList<>();
        if (text == null) {
            return null;
        }
        for (String token : text.split(",")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                long delay = Long.parseLong(trimmed);
                if (delay < 0) {
                    return null;
                }
                delays.add(delay);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return delays;
    }

    private static int positive(String property, int fallback) {
        Integer value = SystemProperties.getInteger(property, fallback);
        return value == null || value <= 0 ? fallback : value;
    }

    private static int nonNegative(String property, int fallback) {
        Integer value = SystemProperties.getInteger(property, fallback);
        return value == null || value < 0 ? fallback : value;
    }

    // ------------------------------------------------------------------ what may be logged

    /** The URL as far as it may be logged: scheme and host only. */
    static String where(@CheckForNull URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return "the webhook";
        }
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getHost();
    }

    /**
     * An exception message with every form of the URL beyond its scheme and host removed (some
     * {@code java.net} exceptions quote the URI).
     */
    static String redact(@CheckForNull String message, URI uri) {
        if (message == null) {
            return "";
        }
        String text = message;
        for (String secret : new String[] {
            uri.toString(), uri.toASCIIString(), uri.getRawSchemeSpecificPart(), uri.getSchemeSpecificPart(),
            uri.getRawPath(), uri.getPath(), uri.getRawQuery(), uri.getQuery(), uri.getRawUserInfo(),
            uri.getUserInfo(), uri.getRawFragment(), uri.getFragment()}) {
            if (secret != null && secret.length() > 1) {
                text = text.replace(secret, "[redacted]");
            }
        }
        return text;
    }
}
