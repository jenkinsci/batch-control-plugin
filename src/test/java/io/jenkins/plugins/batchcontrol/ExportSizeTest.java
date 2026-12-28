package io.jenkins.plugins.batchcontrol;

import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.ops.IncidentService;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.MIB;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.about;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.as;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.briefAll;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.changeControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.count;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.data;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventId;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.midMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.op;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.text;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withDiffs;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The 1 MiB rules of record export (docs/DESIGN-RECORD-EXPORT.md section 6 "Size" as amended in
 * 2d09e8f7, section 7 "a 1 MiB body for a webhook"; SPEC item 4: "A line longer than 1 MiB is
 * skipped on every read path, including CSV exports"; spec-review-d89 SG-D89-09 and SG-D89-12; the
 * main session's ruling: the writer is a read path of SPEC 4; contract section 11:
 * {@code ExportStatus#getSkippedLines()}, {@code data.logTailTruncated}). Matrix rows T-14-84 ..
 * T-14-86 (note 412).
 *
 * <p>Every target is a webhook on the loopback receiver of {@link ExportFixtures}; a body the
 * receiver gets is measured in bytes as sent. An oversized run record line is written into a past
 * month's file before any target exists, templated from what the store itself wrote, as the SPEC 4
 * rows do ({@link OversizedLineTest}, note 89).
 *
 * <p>Written from docs/SPEC.md items 4, 9, 11 and 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 6
 * and 7, docs/reports/spec-review-d89.md and the frozen D-89 contract (section 11); no src/main
 * knowledge.
 */
@WithJenkins
public class ExportSizeTest {

    /** The SPEC 4 screens' notice for a skipped line (the pinned wording of note 89). */
    private static final Pattern NOTICE = Pattern.compile("(?i)(skipped|oversized|too large|1\\s*MiB)");

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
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
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        receiver = new ExportFixtures.Receiver();
        ExportFixtures.secure(j);
        ChannelFixtures.secretText("sig", "export-signing-secret");
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
    }

    /**
     * T-14-84 (SPEC 4 "A line longer than 1 MiB is skipped on every read path"; design section 6
     * "Size": the writer is a read path, the skip is logged as a warning naming the stream, month
     * and offset, and the target status counts it; SG-D89-09; contract section 11): before any
     * target, M-3's run file holds an ordinary run line, a well-formed run line whose job name alone
     * is 1.1 MiB, and another ordinary line (premise: the store lists the two ordinary runs and not
     * the long one). A default webhook target is added and a run is made (barrier). The target
     * acknowledges both ordinary M-3 runs, the second one after the skip, and never sends the long
     * one; every body is at most 1 MiB; {@code getSkippedLines()} is 1; a WARNING of
     * {@code io.jenkins.plugins.batchcontrol.ops.export} names the stream {@code runs}, M-3 and the
     * long line's offset. Guard (SPEC 4): the History screen over M-3 lists the two ordinary runs,
     * not the long one, and says it skipped a line.
     */
    @Test
    public void t_14_84_runLineOver1MiBIsSkippedCountedAndLogged() throws Exception {
        YearMonth m3 = thisMonth().minusMonths(3);
        String longJob = "bigline" + "x".repeat(1_100_000);
        StoreDataFixtures.RunLine template = StoreDataFixtures.runLineTemplate();
        String before = template.render("big-a#1", "big-a", 1, midMonth(m3).minus(Duration.ofDays(2)));
        String longLine = template.render(longJob + "#1", longJob, 1, midMonth(m3));
        String after = template.render("big-b#1", "big-b", 1, midMonth(m3).plus(Duration.ofDays(2)));
        assertTrue(longLine.getBytes(StandardCharsets.UTF_8).length > MIB, "fixture: the long line is longer than 1 MiB");
        Path file = ExportFixtures.runs(m3);
        Files.createDirectories(file.getParent());
        assertFalse(Files.exists(file), "premise: M-3 has no run file yet");
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            for (String line : new String[] {before, longLine, after}) {
                out.write(line);
                out.write('\n');
            }
        }
        long longOffset = before.getBytes(StandardCharsets.UTF_8).length + 1;
        List<String> listed = FileStore.get().listRunRecords(m3).stream().map(RunRecord::getRunId).collect(Collectors.toList());
        assertTrue(listed.contains("big-a#1") && listed.contains("big-b#1"), "premise: the store reads the ordinary lines: " + listed);
        assertTrue(listed.stream().noneMatch(id -> id.startsWith("bigline")), "premise (SPEC 4): the store skips the long line");
        j.createFreeStyleProject("big-a"); // the History screen lists runs of jobs the reader can see
        j.createFreeStyleProject("big-b");

        String m = ChannelFixtures.marker("bigline");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        try (LogRecorder log = new LogRecorder().record("io.jenkins.plugins.batchcontrol", Level.ALL).capture(2000).quiet()) {
            install(webhook("big-reader", "hook", "sig"));
            String barrier = build(j, "big-barrier");
            receiver.awaitAcknowledged(m, "the ordinary run before the long line", run("big-a#1"));
            Map<String, Object> next = receiver.awaitAcknowledged(m, "the ordinary run after the long line", run("big-b#1"));
            receiver.awaitAcknowledged(m, "the barrier run", run(barrier));
            awaitCaughtUp("big-reader");

            assertTrue(eventId(next).startsWith("runs/" + StoreDataFixtures.monthName(m3) + "/"), "premise: " + eventId(next));
            assertEquals(0, count(receiver.sent(m), e -> String.valueOf(ExportFixtures.key(e)).startsWith("bigline")),
                    "the line above 1 MiB is never sent:" + briefAll(receiver.sent(m)));
            assertBodiesWithin(m);
            assertEquals(1, ExportFixtures.skippedLines(status("big-reader")), "the status counts the skipped line: "
                    + describe(status("big-reader")));
            String month = StoreDataFixtures.monthName(m3);
            List<String> warnings = log.getRecords().stream()
                    .filter(r -> r.getLevel().intValue() >= Level.WARNING.intValue())
                    .filter(r -> r.getLoggerName() != null && r.getLoggerName().startsWith("io.jenkins.plugins.batchcontrol.ops.export"))
                    .map(ExportSizeTest::message)
                    .collect(Collectors.toList());
            assertTrue(warnings.stream().anyMatch(w -> w.contains("runs") && w.contains(month) && w.contains(String.valueOf(longOffset))),
                    "a WARNING names the stream, the month and the offset of the skipped line (" + month + ", " + longOffset + "): "
                            + warnings);
        }

        WebResponse history = ExportFixtures.get(j, "viewer", "batch-control/history/?from=" + m3.atDay(1) + "&to=" + m3.atEndOfMonth());
        assertEquals(200, history.getStatusCode(), "guard: the History screen over M-3 opens");
        String shown = visible(history.getContentAsString());
        assertTrue(shown.contains("big-a") && shown.contains("big-b"), "guard: the History screen lists the ordinary runs");
        assertFalse(shown.contains("bigline"), "guard (SPEC 4): the History screen skips the long line too");
        assertTrue(NOTICE.matcher(shown).find(), "guard (SPEC 4): the History screen says it skipped a line");
    }

    /**
     * T-14-85 (design section 6 "Size" as amended: "then, if it is still too large, its console
     * tail cut and logTailTruncated: true set"; section 7 "a 1 MiB body for a webhook"; SG-D89-09;
     * contract section 11 {@code logTailTruncated}): run control on; a target with diffs and console
     * tails and a default target exist. A build fails after printing 110 lines of 12,000 characters,
     * so the incident's stored log tail is longer than 1 MiB (premise, SPEC 11: the last 100 lines).
     * The target with tails receives the incident (delivered, not skipped) with
     * {@code logTailTruncated: true} and a {@code logTail} that is not empty and shorter than the
     * stored one; a target with tails added afterwards receives the incident's SNAPSHOT the same
     * way; every body to either is at most 1 MiB. Guard: the default target receives the incident
     * with no {@code logTail} and without {@code logTailTruncated: true}.
     */
    @Test
    public void t_14_85_consoleTailAbove1MiBIsCutAndTheIncidentDelivered() throws Exception {
        String mTails = ChannelFixtures.marker("tails");
        String mPlain = ChannelFixtures.marker("plain");
        String mLate = ChannelFixtures.marker("latetails");
        ChannelFixtures.secretText("tails-hook", receiver.url(mTails));
        ChannelFixtures.secretText("plain-hook", receiver.url(mPlain));
        ChannelFixtures.secretText("late-hook", receiver.url(mLate));
        runControl(true); // incidents are opened only while run control is on (note 408 (e))
        install(withDiffs(webhook("tails", "tails-hook", "sig")), webhook("plain", "plain-hook", "sig"));

        Incident incident = failingWithLongLines("tail-failing", 110, 12_000);
        List<String> storedLines = IncidentService.get().load(incident.getId()).getLogTail();
        assertNotNull(storedLines, "premise (SPEC 11): the incident keeps a log tail");
        String stored = String.join("\n", storedLines);
        assertTrue(stored.getBytes(StandardCharsets.UTF_8).length > MIB, "premise: the stored log tail is longer than 1 MiB ("
                + stored.getBytes(StandardCharsets.UTF_8).length + " bytes)");

        Map<String, Object> withTail = receiver.awaitAcknowledged(mTails, "the incident at the target with tails",
                about("incident", incident.getId()));
        assertTailCut(withTail, stored, "the target with tails");
        Map<String, Object> plain = receiver.awaitAcknowledged(mPlain, "guard: the incident at the default target",
                about("incident", incident.getId()));
        assertNull(data(plain).get("logTail"), "guard: a target without tails receives no logTail");
        assertNotEquals(Boolean.TRUE, data(plain).get("logTailTruncated"), "guard: nothing was cut for a target without tails");

        install(withDiffs(webhook("tails", "tails-hook", "sig")), webhook("plain", "plain-hook", "sig"),
                withDiffs(webhook("late-tails", "late-hook", "sig")));
        Map<String, Object> snapshot = receiver.awaitAcknowledged(mLate, "the incident's snapshot at a later target with tails",
                about("incident", incident.getId()).and(e -> "SNAPSHOT".equals(op(e))));
        assertTailCut(snapshot, stored, "the snapshot");
        awaitCaughtUp("tails");
        awaitCaughtUp("late-tails");
        assertBodiesWithin(mTails);
        assertBodiesWithin(mLate);
    }

    /**
     * T-14-86 (design section 6 "Size": "An event above 1 MiB has its diff cut and diffTruncated:
     * true set"; section 7 "a 1 MiB body for a webhook"; SPEC 9: a CONFIGURE record keeps the diff;
     * SG-D89-12, note 408 "not covered"): change control on; a target with diffs and a default
     * target exist. A job's description is changed once to a short text and then to a 1.2 MiB text,
     * so the second CONFIGURE record's stored diff is longer than 1 MiB (premise). The target with
     * diffs receives that record with {@code hasDiff: true}, {@code diffTruncated: true} and a
     * {@code diff} that is not empty and shorter than the stored one; every body to it is at most
     * 1 MiB. Guards: the short change's record carries its whole diff and no
     * {@code diffTruncated: true}; the default target receives the long change without a diff and
     * without {@code diffTruncated: true}.
     */
    @Test
    public void t_14_86_diffAbove1MiBIsCutAndMarked() throws Exception {
        String mDiffs = ChannelFixtures.marker("bigdiffs");
        String mPlain = ChannelFixtures.marker("nodiffs");
        ChannelFixtures.secretText("diffs-hook", receiver.url(mDiffs));
        ChannelFixtures.secretText("plain-hook", receiver.url(mPlain));
        install(withDiffs(webhook("diffs", "diffs-hook", "sig")), webhook("no-diffs", "plain-hook", "sig"));
        changeControl(true); // CONFIGURE records with a diff are written while a switch is on (SPEC 9)
        FreeStyleProject job = j.createFreeStyleProject("big-diff");
        String shortText = "short description " + ChannelFixtures.marker("short");
        String longText = "long description " + "y".repeat(1_200_000);
        as("admin", () -> {
            job.setDescription(shortText);
            return null;
        });
        as("admin", () -> {
            job.setDescription(longText);
            return null;
        });
        List<ChangeRecord> configures = FileStore.get().listChangeRecords(thisMonth()).stream()
                .filter(r -> "CONFIGURE".equals(r.getType().name()) && "big-diff".equals(r.getTarget()) && r.getDiff() != null)
                .collect(Collectors.toList());
        ChangeRecord small = configures.stream().filter(r -> r.getDiff().contains(shortText) && !r.getDiff().contains("yyyyyyyyyy"))
                .findFirst().orElse(null);
        ChangeRecord large = configures.stream().filter(r -> r.getDiff().contains("yyyyyyyyyy")).findFirst().orElse(null);
        assertNotNull(small, "premise (SPEC 9): the short change is a CONFIGURE record with its diff");
        assertNotNull(large, "premise (SPEC 9): the long change is a CONFIGURE record with its diff");
        assertTrue(large.getDiff().getBytes(StandardCharsets.UTF_8).length > MIB, "premise: the stored diff is longer than 1 MiB ("
                + large.getDiff().getBytes(StandardCharsets.UTF_8).length + " bytes)");

        Map<String, Object> cut = receiver.awaitAcknowledged(mDiffs, "the long change", about("changeRecord", large.getId()));
        assertEquals(Boolean.TRUE, data(cut).get("diffTruncated"), "an event above 1 MiB carries diffTruncated: true: " + keys(cut));
        assertEquals(Boolean.TRUE, data(cut).get("hasDiff"), "the record still says it has a diff: " + keys(cut));
        String diff = text(data(cut), "diff");
        assertNotNull(diff, "the diff is cut, not dropped: " + keys(cut));
        assertFalse(diff.isEmpty(), "the diff is cut, not emptied");
        assertTrue(diff.length() < large.getDiff().length(), "the exported diff is shorter than the stored one");
        Map<String, Object> whole = receiver.awaitAcknowledged(mDiffs, "guard: the short change", about("changeRecord", small.getId()));
        assertEquals(small.getDiff(), text(data(whole), "diff"), "guard: a small diff is exported whole");
        assertNotEquals(Boolean.TRUE, data(whole).get("diffTruncated"), "guard: a small diff is not marked as cut");
        Map<String, Object> plain = receiver.awaitAcknowledged(mPlain, "guard: the long change without diffs",
                about("changeRecord", large.getId()));
        assertNull(data(plain).get("diff"), "guard: a target without diffs receives no diff");
        assertNotEquals(Boolean.TRUE, data(plain).get("diffTruncated"), "guard: nothing was cut for a target without diffs");
        awaitCaughtUp("diffs");
        assertBodiesWithin(mDiffs);
    }

    // ------------------------------------------------------------------ helpers

    /** Every body posted for {@code marker} is at most 1 MiB (design section 7). */
    private void assertBodiesWithin(String marker) {
        for (ExportFixtures.Delivery d : receiver.to(marker)) {
            assertTrue(d.body.length <= MIB, "a webhook body is at most 1 MiB, got " + d.body.length + " bytes");
        }
    }

    private static void assertTailCut(Map<String, Object> e, String stored, String what) {
        assertEquals(Boolean.TRUE, data(e).get("logTailTruncated"), what + ": an incident above 1 MiB carries logTailTruncated: true: "
                + keys(e));
        String tail = tailText(data(e).get("logTail"));
        assertNotNull(tail, what + ": the console tail is cut, not dropped: " + keys(e));
        assertFalse(tail.isEmpty(), what + ": the console tail is cut, not emptied");
        assertTrue(tail.length() < stored.length(), what + ": the exported tail is shorter than the stored one");
    }

    /** An exported log tail as one text: a list of lines joined by line breaks, or the text itself (null: none). */
    private static String tailText(Object value) {
        if (value instanceof List<?> lines) {
            return lines.stream().map(String::valueOf).collect(Collectors.joining("\n"));
        }
        return value == null ? null : String.valueOf(value);
    }

    /** The keys of an event's {@code data} with the length of each text value, for messages (the values are megabytes). */
    private static String keys(Map<String, Object> e) {
        Map<String, Object> d = data(e);
        if (d == null) {
            return "no data";
        }
        return d.entrySet().stream().map(x -> x.getKey() + "=" + (x.getValue() instanceof String || x.getValue() instanceof List
                        ? "<" + tailText(x.getValue()).length() + " chars>" : String.valueOf(x.getValue())))
                .collect(Collectors.joining(", ", "{", "}"));
    }

    /** The formatted message of a log record, without its logger or source names. */
    private static String message(LogRecord r) {
        String formatted;
        try {
            formatted = new SimpleFormatter().formatMessage(r);
        } catch (RuntimeException e) {
            formatted = String.valueOf(r.getMessage());
        }
        StringBuilder sb = new StringBuilder(formatted);
        if (r.getParameters() != null) {
            for (Object p : r.getParameters()) {
                sb.append(' ').append(p);
            }
        }
        return sb.toString();
    }

    /**
     * One failed build of a new uncontrolled, activated job that prints {@code lines} lines of
     * {@code width} characters first; returns the incident it opened (SPEC 11). Run control must be
     * on.
     */
    private Incident failingWithLongLines(String name, int lines, int width) throws Exception {
        FreeStyleProject job = BatchControlFixtures.uncontrolled(j.createFreeStyleProject(name));
        BatchControlFixtures.activateAsAdmin(job); // created under run control: not activated until then (note 109)
        String filler = "t".repeat(width);
        job.getBuildersList().add(new TestBuilder() {
            @Override
            public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
                for (int k = 0; k < lines; k++) {
                    listener.getLogger().println(String.format(java.util.Locale.ROOT, "TAIL%03d ", k) + filler);
                }
                return false;
            }
        });
        j.buildAndAssertStatus(Result.FAILURE, job);
        j.waitUntilNoActivity(); // the incident is opened when the run is finalized
        Incident incident = IncidentService.get().list(thisMonth()).stream()
                .filter(i -> (name + "#1").equals(i.getRunId())).findFirst().orElse(null);
        assertNotNull(incident, "fixture: the failed run of " + name + " opens an incident");
        return incident;
    }
}
