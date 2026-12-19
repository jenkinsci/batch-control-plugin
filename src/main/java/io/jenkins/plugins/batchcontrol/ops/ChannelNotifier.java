package io.jenkins.plugins.batchcontrol.ops;

import hudson.Extension;
import hudson.util.FormValidation;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * The shipped chat and webhook {@link BatchControlNotifier} (D-88). It runs on the dispatcher's
 * thread and only hands each event to the channels that subscribe to it and whose folder filter
 * matches; every channel then delivers on its own thread ({@link WebhookPoster}), so neither the
 * request, the e-mail nor another channel waits for an endpoint. A channel receives each subscribed
 * event once, whoever the event's recipients are (the dispatcher calls this notifier even when there
 * are none). With no channel configured nothing happens and no connection is opened.
 *
 * <p>A delivery follows the configuration (R2): it is posted only if, when it starts, a channel of
 * its name with the settings it was queued under ({@link NotificationChannel#describe()}) is still
 * configured, and a save that removes, renames or changes a channel drops what that channel has
 * queued ({@link #channelsReplaced}).
 *
 * <p>The ordinal puts this notifier first on the dispatcher thread, so handing events to the
 * channels is never held up by a slow mail server.
 */
@Extension(ordinal = 100)
@Restricted(NoExternalUse.class)
public class ChannelNotifier extends BatchControlNotifier {

    private static final Logger LOGGER = Logger.getLogger(ChannelNotifier.class.getName());

    /** Whether any channel is configured (an empty list sends nothing and opens no connection). */
    boolean hasChannels() {
        try {
            return !BatchControlGlobalConfiguration.get().getNotificationChannels().isEmpty();
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not read the notification channels", e);
            return false;
        }
    }

    @Override
    public void notify(NotificationEvent event, Notification notification) {
        List<NotificationChannel> channels = BatchControlGlobalConfiguration.get().getNotificationChannels();
        if (channels.isEmpty()) {
            return;
        }
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null || jenkins.isTerminating()) {
            return;
        }
        for (NotificationChannel channel : channels) {
            if (channel.getName() == null || !channel.isSubscribed(event)
                    || !channel.matchesFolder(notification.getSubject())) {
                continue;
            }
            Delivery delivery = new Delivery(channel, ChannelMessage.of(event, notification, channel.isIncludeReason()));
            switch (WebhookPoster.submit(channel.getName(), delivery, delivery::isCurrent)) {
                case NOT_CONFIGURED:
                    delivery.logDropped("was removed or its settings changed");
                    break;
                case FULL:
                    LOGGER.log(Level.WARNING, "The delivery queue of channel ''{0}'' is full or shutting down; dropping"
                            + " the {1} message of request {2}", new Object[] {
                                channel.getName(), event, notification.getRequestId()});
                    break;
                default:
                    break;
            }
        }
    }

    /**
     * One event for one channel, queued on the channel's thread. It keeps the settings the channel
     * had when the event was handed over, so it can tell whether that channel is still configured
     * (R2), and names the channel, event and request when it is dropped.
     */
    static final class Delivery implements Runnable {

        private final NotificationChannel channel;
        private final String settings;
        private final ChannelMessage message;

        Delivery(NotificationChannel channel, ChannelMessage message) {
            this.channel = channel;
            this.settings = channel.describe();
            this.message = message;
        }

        /** Whether a channel of this name with these settings is configured now. */
        boolean isCurrent() {
            return isConfiguredAs(channel.getName(), settings);
        }

        /** R2: posted only if the channel is still configured as it was when the event was queued. */
        @Override
        public void run() {
            if (!isCurrent()) {
                logDropped("was removed or its settings changed");
                return;
            }
            deliver(channel, message);
        }

        void logDropped(String why) {
            LOGGER.log(Level.INFO, "Channel ''{0}'' {1}; dropping the {2} message of request {3}", new Object[] {
                channel.getName(), why, message.getEventName(), message.getNotification().getRequestId()});
        }
    }

    /**
     * D-88 A5, R2: called once a new channel list is in effect (a save, JCasC). Every channel name
     * that was configured before and is not configured now with the same settings (removed, renamed,
     * or changed) has its queued deliveries dropped (each logged with the channel, event and request
     * id), its thread stopped and its entry on the {@link ChannelFailureMonitor} cleared. Settings
     * are compared by {@link NotificationChannel#describe()}, never by identity: a save binds new
     * channel objects every time, and a channel it leaves unchanged keeps its queue and its streak.
     * A delivery already in flight finishes but is no longer recorded on the monitor. Never throws.
     */
    public static void channelsReplaced(List<NotificationChannel> before, List<NotificationChannel> after) {
        try {
            Map<String, String> now = settingsByName(after);
            ChannelFailureMonitor monitor = ChannelFailureMonitor.get();
            for (Map.Entry<String, String> previous : settingsByName(before).entrySet()) {
                String name = previous.getKey();
                if (previous.getValue().equals(now.get(name))) {
                    continue;
                }
                for (Runnable dropped : WebhookPoster.retire(name)) {
                    if (dropped instanceof Delivery) {
                        ((Delivery) dropped).logDropped("was removed or its settings changed");
                    }
                }
                if (monitor != null) {
                    monitor.forget(name);
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not stop the deliveries of removed or changed channels", e);
        }
    }

    /** Each named channel's {@link NotificationChannel#describe()}, by name. */
    private static Map<String, String> settingsByName(List<NotificationChannel> channels) {
        Map<String, String> settings = new HashMap<>();
        for (NotificationChannel channel : channels) {
            if (channel != null && channel.getName() != null) {
                settings.put(channel.getName(), channel.describe());
            }
        }
        return settings;
    }

    /**
     * R2: whether a channel of this name with these settings ({@link NotificationChannel#describe()})
     * is configured now. A delivery of a channel that is not is dropped, and its late outcome is not
     * recorded on the monitor.
     */
    static boolean isConfiguredAs(String channelName, String settings) {
        try {
            for (NotificationChannel channel : BatchControlGlobalConfiguration.get().getNotificationChannels()) {
                if (channelName.equals(channel.getName())) {
                    return settings.equals(channel.describe());
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not read the notification channels", e);
        }
        return false;
    }

    /**
     * One delivery on the channel's thread: the credential is resolved now (in the system context,
     * {@link ChannelCredentials}), the message formatted, posted with retries (one attempt while the
     * channel is failing), and the outcome recorded on the {@link ChannelFailureMonitor}.
     */
    static void deliver(NotificationChannel channel, ChannelMessage message) {
        String context = "Channel '" + channel.getName() + "', " + message.getEventName() + " of request "
                + message.getNotification().getRequestId();
        ChannelFailureMonitor monitor = ChannelFailureMonitor.get();
        boolean failing = monitor != null && monitor.isFailing(channel.getName());
        WebhookPoster.Outcome outcome;
        URI uri = null;
        try {
            uri = ChannelCredentials.webhookUri(channel.getCredentialsId());
            String body = channel.body(message);
            Map<String, String> headers = channel.headers(message, body);
            outcome = WebhookPoster.post(uri, body, headers, !failing, context);
        } catch (DeliveryFailure e) {
            outcome = WebhookPoster.Outcome.ofFailure(e.getKind());
            LOGGER.log(Level.WARNING, "{0}: not delivered: {1}", new Object[] {context, e.getMessage()});
        } catch (RuntimeException e) {
            // Never the exception itself: its message or a cause could quote the URL.
            outcome = WebhookPoster.Outcome.ofFailure(DeliveryFailure.CONNECTION_FAILED);
            LOGGER.log(Level.WARNING, "{0}: not delivered: {1}", new Object[] {context, e.getClass().getName()});
        }
        if (outcome.success()) {
            LOGGER.log(Level.FINE, "{0}: delivered to {1} ({2})", new Object[] {
                context, WebhookPoster.where(uri), outcome.description()});
        } else if (uri != null) {
            LOGGER.log(Level.WARNING, "{0}: not delivered to {1}: {2}{3}", new Object[] {
                context, WebhookPoster.where(uri), outcome.description(), failing ? " (one attempt: the channel is failing)" : ""});
        }
        if (monitor != null && isConfiguredAs(channel.getName(), channel.describe())) {
            if (outcome.success()) {
                monitor.recordSuccess(channel.getName());
            } else {
                monitor.recordFailure(channel.getName(), outcome.description());
            }
        }
    }

    /**
     * The "Send test message" button (D-88): posts the fixed sample once, without retries, and says
     * only {@code HTTP <status>} or a fixed failure kind; never the URL, an exception message or the
     * response body. Not recorded on the failure monitor. The caller has checked
     * {@code Overall/Administer}.
     */
    static FormValidation sendTest(NotificationChannel channel) {
        ChannelMessage message = ChannelMessage.sample();
        String context = "Test message of a " + channel.typeSymbol() + " channel";
        try {
            URI uri = ChannelCredentials.webhookUri(channel.getCredentialsId());
            String body = channel.body(message);
            Map<String, String> headers = channel.headers(message, body);
            WebhookPoster.Outcome outcome = WebhookPoster.post(uri, body, headers, false, context);
            LOGGER.log(Level.FINE, "{0} to {1}: {2}", new Object[] {context, WebhookPoster.where(uri), outcome.description()});
            if (outcome.success()) {
                return FormValidation.ok(channel.testAccepted(outcome.status()));
            }
            if (outcome.status() > 0) {
                return FormValidation.error(outcome.description() + ": the test message was not accepted.");
            }
            return FormValidation.error("Could not send the test message: " + outcome.description() + ".");
        } catch (DeliveryFailure e) {
            return FormValidation.error("Could not send the test message: " + e.getMessage() + ".");
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "{0}: {1}", new Object[] {context, e.getClass().getName()});
            return FormValidation.error("Could not send the test message: " + DeliveryFailure.CONNECTION_FAILED + ".");
        }
    }
}
