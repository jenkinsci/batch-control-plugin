package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.ops.export.ExportCategory;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.about;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.at;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.briefAll;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.casc;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.cascTargets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.changeControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.count;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.entity;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventId;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.only;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.op;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.pastRun;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.startingAt;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.stored;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.text;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.transition;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.yamlItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 14, third D-89 criterion: "a new target receives every retained record by default; with
 * a later start point it receives no record appended before that point and still receives the
 * current state of every open entity", and the seventh: a target "never applies its start point
 * again" (design section 9: the start point table, "Open entities are always sent", "Applied once",
 * and section 8 "A newly selected category starts at the target's current position"). Matrix rows
 * T-14-18 .. T-14-21 and T-14-24 (note 408). The restart half of "applied once" is T-14-22
 * (ExportRestartTest).
 *
 * <p>The past is written with the plugin clock fixed in an earlier month ({@code BatchClock}, SPEC
 * "no timer dependency"), before any target exists, so no cursor ever sees the clock move back:
 * three months ago ({@code M-3}) a run record, a job created with change control on (its CREATE
 * record), a request rejected and an incident left open; one month ago ({@code M-1}) a run record
 * and a rejected request; this month, before the target, a run record. The retention period is the
 * default (24 months), so every one of these months is retained however "retained" is read.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 8 and 9 and the
 * frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportStartPointTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private YearMonth m3;
    private YearMonth m1;
    private String oldRun;
    private String midRun;
    private String nowRun;
    private String oldClosed;
    private String midClosed;
    private Incident oldOpen;

    @BeforeAll
    public static void knobs() {
        CLASS_TUNABLES.fast();
    }

    @AfterAll
    public static void restoreKnobs() {
        CLASS_TUNABLES.restore();
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        receiver = new ExportFixtures.Receiver();
        ExportFixtures.secure(j);
        ChannelFixtures.secretText("sig", "export-signing-secret");
        m3 = thisMonth().minusMonths(3);
        m1 = thisMonth().minusMonths(1);
        changeControl(true);
        runControl(true);
        FreeStyleProject job = at(m3, () -> controlledJob(j, "sp-old-job"));
        oldRun = pastRun("sp-old-run", m3);
        oldClosed = at(m3, () -> {
            String id = runRequest(job, "closed three months ago");
            reject(id);
            return id;
        });
        oldOpen = at(m3, () -> ExportFixtures.failingBuild(j, "sp-old-failing", "left open"));
        midRun = pastRun("sp-mid-run", m1);
        midClosed = at(m1, () -> {
            String id = runRequest(job, "closed last month");
            reject(id);
            return id;
        });
        nowRun = build(j, "sp-now-run");
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
    }

    /**
     * T-14-18 (criterion 3, default start point): a target added with the defaults receives the
     * M-3, M-1 and current run records as APPEND events whose eventIds name their months, the M-3
     * CREATE record of {@code sp-old-job}, and every stored entity as a SNAPSHOT (both closed
     * requests and the open incident) with a {@code snapshot/...} eventId. Guard: a run made after
     * the target was added is delivered as well, as an ordinary APPEND.
     */
    @Test
    public void t_14_18_defaultTargetReceivesEveryRetainedRecord() throws Exception {
        String m = ChannelFixtures.marker("all");
        ChannelFixtures.secretText("hook", receiver.url(m));
        install(webhook("everything", "hook", "sig"));
        String after = build(j, "sp-after-run");
        receiver.awaitAcknowledged(m, "the run made after the target", run(after));
        awaitCaughtUp("everything");
        List<Map<String, Object>> events = receiver.acknowledged(m);
        String all = briefAll(events);

        assertAppendIn(events, oldRun, m3, all);
        assertAppendIn(events, midRun, m1, all);
        assertAppendIn(events, nowRun, thisMonth(), all);
        assertTrue(count(events, e -> "changeRecord".equals(entity(e)) && "CREATE".equals(text(ExportFixtures.data(e), "type"))
                && "sp-old-job".equals(text(ExportFixtures.data(e), "target"))
                && eventId(e).startsWith("changes/" + StoreDataFixtures.monthName(m3) + "/")) > 0,
                "the CREATE record of three months ago reaches a default target:" + all);
        assertSnapshot(events, "runRequest", oldClosed, all);
        assertSnapshot(events, "runRequest", midClosed, all);
        assertSnapshot(events, "incident", oldOpen.getId(), all);
        assertEquals("APPEND", op(events.stream().filter(run(after)).findFirst().orElseThrow()), "guard: a later run is an APPEND");
    }

    /**
     * T-14-19 (criterion 3, "from a month"): a target starting at M-1 receives the M-1 and current
     * run records, the request closed in M-1 (SNAPSHOT) and the incident left open in M-3 (open
     * entities are always sent), and never the M-3 run record, the M-3 CREATE record or the request
     * closed in M-3. Barrier: a run made after the target is acknowledged and the target is caught
     * up. Guard: a default twin on the same receiver receives the M-3 run record and the request
     * closed in M-3.
     */
    @Test
    public void t_14_19_fromMonthSkipsOlderRecordsButSendsOpenEntities() throws Exception {
        String mFrom = ChannelFixtures.marker("from");
        String mAll = ChannelFixtures.marker("twin");
        ChannelFixtures.secretText("from-hook", receiver.url(mFrom));
        ChannelFixtures.secretText("twin-hook", receiver.url(mAll));
        install(startingAt(webhook("from-month", "from-hook", "sig"), StartPoint.FROM_MONTH, StoreDataFixtures.monthName(m1)),
                webhook("twin", "twin-hook", "sig"));
        String after = build(j, "sp-after-run");
        receiver.awaitAcknowledged(mFrom, "the run made after the target", run(after));
        receiver.awaitAcknowledged(mAll, "twin: the run made after the target", run(after));
        awaitCaughtUp("from-month");
        awaitCaughtUp("twin");
        List<Map<String, Object>> events = receiver.sent(mFrom);
        String all = briefAll(events);

        assertAppendIn(receiver.acknowledged(mFrom), midRun, m1, all);
        assertAppendIn(receiver.acknowledged(mFrom), nowRun, thisMonth(), all);
        assertSnapshot(receiver.acknowledged(mFrom), "runRequest", midClosed, all);
        assertSnapshot(receiver.acknowledged(mFrom), "incident", oldOpen.getId(), all);
        assertEquals(0, count(events, run(oldRun)), "a target from M-1 never receives a run record of M-3:" + all);
        assertEquals(0, count(events, e -> eventId(e).startsWith("changes/" + StoreDataFixtures.monthName(m3) + "/")),
                "a target from M-1 never receives a change record of M-3:" + all);
        assertEquals(0, count(events, about("runRequest", oldClosed)), "a request closed before M-1 is not sent:" + all);

        List<Map<String, Object>> twin = receiver.acknowledged(mAll);
        assertTrue(count(twin, run(oldRun)) > 0, "guard: the default twin receives the M-3 run record:" + briefAll(twin));
        assertTrue(count(twin, about("runRequest", oldClosed)) > 0, "guard: the default twin receives the request closed in M-3");
    }

    /**
     * T-14-20 (criterion 3, "from now"): a target starting now receives the run made after it and
     * the incident left open in M-3 (SNAPSHOT), and none of the run records appended before it (M-3,
     * M-1 and this month) nor either closed request. Barrier as in T-14-19. Guard: the default twin
     * receives the run record of this month made before the targets.
     */
    @Test
    public void t_14_20_fromNowSendsOnlyNewRecordsAndOpenEntities() throws Exception {
        String mNow = ChannelFixtures.marker("now");
        String mAll = ChannelFixtures.marker("twin");
        ChannelFixtures.secretText("now-hook", receiver.url(mNow));
        ChannelFixtures.secretText("twin-hook", receiver.url(mAll));
        install(startingAt(webhook("from-now", "now-hook", "sig"), StartPoint.NOW, null), webhook("twin", "twin-hook", "sig"));
        String after = build(j, "sp-after-run");
        receiver.awaitAcknowledged(mNow, "the run made after the target", run(after));
        receiver.awaitAcknowledged(mAll, "twin: the run made after the target", run(after));
        awaitCaughtUp("from-now");
        awaitCaughtUp("twin");
        List<Map<String, Object>> events = receiver.sent(mNow);
        String all = briefAll(events);

        assertSnapshot(receiver.acknowledged(mNow), "incident", oldOpen.getId(), all);
        for (String before : new String[] {oldRun, midRun, nowRun}) {
            assertEquals(0, count(events, run(before)), "a target from now never receives " + before + ":" + all);
        }
        assertEquals(0, count(events, about("runRequest", oldClosed)) + count(events, about("runRequest", midClosed)),
                "a target from now receives no closed request:" + all);
        assertTrue(count(receiver.acknowledged(mAll), run(nowRun)) > 0, "guard: the default twin receives the earlier run of this month");
    }

    /**
     * T-14-21 (criterion 7 "never applies its start point again"; design section 9 "Applied once"):
     * a target from now and a default target are added and catch up. The receiver then answers 503
     * and a run is made; while it is unsent, the list is saved again three ways: through the API with
     * equal targets, by the administrator's unchanged save of the Batch Control page, and by JCasC
     * with the same two targets. After each the stored list is unchanged. The receiver then answers
     * 204: the target from now receives the run made while it was failing (a start point applied
     * again would have skipped it), and the default target has acknowledged the M-3 run record and
     * the snapshot of the request closed in M-3 exactly once (a start point applied again would have
     * sent them again). Guard: the target from now never receives the M-3 run record.
     */
    @Test
    public void t_14_21_laterSavesNeverApplyTheStartPointAgain() throws Exception {
        String mNow = ChannelFixtures.marker("now");
        String mAll = ChannelFixtures.marker("twin");
        ChannelFixtures.secretText("now-hook", receiver.url(mNow));
        ChannelFixtures.secretText("twin-hook", receiver.url(mAll));
        install(startingAt(webhook("from-now", "now-hook", "sig"), StartPoint.NOW, null), webhook("twin", "twin-hook", "sig"));
        String first = build(j, "sp-first-run");
        receiver.awaitAcknowledged(mNow, "the first run", run(first));
        receiver.awaitAcknowledged(mAll, "twin: the old run", run(oldRun));
        receiver.awaitAcknowledged(mAll, "twin: the first run", run(first));
        awaitCaughtUp("from-now");
        awaitCaughtUp("twin");
        List<String> before = stored();

        receiver.answer(503);
        String during = build(j, "sp-during-run");
        receiver.awaitDeliveries(mNow, receiver.to(mNow).size() + 1);

        install(startingAt(webhook("from-now", "now-hook", "sig"), StartPoint.NOW, null), webhook("twin", "twin-hook", "sig"));
        assertEquals(before, stored(), "premise: the API save kept the list");
        ChannelFixtures.assertSaved(ExportFixtures.crafted(j, "admin", null).answer, "premise: the administrator's unchanged save");
        assertEquals(before, stored(), "the administrator's unchanged page save keeps the list exactly");
        casc(cascTargets(yamlItem("webhook", "name", "from-now", "credentialsId", "now-hook", "signingCredentialsId", "sig",
                "startPoint", "NOW"), yamlItem("webhook", "name", "twin", "credentialsId", "twin-hook", "signingCredentialsId", "sig")));
        assertEquals(before, stored(), "a JCasC apply of the same targets keeps the list");

        receiver.answer(204);
        String last = build(j, "sp-last-run");
        receiver.awaitAcknowledged(mNow, "the run made while the target was failing", run(during));
        receiver.awaitAcknowledged(mNow, "the last run", run(last));
        receiver.awaitAcknowledged(mAll, "twin: the last run", run(last));
        awaitCaughtUp("from-now");
        awaitCaughtUp("twin");

        List<Map<String, Object>> twin = receiver.acknowledged(mAll);
        assertEquals(1, count(twin, run(oldRun)), "a later save must not send the default target's past again:" + briefAll(twin));
        assertEquals(1, count(twin, about("runRequest", oldClosed).and(e -> "SNAPSHOT".equals(op(e)))),
                "a later save must not run the snapshot pass again:" + briefAll(twin));
        assertEquals(0, count(receiver.sent(mNow), run(oldRun)), "guard: the target from now never receives the past");
    }

    /**
     * T-14-24 (design section 8: "A newly selected category starts at the target's current
     * position. Resend fills the past."): a target with [RUN] is caught up after a run; a request is
     * created (not sent: REQUEST is not selected). The target is saved with [RUN, REQUEST]; a request
     * created afterwards reaches it, the earlier one does not (barrier: a later run acknowledged and
     * caught up). Guard: a resend from this month then sends the earlier request.
     */
    @Test
    public void t_14_24_categoryAddedLaterStartsAtTheCurrentPosition() throws Exception {
        String m = ChannelFixtures.marker("cat");
        ChannelFixtures.secretText("hook", receiver.url(m));
        install(only(webhook("runs-first", "hook", "sig"), ExportCategory.RUN));
        String first = build(j, "sp-cat-run");
        FreeStyleProject job = j.jenkins.getItemByFullName("sp-old-job", FreeStyleProject.class);
        String earlier = runRequest(job, "made while REQUEST was not selected");
        String barrier = build(j, "sp-cat-barrier");
        receiver.awaitAcknowledged(m, "the barrier run", run(barrier));
        awaitCaughtUp("runs-first");
        assertTrue(count(receiver.acknowledged(m), run(first)) > 0, "premise: the RUN target received the run");

        install(only(webhook("runs-first", "hook", "sig"), ExportCategory.RUN, ExportCategory.REQUEST));
        String later = runRequest(job, "made after REQUEST was selected");
        String last = build(j, "sp-cat-last");
        receiver.awaitAcknowledged(m, "the request made after the category was added", transition("runRequest", later, "PENDING"));
        receiver.awaitAcknowledged(m, "the last run", run(last));
        awaitCaughtUp("runs-first");
        assertEquals(0, count(receiver.sent(m), about("runRequest", earlier)),
                "a newly selected category starts at the current position; the past waits for a resend:" + briefAll(receiver.sent(m)));

        WebResponse resend = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportResend",
                "target=runs-first&month=" + StoreDataFixtures.monthName(thisMonth()));
        assertTrue(resend.getStatusCode() < 400, "premise: the resend is accepted, got " + resend.getStatusCode());
        receiver.awaitAcknowledged(m, "guard: the resend fills the past", about("runRequest", earlier));
    }

    // ------------------------------------------------------------------ helpers

    private static void assertAppendIn(List<Map<String, Object>> events, String runId, YearMonth month, String all) {
        Predicate<Map<String, Object>> filter = run(runId);
        Map<String, Object> e = events.stream().filter(filter).findFirst().orElse(null);
        assertTrue(e != null, runId + " must reach the target:" + all);
        assertEquals("APPEND", op(e), runId + ": a stream record is an APPEND");
        assertTrue(eventId(e).startsWith("runs/" + StoreDataFixtures.monthName(month) + "/"),
                runId + ": the eventId names the month the record is stored in: " + eventId(e));
    }

    private static void assertSnapshot(List<Map<String, Object>> events, String entity, String key, String all) {
        Map<String, Object> e = events.stream().filter(about(entity, key).and(x -> "SNAPSHOT".equals(op(x)))).findFirst().orElse(null);
        assertTrue(e != null, entity + " " + key + " must reach the target as a SNAPSHOT:" + all);
        assertTrue(ExportFixtures.SNAPSHOT_EVENT_ID.matcher(eventId(e)).matches()
                && eventId(e).startsWith("snapshot/" + entity + "/" + key + "/"), "a snapshot's eventId: " + eventId(e));
    }
}
