package io.jenkins.plugins.batchcontrol;

import hudson.model.Cause;
import hudson.model.CauseAction;
import hudson.model.Failure;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.User;
import hudson.model.queue.QueueTaskFuture;
import hudson.security.ACLContext;
import hudson.triggers.TimerTrigger;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.CauseType;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import org.htmlunit.Page;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.core.Authentication;

import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.activate;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.PluginInteractionFixtures.assertBlocked;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The trust boundary of the upstream door. Matrix rows T-06-115 .. T-06-118 (note 384).
 *
 * <p>SPEC item 6: an upstream (chained) run passes by default; {@code blockUpstream=true} blocks
 * it, and a non-empty {@code allowedUpstreamJobs} lets only the listed jobs through (D-16). Item
 * 6a: an upstream cause is unattended and needs the job's activation (D-46). D-47: a queue
 * submission counts as human only if <em>its own</em> cause is a live person acting now. Read
 * together, the gate judges a submission by its own cause and, for an upstream cause, by the
 * job directly above it. Who or what started the chain further up does not take part in the
 * decision: a chain a person started by clicking an unprotected upstream job is treated exactly
 * like the same chain started by that job's timer, over one hop or several, and allow-listing a
 * job trusts whatever can start it. These rows pin that boundary so that a change to it is a
 * deliberate specification change and not a side effect.
 *
 * <p>Fixture. {@code P} is the protected job: a Freestyle job with a string parameter {@code X},
 * {@code approvalRequired=true} and activated. The upstream jobs ({@code U}, {@code A},
 * {@code B}) are activated Pipeline jobs that call the next job with
 * {@code build job: ..., wait: false}; they are not approval-required unless a row says so, and
 * both of their trigger switches are off. A "person" start is alice POSTing (with a crumb) to the
 * job's {@code build} URL through a logged-in web client, the request Build Now sends; alice
 * holds Overall/Read and Item/Read + Item/Build on {@code A} and {@code U} only, nothing on
 * {@code B} or {@code P}. A "timer" start is a submission with a
 * {@link TimerTrigger.TimerTriggerCause} from the test thread, which runs as SYSTEM as cron
 * does. No authorize-project is installed, so every upstream build runs as SYSTEM.
 *
 * <p>Guards. Every row first shows that P's gate is live for a person: alice's own submission
 * of {@code P} (a live {@code UserIdCause(alice)}, D-47) is refused with the blocking triple.
 * Every chain asserts that its root really is what the row says (alice's {@code UserIdCause}, or
 * the timer cause) at the bottom of {@code P}'s {@code getUpstreamCauses()}, and that {@code P}'s
 * own cause is a single upstream cause naming the job directly above.
 *
 * <p>The plugin's run history is checked for its cause type only (SPEC 10: USER, TIMER,
 * UPSTREAM). Its user field for {@code P}'s upstream runs is deliberately not asserted: it is
 * empty today, a known audit gap that may change, not a contract (note 384).
 *
 * <p>Written from docs/SPEC.md items 6, 6a and 10, docs/DECISIONS.md D-16, D-46 and D-47 and
 * docs/TEST-MATRIX.md only (no src/main knowledge).
 */
@WithJenkins
public class UpstreamEntryPointTest {

    private static final String ALICE = "alice";
    private static final String FROM_UPSTREAM = "from-upstream";
    private static final String CALL_P =
            "build job: 'P', parameters: [string(name: 'X', value: '" + FROM_UPSTREAM + "')], wait: false";
    private static final String CALL_B = "build job: 'B', wait: false";
    private static final String ALICE_ROOT = "UserIdCause(alice)";
    private static final String TIMER_ROOT = "TimerTriggerCause";

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        // Runtime only: the queue gate is asked when a submission is scheduled, before any quiet
        // period, so a zero quiet period changes no decision. It saves the 5 s default plus a
        // queue maintenance tick on every Build Now and every `build job:` hop.
        j.jenkins.setQuietPeriod(0);
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1")
                .grant(Jenkins.READ).everywhere().to(ALICE)
                .grant(Item.READ, Item.BUILD).onPaths("A|U").to(ALICE));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(Arrays.asList("a1"));
        cfg.save();
        assertTrue(BatchControlGlobalConfiguration.get().isRunControlEnabled(), "fixture: run control must be on");
    }

    /**
     * T-06-115: blockUpstream off; U calls P. alice's Build Now on U and U's timer run each run P
     * once, and P's own cause is the upstream cause U#n in both, whatever sits at the root.
     */
    @Test
    public void t_06_115_oneHopChainRunsPWhetherAPersonOrTheTimerStartedIt() throws Exception {
        FreeStyleProject p = protectedP(false, null);
        WorkflowJob u = upstream("U", CALL_P, false);
        activate(p);
        activate(u);
        assertAliceMayStartOnly(u, p);
        assertAliceCannotSubmitPDirectly(p);
        int blockedBefore = triggerBlocked().size();

        WorkflowRun byAlice = personStarts(u, 1);
        j.assertBuildStatusSuccess(byAlice);
        assertHistory(byAlice, CauseType.USER);
        FreeStyleBuild p1 = assertPRan(p, 1);
        assertChain(p1, ALICE_ROOT, "U#1");
        assertHistory(p1, CauseType.UPSTREAM);

        WorkflowRun byTimer = timerStarts(u, 2);
        j.assertBuildStatusSuccess(byTimer);
        assertHistory(byTimer, CauseType.TIMER);
        FreeStyleBuild p2 = assertPRan(p, 2);
        assertChain(p2, TIMER_ROOT, "U#2");
        assertHistory(p2, CauseType.UPSTREAM);

        assertEquals(blockedBefore, triggerBlocked().size(),
                "a chain that passes writes no TRIGGER_BLOCKED record: " + describe(triggerBlocked()));
    }

    /**
     * T-06-116: blockUpstream off; A calls B, B calls P. alice's Build Now on A and A's timer run
     * each run P once; P's own cause is B#n, and the root two levels down is alice or the timer.
     */
    @Test
    public void t_06_116_twoHopChainRunsPWhetherAPersonOrTheTimerStartedIt() throws Exception {
        FreeStyleProject p = protectedP(false, null);
        WorkflowJob b = upstream("B", CALL_P, false);
        WorkflowJob a = upstream("A", CALL_B, false);
        activate(p);
        activate(b);
        activate(a);
        assertAliceMayStartOnly(a, p, b);
        assertAliceCannotSubmitPDirectly(p);
        int blockedBefore = triggerBlocked().size();

        WorkflowRun byAlice = personStarts(a, 1);
        j.assertBuildStatusSuccess(byAlice);
        assertHistory(byAlice, CauseType.USER);
        WorkflowRun b1 = assertUpstreamRan(b, 1, ALICE_ROOT, "A#1");
        assertHistory(b1, CauseType.UPSTREAM);
        FreeStyleBuild p1 = assertPRan(p, 1);
        assertChain(p1, ALICE_ROOT, "B#1", "A#1");
        assertHistory(p1, CauseType.UPSTREAM);

        WorkflowRun byTimer = timerStarts(a, 2);
        j.assertBuildStatusSuccess(byTimer);
        assertHistory(byTimer, CauseType.TIMER);
        WorkflowRun b2 = assertUpstreamRan(b, 2, TIMER_ROOT, "A#2");
        assertHistory(b2, CauseType.UPSTREAM);
        FreeStyleBuild p2 = assertPRan(p, 2);
        assertChain(p2, TIMER_ROOT, "B#2", "A#2");
        assertHistory(p2, CauseType.UPSTREAM);

        assertEquals(blockedBefore, triggerBlocked().size(),
                "a chain that passes writes no TRIGGER_BLOCKED record: " + describe(triggerBlocked()));
    }

    /**
     * T-06-117: P has blockUpstream=true and allowedUpstreamJobs=[B]; A is not listed. A → B → P
     * runs P whether alice or the timer started A. Then A is changed to call P directly: the same
     * starts are refused at P's queue entry, A ends FAILURE, and the refusal is recorded once as
     * an UPSTREAM refusal by blockUpstream. Only the job directly above P is matched.
     */
    @Test
    public void t_06_117_allowListJudgesOnlyTheJobDirectlyAboveP() throws Exception {
        FreeStyleProject p = protectedP(true, Collections.singletonList("B"));
        WorkflowJob b = upstream("B", CALL_P, false);
        WorkflowJob a = upstream("A", CALL_B, false);
        activate(p);
        activate(b);
        activate(a);
        assertAliceMayStartOnly(a, p, b);
        assertAliceCannotSubmitPDirectly(p);
        assertTrue(triggerBlocked("P").isEmpty(), "fixture: no TRIGGER_BLOCKED record for P before the chains");

        // A -> B -> P: B is allow-listed, so P runs, whoever started A.
        WorkflowRun aByAlice = personStarts(a, 1);
        j.assertBuildStatusSuccess(aByAlice);
        assertUpstreamRan(b, 1, ALICE_ROOT, "A#1");
        FreeStyleBuild p1 = assertPRan(p, 1);
        assertChain(p1, ALICE_ROOT, "B#1", "A#1");
        assertHistory(p1, CauseType.UPSTREAM);

        WorkflowRun aByTimer = timerStarts(a, 2);
        j.assertBuildStatusSuccess(aByTimer);
        assertUpstreamRan(b, 2, TIMER_ROOT, "A#2");
        FreeStyleBuild p2 = assertPRan(p, 2);
        assertChain(p2, TIMER_ROOT, "B#2", "A#2");
        assertHistory(p2, CauseType.UPSTREAM);
        assertTrue(triggerBlocked("P").isEmpty(),
                "an allow-listed chain writes no TRIGGER_BLOCKED record: " + describe(triggerBlocked("P")));

        // A -> P directly: A is not allow-listed, so P is refused, whoever started A.
        a.setDefinition(new CpsFlowDefinition(CALL_P, true));
        WorkflowRun directByAlice = personStarts(a, 3);
        j.assertBuildStatus(Result.FAILURE, directByAlice);
        assertBlocked(j, p, 3, 2);
        assertEquals(2, b.getBuilds().size(), "B takes no part in the direct call");

        List<ChangeRecord> records = triggerBlocked("P");
        assertEquals(1, records.size(), "the refused upstream run of P writes one TRIGGER_BLOCKED record: "
                + describe(records));
        String detail = records.get(0).getDetail();
        assertNotNull(detail, "the record names the cause kind and the switch");
        assertTrue(detail.contains("UPSTREAM"), "the record names the cause kind UPSTREAM: " + detail);
        assertTrue(detail.contains("blockUpstream"), "the record names the switch blockUpstream: " + detail);

        WorkflowRun directByTimer = timerStarts(a, 4);
        j.assertBuildStatus(Result.FAILURE, directByTimer);
        assertBlocked(j, p, 3, 2);
        assertEquals(2, b.getBuilds().size(), "B takes no part in the direct call");
    }

    /**
     * T-06-118: U itself is approval-required (activated, switches off) and calls P. alice's Build
     * Now on U is refused and nothing runs; U's timer run still runs U, and U runs P.
     */
    @Test
    public void t_06_118_approvalRequiredUpstreamRefusesThePersonButItsTimerRunStillRunsP() throws Exception {
        FreeStyleProject p = protectedP(false, null);
        WorkflowJob u = upstream("U", CALL_P, true);
        activate(p);
        activate(u);
        assertAliceMayStartOnly(u, p);
        assertAliceCannotSubmitPDirectly(p);
        int blockedBefore = triggerBlocked().size();

        Page page = PluginInteractionFixtures.post(j, ALICE, "job/U/build");
        int status = page.getWebResponse().getStatusCode();
        assertTrue(status >= 400 && status < 500, "alice's Build Now on the approval-required U is refused, got " + status);
        assertTrue(page.getWebResponse().getContentAsString().toLowerCase().contains("approval"),
                "the refusal names the approval requirement (SPEC 6, no silent failure)");
        assertBlocked(j, u, 1, 0);
        assertBlocked(j, p, 1, 0);

        WorkflowRun byTimer = timerStarts(u, 1);
        j.assertBuildStatusSuccess(byTimer);
        assertHistory(byTimer, CauseType.TIMER);
        FreeStyleBuild p1 = assertPRan(p, 1);
        assertChain(p1, TIMER_ROOT, "U#1");
        assertHistory(p1, CauseType.UPSTREAM);

        assertEquals(blockedBefore, triggerBlocked().size(),
                "a timer chain that passes writes no TRIGGER_BLOCKED record: " + describe(triggerBlocked()));
    }

    // ---------------------------------------------------------------- fixtures

    /** P: Freestyle, string parameter X, approval-required, the given upstream settings. */
    private FreeStyleProject protectedP(boolean blockUpstream, List<String> allowed) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject("P");
        p.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("X", "default")));
        BatchControlJobProperty property = new BatchControlJobProperty(true);
        property.setBlockUpstream(blockUpstream);
        if (allowed != null) {
            property.setAllowedUpstreamJobs(allowed);
        }
        BatchControlJobProperty read = setBatchControl(p, property);
        assertTrue(read.isApprovalRequired(), "fixture: P is approval-required");
        assertEquals(blockUpstream, read.isBlockUpstream(), "fixture: P's blockUpstream");
        assertFalse(read.isBlockTimer(), "fixture: P's blockTimer is off");
        if (allowed != null) {
            assertEquals(allowed, read.getAllowedUpstreamJobs(), "fixture: P's allow list");
        }
        return p;
    }

    /** An upstream Pipeline job running {@code script}, both trigger switches off. */
    private WorkflowJob upstream(String name, String script, boolean approvalRequired) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(script, true));
        BatchControlJobProperty read = setBatchControl(job, new BatchControlJobProperty(approvalRequired));
        assertEquals(approvalRequired, read.isApprovalRequired(), "fixture: " + name + "'s approvalRequired");
        assertFalse(read.isBlockTimer(), "fixture: " + name + "'s blockTimer is off");
        assertFalse(read.isBlockUpstream(), "fixture: " + name + "'s blockUpstream is off");
        return job;
    }

    /** Premise: alice may start {@code starts} and holds no permission on the other jobs. */
    private void assertAliceMayStartOnly(Job<?, ?> starts, Job<?, ?>... others) {
        Authentication alice = User.getById(ALICE, true).impersonate2();
        assertTrue(starts.getACL().hasPermission2(alice, Item.BUILD), "fixture: alice may build " + starts.getFullName());
        for (Job<?, ?> other : others) {
            assertFalse(other.getACL().hasPermission2(alice, Item.READ),
                    "fixture: alice holds no Item/Read on " + other.getFullName());
            assertFalse(other.getACL().hasPermission2(alice, Item.BUILD),
                    "fixture: alice holds no Item/Build on " + other.getFullName());
        }
    }

    /**
     * Guard: P's gate is live for a person. alice's own submission of P, whose own cause is her
     * live {@code UserIdCause} (D-47), is refused with the blocking triple. The refusal of a
     * person's submission may be thrown as a {@link Failure} so that the person is told why.
     */
    private void assertAliceCannotSubmitPDirectly(FreeStyleProject p) throws Exception {
        int next = p.getNextBuildNumber();
        int builds = p.getBuilds().size();
        QueueTaskFuture<FreeStyleBuild> future = null;
        try (ACLContext ignored = PluginInteractionFixtures.as(ALICE)) {
            Cause.UserIdCause own = new Cause.UserIdCause();
            assertEquals(ALICE, own.getUserId(), "fixture: the direct submission's own cause names alice");
            try {
                future = p.scheduleBuild2(0, new CauseAction(own),
                        new ParametersAction(new StringParameterValue("X", "direct")));
            } catch (Failure refused) {
                // refused and explained to the person
            }
        }
        assertNull(future, "guard: alice's own submission of the approval-required P must be refused");
        assertBlocked(j, p, next, builds);
    }

    /** alice clicks Build Now on {@code job}; returns run #{@code number}, whose own cause is her click. */
    private WorkflowRun personStarts(WorkflowJob job, int number) throws Exception {
        Page page = PluginInteractionFixtures.post(j, ALICE, "job/" + job.getName() + "/build");
        int status = page.getWebResponse().getStatusCode();
        assertTrue(status >= 200 && status < 400,
                "alice's Build Now on " + job.getFullName() + " is accepted, got " + status);
        j.waitUntilNoActivity();
        WorkflowRun run = job.getBuildByNumber(number);
        assertNotNull(run, job.getFullName() + "#" + number + " runs after alice's Build Now");
        assertChain(run, ALICE_ROOT);
        return run;
    }

    /** {@code job}'s timer fires (as SYSTEM); returns run #{@code number}, whose own cause is the timer. */
    private WorkflowRun timerStarts(WorkflowJob job, int number) throws Exception {
        assertNotNull(job.scheduleBuild2(0, new CauseAction(new TimerTrigger.TimerTriggerCause())),
                "the timer start of the activated " + job.getFullName() + " is accepted");
        j.waitUntilNoActivity();
        WorkflowRun run = job.getBuildByNumber(number);
        assertNotNull(run, job.getFullName() + "#" + number + " runs after its timer fired");
        assertChain(run, TIMER_ROOT);
        return run;
    }

    // ---------------------------------------------------------------- assertions

    /** An intermediate upstream job ran build #{@code number}, SUCCESS, reached through {@code path}. */
    private WorkflowRun assertUpstreamRan(WorkflowJob job, int number, String root, String... path)
            throws Exception {
        assertEquals(number, job.getBuilds().size(), job.getFullName() + " runs once per chain");
        WorkflowRun run = job.getBuildByNumber(number);
        assertNotNull(run, job.getFullName() + "#" + number + " exists");
        j.assertBuildStatusSuccess(run);
        assertChain(run, root, path);
        return run;
    }

    /** P ran exactly {@code number} builds; build #{@code number} succeeded with the upstream's X. */
    private FreeStyleBuild assertPRan(FreeStyleProject p, int number) throws Exception {
        assertEquals(number, p.getBuilds().size(), "P runs once per chain");
        assertEquals(number + 1, p.getNextBuildNumber(), "P consumes one build number per chain");
        assertEquals(0, j.jenkins.getQueue().getItems().length, "nothing is left in the queue");
        FreeStyleBuild build = p.getBuildByNumber(number);
        assertNotNull(build, "P#" + number + " exists");
        j.assertBuildStatusSuccess(build);
        ParametersAction params = build.getAction(ParametersAction.class);
        assertNotNull(params, "P#" + number + " carries parameters");
        ParameterValue x = params.getParameter("X");
        assertNotNull(x, "P#" + number + " carries X");
        assertEquals(FROM_UPSTREAM, x.getValue(), "P#" + number + " carries the value its upstream call passed");
        return build;
    }

    /**
     * Walks the cause chain of {@code run}: at each level of {@code path} there is exactly one
     * cause, an upstream cause naming that job and build ("U#1"); below the last level there is
     * exactly one cause, described by {@code root}. With an empty path, {@code run}'s own causes
     * are exactly {@code root}.
     */
    private static void assertChain(Run<?, ?> run, String root, String... path) {
        String id = run.getExternalizableId();
        List<Cause> level = run.getCauses();
        for (String hop : path) {
            assertEquals(1, level.size(), id + ": one cause at the level of " + hop + ": " + describeCauses(level));
            Cause cause = level.get(0);
            assertTrue(cause instanceof Cause.UpstreamCause,
                    id + ": the cause at the level of " + hop + " is an upstream cause: " + describeCauses(level));
            Cause.UpstreamCause upstream = (Cause.UpstreamCause) cause;
            assertEquals(hop, upstream.getUpstreamProject() + "#" + upstream.getUpstreamBuild(),
                    id + ": the upstream job and build at this level");
            level = upstream.getUpstreamCauses();
        }
        assertEquals(Collections.singletonList(root), level.stream().map(UpstreamEntryPointTest::describe)
                .collect(Collectors.toList()), id + ": the root of the chain");
    }

    /** The plugin's run history classifies {@code run} as {@code expected} (SPEC 10) with its result. */
    private static void assertHistory(Run<?, ?> run, CauseType expected) {
        String id = run.getExternalizableId();
        RunRecord record = FileStore.get().listRunRecords(YearMonth.now(BatchClock.clock())).stream()
                .filter(r -> id.equals(r.getRunId()))
                .findFirst().orElse(null);
        assertNotNull(record, "a RunRecord exists for " + id);
        assertEquals(expected, record.getCauseType(), "the history cause type of " + id);
        assertNotNull(run.getResult(), id + " has completed");
        assertEquals(run.getResult().toString(), record.getResult(), "the history result of " + id);
    }

    // ---------------------------------------------------------------- reading results

    private static List<ChangeRecord> triggerBlocked() {
        return FileStore.get().listChangeRecords(YearMonth.now(BatchClock.clock())).stream()
                .filter(r -> r.getType() == ChangeType.TRIGGER_BLOCKED)
                .collect(Collectors.toList());
    }

    private static List<ChangeRecord> triggerBlocked(String target) {
        return triggerBlocked().stream()
                .filter(r -> target.equals(r.getTarget()))
                .collect(Collectors.toList());
    }

    private static String describe(Cause cause) {
        if (cause instanceof Cause.UpstreamCause upstream) {
            return "Upstream(" + upstream.getUpstreamProject() + "#" + upstream.getUpstreamBuild() + ")";
        }
        if (cause instanceof Cause.UserIdCause user) {
            return "UserIdCause(" + user.getUserId() + ")";
        }
        return cause.getClass().getSimpleName();
    }

    private static String describeCauses(List<Cause> causes) {
        return causes.stream().map(UpstreamEntryPointTest::describe).collect(Collectors.joining(", ", "[", "]"));
    }

    private static String describe(List<ChangeRecord> records) {
        return records.stream()
                .map(r -> r.getType() + "/" + r.getTarget() + "/" + r.getDetail())
                .collect(Collectors.joining("; ", "[", "]"));
    }
}
