package io.jenkins.plugins.batchcontrol;

import hudson.model.Cause;
import hudson.model.CauseAction;
import hudson.model.Item;
import hudson.model.Items;
import hudson.model.Result;
import hudson.model.User;
import hudson.model.queue.QueueTaskFuture;
import hudson.triggers.TimerTrigger;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.policy.ActivationService;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedCause;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import jenkins.model.Jenkins;
import jenkins.security.QueueItemAuthenticatorConfiguration;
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
import org.jvnet.hudson.test.MockQueueItemAuthenticator;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ActivationFixtures.isActivated;
import static io.jenkins.plugins.batchcontrol.ActivationFixtures.recordsFor;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.assertSuccess;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.decideRun;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.excerpt;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.post;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.activate;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.assertDiffReplacesTheOldCopy;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.assertOnlyProperty;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.assertRefused;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.assertTightenedSettingsInForce;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.batchControlProperties;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.configureRecordIds;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.describe;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.describeRecords;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.fieldLines;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.hasValues;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.newConfigureRecords;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.openActivatedJob;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.runUpstream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * <p>Matrix rows T-06-115 .. T-06-120, T-06a-116 .. T-06a-118 (note 385). Each step row has a
 * configure-page twin that performs the same steps with a configure-page save instead of the step
 * and asserts the same outcome (T-06-117 for T-06-115/116, T-06a-117 for T-06a-116); T-06-118 is
 * the step on a job without the property, the path that has to keep working. Two cases the issue
 * left open were settled by the maintainer afterwards with the rule "the newest Batch Control
 * property wins" (note 385): the step's save is recorded like a configure-page save, as one
 * CONFIGURE record by the build's identity (T-06-119, with its guard T-06-120 under a queue item
 * authenticator), and a later run of the step without {@code batchControl} leaves the job without
 * the property and its activation unchanged (T-06a-118). The third, a job that holds two copies at
 * startup, needs a restart and is in {@link NewJobPropertiesStepRestartTest}.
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
 * off, so they are activated at creation (D-45) and carry no property. Change control is on only
 * in T-06-119 and T-06-120, the rows about the change record, as in the CONFIGURE recording rows
 * of SPEC 9.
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

    /** A later run of the step that no longer sets {@code batchControl} (note 385 (b)). */
    private static final String DROPPING_STEP = "properties([])\n"
            + "echo 'properties step without batchControl'\n";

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
        WorkflowJob job = openActivatedJob(j, "target", TIGHTENING_STEP);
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
        WorkflowJob job = openActivatedJob(j, "target", TIGHTENING_STEP);
        String pending = submitRunOk(j, "u1", job, "month-end batch, two approvers", "a1", "a2");
        adminBuildsOnce(job);
        assertEquals(RequestStatus.PENDING, RunRequestService.get().load(pending).getStatus(),
                "premise: the request designating a1 and a2 is still pending after the step's build");

        assertTightenedSettingsInForce(j, job, up, otherUp, pending, "the properties step");
    }

    /**
     * T-06-117 (#205, guard of T-06-115/116): the same fixture with a script that runs no
     * {@code properties} step; the administrator builds it once, then saves the same values on the
     * job's configure page. The job holds one Batch Control property with those values, and every
     * outcome of T-06-116 holds.
     */
    @Test
    public void t_06_117_configurePageSaveOfTheSameValuesIsInForceFromTheNextStart() throws Exception {
        WorkflowJob job = openActivatedJob(j, "target", NO_STEP);
        String pending = submitRunOk(j, "u1", job, "month-end batch, two approvers", "a1", "a2");
        adminBuildsOnce(job);
        saveOnConfigurePage(job, true, false, true, List.of("a2"), List.of("up"));

        assertOnlyProperty(job, "the configure-page save", true, false, true, List.of("a2"), List.of("up"));
        assertEquals(RequestStatus.PENDING, RunRequestService.get().load(pending).getStatus(),
                "premise: the request designating a1 and a2 is still pending after the save");
        assertTightenedSettingsInForce(j, job, up, otherUp, pending, "the configure-page save");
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
        assertTightenedSettingsInForce(j, fresh, up, otherUp, null, "the properties step on a job without the property");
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

    /**
     * T-06-119 (#205, note 385 (a); SPEC 9): run control and change control on, no queue item
     * authenticator (premise); the job of T-06-115 (open property, activated) whose script runs
     * the tightening step; the administrator's plain Build. The step's build writes exactly one
     * CONFIGURE record for the job: it names the build's identity, SYSTEM (not the administrator
     * who started the build), carries no grant id, and its diff goes from the previous values to
     * the step's (every value only the old copy had removed, every value only the step's copy has
     * added, none of the step's removed). The job then holds the step's copy only.
     */
    @Test
    public void t_06_119_propertiesStepSaveIsOneConfigureRecordByTheBuildIdentity() throws Exception {
        changeControlOn();
        assertTrue(QueueItemAuthenticatorConfiguration.get().getAuthenticators().isEmpty(),
                "premise: no queue item authenticator is configured, so the job's builds run as SYSTEM");
        WorkflowJob job = openActivatedJob(j, "target", TIGHTENING_STEP);
        List<String> previous = fieldLines(job.getProperty(BatchControlJobProperty.class));
        Set<String> before = configureRecordIds("target");
        adminBuildsOnce(job);

        List<BatchControlJobProperty> held = batchControlProperties(job);
        BatchControlJobProperty newest = held.get(held.size() - 1);
        assertTrue(hasValues(newest, true, false, true, List.of("a2"), List.of("up")),
                "premise: the newest (last) Batch Control property of target is the step's, the job holds " + describe(held));
        List<ChangeRecord> written = newConfigureRecords("target", before);
        assertEquals(1, written.size(), "#205 (a): the properties step's build must write exactly one CONFIGURE record"
                + " for target, it wrote " + describeRecords(written));
        ChangeRecord record = written.get(0);
        assertEquals("SYSTEM", String.valueOf(record.getUser()).toUpperCase(Locale.ROOT), "#205 (a): the record names"
                + " the build's identity, SYSTEM without a queue item authenticator, not admin who started the build: "
                + describeRecords(written));
        assertNull(record.getGrantId(), "SPEC 9: the step's save was made under no grant, so the record carries no"
                + " grantId: " + describeRecords(written));
        assertDiffReplacesTheOldCopy(record, previous, fieldLines(newest), true, "#205 (a): the step's CONFIGURE record");
        assertOnlyProperty(job, "#205 (a): after the recorded save", true, false, true, List.of("a2"), List.of("up"));
    }

    /**
     * T-06-120 (#205, note 385 (a), guard of T-06-119): as T-06-119, plus a queue item
     * authenticator that runs target's builds as {@code admin}; u1 starts the build with a plain
     * Build (admitted: approvalRequired is false and the job is activated). The step's build
     * writes exactly one CONFIGURE record for the job, and it names {@code admin}, the identity
     * the authenticator gave the build, not u1 who started it and not SYSTEM.
     */
    @Test
    public void t_06_120_propertiesStepRecordNamesTheIdentityTheAuthenticatorGivesTheBuild() throws Exception {
        changeControlOn();
        WorkflowJob job = openActivatedJob(j, "target", TIGHTENING_STEP);
        QueueItemAuthenticatorConfiguration.get().getAuthenticators()
                .add(new MockQueueItemAuthenticator().authenticate("target", User.getById("admin", true).impersonate2()));
        assertEquals(1, QueueItemAuthenticatorConfiguration.get().getAuthenticators().size(),
                "fixture: one queue item authenticator, which runs target's builds as admin");
        Set<String> before = configureRecordIds("target");
        userBuilds(job, "u1", 1, "fixture (D-46 (a)): u1's plain Build of target (approvalRequired false, activated)");

        List<ChangeRecord> written = newConfigureRecords("target", before);
        assertEquals(1, written.size(), "#205 (a): the properties step's build must write exactly one CONFIGURE record"
                + " for target, it wrote " + describeRecords(written));
        assertEquals("admin", written.get(0).getUser(), "#205 (a): with a queue item authenticator the record names the"
                + " identity it gives the build (admin), not u1 who started the build and not SYSTEM: "
                + describeRecords(written));
        assertOnlyProperty(job, "#205 (a): after the recorded save", true, false, true, List.of("a2"), List.of("up"));
    }

    /**
     * T-06a-118 (#205, note 385 (b); SPEC 6a, D-46 (a)): the job {@code locked} of T-06a-116 after
     * its clearing step's build (premises: one property with the three switches off; not
     * activated). Its script then runs {@code properties([])}, a later run of the step without
     * {@code batchControl}, started by u1's plain Build (#2). The step removes the property it set:
     * the job holds no Batch Control property, in memory and in its stored config.xml, and nothing
     * puts the creation lock back. Activation is unchanged: not activated, no ACTIVATED record, no
     * activation request; a timer cause and feeder's trigger are refused (triple each); u1's plain
     * Build is admitted (#3). Guard: after an approved activation the timer cause (#4) and feeder's
     * trigger (#5) are admitted.
     */
    @Test
    public void t_06a_118_laterPropertiesStepWithoutBatchControlLeavesNoPropertyAndTheJobNotActivated() throws Exception {
        WorkflowJob job = lockedJob("locked", CLEARING_STEP);
        adminRunsOnceThroughAnApprovedRequest(job);
        assertOnlyProperty(job, "premise (T-06a-116): after the clearing step's build", false, false, false,
                List.of(), List.of());
        assertFalse(isActivated(job), "premise (SPEC 6a): the clearing step did not activate locked");
        job.setDefinition(new CpsFlowDefinition(DROPPING_STEP, true));
        userBuilds(job, "u1", 2, "premise (D-46 (a)): u1's plain Build of locked, whose approvalRequired the step cleared,"
                + " runs the step without batchControl");

        String name = job.getFullName();
        String how = "the later step without batchControl";
        assertTrue(batchControlProperties(job).isEmpty(), "#205 (b): after " + how + " " + name
                + " must hold no Batch Control property, it holds " + describe(batchControlProperties(job)));
        assertNull(job.getProperty(BatchControlJobProperty.class), "#205 (b): the plugin reads no property of " + name);
        List<BatchControlJobProperty> onDisk = batchControlProperties((WorkflowJob) Items.getConfigFile(job).read());
        assertTrue(onDisk.isEmpty(), "#205 (b): the stored config.xml of " + name + " must hold no Batch Control"
                + " property, it holds " + describe(onDisk));

        assertFalse(isActivated(job), "SPEC 6a: " + how + " must not activate " + name);
        assertTrue(recordsFor(ChangeType.ACTIVATED, name).isEmpty(), "SPEC 6a: no ACTIVATED record after " + how);
        assertTrue(ActivationService.get().list().isEmpty(),
                "SPEC 6a: " + how + " creates no activation request: " + ActivationService.get().list());
        int next = job.getNextBuildNumber();
        int builds = job.getBuilds().size();
        assertNull(job.scheduleBuild2(0, new CauseAction(new TimerTrigger.TimerTriggerCause())),
                "SPEC 6a: after " + how + " the timer cause of " + name + " (not activated) must be refused");
        assertRefused(j, job, next, builds, "SPEC 6a: the timer cause after " + how);
        runUpstream(j, feeder, name);
        assertRefused(j, job, next, builds, "SPEC 6a: after " + how + ", the trigger from feeder (" + name + " not activated)");
        userBuilds(job, "u1", next, "SPEC 6a, D-46 (a) (#205 (b)): after " + how + " u1's plain Build of " + name);

        activate(job, "u1", "a1");
        QueueTaskFuture<WorkflowRun> timer = job.scheduleBuild2(0, new CauseAction(new TimerTrigger.TimerTriggerCause()));
        assertNotNull(timer, "guard: activated and without the property, the timer cause of " + name + " must be admitted");
        j.assertBuildStatusSuccess(timer);
        runUpstream(j, feeder, name);
        assertEquals(builds + 3, job.getBuilds().size(), "guard: activated and without the property, the upstream job"
                + " feeder must trigger one build of " + name);
        WorkflowRun fromFeeder = job.getBuildByNumber(next + 2);
        assertNotNull(fromFeeder, "build #" + (next + 2) + " of " + name + " is feeder's");
        Cause.UpstreamCause upstream = fromFeeder.getCause(Cause.UpstreamCause.class);
        assertNotNull(upstream, "feeder's run carries an UpstreamCause");
        assertEquals("feeder", upstream.getUpstreamProject(), "the UpstreamCause names feeder");
    }

    // ---------------------------------------------------------------- shared outcomes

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
        assertRefused(j, job, next, builds, "SPEC 6a: the timer cause after " + how);
        runUpstream(j, feeder, name);
        assertRefused(j, job, next, builds, "SPEC 6a: after " + how + ", the trigger from feeder (" + name + " not activated)");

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
        runUpstream(j, feeder, name);
        assertEquals(builds + 3, job.getBuilds().size(), "T-08-27 (#205): activated, with blockUpstream cleared by " + how
                + ", the upstream job feeder must trigger one build of " + name);
        WorkflowRun fromFeeder = job.getBuildByNumber(next + 2);
        assertNotNull(fromFeeder, "build #" + (next + 2) + " of " + name + " is feeder's");
        Cause.UpstreamCause upstream = fromFeeder.getCause(Cause.UpstreamCause.class);
        assertNotNull(upstream, "feeder's run carries an UpstreamCause");
        assertEquals("feeder", upstream.getUpstreamProject(), "the UpstreamCause names feeder");
    }

    // ---------------------------------------------------------------- fixtures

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
     * {@code user}'s plain Build (a human cause), which must be admitted and run as build
     * {@code number} with a UserIdCause naming {@code user}, and succeed.
     */
    private void userBuilds(WorkflowJob job, String user, int number, String what) throws Exception {
        assertEquals(number, job.getNextBuildNumber(), "premise: the next build of " + job.getFullName() + " is #" + number);
        WebResponse build = post(j, user, job.getUrl() + "build", new ArrayList<>());
        assertTrue(build.getStatusCode() < 400, what + " must be admitted, got HTTP " + build.getStatusCode() + ": "
                + excerpt(build.getContentAsString()));
        j.waitUntilNoActivity();
        WorkflowRun run = job.getBuildByNumber(number);
        assertNotNull(run, what + " must have run as build #" + number);
        Cause.UserIdCause cause = run.getCause(Cause.UserIdCause.class);
        assertNotNull(cause, what + ": the run carries a UserIdCause");
        assertEquals(user, cause.getUserId(), what + ": the run names " + user);
        j.assertBuildStatus(Result.SUCCESS, run);
    }

    /** Change control on as well (run control is on from setUp), as in the CONFIGURE recording rows. */
    private static void changeControlOn() throws Exception {
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setChangeControlEnabled(true);
        cfg.save();
        assertTrue(BatchControlGlobalConfiguration.get().isChangeControlEnabled()
                && BatchControlGlobalConfiguration.get().isRunControlEnabled(), "fixture: change control and run control must be on");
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
