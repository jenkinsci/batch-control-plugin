package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.IncidentStatus;
import io.jenkins.plugins.batchcontrol.ops.IncidentService;
import io.jenkins.plugins.batchcontrol.ops.export.ExportPositionLostMonitor;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.briefAll;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.count;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventId;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.from;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.linesWithOffsets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.manageText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.pastRun;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.recordText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.recovered;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.startingAt;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.text;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.transition;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What survives a restart (SPEC item 14, D-89 criteria 1 "across restarts", 7 "a configured target
 * whose cursor is missing or no longer matches its files sends again from the oldest retained month,
 * never applies its start point again, skips nothing and holds retention meanwhile, and Manage
 * Jenkins says so. A different record at a position used before gets a different eventId"; design
 * sections 4, 5 "Crash window", 7 "Shutdown and start" and 9 "A lost cursor"). Matrix rows T-14-07,
 * T-14-08, T-14-22 and T-14-41 .. T-14-44 (note 408), and T-14-68 (a rename that changes only the
 * letter case keeps the position, security-42 S-42-03; note 410); after spec-review-d89 (note 412),
 * T-14-83 (a transition after a period without target, across a restart; SG-D89-07) and T-14-88 (a
 * crash between an acknowledgement and the cursor write; SG-D89-12).
 *
 * <p>Each row runs two or more sessions of one {@code JENKINS_HOME} ({@link JenkinsSessionExtension});
 * the webhook receiver lives in the test, so its port and its record of acknowledged batches span
 * the restarts. Files are changed only between sessions, while no Jenkins runs. The rows about a
 * mismatched cursor keep every record in the current month, so "the oldest retained month" (SPEC)
 * and "the beginning of the cursor's month" (design section 9) are the same month (note 408).
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 4-10 and the
 * frozen D-89 contract; no src/main knowledge.
 */
public class ExportRestartTest {

    static final String CASC_PROPERTY = "casc.jenkins.config";

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    @RegisterExtension
    final JenkinsSessionExtension session = new JenkinsSessionExtension();

    @TempDir
    Path tmp;

    private ExportFixtures.Receiver receiver;

    @BeforeAll
    public static void knobs() {
        CLASS_TUNABLES.fast();
    }

    @AfterAll
    public static void restoreKnobs() {
        CLASS_TUNABLES.restore();
    }

    @BeforeEach
    public void startReceiver() throws Exception {
        receiver = new ExportFixtures.Receiver();
    }

    @AfterEach
    public void stopReceiver() {
        if (receiver != null) {
            receiver.close();
        }
    }

    /**
     * T-14-07 (criterion 1 "across restarts"; design section 7 "Shutdown and start"): session 1
     * delivers a run and a request (acknowledged), then the receiver answers 503 while a second run
     * and the request's rejection are made. Session 2: the receiver answers 204; the second run, the
     * rejection and a third run made after the restart are acknowledged; every event the receiver
     * acknowledged over both sessions has its own eventId (nothing acknowledged before the restart is
     * sent again), and none is {@code recovered} (a clean restart needs no reconciliation). Guard:
     * the first run was acknowledged in session 1.
     */
    @Test
    public void t_14_07_restartLosesAndDuplicatesNothing() throws Throwable {
        String m = ChannelFixtures.marker("restart");
        AtomicReference<String> request = new AtomicReference<>();
        session.then(r -> {
            setUpSession(r);
            credentials(m);
            install(webhook("survivor", "hook", "sig"));
            runControl(true);
            String first = build(r, "rs-run");
            FreeStyleProject job = controlledJob(r, "rs-batch");
            request.set(runRequest(job, "across the restart"));
            receiver.awaitAcknowledged(m, "guard: the first run", run(first));
            receiver.awaitAcknowledged(m, "the request", transition("runRequest", request.get(), "PENDING"));
            awaitCaughtUp("survivor");

            receiver.answer(503);
            build(r, "rs-run");
            reject(request.get());
            receiver.awaitDeliveries(m, receiver.to(m).size() + 1);
        });
        receiver.answer(204);
        session.then(r -> {
            setUpSession(r);
            String third = build(r, "rs-run");
            receiver.awaitAcknowledged(m, "the run unsent at the restart", run("rs-run#2"));
            receiver.awaitAcknowledged(m, "the rejection unsent at the restart", transition("runRequest", request.get(), "REJECTED"));
            receiver.awaitAcknowledged(m, "the run after the restart", run(third));
            awaitCaughtUp("survivor");
            List<Map<String, Object>> events = receiver.acknowledged(m);
            List<String> ids = events.stream().map(ExportFixtures::eventId).collect(Collectors.toList());
            assertEquals(ids.size(), new HashSet<>(ids).size(), "a restart sends nothing acknowledged again:" + briefAll(events));
            assertEquals(0, count(events, ExportFixtures::recovered), "a clean restart makes no recovered event:" + briefAll(events));
        });
    }

    /**
     * T-14-08 (design section 5 "Crash window"): session 1 delivers a request's creation; the
     * receiver then answers 503 and the request is rejected, which appends a line to the outbox.
     * Between the sessions that last outbox line is removed (a crash between the entity file move
     * and the outbox append). Session 2 (receiver 204): the target receives the rejection as an
     * UPSERT with {@code recovered: true} and the transition PENDING to REJECTED. Guard: the
     * creation event carries no {@code recovered}, and the request's stored status is REJECTED.
     */
    @Test
    public void t_14_08_missingLastOutboxLineIsRecoveredAtStartup() throws Throwable {
        String m = ChannelFixtures.marker("crash");
        AtomicReference<String> request = new AtomicReference<>();
        AtomicReference<Path> outbox = new AtomicReference<>();
        AtomicReference<Long> cut = new AtomicReference<>();
        session.then(r -> {
            setUpSession(r);
            credentials(m);
            install(webhook("crash-target", "hook", "sig"));
            runControl(true);
            FreeStyleProject job = controlledJob(r, "cw-batch");
            request.set(runRequest(job, "crash window"));
            receiver.awaitAcknowledged(m, "the creation", transition("runRequest", request.get(), "PENDING"));
            awaitCaughtUp("crash-target");
            outbox.set(ExportFixtures.outbox(thisMonth()));
            cut.set(Files.size(outbox.get()));

            receiver.answer(503);
            reject(request.get());
            assertTrue(Files.size(outbox.get()) > cut.get(), "premise: the rejection appended a line to the outbox");
        });
        byte[] bytes = Files.readAllBytes(outbox.get());
        String removed = new String(bytes, cut.get().intValue(), bytes.length - cut.get().intValue(), StandardCharsets.UTF_8);
        assertTrue(removed.contains(request.get()) && removed.indexOf('\n') == removed.length() - 1,
                "premise: exactly the rejection's line is removed: " + removed);
        Files.write(outbox.get(), java.util.Arrays.copyOf(bytes, cut.get().intValue()));
        receiver.answer(204);
        session.then(r -> {
            setUpSession(r);
            Map<String, Object> e = receiver.awaitAcknowledged(m, "the recovered rejection",
                    transition("runRequest", request.get(), "REJECTED"));
            assertTrue(recovered(e), "an event made by reconciliation carries recovered: true: " + e);
            assertEquals("PENDING", from(e), "the transition starts at the last exported status");
            assertEquals("UPSERT", ExportFixtures.op(e), "a recovered change is an UPSERT");
            Map<String, Object> created = receiver.acknowledged(m).stream()
                    .filter(transition("runRequest", request.get(), "PENDING")).findFirst().orElseThrow();
            assertFalse(created.containsKey("recovered") && recovered(created), "guard: an ordinary event is not recovered");
            assertEquals("REJECTED", RunRequestService.get().load(request.get()).getStatus().name(), "guard: the rejection was stored");
        });
    }

    /**
     * T-14-22 (design section 9 "Applied once": "A save that keeps an existing target, a JCasC apply
     * at startup among them, never applies it again"): session 1 adds a target from now (pending
     * timeout 50), delivers a run, and then, with the receiver answering 503, makes a second run.
     * Session 2 starts with {@code casc.jenkins.config} naming a YAML with the same target (start
     * point NOW) and a pending timeout of 49. Premise: the timeout is 49 (the YAML was applied).
     * With the receiver answering 204 the second run is acknowledged (a start point applied again at
     * startup would have skipped it). Guard: a run made before the target in session 1 is never sent.
     */
    @Test
    public void t_14_22_jcascAtStartupNeverAppliesTheStartPointAgain() throws Throwable {
        String m = ChannelFixtures.marker("casc");
        Path yaml = tmp.resolve("export-casc.yaml");
        session.then(r -> {
            setUpSession(r);
            credentials(m);
            BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
            cfg.setPendingTimeoutHours(50);
            cfg.save();
            runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            String before = build(r, "jc-before");
            install(startingAt(webhook("startup", "hook", "sig"), StartPoint.NOW, null));
            String first = build(r, "jc-run");
            receiver.awaitAcknowledged(m, "the first run", run(first));
            awaitCaughtUp("startup");
            receiver.answer(503);
            build(r, "jc-run");
            receiver.awaitDeliveries(m, receiver.to(m).size() + 1);
            assertEquals(0, count(receiver.sent(m), run(before)), "premise: a target from now skipped the earlier run");
        });
        Files.writeString(yaml, "unclassified:\n  batchControl:\n    pendingTimeoutHours: 49\n    exportTargets:\n"
                + ExportFixtures.yamlItem("webhook", "name", "startup", "credentialsId", "hook", "signingCredentialsId", "sig",
                        "startPoint", "NOW"), StandardCharsets.UTF_8);
        receiver.answer(204);
        String previous = System.getProperty(CASC_PROPERTY);
        System.setProperty(CASC_PROPERTY, yaml.toString());
        try {
            session.then(r -> {
                assertEquals(49, BatchControlGlobalConfiguration.get().getPendingTimeoutHours(),
                        "premise: JCasC applied the YAML at startup");
                setUpSession(r);
                receiver.awaitAcknowledged(m, "the run made while the target was failing", run("jc-run#2"));
                awaitCaughtUp("startup");
                assertEquals(0, count(receiver.sent(m), run("jc-before#1")), "guard: the run made before the target is never sent");
            });
        } finally {
            if (previous == null) {
                System.clearProperty(CASC_PROPERTY);
            } else {
                System.setProperty(CASC_PROPERTY, previous);
            }
        }
    }

    /**
     * T-14-41 (criterion 7, a missing cursor; design section 9 "A lost cursor"): session 1 appends a
     * run record three months ago, then adds a target from now, which delivers a later run and never
     * the old one (premise). Between the sessions the target's cursor file is deleted. Session 2,
     * receiver answering 503: the status names the month it sends from again
     * ({@code getPositionLostFrom()} = M-3), {@code ExportPositionLostMonitor} is active and Manage
     * Jenkins names the target and M-3; with the retention period then cut to one month, retention
     * keeps M-3 and {@code heldMonths()} names the target for it ("holds retention meanwhile"). With
     * the receiver answering 204, the old run record and the later run are acknowledged (nothing
     * skipped; the start point "now" was not applied again), and no CONFIG_CHANGE names the target
     * beyond the one that added it. Guard: once caught up, retention deletes M-3.
     */
    @Test
    public void t_14_41_missingCursorSendsAgainFromTheOldestRetainedMonth() throws Throwable {
        lostPosition("lost-target", "missing", cursor -> Files.delete(cursor));
    }

    /**
     * T-14-44 (criterion 7, an unreadable cursor): as T-14-41, with the cursor file overwritten by
     * text that is not a cursor instead of deleted.
     */
    @Test
    public void t_14_44_unreadableCursorIsALostPosition() throws Throwable {
        lostPosition("garbled-target", "unreadable",
                cursor -> Files.writeString(cursor, "<<< not a cursor >>>", StandardCharsets.UTF_8));
    }

    /**
     * T-14-42 (criterion 7, a cursor that no longer matches: the file is shorter than the offset;
     * design section 9): session 1 delivers three runs. Between the sessions {@code runs/<month>.jsonl}
     * is cut back to its first line (a backup restored). Session 2 with the receiver answering 503:
     * the position-lost monitor is active and the status names this month; with 204, a run made
     * after the restart, whose line now starts where the second run's did, is acknowledged with an
     * eventId other than the second run's (never dropped as a duplicate). Guard: the first line's
     * run is acknowledged again with its old eventId (same line, same id).
     */
    @Test
    public void t_14_42_fileShorterThanTheCursorIsSentAgainFromItsMonth() throws Throwable {
        String m = ChannelFixtures.marker("short");
        AtomicReference<Path> runs = new AtomicReference<>();
        Map<String, String> ids = new LinkedHashMap<>();
        session.then(r -> {
            setUpSession(r);
            credentials(m);
            install(webhook("short-target", "hook", "sig"));
            runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            for (String job : new String[] {"sh-a", "sh-b", "sh-c"}) {
                String id = build(r, job);
                ids.put(id, eventId(receiver.awaitAcknowledged(m, job, run(id))));
            }
            awaitCaughtUp("short-target");
            runs.set(ExportFixtures.runs(thisMonth()));
        });
        LinkedHashMap<Long, String> lines = linesWithOffsets(runs.get());
        long second = new ArrayList<>(lines.keySet()).get(1);
        assertTrue(lines.get(0L).contains("sh-a#1") && lines.get(second).contains("sh-b#1"), "premise: the runs file holds the three runs");
        Files.write(runs.get(), java.util.Arrays.copyOf(Files.readAllBytes(runs.get()), (int) second));
        receiver.answer(503);
        session.then(r -> {
            setUpSession(r);
            awaitPositionLost("short-target", thisMonth(), r);
            receiver.answer(204);
            int before = (int) count(receiver.acknowledged(m), run("sh-a#1"));
            String fresh = build(r, "sh-fresh");
            Map<String, Object> e = receiver.awaitAcknowledged(m, "the run written over the old position", run(fresh));
            assertTrue(eventId(e).startsWith("runs/" + StoreDataFixtures.monthName(thisMonth()) + "/" + String.format(java.util.Locale.ROOT, "%012d", second)),
                    "premise: the new run's line starts where the second run's did: " + eventId(e));
            assertNotEquals(ids.get("sh-b#1"), eventId(e), "a different record at a reused position gets a different eventId");
            eventually("guard: the first line is sent again", () -> count(receiver.acknowledged(m), run("sh-a#1")) > before);
            assertTrue(receiver.acknowledged(m).stream().filter(run("sh-a#1")).allMatch(x -> ids.get("sh-a#1").equals(eventId(x))),
                    "guard: the same line keeps its eventId");
        });
    }

    /**
     * T-14-43 (criterion 7: "A different record at a position used before gets a different eventId,
     * so it is never dropped as a duplicate"; design section 9 "the line before the offset has
     * another hash"): session 1 delivers two runs. Between the sessions the second run's line is
     * rewritten in place with the same length ({@code SUCCESS} to {@code FAILURE}). Session 2: the
     * position-lost monitor is active (with the receiver answering 503); with 204, the rewritten line
     * is acknowledged as an event for the same run whose eventId has the same offset and another
     * hash, and whose {@code data.result} is FAILURE. Guard: the eventId acknowledged in session 1
     * carried the hash of the SUCCESS line.
     */
    @Test
    public void t_14_43_differentLineAtTheSamePositionGetsANewEventId() throws Throwable {
        String m = ChannelFixtures.marker("swap");
        AtomicReference<Path> runs = new AtomicReference<>();
        AtomicReference<String> oldId = new AtomicReference<>();
        session.then(r -> {
            setUpSession(r);
            credentials(m);
            install(webhook("swap-target", "hook", "sig"));
            runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            build(r, "sw-a");
            String second = build(r, "sw-b");
            oldId.set(eventId(receiver.awaitAcknowledged(m, "the second run", run(second))));
            awaitCaughtUp("swap-target");
            runs.set(ExportFixtures.runs(thisMonth()));
        });
        LinkedHashMap<Long, String> lines = linesWithOffsets(runs.get());
        Map.Entry<Long, String> line = lines.entrySet().stream().filter(e -> e.getValue().contains("sw-b#1")).findFirst().orElseThrow();
        Matcher old = ExportFixtures.STREAM_EVENT_ID.matcher(oldId.get());
        assertTrue(old.matches() && Long.parseLong(old.group(3)) == line.getKey(), "premise: the old eventId names the line's offset");
        assertEquals(ExportFixtures.lineHash(line.getValue()), old.group(4), "guard: the old eventId carries the SUCCESS line's hash");
        assertTrue(line.getValue().contains("\"SUCCESS\""), "premise: the line holds the result SUCCESS: " + line.getValue());
        String swapped = line.getValue().replaceFirst("\"SUCCESS\"", "\"FAILURE\"");
        String content = Files.readString(runs.get(), StandardCharsets.UTF_8);
        Files.writeString(runs.get(), content.replace(line.getValue(), swapped), StandardCharsets.UTF_8);
        assertEquals(content.length(), Files.readString(runs.get(), StandardCharsets.UTF_8).length(), "premise: the file keeps its length");
        receiver.answer(503);
        session.then(r -> {
            setUpSession(r);
            awaitPositionLost("swap-target", thisMonth(), r);
            receiver.answer(204);
            Map<String, Object> e = receiver.awaitAcknowledged(m, "the rewritten line",
                    run("sw-b#1").and(x -> "FAILURE".equals(text(ExportFixtures.data(x), "result"))));
            Matcher now = ExportFixtures.STREAM_EVENT_ID.matcher(eventId(e));
            assertTrue(now.matches(), "a stream eventId: " + eventId(e));
            assertEquals(line.getKey().longValue(), Long.parseLong(now.group(3)), "the rewritten line is at the same offset");
            assertEquals(ExportFixtures.lineHash(swapped), now.group(4), "its eventId carries the new line's hash");
            assertNotEquals(oldId.get(), eventId(e), "a different line at a used position gets a different eventId");
        });
    }

    /**
     * T-14-68 (security-42 S-42-03; D-89 criterion 7 "never applies its start point again, skips
     * nothing"; design section 9 "Applied once"): session 1 appends a run record three months ago,
     * then adds the target {@code Audit} from now, which delivers a later run. The administrator then
     * renames it to {@code audit} (only the letter case changes; from now), and a second run is
     * delivered to {@code audit}. Session 2 (a restart) delivers a third run. Over both sessions:
     * no target acknowledges an eventId twice (nothing is sent again), each of the three runs is
     * acknowledged exactly once, the old run record is never sent, and {@code audit} never reports
     * a lost position nor turns on the position-lost monitor. On a file system that ignores letter
     * case (macOS by default, Windows) the two names share one cursor file, so this is where the row
     * discriminates; on Linux it is a regression guard (note 410). Premise: the stored list is
     * exactly {@code audit} after the rename.
     */
    @Test
    public void t_14_68_caseOnlyRenameKeepsThePositionAcrossARestart() throws Throwable {
        String m = ChannelFixtures.marker("case");
        AtomicReference<String> first = new AtomicReference<>();
        AtomicReference<String> second = new AtomicReference<>();
        session.then(r -> {
            setUpSession(r);
            credentials(m);
            runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            pastRun("cr-old", thisMonth().minusMonths(3));
            install(startingAt(webhook("Audit", "hook", "sig"), StartPoint.NOW, null));
            first.set(build(r, "cr-first"));
            receiver.awaitAcknowledged(m, "the run before the rename", run(first.get()));
            awaitCaughtUp("Audit");

            install(startingAt(webhook("audit", "hook", "sig"), StartPoint.NOW, null));
            assertEquals(List.of("audit"), ExportFixtures.storedNames(), "premise: the rename is stored");
            second.set(build(r, "cr-second"));
            receiver.awaitAcknowledged(m, "the run after the rename", run(second.get()));
            awaitCaughtUp("audit");
            assertNoResend(m, first.get(), second.get(), null);
            assertNull(status("audit").getPositionLostFrom(), "a case-only rename loses no position: " + describe(status("audit")));
            assertFalse(ExtensionList.lookupSingleton(ExportPositionLostMonitor.class).isActivated(),
                    "the position-lost monitor stays off after a case-only rename");
        });
        session.then(r -> {
            setUpSession(r);
            String third = build(r, "cr-third");
            receiver.awaitAcknowledged(m, "a run after the restart", run(third));
            awaitCaughtUp("audit");
            assertNoResend(m, first.get(), second.get(), third);
            assertNull(status("audit").getPositionLostFrom(), "the restart finds the renamed target's position: " + describe(status("audit")));
            assertFalse(ExtensionList.lookupSingleton(ExportPositionLostMonitor.class).isActivated(),
                    "the position-lost monitor stays off after the restart");
        });
    }

    /**
     * The old run never sent; each run acknowledged exactly once; and no eventId acknowledged twice
     * by one target. Both names post to the same receiver, so "one target" is the body's
     * {@code target} (design section 6): a change record written while the rename is saved may
     * reach the receiver from both the old and the new name, and that is not a resend.
     */
    private void assertNoResend(String m, String first, String second, String third) {
        List<Map<String, Object>> acknowledged = receiver.acknowledged(m);
        assertEquals(0, count(receiver.sent(m), run("cr-old#1")), "the run from before the target is never sent:" + briefAll(receiver.sent(m)));
        for (String runId : third == null ? new String[] {first, second} : new String[] {first, second, third}) {
            assertEquals(1, count(acknowledged, run(runId)), runId + " is acknowledged exactly once:" + briefAll(acknowledged));
        }
        for (String target : new String[] {"Audit", "audit"}) {
            List<Map<String, Object>> byTarget = new ArrayList<>();
            for (ExportFixtures.Delivery d : receiver.to(m)) {
                if (d.acknowledged() && target.equals(text(d.json(), "target"))) {
                    byTarget.addAll(d.events());
                }
            }
            List<String> ids = byTarget.stream().map(ExportFixtures::eventId).collect(Collectors.toList());
            assertEquals(new HashSet<>(ids).size(), ids.size(), target + " acknowledges no event twice (nothing is sent again):"
                    + briefAll(byTarget));
        }
    }

    // ------------------------------------------------------------------ shared steps

    private interface CursorDamage {
        void apply(Path cursor) throws Exception;
    }

    private void lostPosition(String target, String label, CursorDamage damage) throws Throwable {
        String m = ChannelFixtures.marker(label);
        AtomicReference<Path> cursor = new AtomicReference<>();
        AtomicReference<YearMonth> old = new AtomicReference<>();
        AtomicInteger addRecords = new AtomicInteger();
        session.then(r -> {
            setUpSession(r);
            old.set(thisMonth().minusMonths(3));
            credentials(m);
            runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            pastRun("lp-old", old.get());
            install(startingAt(webhook(target, "hook", "sig"), StartPoint.NOW, null));
            String later = build(r, "lp-later");
            receiver.awaitAcknowledged(m, "the run after the target", run(later));
            awaitCaughtUp(target);
            assertEquals(0, count(receiver.sent(m), run("lp-old#1")), "premise: a target from now skipped the old run record");
            cursor.set(ExportFixtures.cursor(target));
            assertTrue(Files.isRegularFile(cursor.get()), "premise (contract 5): the cursor file is " + cursor.get());
            addRecords.set(namingTarget(target).size());
            assertTrue(addRecords.get() >= 1, "premise: adding the target was recorded");
        });
        damage.apply(cursor.get());
        receiver.answer(503);
        session.then(r -> {
            setUpSession(r);
            YearMonth m3 = old.get();
            awaitPositionLost(target, m3, r);
            BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
            cfg.setRetentionMonths(1);
            cfg.save();
            ExportFixtures.retention();
            assertFalse(FileStore.get().listRunRecords(m3).isEmpty(), "a target that lost its position holds retention meanwhile");
            List<String> holders = RecordExporter.get().heldMonths().get(m3);
            assertTrue(holders != null && holders.contains(target), "heldMonths() names the target for " + m3 + ": "
                    + RecordExporter.get().heldMonths());

            receiver.answer(204);
            receiver.awaitAcknowledged(m, "the old run record, sent again from the oldest retained month", run("lp-old#1"));
            String after = build(r, "lp-after");
            receiver.awaitAcknowledged(m, "a run after the restart", run(after));
            awaitCaughtUp(target);
            assertTrue(count(receiver.acknowledged(m), run("lp-later#1")) >= 1, "nothing is skipped");
            assertEquals(addRecords.get(), namingTarget(target).size(),
                    "a lost position writes no CONFIG_CHANGE: no one changed the configuration: " + namingTarget(target));

            ExportFixtures.retention();
            assertTrue(FileStore.get().listRunRecords(m3).isEmpty(), "guard: once caught up the target releases the month");
        });
    }

    // ================================================================== note 412 (spec-review-d89)

    /**
     * T-14-83 (design section 5 as amended in 2d09e8f7: the transition map is "rebuilt at startup
     * from the outbox" and "set from the entity files" when capture starts again, so a {@code from}
     * is "never a status from before a period that was not captured"; SG-D89-07 (ii) "a restart
     * rebuilds it from every outbox line"): session 1 is T-14-82 up to the snapshot: an incident
     * exported as OPEN to a first target, the target removed, the incident acknowledged with no
     * target, a second target added that receives the ACKNOWLEDGED snapshot (premises). Session 2,
     * after a restart, resolves the incident: the second target receives the resolution with
     * {@code from: ACKNOWLEDGED, to: RESOLVED}, and no event for the incident with {@code from: OPEN}.
     */
    @Test
    public void t_14_83_fromAfterAPeriodWithoutTargetSurvivesARestart() throws Throwable {
        String mFirst = ChannelFixtures.marker("firstcap");
        String mSecond = ChannelFixtures.marker("secondcap");
        AtomicReference<String> incident = new AtomicReference<>();
        session.then(r -> {
            setUpSession(r);
            credentials(mFirst);
            ChannelFixtures.secretText("second-hook", receiver.url(mSecond));
            install(webhook("first-capture", "hook", "sig"));
            runControl(true); // incidents are opened only while run control is on (note 408 (e))
            String id = ExportFixtures.failingBuild(r, "gap-restart", "opened while the first target exists").getId();
            incident.set(id);
            receiver.awaitAcknowledged(mFirst, "premise: the incident is exported as OPEN", transition("incident", id, "OPEN"));
            awaitCaughtUp("first-capture");
            install();
            ExportFixtures.acknowledgeIncident(id);
            assertEquals(IncidentStatus.ACKNOWLEDGED, IncidentService.get().load(id).getStatus(), "premise: acknowledged with no target");
            install(webhook("second-capture", "second-hook", "sig"));
            Map<String, Object> snapshot = receiver.awaitAcknowledged(mSecond, "premise: the incident as a snapshot",
                    ExportFixtures.about("incident", id).and(e -> "SNAPSHOT".equals(ExportFixtures.op(e))));
            assertEquals("ACKNOWLEDGED", text(ExportFixtures.data(snapshot), "status"), "premise: the snapshot carries ACKNOWLEDGED");
            awaitCaughtUp("second-capture");
        });
        session.then(r -> {
            setUpSession(r);
            String id = incident.get();
            ExportFixtures.resolveIncident(id);
            Map<String, Object> resolved = receiver.awaitAcknowledged(mSecond, "the resolution after the restart",
                    transition("incident", id, "RESOLVED"));
            assertEquals("ACKNOWLEDGED", from(resolved), "after a restart the resolution still starts at ACKNOWLEDGED, never at OPEN: "
                    + ExportFixtures.brief(resolved));
            assertEquals(0, count(receiver.sent(mSecond), ExportFixtures.about("incident", id).and(e -> "OPEN".equals(from(e)))),
                    "no event pairs OPEN with a later status:" + briefAll(receiver.sent(mSecond)));
        });
    }

    /**
     * T-14-88 (design section 4: "A crash after the acknowledgement but before the write sends that
     * batch again, and the duplicates are ignored"; spec-review-d89 SG-D89-12): session 1 delivers
     * a run (all acknowledged, caught up). Between the sessions the target's cursor file is copied.
     * Session 2 delivers a second run and a run request's creation (acknowledged, caught up).
     * Between sessions 2 and 3 the copy is put back: the acknowledgement of session 2 happened, its
     * cursor write did not. Session 3, with a third run: the second run and the request's creation
     * are sent again, each with the eventId it had in session 2 (a duplicate a receiver ignores);
     * nothing acknowledged in session 1 is sent again; every other event of session 3 is a line
     * written in session 3 (its offset is at or beyond the end its file had after session 2); no
     * event is a SNAPSHOT or {@code recovered}, and the target reports no lost position (the older
     * cursor still matches its files). Guard: the third run is acknowledged once.
     */
    @Test
    public void t_14_88_crashBetweenAcknowledgementAndCursorWriteSendsOnlyDuplicates() throws Throwable {
        String m = ChannelFixtures.marker("ackcrash");
        AtomicReference<Path> cursor = new AtomicReference<>();
        Map<String, Path> files = new LinkedHashMap<>();
        AtomicReference<String> request = new AtomicReference<>();
        session.then(r -> {
            setUpSession(r);
            credentials(m);
            install(webhook("acked", "hook", "sig"));
            runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
            String first = build(r, "ack-first");
            receiver.awaitAcknowledged(m, "the first run", run(first));
            awaitCaughtUp("acked");
            cursor.set(ExportFixtures.cursor("acked"));
            files.put("runs", ExportFixtures.runs(thisMonth()));
            files.put("changes", ExportFixtures.changes(thisMonth()));
            files.put("entities", ExportFixtures.outbox(thisMonth()));
        });
        assertTrue(Files.isRegularFile(cursor.get()), "premise (contract 5): the cursor file is " + cursor.get());
        byte[] olderCursor = Files.readAllBytes(cursor.get());
        int firstEnd = receiver.acknowledged(m).size();
        Set<String> firstSession = eventIds(receiver.acknowledged(m));
        session.then(r -> {
            setUpSession(r);
            String second = build(r, "ack-second");
            FreeStyleProject job = controlledJob(r, "ack-batch");
            request.set(runRequest(job, "acknowledged before the crash"));
            receiver.awaitAcknowledged(m, "the second run", run(second));
            receiver.awaitAcknowledged(m, "the request's creation", transition("runRequest", request.get(), "PENDING"));
            awaitCaughtUp("acked");
        });
        int secondEnd = receiver.acknowledged(m).size();
        List<Map<String, Object>> secondSessionEvents = receiver.acknowledged(m).subList(firstEnd, secondEnd);
        Set<String> secondSession = eventIds(secondSessionEvents);
        String secondRunId = eventId(secondSessionEvents.stream().filter(run("ack-second#1")).findFirst().orElseThrow());
        String requestId = eventId(secondSessionEvents.stream().filter(transition("runRequest", request.get(), "PENDING"))
                .findFirst().orElseThrow());
        Map<String, Long> ends = new LinkedHashMap<>();
        for (Map.Entry<String, Path> f : files.entrySet()) {
            ends.put(f.getKey(), Files.isRegularFile(f.getValue()) ? Files.size(f.getValue()) : 0L);
        }
        Files.write(cursor.get(), olderCursor);
        session.then(r -> {
            setUpSession(r);
            String third = build(r, "ack-third");
            receiver.awaitAcknowledged(m, "the third run", run(third));
            receiver.awaitAcknowledged(m, "the second run, sent again", e -> secondRunId.equals(eventId(e)));
            receiver.awaitAcknowledged(m, "the request's creation, sent again", e -> requestId.equals(eventId(e)));
            awaitCaughtUp("acked");
            List<Map<String, Object>> all = receiver.acknowledged(m);
            List<Map<String, Object>> third3 = all.subList(secondEnd, all.size());
            String shown = briefAll(third3);

            assertTrue(third3.stream().filter(run("ack-second#1")).allMatch(e -> secondRunId.equals(eventId(e))),
                    "the second run is sent again with its eventId:" + shown);
            for (Map<String, Object> e : third3) {
                String id = eventId(e);
                assertFalse(firstSession.contains(id), "nothing acknowledged before the restored cursor is sent again: " + id + shown);
                assertNotEquals("SNAPSHOT", ExportFixtures.op(e), "an older cursor that matches its files is no lost position:" + shown);
                assertFalse(recovered(e), "a clean restart makes no recovered event:" + shown);
                if (secondSession.contains(id)) {
                    continue; // a duplicate of an acknowledged event, under the same eventId
                }
                Matcher position = ExportFixtures.STREAM_EVENT_ID.matcher(id);
                assertTrue(position.matches(), "an event of session 3 is either a duplicate or a stream line: " + id + shown);
                long offset = Long.parseLong(position.group(3));
                assertTrue(offset >= ends.get(position.group(1)), "an event of session 3 that is no duplicate is a line written in session 3: "
                        + id + " (the " + position.group(1) + " file ended at " + ends.get(position.group(1)) + ")" + shown);
            }
            assertEquals(1, count(all, run(third)), "guard: the third run is acknowledged once");
            assertNull(status("acked").getPositionLostFrom(), "no lost position: " + describe(status("acked")));
            assertFalse(ExtensionList.lookupSingleton(ExportPositionLostMonitor.class).isActivated(), "the position-lost monitor stays off");
        });
    }

    private static Set<String> eventIds(List<Map<String, Object>> events) {
        return events.stream().map(ExportFixtures::eventId).collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    /** Waits until the target reports a lost position from {@code month} and Manage Jenkins says so. */
    private static void awaitPositionLost(String target, YearMonth month, JenkinsRule r) throws Exception {
        eventually("the target reports the month it sends from again", () -> month.equals(status(target).getPositionLostFrom()));
        ExportPositionLostMonitor monitor = ExtensionList.lookupSingleton(ExportPositionLostMonitor.class);
        assertTrue(monitor.isActivated(), "the position-lost monitor is active: " + describe(status(target)));
        String page = manageText(r);
        assertTrue(page.contains(target) && page.contains(StoreDataFixtures.monthName(month)),
                "Manage Jenkins names the target and the month: " + page);
        assertNotEquals(ExportStatus.Kind.NEW, status(target).getKind(), "a target that lost its position is never new again");
    }

    private static List<ChangeRecord> namingTarget(String target) {
        return ExportFixtures.configChanges().stream().filter(c -> recordText(c).contains(target)).collect(Collectors.toList());
    }

    /** Every session: the users of {@link ExportFixtures#secure}. Credentials persist across restarts and are added once. */
    private static void setUpSession(JenkinsRule r) throws Exception {
        ExportFixtures.secure(r);
    }

    /** The first session's credentials: the receiver URL and the signing secret. */
    private void credentials(String marker) throws Exception {
        ChannelFixtures.secretText("hook", receiver.url(marker));
        ChannelFixtures.secretText("sig", "export-signing-secret");
    }
}
