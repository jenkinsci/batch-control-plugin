package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Run;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.TaskListener;
import hudson.model.User;
import hudson.model.listeners.RunListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.GlobalMatrixAuthorizationStrategy;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedCause;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.matrixauth.PermissionEntry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 4 ("승인됐지만 큐 투입 전 재시작된 요청은 재시작 후 자동으로 큐에 투입된다(중복 투입 없음)")
 * under one startup ordering: Batch Control's restart recovery runs, and the recovered run starts,
 * before core has restored its queue. Matrix row T-RT-21, note 382 (issue #200).
 *
 * <p>Both core's queue restore ({@code hudson.model.Queue.init}) and Batch Control's recovery are
 * initializers after {@code JOB_CONFIG_ADAPTED} (docs/ARCHITECTURE.md section 2), so the reactor
 * may run them in either order. {@link QueueRestoreHold} makes the order deterministic: it holds
 * the queue restore until a build of the job has started, at most
 * {@link QueueRestoreHold#LIMIT_SECONDS}. "Approved, never queued" is reached as in T-05-131: the
 * request is approved while the test's queue handler refuses the job before the gate
 * ({@link QueueRefusalFixtures#refusedBeforeTheGate}). Persistable security as in
 * RestartRecoveryTest (a matrix strategy, the dummy realm).
 *
 * <p>Tagged {@code core} (note 330 (a) an approved run is queued exactly once, (c) persistence
 * across a restart): the ordering was seen once on ci.jenkins.io (Windows, JDK 21) through
 * T-05-131's guard; this row reproduces it on every run.
 *
 * <p>The restarted session waits until the request has left APPROVED before it waits for the queue
 * to drain: the recovery submits from a timer after startup, which may be after the test body has
 * started (matrix note 395).
 *
 * <p>Written from docs/SPEC.md item 4, docs/TEST-MATRIX.md (T-RT-17, T-05-131), docs/ARCHITECTURE.md
 * section 2 and core 2.568.3's {@code Queue#init} and {@code Queue#load} (no src/main knowledge).
 */
@Tag("core")
public class RequestRecoveryBeforeQueueRestoreTest {

    private static final String JOB = "rq-order";
    private static final String VALUE = "recovered-once";

    @RegisterExtension
    final JenkinsSessionExtension session = new JenkinsSessionExtension();

    private String requestId;

    /** Refuses armed jobs before Batch Control's queue gate (QueueRefusalFixtures). */
    @TestExtension
    public static final class RefuseBeforeGate extends QueueRefusalFixtures.RefusingHandler {
    }

    /** Tells {@link QueueRestoreHold} when a build starts. */
    @TestExtension
    public static final class BuildStartSignal extends RunListener<Run<?, ?>> {
        @Override
        public void onStarted(Run<?, ?> run, TaskListener listener) {
            QueueRestoreHold.buildStarted(run.getParent().getFullName());
        }
    }

    /**
     * T-RT-21 (SPEC 4, issue #200): a request is approved while the queue refuses its run (premise:
     * APPROVED, no build, next build number 1, nothing queued). At the next startup core's queue
     * restore is held until a build of the job has started (at most 10 s), so a run the recovery
     * submits can start before core has read {@code queue.xml}; an implementation that submits
     * only after the restore starts nothing while it is held, the hold expires and that is not a
     * failure. After startup the job has exactly one build, number 1, with the request's value and
     * an {@code ApprovedCause} naming the request; the request is EXECUTED; nothing is queued after
     * {@code waitUntilNoActivity()}; the next build number is 2. Fixture guards: the hold saw core's
     * queue-restore task exactly once, and the startup reactor runs tasks in parallel (otherwise
     * the hold would stall the recovery too and order nothing).
     */
    @Test
    public void t_rt_21_recoveryBeforeTheQueueRestoreStillRunsTheRequestExactlyOnce() throws Throwable {
        session.then(r -> {
            prepare(r);
            FreeStyleProject job = r.createFreeStyleProject(JOB);
            job.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("TARGET", "default-target")));
            setBatchControl(job, new BatchControlJobProperty(true));
            List<ParameterValue> values = new ArrayList<>();
            values.add(new StringParameterValue("TARGET", VALUE));
            String id = createAsU1(job, values);
            requestId = id;
            QueueRefusalFixtures.refusedBeforeTheGate(job, () -> approveAsA1(id));
            r.waitUntilNoActivity();
            assertEquals(RequestStatus.APPROVED, RunRequestService.get().load(id).getStatus(), "premise: approved, not queued");
            assertTrue(job.getBuilds().isEmpty(), "premise: nothing ran before the restart");
            assertEquals(1, job.getNextBuildNumber(), "premise: no build number was consumed before the restart");
            assertTrue(r.jenkins.getQueue().isEmpty(), "premise: nothing is queued before the restart");
        });
        QueueRestoreHold.arm(JOB);
        try {
            session.then(r -> {
                // the recovery submits from a timer after startup (issue #200), possibly after this body
                // has started; wait for its effect before waiting for the queue to drain (note 395)
                RecoveryWaitFixtures.awaitLeftApproved("the approved, never queued request " + requestId, requestId);
                r.waitUntilNoActivity();
                assertEquals(1, QueueRestoreHold.restoresSeen(),
                        "fixture: the hold must have seen core's queue-restore task (hudson.model.Queue.init) exactly once;"
                                + " is META-INF/services/hudson.init.InitReactorListener read, or did core rename the task?");
                assertTrue(Jenkins.PARALLEL_LOAD, "fixture: the startup reactor must run tasks in parallel"
                        + " (jenkins.model.Jenkins.parallelLoad), or holding the queue restore holds the recovery too");

                FreeStyleProject job = r.jenkins.getItemByFullName(JOB, FreeStyleProject.class);
                assertNotNull(job);
                assertEquals(1, job.getBuilds().size(), "SPEC 4: the recovered approval runs exactly once (the queue restore was held"
                        + " until a build started: " + QueueRestoreHold.releasedByBuildStart() + ")");
                FreeStyleBuild build = job.getBuildByNumber(1);
                assertNotNull(build, "guard: the one build is build 1");
                ApprovedCause cause = build.getCause(ApprovedCause.class);
                assertNotNull(cause, "guard: the recovered build carries the approval");
                assertEquals(requestId, cause.getRequestId(), "guard: the recovered build names its request");
                assertEquals(VALUE, build.getAction(ParametersAction.class).getParameter("TARGET").getValue(),
                        "guard: the recovered build receives the request's value");
                assertEquals(RequestStatus.EXECUTED, RunRequestService.get().load(requestId).getStatus(), "the request is EXECUTED");
                assertTrue(r.jenkins.getQueue().isEmpty(), "nothing is left in the queue");
                assertEquals(2, job.getNextBuildNumber(), "no second build number was consumed");
            });
        } finally {
            QueueRestoreHold.disarm();
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String createAsU1(FreeStyleProject job, List<ParameterValue> values) {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get().create(job, values, "recovery before the queue restore (#200)", "a1").getId();
        }
    }

    private static void approveAsA1(String id) {
        try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
            RunRequestService.get().approve(id, "approved before the restart");
        }
    }

    private static void prepare(JenkinsRule r) throws Exception {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        GlobalMatrixAuthorizationStrategy strategy = new GlobalMatrixAuthorizationStrategy();
        strategy.add(Jenkins.ADMINISTER, PermissionEntry.user("admin"));
        for (String userId : new String[] {"u1", "a1"}) {
            strategy.add(Jenkins.READ, PermissionEntry.user(userId));
            strategy.add(Item.READ, PermissionEntry.user(userId));
        }
        strategy.add(BatchControlPermissions.REQUEST, PermissionEntry.user("u1"));
        strategy.add(BatchControlPermissions.APPROVE, PermissionEntry.user("a1"));
        r.jenkins.setAuthorizationStrategy(strategy);
        r.jenkins.save();

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(List.of("a1"));
        cfg.save();
    }
}
