package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.ops.export.ExportRetentionHeldMonitor;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.List;
import java.util.stream.Collectors;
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
 * Matrix rows T-14-36 .. T-14-39 and T-14-63 (note 408).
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

    // ------------------------------------------------------------------ helpers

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
