package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import java.util.Locale;
import org.junit.jupiter.api.Test;

import static io.jenkins.plugins.batchcontrol.ChannelUxTest.CHANNEL_APPROVERS_CHANGED;
import static io.jenkins.plugins.batchcontrol.ChannelUxTest.CHANNEL_REQUEST_CREATED;
import static io.jenkins.plugins.batchcontrol.ChannelUxTest.MAIL_APPROVERS_CHANGED;
import static io.jenkins.plugins.batchcontrol.ChannelUxTest.MAIL_REQUEST_CREATED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit row (no Jenkins) of the D-88 UX follow-up UX-1 (spec-review-d88 m-2): channels are read by
 * several people and configured by an administrator, so they use their own event titles; the mail
 * keeps its second-person ones. Matrix row T-13-101 (note 391).
 *
 * <p>This is the only class that calls {@code NotificationEvent#getChannelTitle()}; the payload,
 * form and mail rows ({@link ChannelUxTest}) compare against the frozen texts, so they compile and
 * can be run before the method exists.
 *
 * <p>Written from the frozen UX follow-up contract (UX-1), docs/DESIGN-CHAT-NOTIFICATIONS.md
 * section 6 and docs/SPEC.md item 13; no src/main knowledge.
 */
public class ChannelEventTitleTest {

    /**
     * T-13-101: {@code getChannelTitle()} is "New request awaiting a decision" for REQUEST_CREATED,
     * "Request routed to new approvers" for APPROVERS_CHANGED and the mail's {@code getTitle()} for
     * every other event; no channel title speaks to "you". Guard: {@code getTitle()} still carries
     * the mail's second-person titles, so the two vocabularies differ exactly where UX-1 says.
     */
    @Test
    public void t_13_101_channelTitlesDoNotSpeakToTheReader() {
        assertEquals(CHANNEL_REQUEST_CREATED, NotificationEvent.REQUEST_CREATED.getChannelTitle(), "REQUEST_CREATED channel title");
        assertEquals(CHANNEL_APPROVERS_CHANGED, NotificationEvent.APPROVERS_CHANGED.getChannelTitle(), "APPROVERS_CHANGED channel title");
        for (NotificationEvent e : NotificationEvent.values()) {
            String channel = e.getChannelTitle();
            assertTrue(channel != null && !channel.isBlank(), e + ": a channel title is never blank");
            String lower = channel.toLowerCase(Locale.ROOT);
            assertFalse(lower.contains("your decision") || lower.contains("routed to you"),
                    e + ": a channel title must not address the reader as the approver: " + channel);
            if (e != NotificationEvent.REQUEST_CREATED && e != NotificationEvent.APPROVERS_CHANGED) {
                assertEquals(e.getTitle(), channel, e + ": every other event keeps the mail's title on channels");
            }
        }

        assertEquals(MAIL_REQUEST_CREATED, NotificationEvent.REQUEST_CREATED.getTitle(), "guard: the mail title is unchanged");
        assertEquals(MAIL_APPROVERS_CHANGED, NotificationEvent.APPROVERS_CHANGED.getTitle(), "guard: the mail title is unchanged");
        assertNotEquals(NotificationEvent.REQUEST_CREATED.getTitle(), NotificationEvent.REQUEST_CREATED.getChannelTitle(),
                "guard: the channel and mail titles of REQUEST_CREATED differ");
    }
}
