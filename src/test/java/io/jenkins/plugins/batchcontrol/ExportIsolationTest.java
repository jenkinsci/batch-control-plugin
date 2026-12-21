package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import hudson.model.Result;
import io.jenkins.plugins.batchcontrol.model.CauseType;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.Store;
import java.util.ArrayList;
import java.util.List;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.approve;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitKind;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.database;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.failingBuild;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 14, fourth D-89 criterion, second half: "a target that is down never delays or fails a
 * store write or a queue decision" (design section 7 "Isolation", section 12 "Store behaviour is
 * unchanged"). Matrix rows T-14-27 and T-14-28 (note 408).
 *
 * <p>Three targets are down in three ways while the rows time the operations: a webhook whose
 * receiver holds every request (request timeout one hour), a database target on a closed port, and
 * a database target behind a TCP proxy that accepts and never answers. A writer that waited on any
 * of them would take seconds (the database connect timeout is 10 s) or forever; the bound of 4 s per
 * operation is the one D-88 used for "never delays" (ChannelDeliveryTest). A timed operation that
 * goes through the web layer is preceded by an untimed page view, so its time is the operation's
 * and not the web layer's cold start (note 411).
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 5, 7 and 12 and
 * the frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportIsolationTest {

    /** The most one operation may take while every target is down. */
    static final long BOUND_MS = 4_000;

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private ExportDatabaseFixtures.TcpProxy blackhole;
    private String marker;

    @BeforeAll
    public static void knobs() {
        CLASS_TUNABLES.fast().poster("requestTimeoutSeconds", "3600");
    }

    @AfterAll
    public static void restoreKnobs() {
        CLASS_TUNABLES.restore();
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        receiver = new ExportFixtures.Receiver();
        blackhole = new ExportDatabaseFixtures.TcpProxy(ChannelFixtures.closedPort(), ExportDatabaseFixtures.TcpProxy.Mode.HOLD);
        ExportFixtures.secure(j);
        ChannelFixtures.secretText("sig", "export-signing-secret");
        marker = ChannelFixtures.marker("stall");
        ChannelFixtures.secretText("stall-hook", receiver.url(marker));
        ExportDatabaseFixtures.databaseCredential("db", "writer", "unused");
        receiver.hold();
        install(webhook("stalled-hook", "stall-hook", "sig"),
                database("closed-db", "127.0.0.1", ChannelFixtures.closedPort(), "audit", "batch_control", "db"),
                database("silent-db", "127.0.0.1", blackhole.port(), "audit", "batch_control", "db"));
        build(j, "iso-wake");
        receiver.awaitDeliveries(marker, 1);
        eventually("premise: the silent database accepted a connection", () -> blackhole.accepted.get() > 0);
        awaitKind("closed-db", ExportStatus.Kind.NOT_DELIVERED);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (receiver != null) {
            receiver.close();
        }
        if (blackhole != null) {
            blackhole.close();
        }
    }

    /**
     * T-14-27: with the three targets down (premise: the held webhook request is still unanswered,
     * the silent database accepted a connection, the closed one is NOT_DELIVERED), five run requests
     * are created and rejected, a run record is appended through {@code Store.get()}, a failed build
     * opens an incident that is acknowledged: each store write returns within 4 s, none throws, and
     * the stored states are the ones written. Guard: the held webhook request is still unanswered
     * afterwards, so the writer was stuck on it throughout.
     */
    @Test
    public void t_14_27_downTargetsNeverDelayAStoreWrite() throws Exception {
        runControl(true);
        FreeStyleProject job = controlledJob(j, "iso-batch");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long start = System.nanoTime();
            String id = runRequest(job, "isolation " + i);
            reject(id);
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < BOUND_MS, "creating and rejecting a request must not wait for a down target; took " + ms + " ms");
            ids.add(id);
        }
        for (String id : ids) {
            assertEquals(RequestStatus.REJECTED, RunRequestService.get().load(id).getStatus(), "the write was stored: " + id);
        }
        long start = System.nanoTime();
        Store.get().appendRunRecord(new RunRecord("iso-direct#1", "iso-direct", 1, CauseType.USER, "SUCCESS",
                BatchClock.clock().instant(), 3L));
        long appendMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(appendMs < BOUND_MS, "a run record append must not wait for a down target; took " + appendMs + " ms");
        assertTrue(Store.get().listRunRecords(ExportFixtures.thisMonth()).stream().anyMatch(r -> "iso-direct#1".equals(r.getRunId())),
                "the appended run record is stored");

        Incident incident = failingBuild(j, "iso-failing", "isolation");
        start = System.nanoTime();
        ExportFixtures.acknowledgeIncident(incident.getId());
        long ackMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(ackMs < BOUND_MS, "an incident transition must not wait for a down target; took " + ackMs + " ms");

        assertTrue(receiver.to(marker).stream().allMatch(d -> d.status == 0),
                "guard: the held webhook request was never answered, so the writer stayed stuck: " + receiver.summary(marker));
    }

    /**
     * T-14-28: with the same three targets down, a Build Now of an approval-required job by u1 is
     * refused within 4 s and blocked (standard triple: queue empty, next build number unchanged, no
     * build after waiting); an approved run starts within 4 s of the approval, ends SUCCESS and its
     * request is EXECUTED; a build of an uncontrolled job is scheduled and runs. Guard: the held
     * webhook request is still unanswered.
     *
     * <p>Before the timer starts, u1 opens the job's page once, untimed (note 411). Without it the
     * timed Build Now was the first HTTP request of the JVM and carried the web layer's cold start:
     * the login, the first rendering of Jenkins' pages and Stapler's first dispatch. With this
     * set-up that first request took about 2.1 s with no export target at all, the same as with the
     * three targets down, and up to 5.7 s on GitHub Actions. A page view reaches no queue decision,
     * so the timed Build Now is still the first decision made while the targets are down.
     */
    @Test
    public void t_14_28_downTargetsNeverDelayOrFailAQueueDecision() throws Exception {
        runControl(true);
        FreeStyleProject job = controlledJob(j, "iso-gated");
        int next = job.getNextBuildNumber();
        long warmStart = System.nanoTime();
        WebResponse page = ChannelFixtures.getQuery(j, "u1", "job/iso-gated/", null);
        long warmMs = (System.nanoTime() - warmStart) / 1_000_000;
        assertEquals(200, page.getStatusCode(), "premise: u1 opens the job page (the untimed warm-up of the web layer, note 411)");
        long start = System.nanoTime();
        WebResponse buildNow = ChannelFixtures.postQuery(j, "u1", "job/iso-gated/build", "delay=0sec");
        long refuseMs = (System.nanoTime() - start) / 1_000_000;
        System.out.println("T-14-28 timing: untimed warm-up " + warmMs + " ms, refused Build Now " + refuseMs + " ms");
        assertTrue(refuseMs < BOUND_MS, "the queue decision must not wait for a down target; took " + refuseMs
                + " ms (the untimed warm-up before it took " + warmMs + " ms)");
        assertTrue(buildNow.getStatusCode() >= 400, "premise: the direct Build Now is refused, got " + buildNow.getStatusCode());
        j.waitUntilNoActivity();
        assertTrue(j.jenkins.getQueue().isEmpty(), "blocked: the queue is empty");
        assertEquals(next, job.getNextBuildNumber(), "blocked: no build number was allocated");
        assertEquals(0, job.getBuilds().size(), "blocked: no build ran");

        String id = runRequest(job, "approved while every target is down");
        start = System.nanoTime();
        approve(id);
        eventually("the approved run starts", () -> job.getLastBuild() != null);
        long startMs = (System.nanoTime() - start) / 1_000_000;
        System.out.println("T-14-28 timing: approved run started " + startMs + " ms after the approval");
        assertTrue(startMs < BOUND_MS, "the approved run must start without waiting for a down target; took " + startMs + " ms");
        j.waitUntilNoActivity();
        assertNotNull(job.getLastBuild(), "the approved run exists");
        assertEquals(Result.SUCCESS, job.getLastBuild().getResult(), "the approved run succeeds");
        assertEquals(RequestStatus.EXECUTED, RunRequestService.get().load(id).getStatus(), "the request is EXECUTED");

        start = System.nanoTime();
        String plain = build(j, "iso-plain");
        long plainMs = (System.nanoTime() - start) / 1_000_000;
        System.out.println("T-14-28 timing: uncontrolled build " + plainMs + " ms");
        assertEquals("iso-plain#1", plain, "an uncontrolled build runs");
        assertTrue(plainMs < BOUND_MS * 3, "an uncontrolled build is not held back by a down target; took " + plainMs + " ms");

        assertTrue(receiver.to(marker).stream().allMatch(d -> d.status == 0),
                "guard: the held webhook request was never answered: " + receiver.summary(marker));
    }
}
