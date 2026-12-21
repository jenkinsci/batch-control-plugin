package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.IncidentStatus;
import io.jenkins.plugins.batchcontrol.ops.IncidentService;
import io.jenkins.plugins.batchcontrol.ops.export.ExportRetentionHeldMonitor;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.about;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.acknowledgeIncident;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.at;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.data;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.failingBuild;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.resolveIncident;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.text;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.manageText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.pastRun;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.paused;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.retention;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.startingAt;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 14, sixth D-89 criterion: "retention does not delete a month or a closed entity that a
 * target has not acknowledged, and Manage Jenkins names the target that holds it" (design section
 * 10: no RETENTION record for a held month, a paused target keeps its hold, removing the target
 * releases it at the next retention run, a target never holds a month before its start point).
 * Matrix rows T-14-36 .. T-14-39 and T-14-63 (note 408); after spec-review-d89 (note 412), the
 * incident rows T-14-76 .. T-14-78 (SG-D89-02), the named closed-entity hold T-14-79 (SG-D89-11)
 * and the outbox month pruning T-14-92 (SG-D89-12).
 *
 * <p>The old month is three months ago ({@code M-3}). Targets are added while the retention period
 * is the default (24 months), so M-3 is a retained month however "retained" is read; the period is
 * then cut to one month and retention is run by hand ({@code RetentionPeriodicWork#doRun}), as
 * HistoryWebTest does. A target that has not acknowledged M-3 answers 503.
 *
 * <p>Written from docs/SPEC.md items 12 and 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 9 and 10
 * and the frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportRetentionHoldTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private YearMonth m3;
    private String oldRun;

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
        oldRun = pastRun("rh-old", m3);
        assertFalse(FileStore.get().listRunRecords(m3).isEmpty(), "premise: M-3 holds a run record");
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
    }

    /**
     * T-14-36: a default target that cannot deliver (503) holds M-3. Retention with a one-month
     * period keeps the M-3 run records and writes no RETENTION record naming M-3;
     * {@code heldMonths()} names the target for M-3, the target's status lists M-3,
     * {@code ExportRetentionHeldMonitor} is active and Manage Jenkins names the target and M-3. Once
     * the receiver answers 204 and the target is caught up, the next retention run deletes M-3 and
     * writes its RETENTION record (guard: the hold, not something else, kept the month).
     */
    @Test
    public void t_14_36_monthNotAcknowledgedIsHeldAndNamed() throws Exception {
        String m = ChannelFixtures.marker("hold");
        ChannelFixtures.secretText("hook", receiver.url(m));
        receiver.answer(503);
        install(webhook("holder", "hook", "sig"));
        awaitKind("holder", ExportStatus.Kind.NOT_DELIVERED);
        oneMonthRetention();
        retention();

        assertFalse(FileStore.get().listRunRecords(m3).isEmpty(), "a month a target has not acknowledged is not deleted");
        assertTrue(retentionRecordsNaming(m3).isEmpty(), "a held month gets no RETENTION record");
        assertHeldBy(m3, "holder");
        assertTrue(status("holder").getHeldMonths().contains(m3), "the status lists the held month: " + describe(status("holder")));
        assertTrue(ExtensionList.lookupSingleton(ExportRetentionHeldMonitor.class).isActivated(), "the retention-held monitor is active");
        String page = manageText(j);
        assertTrue(page.contains("holder") && page.contains(StoreDataFixtures.monthName(m3)),
                "Manage Jenkins names the target and the month it holds: " + page);

        receiver.answer(204);
        receiver.awaitAcknowledged(m, "the old run record", run(oldRun));
        awaitCaughtUp("holder");
        retention();
        assertTrue(FileStore.get().listRunRecords(m3).isEmpty(), "guard: once acknowledged, the month is deleted");
        assertFalse(retentionRecordsNaming(m3).isEmpty(), "guard: and its RETENTION record is written");
    }

    /**
     * T-14-37 (design section 10 "Closed entities"): with the plugin clock in M-3, a target that
     * answers 503 is added and a run request is created and rejected (its outbox lines are written
     * and not acknowledged). Back in the present, retention with a one-month period keeps the
     * request's file. Guard: once the receiver answers 204 and the target is caught up, the next
     * retention run deletes it, as RetentionClosedRequestsTest shows for a request with no target.
     */
    @Test
    public void t_14_37_closedEntityNotAcknowledgedIsKept() throws Exception {
        String m = ChannelFixtures.marker("entity");
        ChannelFixtures.secretText("hook", receiver.url(m));
        receiver.answer(503);
        runControl(true);
        String request = at(m3, () -> {
            install(webhook("entity-holder", "hook", "sig"));
            FreeStyleProject job = controlledJob(j, "rh-batch");
            String id = runRequest(job, "closed three months ago");
            reject(id);
            return id;
        });
        Path file = ExportFixtures.store().resolve("requests/run/" + request + ".xml");
        assertTrue(Files.isRegularFile(file), "premise (ARCHITECTURE 5): the request is stored at " + file);
        oneMonthRetention();
        retention();
        assertTrue(Files.isRegularFile(file), "a closed request whose last change a target has not acknowledged is kept");

        receiver.answer(204);
        receiver.awaitAcknowledged(m, "the rejection", ExportFixtures.transition("runRequest", request, "REJECTED"));
        awaitCaughtUp("entity-holder");
        retention();
        assertFalse(Files.exists(file), "guard: once acknowledged, retention deletes the closed request");
    }

    /**
     * T-14-38 (design section 10 "Releasing a hold"): a paused default target holds M-3: retention
     * keeps it and {@code heldMonths()} names the target. After the target is removed, the next
     * retention run deletes M-3 and writes its RETENTION record, and {@code heldMonths()} no longer
     * names M-3.
     */
    @Test
    public void t_14_38_pauseKeepsTheHoldAndRemovalReleasesIt() throws Exception {
        String m = ChannelFixtures.marker("pause");
        ChannelFixtures.secretText("hook", receiver.url(m));
        install(paused(webhook("sleeper", "hook", "sig")));
        assertEquals(ExportStatus.Kind.PAUSED, status("sleeper").getKind(), "premise: the target is paused");
        oneMonthRetention();
        retention();
        assertFalse(FileStore.get().listRunRecords(m3).isEmpty(), "a paused target keeps holding retention");
        assertHeldBy(m3, "sleeper");
        assertTrue(receiver.to(m).isEmpty(), "premise: a paused target sends nothing");

        install();
        retention();
        assertTrue(FileStore.get().listRunRecords(m3).isEmpty(), "removing the target releases its hold at the next retention run");
        assertFalse(retentionRecordsNaming(m3).isEmpty(), "the released month gets its RETENTION record");
        assertFalse(RecordExporter.get().heldMonths().containsKey(m3), "no target holds M-3 any more: " + RecordExporter.get().heldMonths());
    }

    /**
     * T-14-39 (design section 10: "A target never holds a month before its start point"): a target
     * from now that cannot deliver (503) does not hold M-3: retention deletes it and writes its
     * RETENTION record, and {@code heldMonths()} does not name M-3. Guard: T-14-36's default target
     * holds the same month.
     */
    @Test
    public void t_14_39_targetNeverHoldsAMonthBeforeItsStartPoint() throws Exception {
        String m = ChannelFixtures.marker("now");
        ChannelFixtures.secretText("hook", receiver.url(m));
        receiver.answer(503);
        install(startingAt(webhook("from-now", "hook", "sig"), StartPoint.NOW, null));
        oneMonthRetention();
        retention();
        assertTrue(FileStore.get().listRunRecords(m3).isEmpty(), "a target from now does not hold an earlier month");
        assertFalse(retentionRecordsNaming(m3).isEmpty(), "the month gets its RETENTION record");
        assertFalse(RecordExporter.get().heldMonths().containsKey(m3), "heldMonths() does not name M-3");
    }

    /**
     * T-14-63 (criterion 6, "a closed entity that a target has not acknowledged"): a request closed
     * in M-3 before any target exists has no outbox line; a default target added afterwards owes it
     * as a SNAPSHOT and cannot deliver (503). Retention with a one-month period keeps the request's
     * file. Guard: once the snapshot is acknowledged and the target is caught up, retention deletes
     * it. (Design section 10 states the rule for outbox lines; SPEC states it for every closed
     * entity a target has not acknowledged, note 408.)
     */
    @Test
    public void t_14_63_closedEntityOwedAsASnapshotIsKept() throws Exception {
        String m = ChannelFixtures.marker("snap");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true);
        String request = at(m3, () -> {
            FreeStyleProject job = controlledJob(j, "rh-snap-batch");
            String id = runRequest(job, "closed before any target");
            reject(id);
            return id;
        });
        Path file = ExportFixtures.store().resolve("requests/run/" + request + ".xml");
        assertTrue(Files.isRegularFile(file), "premise: the request is stored at " + file);
        receiver.answer(503);
        install(webhook("snapshot-holder", "hook", "sig"));
        awaitKind("snapshot-holder", ExportStatus.Kind.NOT_DELIVERED);
        oneMonthRetention();
        retention();
        assertTrue(Files.isRegularFile(file), "a closed request a target has not acknowledged (owed as a snapshot) is kept");

        receiver.answer(204);
        receiver.awaitAcknowledged(m, "the request's snapshot", about("runRequest", request));
        awaitCaughtUp("snapshot-holder");
        retention();
        assertFalse(Files.exists(file), "guard: once acknowledged, retention deletes the closed request");
    }

    // ================================================================== note 412 (spec-review-d89)

    /**
     * T-14-76 (criterion 6; design section 10 "Incidents" as amended in 2d09e8f7; spec-review-d89
     * SG-D89-02 (i)): before any target, an incident is opened and acknowledged in M-3 (stored in
     * M-3) and resolved in M-2. A target from month M-2, whose receiver answers 503, owes it as a
     * snapshot (design 9: closed entities whose last activity is in M or later); its snapshot pass
     * has not finished (premise). Retention with a one-month period keeps the incident (its file and
     * M-3's index), writes no RETENTION record for M-3, and {@code heldMonths()} names the target for
     * M-3. Once the receiver answers 204 the target receives the incident as a SNAPSHOT with status
     * RESOLVED. Guard: once the target is caught up, retention deletes the incident with its month.
     */
    @Test
    public void t_14_76_incidentOwedToAPendingSnapshotPassKeepsItsMonth() throws Exception {
        YearMonth m2 = thisMonth().minusMonths(2);
        String m = ChannelFixtures.marker("owed");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // incidents are opened only while run control is on (note 408 (e))
        String id = at(m3, () -> failingBuild(j, "rh-owed", "owed to a pending pass").getId());
        at(m3, () -> {
            acknowledgeIncident(id);
            return null;
        });
        at(m2, () -> {
            resolveIncident(id);
            return null;
        });
        assertIncidentStored(id, m3, IncidentStatus.RESOLVED, "premise");

        receiver.answer(503);
        install(startingAt(webhook("owed-from", "hook", "sig"), StartPoint.FROM_MONTH, StoreDataFixtures.monthName(m2)));
        awaitKind("owed-from", ExportStatus.Kind.NOT_DELIVERED);
        assertFalse(status("owed-from").isCaughtUp(), "premise: the target's snapshot pass has not finished: " + describe(status("owed-from")));
        oneMonthRetention();
        retention();

        assertIncidentStored(id, m3, IncidentStatus.RESOLVED,
                "an incident a pending snapshot pass still owes is not deleted with its month (SG-D89-02 (i))");
        assertTrue(retentionRecordsNaming(m3).isEmpty(), "a month held for an incident gets no RETENTION record");
        assertHeldBy(m3, "owed-from");

        receiver.answer(204);
        Map<String, Object> e = receiver.awaitAcknowledged(m, "the incident the pass owes", about("incident", id));
        assertEquals("SNAPSHOT", ExportFixtures.op(e), "a closed incident from before the target is sent as a snapshot: " + e);
        assertEquals("RESOLVED", text(data(e), "status"), "the snapshot carries the current status: " + e);
        awaitCaughtUp("owed-from");
        retention();
        assertFalse(Files.exists(ExportFixtures.incidentFile(id)), "guard: once the pass is done, retention deletes the incident with its month");
    }

    /**
     * T-14-77 (criterion 6; design section 10 "Incidents": "a month is also held while it holds an
     * incident whose last outbox line some target has not acknowledged"; SG-D89-02 (ii)): an
     * incident is opened in M-3 before any target. A default target delivers everything (the M-3
     * run records, change records and the incident's snapshot; caught up, premise). The receiver
     * then answers 503 and the incident is acknowledged and resolved now (two outbox lines of this
     * month, not acknowledged). Retention with a one-month period keeps the incident, writes no
     * RETENTION record for M-3, and {@code heldMonths()} names the target for M-3. Once the receiver
     * answers 204 the resolution is acknowledged; when the target is caught up the next retention run
     * deletes M-3 with the incident and writes its RETENTION record (guard). The no-target twin is
     * T-14-78.
     */
    @Test
    public void t_14_77_incidentWithAnUnacknowledgedLastLineKeepsItsMonth() throws Exception {
        String m = ChannelFixtures.marker("unacked");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // incidents are opened only while run control is on (note 408 (e))
        String id = at(m3, () -> failingBuild(j, "rh-unacked", "resolved while the target is down").getId());
        String now = ExportFixtures.build(j, "rh-unacked-now");
        install(webhook("unacked", "hook", "sig"));
        receiver.awaitAcknowledged(m, "premise: the incident's snapshot", about("incident", id));
        receiver.awaitAcknowledged(m, "premise: this month's run", run(now));
        awaitCaughtUp("unacked");

        receiver.answer(503);
        acknowledgeIncident(id);
        resolveIncident(id);
        assertIncidentStored(id, m3, IncidentStatus.RESOLVED, "premise");
        receiver.awaitDeliveries(m, receiver.to(m).size() + 1);
        awaitKind("unacked", ExportStatus.Kind.NOT_DELIVERED);
        oneMonthRetention();
        retention();

        assertIncidentStored(id, m3, IncidentStatus.RESOLVED,
                "an incident whose last outbox line a target has not acknowledged keeps its month (SG-D89-02 (ii))");
        assertTrue(retentionRecordsNaming(m3).isEmpty(), "a held month gets no RETENTION record");
        assertHeldBy(m3, "unacked");

        receiver.answer(204);
        receiver.awaitAcknowledged(m, "the resolution", ExportFixtures.transition("incident", id, "RESOLVED"));
        awaitCaughtUp("unacked");
        retention();
        assertFalse(Files.exists(ExportFixtures.incidentFile(id)), "guard: once acknowledged, the month and its incident are deleted");
        assertFalse(retentionRecordsNaming(m3).isEmpty(), "guard: and M-3 gets its RETENTION record");
    }

    /**
     * T-14-78 (the no-target twin of T-14-76 and T-14-77; CLAUDE.md "A new feature does not change
     * existing Jenkins behaviour while the global switch is off"; SPEC 12 retention): with no target,
     * an incident opened in M-3 and resolved now is deleted with M-3 by retention with a one-month
     * period, as before D-89: its file is gone, M-3's index no longer lists it, M-3 gets its
     * RETENTION record, and {@code heldMonths()} is empty.
     */
    @Test
    public void t_14_78_withoutTargetAnIncidentMonthIsDeletedAsBefore() throws Exception {
        runControl(true); // incidents are opened only while run control is on (note 408 (e))
        String id = at(m3, () -> failingBuild(j, "rh-plain", "no target at all").getId());
        acknowledgeIncident(id);
        resolveIncident(id);
        assertIncidentStored(id, m3, IncidentStatus.RESOLVED, "premise");
        assertTrue(BatchControlGlobalConfiguration.get().getExportTargets().isEmpty(), "premise: no target");
        oneMonthRetention();
        retention();

        assertFalse(Files.exists(ExportFixtures.incidentFile(id)), "with no target, retention deletes the incident with its month");
        assertTrue(IncidentService.get().list(m3).stream().noneMatch(i -> id.equals(i.getId())), "M-3's index no longer lists it");
        assertFalse(retentionRecordsNaming(m3).isEmpty(), "M-3 gets its RETENTION record");
        assertTrue(RecordExporter.get().heldMonths().isEmpty(), "no target, no hold: " + RecordExporter.get().heldMonths());
    }

    /**
     * T-14-79 (criterion 6 "and Manage Jenkins names the target that holds it"; design section 10
     * as amended: "Manage Jenkins names the target for every hold, including a closed entity held
     * while no month is"; SG-D89-11; contract section 11 {@code heldEntities()}): a run request is
     * created and rejected in M-3 before any target. A target from month M-1, whose receiver answers
     * 503, has a snapshot pass that has not finished, so retention deletes no closed entity (design
     * 10), but it holds no month before M-1. Retention with a one-month period: premise, no month
     * beyond the period is held (M-3's run records are deleted, M-3 gets its RETENTION record, and
     * {@code heldMonths()} names the target for no month before M-1; SG-D89-11's case, note 412).
     * Then the request's file is kept, {@code heldEntities()} maps
     * the target to 1, {@code ExportRetentionHeldMonitor} is active and Manage Jenkins names the
     * target. Guard: once the target is caught up, retention deletes the request,
     * {@code heldEntities()} no longer names the target and the monitor is off.
     */
    @Test
    public void t_14_79_closedEntityHeldWithoutAMonthIsNamed() throws Exception {
        YearMonth m1 = thisMonth().minusMonths(1);
        String m = ChannelFixtures.marker("entityonly");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true);
        FreeStyleProject job = controlledJob(j, "rh-entity-only");
        String request = at(m3, () -> {
            String id = runRequest(job, "closed three months ago, before any target");
            reject(id);
            return id;
        });
        Path file = ExportFixtures.store().resolve("requests/run/" + request + ".xml");
        assertTrue(Files.isRegularFile(file), "premise (ARCHITECTURE 5): the request is stored at " + file);

        receiver.answer(503);
        install(startingAt(webhook("entity-only", "hook", "sig"), StartPoint.FROM_MONTH, StoreDataFixtures.monthName(m1)));
        awaitKind("entity-only", ExportStatus.Kind.NOT_DELIVERED);
        assertFalse(status("entity-only").isCaughtUp(), "premise: the snapshot pass has not finished");
        oneMonthRetention();
        retention();
        assertTrue(FileStore.get().listRunRecords(m3).isEmpty(), "premise: M-3 is not held (it is before the start point)");
        assertFalse(retentionRecordsNaming(m3).isEmpty(), "premise: M-3 got its RETENTION record");
        // SG-D89-11's case is "no month beyond the period is held"; a month retention keeps anyway (this month) is not one
        assertTrue(RecordExporter.get().heldMonths().entrySet().stream()
                        .noneMatch(e -> e.getKey().isBefore(m1) && e.getValue().contains("entity-only")),
                "premise: the target holds no month beyond the retention period: " + RecordExporter.get().heldMonths());

        assertTrue(Files.isRegularFile(file), "a closed request is kept while a snapshot pass is pending (design 10)");
        Map<String, Integer> held = ExportFixtures.heldEntities();
        assertEquals(Integer.valueOf(1), held.get("entity-only"), "heldEntities() counts the closed entity held for the target: " + held);
        ExportRetentionHeldMonitor monitor = ExtensionList.lookupSingleton(ExportRetentionHeldMonitor.class);
        assertTrue(monitor.isActivated(), "a closed entity held while no month is held activates the retention-held monitor");
        String page = manageText(j);
        assertTrue(page.contains("entity-only"), "Manage Jenkins names the target that holds the closed entity: " + page);

        receiver.answer(204);
        awaitCaughtUp("entity-only");
        retention();
        assertFalse(Files.exists(file), "guard: once the pass is done, retention deletes the closed request");
        assertFalse(ExportFixtures.heldEntities().containsKey("entity-only"), "guard: heldEntities() no longer names the target: "
                + ExportFixtures.heldEntities());
        assertFalse(monitor.isActivated(), "guard: with nothing held the monitor is off");
    }

    /**
     * T-14-92 (design section 10 "The outbox's own months are deleted once every target has passed
     * them and they are older than the retention period"; spec-review-d89 SG-D89-12): with the
     * plugin clock in M-3, a target that answers 503 is added and a request is created and rejected,
     * so the outbox has an M-3 file (premise); in this month another request is created and
     * rejected (this month's outbox file, premise). Retention with a one-month period keeps the M-3
     * outbox file while the target has not passed it. Once the target is caught up, the next
     * retention run deletes it. Guard: this month's outbox file stays.
     */
    @Test
    public void t_14_92_outboxMonthIsDeletedOnceEveryTargetPassedIt() throws Exception {
        String m = ChannelFixtures.marker("outbox");
        ChannelFixtures.secretText("hook", receiver.url(m));
        receiver.answer(503);
        runControl(true);
        String old = at(m3, () -> {
            install(webhook("outbox-reader", "hook", "sig"));
            FreeStyleProject job = controlledJob(j, "rh-outbox-old");
            String id = runRequest(job, "outbox line three months ago");
            reject(id);
            return id;
        });
        Path oldOutbox = ExportFixtures.outbox(m3);
        assertTrue(Files.isRegularFile(oldOutbox), "premise (design 4): the outbox has an M-3 file at " + oldOutbox);
        String current = runRequest(controlledJob(j, "rh-outbox-now"), "outbox line this month");
        reject(current);
        Path currentOutbox = ExportFixtures.outbox(thisMonth());
        assertTrue(Files.isRegularFile(currentOutbox), "premise: this month's outbox file exists at " + currentOutbox);
        oneMonthRetention();
        retention();
        assertTrue(Files.isRegularFile(oldOutbox), "an outbox month a target has not passed is kept");

        receiver.answer(204);
        receiver.awaitAcknowledged(m, "the M-3 rejection", ExportFixtures.transition("runRequest", old, "REJECTED"));
        receiver.awaitAcknowledged(m, "this month's rejection", ExportFixtures.transition("runRequest", current, "REJECTED"));
        awaitCaughtUp("outbox-reader");
        retention();
        assertFalse(Files.exists(oldOutbox), "once every target has passed it, retention deletes the M-3 outbox month");
        assertTrue(Files.isRegularFile(currentOutbox), "guard: this month's outbox file stays");
    }

    // ------------------------------------------------------------------ helpers

    /** The incident is stored: its file exists, {@code month}'s index lists it, and it has {@code status}. */
    private static void assertIncidentStored(String id, YearMonth month, IncidentStatus status, String what) {
        assertTrue(Files.isRegularFile(ExportFixtures.incidentFile(id)), what + ": the incident file exists at "
                + ExportFixtures.incidentFile(id));
        assertTrue(IncidentService.get().list(month).stream().anyMatch(i -> id.equals(i.getId())),
                what + ": the incident is in " + month + "'s index");
        assertEquals(status, IncidentService.get().load(id).getStatus(), what + ": the incident is " + status);
    }

    private static void oneMonthRetention() throws Exception {
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRetentionMonths(1);
        cfg.save();
    }

    private static void assertHeldBy(YearMonth month, String target) {
        List<String> holders = RecordExporter.get().heldMonths().get(month);
        assertTrue(holders != null && holders.contains(target), "heldMonths() names " + target + " for " + month + ": "
                + RecordExporter.get().heldMonths());
    }

    /** RETENTION records of this month that name {@code month}. */
    private static List<ChangeRecord> retentionRecordsNaming(YearMonth month) {
        String name = StoreDataFixtures.monthName(month);
        return FileStore.get().listChangeRecords(thisMonth()).stream()
                .filter(r -> r.getType() != null && "RETENTION".equals(r.getType().name()))
                .filter(r -> (r.getTarget() + " " + r.getDetail()).contains(name) || (r.getTarget() + " " + r.getDetail()).contains(month.toString()))
                .collect(Collectors.toList());
    }
}
