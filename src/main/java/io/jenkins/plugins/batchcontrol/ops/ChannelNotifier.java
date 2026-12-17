package io.jenkins.plugins.batchcontrol.ops;

import hudson.Extension;
import hudson.util.FormValidation;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
            ChannelMessage message = ChannelMessage.of(event, notification, channel.isIncludeReason());
            if (!WebhookPoster.submit(channel.getName(), () -> deliver(channel, message))) {
                LOGGER.log(Level.WARNING, "The delivery queue of channel ''{0}'' is full or shutting down; dropping"
                        + " the {1} message of request {2}", new Object[] {
                            channel.getName(), event, notification.getRequestId()});
            }
        }
    }

    /**
     * D-88 A5: called once a new channel list is in effect (a save, JCasC). Every channel name that
     * was configured before and is not any more (removed or renamed) has its queued deliveries
     * dropped, its thread stopped and its entry on the {@link ChannelFailureMonitor} cleared. A
     * delivery already in flight finishes but is no longer recorded on the monitor. Never throws.
     */
    public static void channelsReplaced(List<NotificationChannel> before, List<NotificationChannel> after) {
        try {
            Set<String> kept = names(after);
            ChannelFailureMonitor monitor = ChannelFailureMonitor.get();
            for (String name : names(before)) {
                if (kept.contains(name)) {
                    continue;
                }
                int dropped = WebhookPoster.retire(name);
                if (monitor != null) {
                    monitor.forget(name);
                }
                if (dropped > 0) {
                    LOGGER.log(Level.INFO, "Channel ''{0}'' was removed or renamed; {1} queued deliveries were dropped",
                            new Object[] {name, dropped});
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not stop the deliveries of removed channels", e);
        }
    }

    private static Set<String> names(List<NotificationChannel> channels) {
        Set<String> names = new HashSet<>();
        for (NotificationChannel channel : channels) {
            if (channel != null && channel.getName() != null) {
                names.add(channel.getName());
            }
        }
        return names;
    }

    /** Whether a channel of this name is configured now (a retired channel's late outcome is not recorded). */
    private static boolean isConfigured(String channelName) {
        try {
            for (NotificationChannel channel : BatchControlGlobalConfiguration.get().getNotificationChannels()) {
                if (channelName.equals(channel.getName())) {
                    return true;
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
        if (monitor != null && isConfigured(channel.getName())) {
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
