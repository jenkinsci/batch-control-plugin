package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.briefAll;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.count;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.from;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.recovered;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.transition;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Design section 5, "An outbox failure never fails the save" and "Crash window": when the outbox
 * append fails, the entity save still succeeds, a warning is logged, and reconciliation later emits
 * the change with {@code recovered: true} and the transition from the last exported status. Matrix
 * row T-14-09 (note 408); the restart half (the last outbox line lost) is T-14-08
 * (ExportRestartTest). T-14-89 (note 412, spec-review-d89 SG-D89-12): a torn last line of a stream
 * is not read until its line break is written.
 *
 * <p>The append is made to fail by making the outbox month file and its directory read-only. That
 * does not stop the root user, and a read-only directory does not stop file creation on Windows,
 * so the row is skipped when the process runs as root or when the file stays writable.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 5 and 6 and the frozen D-89 contract; no
 * src/main knowledge.
 */
@WithJenkins
public class ExportCrashWindowTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private Path outbox;
    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            logged.add(r);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private final Logger pluginLogger = Logger.getLogger("io.jenkins.plugins.batchcontrol");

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
        pluginLogger.addHandler(capture);
    }

    @AfterEach
    public void tearDown() {
        pluginLogger.removeHandler(capture);
        if (outbox != null) {
            outbox.toFile().setWritable(true);
            outbox.getParent().toFile().setWritable(true);
        }
        if (receiver != null) {
            receiver.close();
        }
    }

    /**
     * T-14-09: a request's creation is delivered (so the outbox month file exists). With the
     * outbox file and directory read-only, the request is rejected: the rejection is stored
     * (status REJECTED), the call does not throw, the outbox did not grow (premise: the append
     * failed), and a WARNING is logged under {@code io.jenkins.plugins.batchcontrol}. After the
     * outbox is writable again and another request is created, the target receives the rejection
     * as an UPSERT with {@code recovered: true} and the transition PENDING to REJECTED. Guard: the
     * creation events of both requests carry no {@code recovered}.
     */
    @Test
    public void t_14_09_failedOutboxAppendKeepsTheSaveAndIsRecoveredLater() throws Exception {
        assumeFalse("root".equals(System.getProperty("user.name")), "a read-only file does not stop root");
        String m = ChannelFixtures.marker("window");
        ChannelFixtures.secretText("hook", receiver.url(m));
        install(webhook("window", "hook", "sig"));
        runControl(true);
        FreeStyleProject job = controlledJob(j, "cw-batch");
        String request = runRequest(job, "crash window");
        receiver.awaitAcknowledged(m, "the creation", transition("runRequest", request, "PENDING"));
        awaitCaughtUp("window");
        outbox = ExportFixtures.outbox(thisMonth());
        assertTrue(Files.isRegularFile(outbox), "premise (contract 5): the outbox month file is " + outbox);

        outbox.toFile().setWritable(false);
        outbox.getParent().toFile().setWritable(false);
        assumeTrue(!Files.isWritable(outbox), "the outbox file could not be made read-only here");
        long size = Files.size(outbox);
        logged.clear();

        reject(request);
        assertEquals(RequestStatus.REJECTED, RunRequestService.get().load(request).getStatus(),
                "an outbox failure never fails the save: the rejection is stored");
        assertEquals(size, Files.size(outbox), "premise: the outbox append failed");
        assertTrue(logged.stream().anyMatch(r -> r.getLevel().intValue() >= Level.WARNING.intValue()),
                "a failed outbox append logs a warning; logged: " + logged.stream().map(ChannelFixtures::flatten).toList());

        outbox.toFile().setWritable(true);
        outbox.getParent().toFile().setWritable(true);
        String other = runRequest(job, "after the outbox is writable again");
        Map<String, Object> e = receiver.awaitAcknowledged(m, "the recovered rejection", transition("runRequest", request, "REJECTED"));
        assertTrue(recovered(e), "the rejection whose outbox line was lost arrives with recovered: true: " + e);
        assertEquals("PENDING", from(e), "the transition starts at the last exported status");
        assertEquals("UPSERT", ExportFixtures.op(e), "a recovered change is an UPSERT");

        receiver.awaitAcknowledged(m, "the other request", transition("runRequest", other, "PENDING"));
        List<Map<String, Object>> events = receiver.acknowledged(m);
        assertEquals(0, count(events, transition("runRequest", request, "PENDING").and(ExportFixtures::recovered))
                + count(events, transition("runRequest", other, "PENDING").and(ExportFixtures::recovered)),
                "guard: ordinary events carry no recovered flag:" + briefAll(events));
        assertFalse(events.stream().filter(transition("runRequest", other, "PENDING")).anyMatch(x -> x.containsKey("recovered")
                && x.get("recovered") != null && !Boolean.FALSE.equals(x.get("recovered"))),
                "guard: recovered is present only on reconciliation events");
    }

    /** A quiet period of 15 polls of this class (100 ms): long enough for a reader that read a torn line to have sent it. */
    private static final long TORN_QUIET_MS = 1_500;

    /**
     * T-14-89 (design section 5: "only lines that end with a line break count as complete";
     * spec-review-d89 SG-D89-12): run control on; a target has delivered a first run and is caught
     * up. Two run record lines, cloned from the first run's own line with another job name, are
     * appended to this month's run file: one whole, one without its line break (torn, as a crash
     * in the middle of an append leaves it). The whole one is acknowledged; the torn one is not sent
     * for {@value #TORN_QUIET_MS} ms. Once its line break is appended, it is acknowledged exactly
     * once, with the eventId of its position and of the whole line ({@code runs/<month>/<12-digit
     * offset>-<8 hex>}); a later build is acknowledged after it. Guard: the reader did not stop at
     * the torn line for good.
     */
    @Test
    public void t_14_89_tornLastLineWaitsForItsLineBreak() throws Exception {
        String m = ChannelFixtures.marker("torn");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        install(webhook("torn", "hook", "sig"));
        String first = ExportFixtures.build(j, "torn-first");
        receiver.awaitAcknowledged(m, "the first run", ExportFixtures.run(first));
        awaitCaughtUp("torn");

        Path runs = ExportFixtures.runs(thisMonth());
        List<String> lines = Files.readAllLines(runs, StandardCharsets.UTF_8);
        String template = lines.stream().filter(l -> l.contains("\"torn-first#1\"")).findFirst().orElse(null);
        assertTrue(template != null, "premise: the run file holds the first run's line: " + lines);
        String whole = template.replace("torn-first", "torn-whole");
        String torn = template.replace("torn-first", "torn-cut");
        long tornOffset = Files.size(runs) + whole.getBytes(StandardCharsets.UTF_8).length + 1;
        Files.write(runs, (whole + "\n" + torn).getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);

        receiver.awaitAcknowledged(m, "the whole line", ExportFixtures.run("torn-whole#1"));
        Thread.sleep(TORN_QUIET_MS); // bounded quiet period: proves an absence, no event can serve as a barrier
        assertEquals(0, count(receiver.sent(m), ExportFixtures.run("torn-cut#1")), "a line without its line break is not read:"
                + briefAll(receiver.sent(m)));

        Files.write(runs, "\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        Map<String, Object> e = receiver.awaitAcknowledged(m, "the completed line", ExportFixtures.run("torn-cut#1"));
        String expected = "runs/" + StoreDataFixtures.monthName(thisMonth()) + "/" + String.format(Locale.ROOT, "%012d", tornOffset)
                + "-" + ExportFixtures.lineHash(torn);
        assertEquals(expected, ExportFixtures.eventId(e), "the completed line has the eventId of its position and whole line");
        String later = ExportFixtures.build(j, "torn-later");
        receiver.awaitAcknowledged(m, "a later run", ExportFixtures.run(later));
        awaitCaughtUp("torn");
        assertEquals(1, count(receiver.sent(m), ExportFixtures.run("torn-cut#1")), "the completed line is sent once:"
                + briefAll(receiver.sent(m)));
    }
}
