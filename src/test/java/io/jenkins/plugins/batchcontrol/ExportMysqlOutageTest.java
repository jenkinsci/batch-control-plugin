package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.sf.json.JSONObject;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.changeControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.lineHash;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.linesWithOffsets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.status;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.ADMIN;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.mysql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A MySQL / MariaDB server that goes down and comes back loses nothing and duplicates nothing (SPEC
 * item 14, D-89 criterion 4 "a batch the database does not commit ... is sent again", "loses
 * nothing"; docs/DESIGN-RECORD-EXPORT.md sections 6, 7 and 11a). Matrix row T-14-124 (note 416), the
 * MySQL twin of T-14-26 with the server itself stopped.
 *
 * <p>The embedded MariaDB of this class is stopped and started again on the same port and data
 * ({@link ExportMysqlFixtures.Mdb#stop()}, {@link ExportMysqlFixtures.Mdb#startAgain()}). The retry
 * delay of the row is ten minutes, so only the administrator's Retry now brings the target back
 * within the row: the quiet period after the restart shows that, and Retry now is the barrier.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 6, 7 and 11a and
 * the frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlOutageTest {

    /** A quiet period of at least five backoff periods of the fast knobs (100, 200, 400 ms), were they in force. */
    static final long QUIET_MS = 2_000;

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();
    private static ExportMysqlFixtures.Mdb mdb;

    private JenkinsRule j;

    @BeforeAll
    public static void startMariadb() throws Exception {
        // the class's only row: retries wait ten minutes, set before Jenkins starts
        CLASS_TUNABLES.fast().exporter("retryDelaysMillis", "600000");
        mdb = ExportMysqlFixtures.Mdb.start(ExportMysqlOutageTest.class);
    }

    @AfterAll
    public static void stopMariadb() throws Exception {
        CLASS_TUNABLES.restore();
        if (mdb != null) {
            mdb.close();
        }
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        ExportFixtures.secure(j);
        ExportDatabaseFixtures.databaseCredential("my", ADMIN, mdb.adminPassword());
    }

    /**
     * T-14-124 (D-89 criterion 4; design 6 event ids; design 7 "Retry now"): retries wait ten
     * minutes. With run control on, a target delivers a first run and catches up. The server is
     * stopped; two runs are built, a run request is made and rejected, and change control is turned
     * on (a CONFIG_CHANGE); the target becomes NOT_DELIVERED with a last failure. The server is
     * started again: after a quiet period of {@value #QUIET_MS} ms the target is still NOT_DELIVERED
     * and the runs made during the outage are not in {@code bc_run} (no retry before its delay). The
     * administrator's Retry now is accepted; the target catches up and is DELIVERING. Then the stream
     * event ids of {@code bc_event} are exactly the ids design section 6 gives every event line of
     * this month's run, change and outbox files ({@code <stream>/<YYYY-MM>/<12-digit offset>-<hash>}),
     * each held by exactly one row, and both outage runs are in {@code bc_run} once. Event lines are
     * every line but the outbox's capture markers: design section 5 starts capture when the first
     * target is added, and the outbox records that start as {@code {"mark":"capture","at":...}}
     * (spec-review-d89 SG-D89-03), a line of no entity that no target kind delivers. Guard: this
     * month's outbox holds such a marker, and {@code bc_event} does not (matrix note 417).
     */
    @Test
    public void t_14_124_aServerThatGoesDownAndComesBackLosesNothing() throws Exception {
        String db = mdb.newDatabase("outage");
        install(mysql("outage", "127.0.0.1", mdb.port(), db, "my"));
        runControl(true); // records are written only while a switch is on (SPEC 9, D-13; T-10-15; note 409)
        String first = build(j, "my-outage");
        eventually("the first run arrives", () -> count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", first) == 1);
        awaitCaughtUp("outage");

        mdb.stop();
        String second = build(j, "my-outage");
        String third = build(j, "my-outage");
        FreeStyleProject job = controlledJob(j, "my-outage-requests");
        reject(runRequest(job, "made while the server is down"));
        changeControl(true);
        awaitKind("outage", ExportStatus.Kind.NOT_DELIVERED);
        assertNotNull(status("outage").getLastFailure(), "the status names the failure: " + describe(status("outage")));

        mdb.startAgain();
        Thread.sleep(QUIET_MS); // bounded quiet period: proves an absence (no retry before its ten-minute delay)
        assertEquals(ExportStatus.Kind.NOT_DELIVERED, status("outage").getKind(), "no retry before its delay: " + describe(status("outage")));
        assertEquals(0, mdb.count(db, "SELECT count(*) FROM bc_run WHERE run_id IN (?, ?)", second, third), "premise: nothing was written yet");

        WebResponse retry = ChannelFixtures.postQuery(j, "admin", ExportFixtures.CONFIG_PAGE + "exportRetry", "target=outage");
        assertTrue(retry.getStatusCode() < 400, "the administrator's Retry now is accepted, got " + retry.getStatusCode());
        eventually("the outage runs arrive after Retry now", () -> count(db, "SELECT count(*) FROM bc_run WHERE run_id IN (?, ?)", second, third) == 2);
        awaitCaughtUp("outage");
        assertEquals(ExportStatus.Kind.DELIVERING, status("outage").getKind(), describe(status("outage")));

        YearMonth month = thisMonth();
        Set<String> expected = new TreeSet<>();
        Set<String> captureMarkers = new TreeSet<>();
        Map<String, Path> files = new LinkedHashMap<>();
        files.put("runs", ExportFixtures.runs(month));
        files.put("changes", ExportFixtures.changes(month));
        files.put("entities", ExportFixtures.outbox(month));
        for (Map.Entry<String, Path> f : files.entrySet()) {
            assertTrue(Files.exists(f.getValue()), "premise: the workload wrote " + f.getValue());
            for (Map.Entry<Long, String> line : linesWithOffsets(f.getValue()).entrySet()) {
                String id = f.getKey() + "/" + StoreDataFixtures.monthName(month) + "/" + String.format(Locale.ROOT, "%012d", line.getKey())
                        + "-" + lineHash(line.getValue());
                if ("entities".equals(f.getKey()) && isCaptureMarker(line.getValue())) {
                    captureMarkers.add(id); // design 5: the start of capture, no entity's event; no target kind delivers it
                } else {
                    expected.add(id); // every other line, a malformed one included, is an event the target owes
                }
            }
        }
        // Guard: the one kind of line left out is there, so leaving it out hides nothing else.
        assertFalse(captureMarkers.isEmpty(), "premise (design 5, spec-review-d89 SG-D89-03, SG-D89-07): capture started in this row,"
                + " so this month's outbox holds a {\"mark\":\"capture\"} line with no entity and no key: "
                + linesWithOffsets(files.get("entities")).values());
        List<String> stored = new ArrayList<>();
        for (Map<String, String> row : mdb.query(db, "SELECT event_id FROM bc_event WHERE event_id NOT LIKE 'snapshot/%'")) {
            stored.add(row.get("event_id"));
        }
        for (String marker : captureMarkers) {
            assertFalse(stored.contains(marker), "a capture marker is no event, and bc_event never holds it: " + marker);
        }
        assertEquals(expected, new TreeSet<>(stored), "bc_event holds every event line of this month's files (every line but the"
                + " outbox's capture markers), and nothing else");
        assertEquals(new TreeSet<>(stored).size(), stored.size(), "each event is held once");
        for (String runId : new String[] {first, second, third}) {
            assertEquals(1, mdb.count(db, "SELECT count(*) FROM bc_run WHERE run_id = ?", runId), runId + " is held once");
        }
    }

    /**
     * Whether an outbox line is the marker written when capture starts (design section 5; its form
     * {@code {"mark":"capture","at":...}} as spec-review-d89 SG-D89-03 records it): {@code mark} is
     * {@code capture} and the line names no {@code entity} and no {@code key}. Any other line,
     * including one that cannot be read as JSON, is not a marker.
     */
    private static boolean isCaptureMarker(String line) {
        JSONObject json;
        try {
            json = JSONObject.fromObject(line);
        } catch (RuntimeException e) {
            return false;
        }
        return "capture".equals(json.optString("mark", null)) && !json.has("entity") && !json.has("key");
    }

    private static long count(String db, String sql, Object... args) {
        try {
            return mdb.count(db, sql, args);
        } catch (SQLException e) {
            return -1;
        }
    }
}
