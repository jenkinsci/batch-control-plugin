package io.jenkins.plugins.batchcontrol.ops;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Immutable description of one notification (SPEC item 13, D-36), handed to every
 * {@link BatchControlNotifier}. All values are plain text; a notifier that renders HTML must
 * escape them.
 */
public final class Notification {

    /** {@link #getKind()} of a run request. */
    public static final String KIND_RUN = "RUN";
    /** {@link #getKind()} of a change (grant) request or window. */
    public static final String KIND_GRANT = "GRANT";
    /** {@link #getKind()} of an activation or hold request for a job (SPEC item 6a). */
    public static final String KIND_ACTIVATION = "ACTIVATION";

    private final String kind;
    private final String requestId;
    private final String subject;
    private final String requester;
    private final String reason;
    private final List<String> recipients;
    private final String url;
    private final String action;
    private final List<String> details;
    private final List<String> notices;
    private final List<String> approvers;
    private final String actor;

    public Notification(String kind, String requestId, String subject, String requester,
                        String reason, List<String> recipients, String url) {
        this(kind, requestId, subject, requester, reason, recipients, url, null);
    }

    /**
     * @param action for an activation request the requested action ({@code ACTIVATE} or
     *               {@code HOLD}, security-13 S-13-08); {@code null} for other kinds
     */
    public Notification(String kind, String requestId, String subject, String requester,
                        String reason, List<String> recipients, String url, String action) {
        this(kind, requestId, subject, requester, reason, recipients, url, action, null);
    }

    /**
     * @param details plain-text lines describing what is decided on, each {@code Label: value}
     *                (for a change request its actions, duration and name restriction, e2e-03
     *                DEF-24); {@code null} for none
     */
    public Notification(String kind, String requestId, String subject, String requester,
                        String reason, List<String> recipients, String url, String action,
                        List<String> details) {
        this(kind, requestId, subject, requester, reason, recipients, url, action, details, null);
    }

    /**
     * @param notices plain-text sentences the approver must notice (D-38a: the requester does not
     *                have Build permission on the job); {@code null} for none
     */
    public Notification(String kind, String requestId, String subject, String requester,
                        String reason, List<String> recipients, String url, String action,
                        List<String> details, List<String> notices) {
        this(kind, requestId, subject, requester, reason, recipients, url, action, details, notices, null, null);
    }

    /**
     * D-88: the full form, also naming the request's participants for channels that post to a
     * shared audience rather than to the recipients.
     *
     * @param approvers the request's designated approver set, for every event (independent of the
     *                  recipients); {@code null} for none
     * @param actor     the user who caused the event: the decider for {@code APPROVED} and
     *                  {@code REJECTED}, the canceller for {@code CANCELLED}; {@code null} for
     *                  events nobody caused (expiry, invalidation) and for the others
     */
    public Notification(String kind, String requestId, String subject, String requester,
                        String reason, List<String> recipients, String url, String action,
                        List<String> details, List<String> notices, List<String> approvers, String actor) {
        this.approvers = approvers == null
                ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(approvers));
        this.actor = actor;
        this.notices = notices == null
                ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(notices));
        this.details = details == null
                ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(details));
        this.kind = Objects.requireNonNull(kind, "kind");
        this.requestId = Objects.requireNonNull(requestId, "requestId");
        this.subject = subject;
        this.requester = requester;
        this.reason = reason;
        this.recipients = recipients == null
                ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(recipients));
        this.url = url;
        this.action = action;
    }

    /** {@code ACTIVATE} or {@code HOLD} for an activation request; {@code null} for other kinds. */
    public String getAction() {
        return action;
    }

    /**
     * Plain-text sentences the recipient must notice, for example
     * {@code "The requester does not have Build permission on this job."} (D-38a, run requests,
     * {@code REQUEST_CREATED} and {@code APPROVERS_CHANGED}); never {@code null}, possibly empty.
     */
    public List<String> getNotices() {
        return notices;
    }

    /**
     * Plain-text {@code Label: value} lines describing what the request asks for (for a change
     * request: actions, duration and name restriction); never {@code null}, possibly empty.
     */
    public List<String> getDetails() {
        return details;
    }

    /**
     * {@code "RUN"} for a run request, {@code "GRANT"} for a change request or window,
     * {@code "ACTIVATION"} for an activation or hold request.
     */
    public String getKind() {
        return kind;
    }

    /** The request id (for a window, the id of the change request it came from). */
    public String getRequestId() {
        return requestId;
    }

    /** The job full name (run, activation) or the scope full name (grant). */
    public String getSubject() {
        return subject;
    }

    public String getRequester() {
        return requester;
    }

    public String getReason() {
        return reason;
    }

    /** Jenkins user ids to notify; never {@code null}. */
    public List<String> getRecipients() {
        return recipients;
    }

    /**
     * D-88: the designated approver set of the request (Jenkins user ids), for every event, whoever
     * the recipients are; never {@code null}, possibly empty (for example a change window whose
     * request could not be read).
     */
    public List<String> getApprovers() {
        return approvers;
    }

    /**
     * D-88: the Jenkins user id of who caused the event: the decider for {@code APPROVED} and
     * {@code REJECTED}, the canceller for {@code CANCELLED}; {@code null} for every other event.
     */
    public String getActor() {
        return actor;
    }

    /** Absolute link to the request page from the configured Jenkins URL, or {@code null} when none is configured. */
    public String getUrl() {
        return url;
    }

    @Override
    public String toString() {
        return kind + (action == null ? "" : " " + action) + " request " + requestId + " (" + subject + ") -> " + recipients;
    }
}
