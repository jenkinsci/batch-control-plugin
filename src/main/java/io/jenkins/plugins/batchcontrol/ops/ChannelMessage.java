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
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * One event as a channel renders it (D-88): the {@link Notification} the dispatcher built plus what
 * belongs to the delivery (its id, the time it was handed over, whether the reason is included).
 * Also holds the plain-text helpers the three chat formats share: the labels, the one-line folding,
 * the neutralisation of user text ({@link #chatText}: bidirectional controls removed, links broken),
 * the length cap applied before each platform's own escaping ({@link #cap}) and the {@code <}
 * escaping Slack and Teams share ({@link #breakAngles}). The generic webhook does not use them: it
 * sends the notification's raw values as data.
 */
@Restricted(NoExternalUse.class)
final class ChannelMessage {

    private static final Logger LOGGER = Logger.getLogger(ChannelMessage.class.getName());

    /** The {@code event} value of the test button's fixed sample. */
    static final String TEST_EVENT = "TEST";

    /** The visible marker of a truncated value. */
    static final String ELLIPSIS = "…";

    /** The invisible character that breaks a link, a mention or an {@code <at>} tag (U+2060 WORD JOINER). */
    static final String WORD_JOINER = "⁠";

    /** The fixed requester id of the test button's sample, shown literally (D-88 A6). */
    static final String SAMPLE_REQUESTER = "sample-requester";

    /** The fixed approver id of the test button's sample, shown literally (D-88 A6). */
    static final String SAMPLE_APPROVER = "sample-approver";

    private final String eventName;
    @CheckForNull
    private final NotificationEvent event;
    private final String title;
    private final Notification notification;
    private final boolean includeReason;
    private final String deliveryId;
    private final Instant sentAt;
    /** Whether user ids are shown as display names; {@code false} for the test button's sample. */
    private final boolean resolveNames;

    private ChannelMessage(String eventName, @CheckForNull NotificationEvent event, String title,
                           Notification notification, boolean includeReason, String deliveryId, Instant sentAt,
                           boolean resolveNames) {
        this.resolveNames = resolveNames;
        this.eventName = eventName;
        this.event = event;
        this.title = title;
        this.notification = notification;
        this.includeReason = includeReason;
        this.deliveryId = deliveryId;
        this.sentAt = sentAt.truncatedTo(ChronoUnit.SECONDS);
    }

    /**
     * A real event for one channel; the delivery id is new and stays the same on every retry. The
     * title is the event's channel title (UX-1), never the e-mail's "your decision" wording.
     */
    static ChannelMessage of(NotificationEvent event, Notification notification, boolean includeReason) {
        return new ChannelMessage(event.name(), event, event.getChannelTitle(), notification, includeReason,
                UUID.randomUUID().toString(), BatchClock.now(), true);
    }

    /**
     * The test button's fixed sample (D-88, A6): no real request data, the plugin's own wording, the
     * fixed ids {@value #SAMPLE_REQUESTER} and {@value #SAMPLE_APPROVER} shown literally (never
     * resolved to a Jenkins user's display name), and the link to the Batch Control page when a
     * Jenkins URL is configured.
     */
    static ChannelMessage sample() {
        Notification sample = new Notification(Notification.KIND_RUN, "TEST", "example/sample-job", SAMPLE_REQUESTER,
                "This is a test message from Batch Control. No request was made.", List.of(),
                NotificationDispatcher.url("batch-control/"), null, null,
                List.of("This is a test message; there is nothing to decide."), List.of(SAMPLE_APPROVER), null);
        return new ChannelMessage(TEST_EVENT, null, "Test message from Batch Control", sample, false,
                UUID.randomUUID().toString(), BatchClock.now(), false);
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

    /** The fixed plugin title of the event ({@link NotificationEvent#getChannelTitle()}). */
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

    /** Characters of the request id a card shows (design 7); the full id stays in the link. */
    static final int SHORT_ID = 8;

    /**
     * The roles a card names, one per line (design 7, D-88a): the decider or canceller when there is
     * one, then the requester, then the designated approvers only when there is no decider or
     * canceller (after a decision the decider is what matters, and the pending messages named the
     * set). A role without a value is left out. Values are plain text with user ids shown as display
     * names, line breaks folded and neutralised ({@link #chatText}); each format caps and escapes them.
     */
    List<Field> roles() {
        List<Field> roles = new ArrayList<>();
        String actor = actor();
        if (actor != null) {
            roles.add(new Field(actorLabel(event), actor));
        }
        String requester = requester();
        if (requester != null && !requester.isEmpty()) {
            roles.add(new Field("Requested by", requester));
        }
        String approvers = approvers();
        if (actor == null && !approvers.isEmpty()) {
            roles.add(new Field("Approvers", approvers));
        }
        return roles;
    }

    /** {@code <request kind> <first 8 characters of the id>}, the card's id line (design 7). */
    String idLine() {
        return kindLabel(notification) + " " + shortId(notification.getRequestId());
    }

    /** The first {@value #SHORT_ID} characters of a request id. */
    static String shortId(String id) {
        return id.length() <= SHORT_ID ? id : id.substring(0, SHORT_ID);
    }

    /** The card state of this message's event (design 7); the test sample is {@link Status#TEST}. */
    Status status() {
        return Status.of(event);
    }

    /** A card's colour family (design 7): each format maps it to its own colour or style word. */
    enum Tone {
        WARNING, GOOD, ATTENTION, GREY
    }

    /** The colour family, symbol and button of an event's card (design 7); the test message is grey. */
    enum Status {
        PENDING(Tone.WARNING, "⏳", "Review request", true),
        WINDOW_ENDING(Tone.WARNING, "⏳", "View request", false),
        APPROVED(Tone.GOOD, "✅", "View request", false),
        REJECTED(Tone.ATTENTION, "⛔", "View request", false),
        CANCELLED(Tone.GREY, "⚪", "View request", false),
        EXPIRED(Tone.GREY, "⌛", "View request", false),
        INVALIDATED(Tone.GREY, "⚠", "View request", false),
        TEST(Tone.GREY, new String(Character.toChars(0x1F9EA)), "Open Batch Control", false);

        final Tone tone;
        final String symbol;
        final String button;
        /** Whether a decision is awaited: the button is the card's main action. */
        final boolean primary;

        Status(Tone tone, String symbol, String button, boolean primary) {
            this.tone = tone;
            this.symbol = symbol;
            this.button = button;
            this.primary = primary;
        }

        static Status of(@CheckForNull NotificationEvent event) {
            if (event == null) {
                return TEST;
            }
            switch (event) {
                case REQUEST_CREATED:
                case APPROVERS_CHANGED:
                case EXPIRING:
                    return PENDING;
                case GRANT_EXPIRING:
                    return WINDOW_ENDING;
                case APPROVED:
                    return APPROVED;
                case REJECTED:
                    return REJECTED;
                case CANCELLED:
                    return CANCELLED;
                case EXPIRED:
                    return EXPIRED;
                default:
                    return INVALIDATED;
            }
        }
    }

    /** The job full name or the change request scope, one line, neutralised. */
    String subject() {
        return chatText(oneLine(nullToEmpty(notification.getSubject())));
    }

    /** The requester's name, one line, neutralised; {@code null} when there is none. */
    @CheckForNull
    String requester() {
        return notification.getRequester() == null ? null : chatText(oneLine(name(notification.getRequester())));
    }

    /** The designated approvers' names joined with {@code ", "}, each one line and neutralised; empty when none. */
    String approvers() {
        List<String> names = new ArrayList<>();
        for (String id : notification.getApprovers()) {
            names.add(chatText(oneLine(name(id))));
        }
        return String.join(", ", names);
    }

    /** The decider's or canceller's name, one line, neutralised; {@code null} when there is none. */
    @CheckForNull
    String actor() {
        return notification.getActor() == null ? null : chatText(oneLine(name(notification.getActor())));
    }

    /** The D-38a notices, one line each: the plugin's own wording, never user text, so not neutralised. */
    List<String> notices() {
        List<String> notices = new ArrayList<>();
        for (String notice : notification.getNotices()) {
            notices.add(oneLine(notice));
        }
        return notices;
    }

    /**
     * The reason with its line breaks, neutralised; {@code null} when it is not included or there is
     * none.
     */
    @CheckForNull
    String reason() {
        if (!includeReason) {
            return null;
        }
        String reason = notification.getReason();
        return reason == null || reason.trim().isEmpty() ? null : chatText(reason.strip());
    }

    /** The detail lines, one line each and neutralised; empty when the reason is not included. */
    List<String> details() {
        List<String> details = new ArrayList<>();
        if (!includeReason) {
            return details;
        }
        for (String detail : notification.getDetails()) {
            details.add(chatText(oneLine(detail)));
        }
        return details;
    }

    /** A user as shown in chat: the display name, or the id itself for the test button's sample. */
    private String name(String id) {
        return resolveNames ? displayName(id) : id;
    }

    // ------------------------------------------------------------------ neutralising user text (D-88 A2, A3)

    /**
     * User-controlled text made safe for the chat formats, before each platform's own escaping:
     * bidirectional controls removed ({@link #stripBidi}), then links, domains and addresses broken
     * ({@link #breakLinks}). Fixed plugin strings and the Jenkins link do not go through here.
     */
    static String chatText(String text) {
        return breakLinks(stripBidi(nullToEmpty(text)));
    }

    /**
     * D-88 A3: removes the bidirectional controls U+200E, U+200F, U+061C, U+202A..U+202E and
     * U+2066..U+2069, so user text cannot reorder itself or the text after it (a requester shown as
     * someone else). Right-to-left scripts still render through the implicit bidi algorithm.
     */
    static String stripBidi(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!isBidiControl(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }

    static boolean isBidiControl(char c) {
        return c == '\u200E' || c == '\u200F' || c == '\u061C'
                || (c >= '\u202A' && c <= '\u202E') || (c >= '\u2066' && c <= '\u2069');
    }

    /**
     * D-88 A2 (SPEC 13 criterion 4, "cannot produce a link"): a {@link #WORD_JOINER} is inserted
     * <ol>
     *   <li>between {@code :} and {@code //} of every {@code ://},</li>
     *   <li>after every {@code .} with a letter or digit right before it and a letter right after
     *       it ({@code evil.example}, {@code www.evil.example}; {@code 1.2} is left alone),</li>
     *   <li>after every {@code @} with a letter or digit right before and after it (an e-mail
     *       address).</li>
     * </ol>
     * "Letter" and "digit" are meant in the Unicode sense (categories L and N).
     * The joiner is invisible, so the text reads the same, but no client finds a URL, a bare domain
     * or an address in it. Neighbours are judged on the text as given.
     */
    static String breakLinks(String text) {
        StringBuilder out = new StringBuilder(text.length() + 8);
        int length = text.length();
        int i = 0;
        while (i < length) {
            int cp = text.codePointAt(i);
            int next = i + Character.charCount(cp);
            out.appendCodePoint(cp);
            int before = i > 0 ? text.codePointBefore(i) : -1;
            int after = next < length ? text.codePointAt(next) : -1;
            if (cp == ':' && text.startsWith("//", next)) {
                out.append(WORD_JOINER);
            } else if (cp == '.' && isLetterOrNumber(before) && after >= 0 && Character.isLetter(after)) {
                out.append(WORD_JOINER);
            } else if (cp == '@' && isLetterOrNumber(before) && isLetterOrNumber(after)) {
                out.append(WORD_JOINER);
            }
            i = next;
        }
        return out.toString();
    }

    /**
     * Every {@code <} followed by a {@link #WORD_JOINER}, the escaping of Slack's {@code plain_text}
     * and Teams' {@code TextRun}: no {@code <!...>}, {@code <@...>} or {@code <#...>} sequence for
     * Slack, and no {@code <at>} tag that Teams Workflows would turn into a real mention (Office 365
     * Connector issue #416).
     */
    static String breakAngles(String text) {
        return text == null ? "" : text.replace("<", "<" + WORD_JOINER);
    }

    /** A letter or any number (Unicode categories L and N); {@code false} for -1 (no character). */
    private static boolean isLetterOrNumber(int cp) {
        if (cp < 0) {
            return false;
        }
        int type = Character.getType(cp);
        return Character.isLetter(cp) || type == Character.DECIMAL_DIGIT_NUMBER
                || type == Character.LETTER_NUMBER || type == Character.OTHER_NUMBER;
    }

    /**
     * D-88 A8: {@code text} escaped for a platform and no longer than {@code max}. The cap is applied
     * to the text before escaping: when the escaped whole does not fit, the longest prefix whose
     * escaped form and a visible {@link #ELLIPSIS} fit is kept, so an escape sequence (an HTML
     * entity, a joiner after {@code <}) is never cut and a surrogate pair is never split.
     */
    static String cap(String text, int max, UnaryOperator<String> escape) {
        String source = nullToEmpty(text);
        String whole = escape.apply(source);
        if (whole.length() <= max) {
            return whole;
        }
        int low = 0;
        int high = source.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (escape.apply(prefix(source, mid)).length() + ELLIPSIS.length() <= max) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return escape.apply(prefix(source, low)) + ELLIPSIS;
    }

    /** The first {@code length} chars of {@code text}, one fewer when that would split a surrogate pair. */
    private static String prefix(String text, int length) {
        int end = length;
        if (end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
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
}
