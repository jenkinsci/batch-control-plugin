package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.GlobalMatrixAuthorizationStrategy;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedCause;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.matrixauth.PermissionEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 4 (restart durability of approved-but-unsubmitted requests) and item 7
 * (recovery-time expiry judgment). Matrix rows T-04-02, T-07-04 and T-RT-17.
 *
 * T-RT-17 approximation (matrix note 11): the exact "scheduleBuild2 done, onStarted not
 * reached" crash timing is reproduced by submitting under quiet-down (the item is queued
 * but no build starts) and then restarting the session, so both a restored queue item and
 * the startup recovery could try to run the request; requestId-based idempotency must
 * leave exactly one build.
 *
 * T-04-02 and T-07-04 reach "approved, never submitted" by letting the queue refuse the approved
 * submission ({@link QueueRefusalFixtures}). They used to clear the queue after approving under
 * quiet-down; under D-72b (7) a cancelled approved queue item is no longer resubmitted, so that
 * fixture would now model a different case (matrix note 265; T-05-87 pins that case).
 *
 * <p>The recovery submits from a timer shortly after startup (issue #200), so each restarted session
 * first waits for its observable effect ({@link RecoveryWaitFixtures}, matrix note 395): T-04-02 and
 * T-07-04 until their request has left APPROVED; T-RT-17, whose own request the recovery must leave
 * alone, until a sentinel request planted before the restart has been recovered.
 *
 * Written from docs/SPEC.md and docs/TEST-MATRIX.md only (no src/main knowledge).
 */
@Tag("core")
public class RestartRecoveryTest {

    private static final Instant T0 = Instant.parse("2026-09-20T09:00:00Z");
    private static final String JOB = "batch-x";

    @RegisterExtension
    final JenkinsSessionExtension session = new JenkinsSessionExtension();

    private String requestId;
    private String sentinelId;

    @AfterEach
    public void resetClock() {
        BatchClock.reset();
    }

    /** T-04-02: an APPROVED request with no queue item is submitted exactly once after restart. */
    @Test
    public void t_04_02_approvedUnsubmittedRunsExactlyOnceAfterRestart() throws Throwable {
        session.then(r -> {
            FreeStyleProject job = prepare(r);
            RunRequest request = createAsU1(r, job);

            // the queue refuses the approved submission, so the request is approved and never
            // submitted (not a cancelled queue item: D-72b (7), matrix note 265)
            QueueRefusalFixtures.refusedBeforeTheGate(job, () -> approveAsA1(request.getId()));
            assertTrue(r.jenkins.getQueue().isEmpty(), "premise: nothing was queued");

            requestId = request.getId();
            assertEquals(RequestStatus.APPROVED, RunRequestService.get().load(requestId).getStatus());
            assertTrue(job.getBuilds().isEmpty(), "no build may exist before the restart");
        });
        session.then(r -> {
            // the recovery submits from a timer after startup (note 395)
            RecoveryWaitFixtures.awaitLeftApproved("the approved, never submitted request " + requestId, requestId);
            r.waitUntilNoActivity();
            FreeStyleProject job = r.jenkins.getItemByFullName(JOB, FreeStyleProject.class);
            assertNotNull(job);
            assertEquals(1, job.getBuilds().size(), "startup recovery must submit the approved request exactly once");
            assertEquals(2, job.getNextBuildNumber());

            FreeStyleBuild build = job.getBuildByNumber(1);
            ApprovedCause cause = build.getCause(ApprovedCause.class);
            assertNotNull(cause, "the recovered run must carry the ApprovedCause");
            assertEquals(requestId, cause.getRequestId());

            RunRequest reloaded = RunRequestService.get().load(requestId);
            assertEquals(RequestStatus.EXECUTED, reloaded.getStatus(), "the request must be marked executed after the recovered run");
            assertNotNull(reloaded.getExecutedRunId());
        });
    }

    /** T-07-04: downtime longer than approvedRunTimeout does NOT expire the request; recovery-time judgment. */
    @Test
    public void t_07_04_recoveryJudgesExpiryFromRecoveryTimeNotApprovalTime() throws Throwable {
        session.then(r -> {
            BatchClock.setForTest(Clock.fixed(T0, ZoneOffset.UTC));
            BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
            cfg.setApprovedRunTimeoutMinutes(60);
            cfg.save();

            FreeStyleProject job = prepare(r);
            RunRequest request = createAsU1(r, job);
            // approved and never submitted, without cancelling a queue item (D-72b (7), note 265)
            QueueRefusalFixtures.refusedBeforeTheGate(job, () -> approveAsA1(request.getId()));
            assertTrue(r.jenkins.getQueue().isEmpty(), "premise: nothing was queued");

            requestId = request.getId();
            assertEquals(RequestStatus.APPROVED, RunRequestService.get().load(requestId).getStatus());
        });

        // matrix note 3: the controller stays down for 61 minutes (clock moves between sessions)
        BatchClock.setForTest(Clock.fixed(T0.plus(Duration.ofMinutes(61)), ZoneOffset.UTC));

        session.then(r -> {
            // the recovery submits from a timer after startup (note 395); an EXPIRED request has left
            // APPROVED too, and the assertion below then says so
            RecoveryWaitFixtures.awaitLeftApproved("the approved, never submitted request " + requestId, requestId);
            r.waitUntilNoActivity();
            RunRequest reloaded = RunRequestService.get().load(requestId);
            assertNotEquals(RequestStatus.EXPIRED, reloaded.getStatus(), "restart downtime is the documented exception: the request must not expire");

            FreeStyleProject job = r.jenkins.getItemByFullName(JOB, FreeStyleProject.class);
            assertEquals(1, job.getBuilds().size(), "the recovered approval must be submitted normally");
            assertEquals(RequestStatus.EXECUTED,
                    RunRequestService.get().load(requestId).getStatus());
        });
    }

    /**
     * T-RT-17: queued-but-not-started at shutdown -> after restart exactly one build (no duplicate).
     * The dedup is judged once the recovery has submitted a sentinel request (note 395).
     */
    @Test
    public void t_rt_17_noDuplicateBuildWhenQueuedItemSurvivesRestart() throws Throwable {
        session.then(r -> {
            FreeStyleProject job = prepare(r);
            RunRequest request = createAsU1(r, job);
            // note 395: a sentinel the recovery must submit, so the dedup is judged after the recovery ran
            FreeStyleProject sentinel = RecoveryWaitFixtures.sentinelJob(r);
            String sentinelRequest = createAsU1(r, sentinel).getId();
            QueueRefusalFixtures.refusedBeforeTheGate(sentinel, () -> approveAsA1(sentinelRequest));
            RecoveryWaitFixtures.assertSentinelPlanted(r, sentinelRequest);
            sentinelId = sentinelRequest;

            r.jenkins.doQuietDown();
            approveAsA1(request.getId());
            // scheduleBuild2 has completed but onStarted was never reached: the item is
            // still in the queue when the session shuts down (crash-gap approximation)
            assertEquals(1, r.jenkins.getQueue().getItems().length);
            assertTrue(job.getBuilds().isEmpty());
            requestId = request.getId();
        });
        session.then(r -> {
            // the request's run is restored from queue.xml, so it gives no sign of the recovery, which
            // runs from a timer after startup; wait until the recovery has submitted the sentinel (note 395)
            RecoveryWaitFixtures.awaitSentinelRecovered(r, sentinelId);
            r.waitUntilNoActivity();
            FreeStyleProject job = r.jenkins.getItemByFullName(JOB, FreeStyleProject.class);
            assertEquals(1, job.getBuilds().size(), "restored queue item + startup recovery must be deduplicated by requestId: "
                    + "exactly one build per request");
            assertEquals(2, job.getNextBuildNumber());

            RunRequest reloaded = RunRequestService.get().load(requestId);
            assertEquals(RequestStatus.EXECUTED, reloaded.getStatus());
            assertNotNull(reloaded.getExecutedRunId());
        });
    }

    // ---------------------------------------------------------------- helpers

    /** Refuses armed jobs before Batch Control's queue gate (QueueRefusalFixtures, note 265). */
    @TestExtension
    public static final class RefuseBeforeGate extends QueueRefusalFixtures.RefusingHandler {
    }

    /** Installs a persistable security setup, run control and the protected job. */
    private FreeStyleProject prepare(JenkinsRule r) throws Exception {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        GlobalMatrixAuthorizationStrategy strategy = new GlobalMatrixAuthorizationStrategy();
        strategy.add(Jenkins.ADMINISTER, PermissionEntry.user("admin"));
        for (String userId : new String[] {"u1", "a1"}) {
            strategy.add(Jenkins.READ, PermissionEntry.user(userId));
            strategy.add(Item.READ, PermissionEntry.user(userId));
        }
        strategy.add(Item.BUILD, PermissionEntry.user("u1")); // D-38 (#24)
        strategy.add(BatchControlPermissions.REQUEST, PermissionEntry.user("u1"));
        strategy.add(BatchControlPermissions.APPROVE, PermissionEntry.user("a1"));
        r.jenkins.setAuthorizationStrategy(strategy);

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(Arrays.asList("a1"));
        cfg.save();

        FreeStyleProject job = r.createFreeStyleProject(JOB);
        job.addProperty(new BatchControlJobProperty(true));
        return job;
    }

    private RunRequest createAsU1(JenkinsRule r, FreeStyleProject job) {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get()
                    .create(job, new LinkedHashMap<>(), "restart durability run", "a1");
        }
    }

    private void approveAsA1(String id) {
        try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
            RunRequestService.get().approve(id, "ok");
        }
    }
}
