package io.jenkins.plugins.batchcontrol.ops;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import hudson.model.User;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * One event as a channel renders it (D-88): the {@link Notification} the dispatcher built plus what
 * belongs to the delivery (its id, the time it was handed over, whether the reason is included).
 * Also holds the plain-text helpers every format shares: the labels, the one-line folding and the
 * truncation with a visible ellipsis. The formats escape for their platform themselves.
 */
@Restricted(NoExternalUse.class)
final class ChannelMessage {

    private static final Logger LOGGER = Logger.getLogger(ChannelMessage.class.getName());

    /** The {@code event} value of the test button's fixed sample. */
    static final String TEST_EVENT = "TEST";

    /** The visible marker of a truncated value. */
    static final String ELLIPSIS = "…";

    private final String eventName;
    @CheckForNull
    private final NotificationEvent event;
    private final String title;
    private final Notification notification;
    private final boolean includeReason;
    private final String deliveryId;
    private final Instant sentAt;

    private ChannelMessage(String eventName, @CheckForNull NotificationEvent event, String title,
                           Notification notification, boolean includeReason, String deliveryId, Instant sentAt) {
        this.eventName = eventName;
        this.event = event;
        this.title = title;
        this.notification = notification;
        this.includeReason = includeReason;
        this.deliveryId = deliveryId;
        this.sentAt = sentAt.truncatedTo(ChronoUnit.SECONDS);
    }

    /** A real event for one channel; the delivery id is new and stays the same on every retry. */
    static ChannelMessage of(NotificationEvent event, Notification notification, boolean includeReason) {
        return new ChannelMessage(event.name(), event, event.getTitle(), notification, includeReason,
                UUID.randomUUID().toString(), BatchClock.now());
    }

    /**
     * The test button's fixed sample (D-88): no real request data, the plugin's own wording, and the
     * link to the Batch Control page when a Jenkins URL is configured.
     */
    static ChannelMessage sample() {
        Notification sample = new Notification(Notification.KIND_RUN, "TEST", "example/sample-job", "requester",
                "This is a test message from Batch Control. No request was made.", List.of(),
                rootLink("batch-control/"), null, null,
                List.of("This is a test message; there is nothing to decide."), List.of("approver"), null);
        return new ChannelMessage(TEST_EVENT, null, "Test message from Batch Control", sample, false,
                UUID.randomUUID().toString(), BatchClock.now());
    }

    /** {@code REQUEST_CREATED} and the like, or {@link #TEST_EVENT} for the test button. */
    String getEventName() {
        return eventName;
    }

    /** The event, or {@code null} for the test button's sample. */
    @CheckForNull
    NotificationEvent getEvent() {
        return event;
    }

    /** The fixed plugin title of the event ({@link NotificationEvent#getTitle()}). */
    String getTitle() {
        return title;
    }

    Notification getNotification() {
        return notification;
    }

    boolean isIncludeReason() {
        return includeReason;
    }

    String getDeliveryId() {
        return deliveryId;
    }

    Instant getSentAt() {
        return sentAt;
    }

    // ------------------------------------------------------------------ shared plain-text content

    /** A label and its (plain-text, unescaped) value. */
    record Field(String label, String value) {
    }

    /**
     * The facts every chat format shows, in order (D-88 section 6): the request, the job or scope,
     * the requester, the designated approvers and the decider or canceller. Values are plain text
     * with user ids shown as display names and line breaks folded; each format escapes them for its
     * platform.
     */
    List<Field> fields() {
        Notification n = notification;
        List<Field> fields = new ArrayList<>();
        fields.add(new Field("Request", kindLabel(n) + " " + n.getRequestId()));
        fields.add(new Field(subjectLabel(n), oneLine(nullToEmpty(n.getSubject()))));
        if (n.getRequester() != null) {
            fields.add(new Field("Requester", oneLine(displayName(n.getRequester()))));
        }
        if (!n.getApprovers().isEmpty()) {
            List<String> names = new ArrayList<>();
            for (String id : n.getApprovers()) {
                names.add(oneLine(displayName(id)));
            }
            fields.add(new Field("Approvers", String.join(", ", names)));
        }
        if (n.getActor() != null) {
            fields.add(new Field(actorLabel(event), oneLine(displayName(n.getActor()))));
        }
        return fields;
    }

    /** The D-38a notices, one line each. */
    List<String> notices() {
        List<String> notices = new ArrayList<>();
        for (String notice : notification.getNotices()) {
            notices.add(oneLine(notice));
        }
        return notices;
    }

    /** The reason with its line breaks, or {@code null} when it is not included or there is none. */
    @CheckForNull
    String reason() {
        if (!includeReason) {
            return null;
        }
        String reason = notification.getReason();
        return reason == null || reason.trim().isEmpty() ? null : reason.strip();
    }

    /** The detail lines, one line each; empty when the reason is not included. */
    List<String> details() {
        List<String> details = new ArrayList<>();
        if (!includeReason) {
            return details;
        }
        for (String detail : notification.getDetails()) {
            details.add(oneLine(detail));
        }
        return details;
    }

    /** The request page link from the configured Jenkins URL, or {@code null}. */
    @CheckForNull
    String url() {
        return notification.getUrl();
    }

    /** {@code Run request}, {@code Change request}, {@code ACTIVATE activation request}. */
    static String kindLabel(Notification n) {
        if (Notification.KIND_GRANT.equals(n.getKind())) {
            return "Change request";
        }
        if (Notification.KIND_ACTIVATION.equals(n.getKind())) {
            // security-13 S-13-08: say which of the two opposite actions is asked for.
            return n.getAction() == null ? "Activation request" : oneLine(n.getAction()) + " activation request";
        }
        return "Run request";
    }

    static String subjectLabel(Notification n) {
        return Notification.KIND_GRANT.equals(n.getKind()) ? "Scope" : "Job";
    }

    static String actorLabel(@CheckForNull NotificationEvent event) {
        if (event == null) {
            return "By";
        }
        switch (event) {
            case APPROVED:
                return "Approved by";
            case REJECTED:
                return "Rejected by";
            case CANCELLED:
                return "Cancelled by";
            default:
                return "By";
        }
    }

    /**
     * The user's display name when the user exists, else the id. A display name is user-controlled
     * text; every format neutralises it like the reason.
     */
    static String displayName(String id) {
        try {
            User user = Jenkins.getInstanceOrNull() == null ? null : User.getById(id, false);
            String name = user == null ? null : Util.fixEmptyAndTrim(user.getDisplayName());
            return name == null ? id : name;
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not resolve the display name of a user; showing the id", e);
            return id;
        }
    }

    /** Line breaks folded into a space, as the mail does for one-line fields. */
    static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("[\\r\\n\\u2028\\u2029]+", " ");
    }

    static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }

    /**
     * {@code text} cut to at most {@code max} characters, the last of which is a visible
     * {@link #ELLIPSIS}, so a truncated value is never mistaken for the whole. A surrogate pair is
     * never split.
     */
    static String truncate(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        int end = Math.max(0, max - ELLIPSIS.length());
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + ELLIPSIS;
    }

    /** A link below the configured Jenkins URL, or {@code null} when none is configured (security-08 S-04). */
    @CheckForNull
    static String rootLink(String path) {
        if (Jenkins.getInstanceOrNull() == null) {
            return null;
        }
        String root = Util.fixEmptyAndTrim(JenkinsLocationConfiguration.get().getUrl());
        if (root == null) {
            return null;
        }
        return (root.endsWith("/") ? root : root + "/") + path;
    }
}
