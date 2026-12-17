package io.jenkins.plugins.batchcontrol;

import hudson.model.Cause;
import hudson.model.CauseAction;
import hudson.model.Item;
import hudson.model.Items;
import hudson.model.JobProperty;
import hudson.model.Result;
import hudson.model.User;
import hudson.model.queue.QueueTaskFuture;
import hudson.triggers.TimerTrigger;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.policy.ActivationService;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedCause;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import org.htmlunit.Page;
import org.htmlunit.WebResponse;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlTextArea;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ActivationFixtures.isActivated;
import static io.jenkins.plugins.batchcontrol.ActivationFixtures.recordsFor;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.assertClientError;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.assertSuccess;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.decideRun;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.excerpt;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.post;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.runRequestIds;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRun;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.activate;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #205: a Pipeline {@code properties([batchControl(...)])} step (workflow-multibranch's
 * {@code properties} step; {@code batchControl} is the job property's symbol) has the same effect
 * as saving the same values on the job's configure page. While run control is on every job
 * created carries a Batch Control property from the creation lock (D-31, D-34), so the step meets
 * a job that already holds one (matrix note 42 describes the same shadowing for fixtures). The
 * maintainer's expected behaviour, from the issue: the job holds exactly one Batch Control
 * property, its settings are in force from the job's next start after the step's build, and the
 * rules of a configure-page save apply to it as well (SPEC 5, 6 and 6a; D-31, D-34, D-46).
 *
 * <p>Matrix rows T-06-115 .. T-06-118, T-06a-116 and T-06a-117 (note 383). Each step row has a
 * configure-page twin that performs the same steps with a configure-page save instead of the step
 * and asserts the same outcome (T-06-117 for T-06-115/116, T-06a-117 for T-06a-116); T-06-118 is
 * the step on a job without the property, the path that has to keep working.
 *
 * <p>What a configure-page save does, derived from SPEC and the existing rows: the saved values
 * are the job's only Batch Control property (T-CFG-15) and apply to the next start (SPEC 3: the
 * job's approver list in force at decision time, T-SEC-47; T-05-06: an approver outside the job's
 * list is refused at submission; SPEC 6: approvalRequired, blockUpstream and allowedUpstreamJobs);
 * on a job that is not activated a save never activates it, its timer and upstream causes stay
 * refused, and no ACTIVATED record or activation request appears (SPEC 6a, T-06a-10);
 * approvalRequired governs human runs only (D-46 (a), T-06a-54), and once activated the cleared
 * switches let timer and upstream causes through (T-08-26/27, T-08-289).
 *
 * <p>Users: {@code admin} (Overall/Administer, on the approver list for the self-approved run of
 * T-06a-116/117), {@code u1} (Overall/Read, Job/Read, Job/Build, BatchControl/Request: Job/Build
 * so that a refused Build measures the run gate, not core's permission check), {@code a1} and
 * {@code a2} (Overall/Read, Job/Read, BatchControl/Approve). Upstream jobs {@code up},
 * {@code other-up} and {@code feeder} and the job {@code fresh} are created while run control is
 * off, so they are activated at creation (D-45) and carry no property.
 *
 * <p>Written from docs/SPEC.md, docs/DECISIONS.md, docs/TEST-MATRIX.md and issue #205 only (no
 * src/main knowledge).
 */
@WithJenkins
public class NewJobPropertiesStepTest {

    /** The values of the issue's reproduction, with this instance's user and job ids. */
    private static final String TIGHTENING_STEP = "properties([batchControl(approvalRequired: true, blockTimer: false,"
            + " blockUpstream: true, jobApprovers: ['a2'], allowedUpstreamJobs: ['up'])])\n"
            + "echo 'properties step done'\n";

    /** The three switches of the D-34 lock cleared, as T-06a-10 clears them on the configure page. */
    private static final String CLEARING_STEP = "properties([batchControl(approvalRequired: false, blockTimer: false,"
            + " blockUpstream: false)])\n"
            + "echo 'properties step done'\n";

    private static final String NO_STEP = "echo 'no properties step'\n";

    private JenkinsRule j;
    private WorkflowJob up;
    private WorkflowJob otherUp;
    private WorkflowJob feeder;
    private WorkflowJob fresh;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1", "a2"));

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setApprovers(Arrays.asList("a1", "a2", "admin"));
        cfg.save();
        up = j.jenkins.createProject(WorkflowJob.class, "up");
        otherUp = j.jenkins.createProject(WorkflowJob.class, "other-up");
        feeder = j.jenkins.createProject(WorkflowJob.class, "feeder");
        fresh = j.jenkins.createProject(WorkflowJob.class, "fresh");
        cfg.setRunControlEnabled(true);
        cfg.save();
        assertTrue(BatchControlGlobalConfiguration.get().isRunControlEnabled(), "fixture: run control must be on");
    }

    /**
     * T-06-115 (#205): run control on; the Pipeline job {@code target} was created under run
     * control and its property set to approvalRequired=false, blockTimer=false,
     * blockUpstream=false and empty lists (one property, premise); it is activated. Its script runs
     * the tightening {@code properties} step and the administrator builds it once. The job then
     * holds exactly one Batch Control property, in memory and in its stored config.xml, and it is
     * the step's (the instance the plugin reads carries the step's values).
     */
    @Test
    public void t_06_115_propertiesStepLeavesOneBatchControlPropertyWithTheStepsValues() throws Exception {
        WorkflowJob job = openActivatedJob("target", TIGHTENING_STEP);
        adminBuildsOnce(job);

        assertOnlyProperty(job, "#205: after the properties step's build", true, false, true,
                List.of("a2"), List.of("up"));
    }

    /**
     * T-06-116 (#205, the issue's reproduction): as T-06-115, plus a pending request by u1
     * designating [a1, a2] submitted before the step's build. From the next start the step's
     * settings are in force: u1's plain Build is refused with the approval guidance (blocking
     * triple); a1, who is not on the job's list, cannot approve the pending request (4xx, PENDING,
     * no decidedBy, triple) and cannot be designated on a new one (4xx, nothing stored); the
     * upstream job {@code other-up} cannot trigger it (triple). Guards: a2 approves the same
     * request and its run executes once ({@code ApprovedCause}, EXECUTED, decidedBy a2), and
     * {@code up} triggers a run whose {@code UpstreamCause} names it.
     */
    @Test
    @Tag("core")
    public void t_06_116_propertiesStepSettingsAreInForceFromTheNextStart() throws Exception {
        WorkflowJob job = openActivatedJob("target", TIGHTENING_STEP);
        String pending = submitRunOk(j, "u1", job, "month-end batch, two approvers", "a1", "a2");
        adminBuildsOnce(job);
        assertEquals(RequestStatus.PENDING, RunRequestService.get().load(pending).getStatus(),
                "premise: the request designating a1 and a2 is still pending after the step's build");

        assertTightenedSettingsInForce(job, pending, "the properties step");
    }

    /**
     * T-06-117 (#205, guard of T-06-115/116): the same fixture with a script that runs no
     * {@code properties} step; the administrator builds it once, then saves the same values on the
     * job's configure page. The job holds one Batch Control property with those values, and every
     * outcome of T-06-116 holds.
     */
    @Test
    public void t_06_117_configurePageSaveOfTheSameValuesIsInForceFromTheNextStart() throws Exception {
        WorkflowJob job = openActivatedJob("target", NO_STEP);
        String pending = submitRunOk(j, "u1", job, "month-end batch, two approvers", "a1", "a2");
        adminBuildsOnce(job);
        saveOnConfigurePage(job, true, false, true, List.of("a2"), List.of("up"));

        assertOnlyProperty(job, "the configure-page save", true, false, true, List.of("a2"), List.of("up"));
        assertEquals(RequestStatus.PENDING, RunRequestService.get().load(pending).getStatus(),
                "premise: the request designating a1 and a2 is still pending after the save");
        assertTightenedSettingsInForce(job, pending, "the configure-page save");
    }

    /**
     * T-06-118 (#205, guard): the job {@code fresh}, created while run control was off, carries no
     * Batch Control property (premise) and is activated (D-45). Its script runs the tightening
     * step and the administrator builds it once. It then holds exactly one Batch Control property,
     * the step's, and the step's settings are in force as in T-06-116 (without the pending
     * request: a1 is refused at submission, and a2's request is approved and runs).
     */
    @Test
    public void t_06_118_propertiesStepOnAJobWithoutThePropertyInstallsOnlyItsOwn() throws Exception {
        assertTrue(batchControlProperties(fresh).isEmpty(), "premise: fresh carries no Batch Control property");
        assertTrue(isActivated(fresh), "premise (D-45): fresh was created while run control was off");
        fresh.setDefinition(new CpsFlowDefinition(TIGHTENING_STEP, true));
        adminBuildsOnce(fresh);

        assertOnlyProperty(fresh, "the properties step on a job without the property", true, false, true,
                List.of("a2"), List.of("up"));
        assertTightenedSettingsInForce(fresh, null, "the properties step on a job without the property");
    }

    /**
     * T-06a-116 (#205; SPEC 6a, D-46): run control on; the Pipeline job {@code locked} was created
     * under run control, so it carries the D-34 lock (one property, approvalRequired, blockTimer
     * and blockUpstream on, no lists) and is not activated (premises). Its script runs a
     * {@code properties} step that clears the three switches; it runs once as the administrator's
     * self-approved run request (SPEC 2), since its plain Build needs an approval (SPEC 6). The
     * outcome is the one of a configure-page save of the same values (T-06a-117): one property with
     * the three switches off; still not activated, no ACTIVATED record, no activation request; a
     * timer cause and an upstream cause are refused (triple); u1's plain Build is admitted
     * (approvalRequired governs human runs, D-46 (a)); after an approved activation the timer
     * cause and the upstream job are admitted.
     */
    @Test
    public void t_06a_116_propertiesStepClearingTheLockOfANotActivatedJobDoesNotActivateIt() throws Exception {
        WorkflowJob job = lockedJob("locked", CLEARING_STEP);
        adminRunsOnceThroughAnApprovedRequest(job);

        assertClearedLockOutcome(job, "the properties step");
    }

    /**
     * T-06a-117 (#205, guard of T-06a-116; T-06a-10 on a Pipeline job): the same fixture with a
     * script that runs no {@code properties} step; the administrator's self-approved run, then
     * the administrator unticks the three switches on the job's configure page. Every outcome of
     * T-06a-116 holds.
     */
    @Test
    public void t_06a_117_configurePageClearingTheLockOfANotActivatedJobDoesNotActivateIt() throws Exception {
        WorkflowJob job = lockedJob("locked", NO_STEP);
        adminRunsOnceThroughAnApprovedRequest(job);
        saveOnConfigurePage(job, false, false, false, List.of(), List.of());

        assertClearedLockOutcome(job, "the configure-page save");
    }

    // ---------------------------------------------------------------- shared outcomes

    /**
     * The settings approvalRequired=true, blockUpstream=true, jobApprovers [a2] and
     * allowedUpstreamJobs [up] are in force. {@code pendingBoth} is a pending request designating
     * a1 and a2 made before the change, or null.
     */
    private void assertTightenedSettingsInForce(WorkflowJob job, String pendingBoth, String how) throws Exception {
        String name = job.getFullName();
        int next = job.getNextBuildNumber();
        int builds = job.getBuilds().size();
        assertTrue(job.getACL().hasPermission2(User.getById("u1", true).impersonate2(), Item.BUILD),
                "premise: u1 holds Job/Build on " + name + ", so a refusal is the run gate's");

        WebResponse build = post(j, "u1", job.getUrl() + "build", new ArrayList<>());
        assertTrue(build.getStatusCode() >= 400, "SPEC 6 (#205): after " + how + " set approvalRequired, u1's plain"
                + " Build of " + name + " must be refused, got HTTP " + build.getStatusCode() + ": "
                + excerpt(build.getContentAsString()));
        assertTrue(build.getContentAsString().toLowerCase(Locale.ROOT).contains("approval"),
                "SPEC 6: the refusal must say that an approval is required: " + excerpt(build.getContentAsString()));
        assertRefused(job, next, builds, "u1's plain Build after " + how);

        if (pendingBoth != null) {
            assertClientError(decideRun(j, "a1", pendingBoth, "approve", "ok"), "SPEC 3 (#205): after " + how
                    + " set jobApprovers [a2], the approval by a1, who is not on the job's list,");
            RunRequest refused = RunRequestService.get().load(pendingBoth);
            assertEquals(RequestStatus.PENDING, refused.getStatus(), "a refused approval leaves the request PENDING");
            assertNull(refused.getDecidedBy(), "a refused approval names no decider");
            assertRefused(job, next, builds, "a1's refused approval after " + how);
        }
        Set<String> before = runRequestIds();
        assertClientError(submitRun(j, "u1", job, "designating a1 after the change", "a1"),
                "SPEC 3, T-05-06 (#205): after " + how + " set jobApprovers [a2], u1's request designating a1");
        assertEquals(before, runRequestIds(), "a refused designation stores no request");

        runUpstream(otherUp, name);
        assertRefused(job, next, builds, "SPEC 6 (#205): after " + how + " set blockUpstream with allowedUpstreamJobs [up],"
                + " the trigger from other-up");

        String approvable = pendingBoth != null ? pendingBoth
                : submitRunOk(j, "u1", job, "month-end batch, a2 only", "a2");
        assertSuccess(decideRun(j, "a2", approvable, "approve", "ok"), "guard: the approval by a2, who is on the job's list,");
        j.waitUntilNoActivity();
        RunRequest executed = RunRequestService.get().load(approvable);
        assertEquals(RequestStatus.EXECUTED, executed.getStatus(), "guard: a2's approval runs the request");
        assertEquals("a2", executed.getDecidedBy(), "guard: the request names a2 as its decider");
        assertEquals(builds + 1, job.getBuilds().size(), "guard: a2's approval runs exactly one build of " + name);
        WorkflowRun approved = job.getBuildByNumber(next);
        assertNotNull(approved, "guard: build #" + next + " of " + name + " is the approved run");
        assertNotNull(approved.getCause(ApprovedCause.class), "guard: the approved run carries the ApprovedCause");
        j.assertBuildStatusSuccess(approved);

        runUpstream(up, name);
        assertEquals(builds + 2, job.getBuilds().size(), "guard: the allow-listed upstream job up triggers one build of " + name);
        WorkflowRun fromUp = job.getBuildByNumber(next + 1);
        assertNotNull(fromUp, "guard: build #" + (next + 1) + " of " + name + " is up's");
        Cause.UpstreamCause cause = fromUp.getCause(Cause.UpstreamCause.class);
        assertNotNull(cause, "guard: the run carries an UpstreamCause");
        assertEquals("up", cause.getUpstreamProject(), "guard: the UpstreamCause names up");
        j.assertBuildStatusSuccess(fromUp);
    }

    /** The three switches of the lock are cleared on a job that is not activated (SPEC 6a, T-06a-10). */
    private void assertClearedLockOutcome(WorkflowJob job, String how) throws Exception {
        String name = job.getFullName();
        assertOnlyProperty(job, "#205: after " + how, false, false, false, List.of(), List.of());

        assertFalse(isActivated(job), "SPEC 6a: " + how + " must not activate " + name);
        assertTrue(recordsFor(ChangeType.ACTIVATED, name).isEmpty(), "SPEC 6a: no ACTIVATED record after " + how);
        assertTrue(ActivationService.get().list().isEmpty(),
                "SPEC 6a: " + how + " creates no activation request: " + ActivationService.get().list());

        int next = job.getNextBuildNumber();
        int builds = job.getBuilds().size();
        assertNull(job.scheduleBuild2(0, new CauseAction(new TimerTrigger.TimerTriggerCause())),
                "SPEC 6a: after " + how + " the timer cause of " + name + " (not activated) must be refused");
        assertRefused(job, next, builds, "SPEC 6a: the timer cause after " + how);
        runUpstream(feeder, name);
        assertRefused(job, next, builds, "SPEC 6a: after " + how + ", the trigger from feeder (" + name + " not activated)");

        WebResponse build = post(j, "u1", job.getUrl() + "build", new ArrayList<>());
        assertTrue(build.getStatusCode() < 400, "D-46 (a), T-06a-54 (#205): after " + how + " cleared approvalRequired,"
                + " u1's plain Build of " + name + " must be admitted, got HTTP " + build.getStatusCode() + ": "
                + excerpt(build.getContentAsString()));
        j.waitUntilNoActivity();
        WorkflowRun human = job.getBuildByNumber(next);
        assertNotNull(human, "u1's Build must have run as build #" + next + " of " + name);
        Cause.UserIdCause userCause = human.getCause(Cause.UserIdCause.class);
        assertNotNull(userCause, "u1's run carries a UserIdCause");
        assertEquals("u1", userCause.getUserId(), "u1's run names u1");
        j.assertBuildStatusSuccess(human);

        activate(job, "u1", "a1");
        QueueTaskFuture<WorkflowRun> timer = job.scheduleBuild2(0, new CauseAction(new TimerTrigger.TimerTriggerCause()));
        assertNotNull(timer, "T-08-289 (#205): activated, with blockTimer cleared by " + how + ", the timer cause of "
                + name + " must be admitted");
        j.assertBuildStatusSuccess(timer);
        runUpstream(feeder, name);
        assertEquals(builds + 3, job.getBuilds().size(), "T-08-27 (#205): activated, with blockUpstream cleared by " + how
                + ", the upstream job feeder must trigger one build of " + name);
        WorkflowRun fromFeeder = job.getBuildByNumber(next + 2);
        assertNotNull(fromFeeder, "build #" + (next + 2) + " of " + name + " is feeder's");
        Cause.UpstreamCause upstream = fromFeeder.getCause(Cause.UpstreamCause.class);
        assertNotNull(upstream, "feeder's run carries an UpstreamCause");
        assertEquals("feeder", upstream.getUpstreamProject(), "the UpstreamCause names feeder");
    }

    /**
     * The matrix's blocking triple, each part naming {@code what} was refused: the queue is empty,
     * the next build number is unchanged and no build was added after the instance settled.
     */
    private void assertRefused(WorkflowJob job, int nextBefore, int buildsBefore, String what) throws Exception {
        String refused = what + " must be refused at queue entry: ";
        assertEquals(0, j.jenkins.getQueue().getItems().length, refused + "the queue must be empty");
        j.waitUntilNoActivity();
        assertEquals(nextBefore, job.getNextBuildNumber(), refused + "the next build number of " + job.getFullName()
                + " must not move");
        assertEquals(buildsBefore, job.getBuilds().size(), refused + "no build of " + job.getFullName() + " may have run");
        assertEquals(0, j.jenkins.getQueue().getItems().length, refused + "the queue must still be empty after settling");
    }

    /**
     * Runs {@code upstream} (activated, no property) with a script that triggers {@code target}
     * without waiting, and waits until everything settled. The upstream run's own result is not
     * pinned (note 6): a refused trigger fails it.
     */
    private void runUpstream(WorkflowJob upstream, String target) throws Exception {
        upstream.setDefinition(new CpsFlowDefinition("build job: '" + target + "', wait: false\n", true));
        QueueTaskFuture<WorkflowRun> run = upstream.scheduleBuild2(0);
        assertNotNull(run, "fixture: " + upstream.getFullName() + " (activated, no property) must start");
        j.waitForCompletion(run.get());
        j.waitUntilNoActivity();
    }

    // ---------------------------------------------------------------- fixtures

    /**
     * A Pipeline job created under run control (so it starts with the creation lock, premise),
     * whose property is then set to approvalRequired=false, blockTimer=false, blockUpstream=false
     * and empty lists (the issue's "already carry the property"), with {@code script}, activated.
     */
    private WorkflowJob openActivatedJob(String name, String script) throws Exception {
        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, name);
        assertOnlyProperty(job, "premise (D-31, D-34): created under run control", true, true, true, List.of(), List.of());
        BatchControlJobProperty open = new BatchControlJobProperty(false);
        open.setBlockTimer(false);
        open.setBlockUpstream(false);
        setBatchControl(job, open);
        job.setDefinition(new CpsFlowDefinition(script, true));
        activate(job, "u1", "a1");
        assertOnlyProperty(job, "premise: the property the job already carries", false, false, false, List.of(), List.of());
        return job;
    }

    /** A Pipeline job created under run control, locked and not activated (premises), with {@code script}. */
    private WorkflowJob lockedJob(String name, String script) throws Exception {
        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(script, true));
        assertOnlyProperty(job, "premise (D-31, D-34): created under run control", true, true, true, List.of(), List.of());
        assertFalse(isActivated(job), "premise (SPEC 6a): a job created under run control starts not activated");
        return job;
    }

    /** The administrator's plain Build (a human cause); build #1 must run and succeed. */
    private void adminBuildsOnce(WorkflowJob job) throws Exception {
        assertEquals(1, job.getNextBuildNumber(), "premise: " + job.getFullName() + " has not run yet");
        WebResponse build = post(j, "admin", job.getUrl() + "build", new ArrayList<>());
        assertTrue(build.getStatusCode() < 400, "fixture: the administrator's Build of " + job.getFullName()
                + " must be admitted, got HTTP " + build.getStatusCode() + ": " + excerpt(build.getContentAsString()));
        j.waitUntilNoActivity();
        WorkflowRun first = job.getBuildByNumber(1);
        assertNotNull(first, "fixture: the administrator's Build must have run as build #1");
        j.assertBuildStatus(Result.SUCCESS, first);
        assertEquals(1, job.getBuilds().size(), "fixture: exactly one build of " + job.getFullName());
    }

    /**
     * The administrator's run request designating themselves, self-approved (SPEC 2,
     * allowAdminSelfApproval true by default); build #1 must run and succeed.
     */
    private void adminRunsOnceThroughAnApprovedRequest(WorkflowJob job) throws Exception {
        assertEquals(1, job.getNextBuildNumber(), "premise: " + job.getFullName() + " has not run yet");
        String id = submitRunOk(j, "admin", job, "run the job once", "admin");
        assertSuccess(decideRun(j, "admin", id, "approve", "ok"), "fixture: the administrator's self-approval");
        j.waitUntilNoActivity();
        assertEquals(RequestStatus.EXECUTED, RunRequestService.get().load(id).getStatus(),
                "fixture: the self-approved request must have run");
        WorkflowRun first = job.getBuildByNumber(1);
        assertNotNull(first, "fixture: the approved run must be build #1");
        assertNotNull(first.getCause(ApprovedCause.class), "fixture: build #1 carries the ApprovedCause");
        j.assertBuildStatus(Result.SUCCESS, first);
        assertEquals(1, job.getBuilds().size(), "fixture: exactly one build of " + job.getFullName());
    }

    /** The administrator sets the Batch Control fields on the job's configure page and saves it. */
    private void saveOnConfigurePage(WorkflowJob job, boolean approvalRequired, boolean blockTimer,
                                     boolean blockUpstream, List<String> approvers, List<String> upstream)
            throws Exception {
        JenkinsRule.WebClient admin = j.createWebClient().login("admin");
        HtmlForm form = admin.getPage(job, "configure").getFormByName("config");
        checkbox(form, "approvalRequired").setChecked(approvalRequired);
        checkbox(form, "blockTimer").setChecked(blockTimer);
        checkbox(form, "blockUpstream").setChecked(blockUpstream);
        setList(form, "jobApproversText", approvers);
        setList(form, "allowedUpstreamJobsText", upstream);
        Page saved = j.submit(form);
        assertTrue(saved.getWebResponse().getStatusCode() < 400, "fixture: the administrator's configure-page save of "
                + job.getFullName() + " must succeed, got HTTP " + saved.getWebResponse().getStatusCode());
    }

    // ---------------------------------------------------------------- property reads

    /**
     * The job holds exactly one Batch Control property, in memory and in its stored config.xml,
     * it is the one the plugin reads ({@code getProperty}), and it carries the given values.
     */
    private void assertOnlyProperty(WorkflowJob job, String when, boolean approvalRequired, boolean blockTimer,
                                    boolean blockUpstream, List<String> approvers, List<String> upstream)
            throws Exception {
        List<BatchControlJobProperty> held = batchControlProperties(job);
        assertEquals(1, held.size(), when + ": " + job.getFullName() + " must hold exactly one Batch Control property,"
                + " it holds " + describe(held));
        WorkflowJob stored = (WorkflowJob) Items.getConfigFile(job).read();
        List<BatchControlJobProperty> onDisk = batchControlProperties(stored);
        assertEquals(1, onDisk.size(), when + ": the stored config.xml of " + job.getFullName()
                + " must hold exactly one Batch Control property, it holds " + describe(onDisk));
        BatchControlJobProperty read = job.getProperty(BatchControlJobProperty.class);
        assertSame(held.get(0), read, when + ": the property the plugin reads must be the job's only one");
        String values = when + ": the Batch Control property of " + job.getFullName() + " is " + describe(held)
                + ", expected " + describe(approvalRequired, blockTimer, blockUpstream, approvers, upstream);
        assertEquals(approvalRequired, read.isApprovalRequired(), values);
        assertEquals(blockTimer, read.isBlockTimer(), values);
        assertEquals(blockUpstream, read.isBlockUpstream(), values);
        assertEquals(approvers, orEmpty(read.getJobApprovers()), values);
        assertEquals(upstream, orEmpty(read.getAllowedUpstreamJobs()), values);
    }

    private static List<BatchControlJobProperty> batchControlProperties(WorkflowJob job) {
        List<BatchControlJobProperty> out = new ArrayList<>();
        for (JobProperty<? super WorkflowJob> property : job.getAllProperties()) {
            if (property instanceof BatchControlJobProperty batchControl) {
                out.add(batchControl);
            }
        }
        return out;
    }

    private static List<String> orEmpty(List<String> list) {
        return list == null ? Collections.emptyList() : list;
    }

    private static String describe(List<BatchControlJobProperty> properties) {
        return properties.stream()
                .map(p -> describe(p.isApprovalRequired(), p.isBlockTimer(), p.isBlockUpstream(),
                        orEmpty(p.getJobApprovers()), orEmpty(p.getAllowedUpstreamJobs())))
                .collect(Collectors.joining(", ", "[", "]"));
    }

    private static String describe(boolean approvalRequired, boolean blockTimer, boolean blockUpstream,
                                   List<String> approvers, List<String> upstream) {
        return "{approvalRequired=" + approvalRequired + ", blockTimer=" + blockTimer + ", blockUpstream="
                + blockUpstream + ", jobApprovers=" + approvers + ", allowedUpstreamJobs=" + upstream + "}";
    }

    // ---------------------------------------------------------------- configure-page form

    private static HtmlCheckBoxInput checkbox(HtmlForm form, String field) {
        for (DomElement element : form.getElementsByTagName("input")) {
            String name = element.getAttribute("name");
            if (element instanceof HtmlCheckBoxInput box
                    && (name.equals("_." + field) || name.endsWith("." + field) || name.equals(field))) {
                return box;
            }
        }
        throw new AssertionError("fixture: the job configuration form must offer the " + field + " checkbox");
    }

    /** Fills a list field: one entry per line in a text area, comma-separated in a one-line input. */
    private static void setList(HtmlForm form, String field, List<String> entries) {
        for (String tag : new String[] {"textarea", "input"}) {
            for (DomElement element : form.getElementsByTagName(tag)) {
                String name = element.getAttribute("name");
                if (name.equals("_." + field) || name.endsWith("." + field) || name.equals(field)) {
                    if (element instanceof HtmlTextArea area) {
                        area.setText(String.join("\n", entries));
                    } else {
                        ((HtmlInput) element).setValue(String.join(", ", entries));
                    }
                    return;
                }
            }
        }
        throw new AssertionError("fixture: the job configuration form must offer the " + field + " field");
    }
}
