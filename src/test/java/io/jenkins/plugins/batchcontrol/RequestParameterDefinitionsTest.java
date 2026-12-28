package io.jenkins.plugins.batchcontrol;

import hudson.model.FileParameterDefinition;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.ParameterDefinition;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.GlobalMatrixAuthorizationStrategy;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #164: a run request whose parameters no longer match the job's parameter definitions is
 * neither approved nor run. Matrix rows T-05-213 and T-05-214 (note 423).
 *
 * <p>Basis: SPEC 5 (the approved build receives exactly the stored values; D-72b), LIMITATIONS
 * "A run request whose stored values do not match what the approver sees cannot be approved"
 * (the build must never receive other values; such a request is refused, stays PENDING and can
 * be rejected), SPEC 4 (recovery submits an approved request that was never queued) and issue
 * #164. Core drops a value whose parameter is no longer defined, and gives a parameter defined
 * since the request no value at all, not even its default; either way the build would not
 * receive what the approver saw.
 *
 * <p>Written from docs/SPEC.md, docs/LIMITATIONS.md, issue #164 and the existing D-72b rows
 * only (no src/main knowledge).
 */
@Tag("core")
public class RequestParameterDefinitionsTest {

    @RegisterExtension
    final JenkinsSessionExtension session = new JenkinsSessionExtension();

    private final Map<String, String> ids = new LinkedHashMap<>();

    /** Refuses armed jobs before Batch Control's queue gate (QueueRefusalFixtures). */
    @TestExtension
    public static final class RefuseBeforeGate extends QueueRefusalFixtures.RefusingHandler {
    }

    /**
     * T-05-213 (#164): requests on three jobs, each holding A=approved-A and, where defined,
     * B=approved-B. While they are pending, {@code pd-removed} goes from [A, B] to [A],
     * {@code pd-added} from [A] to [A, C] (C's default {@code c-default}) and {@code pd-both}
     * from [A, B] to [A, C]. a1's approval of each is refused with a message that names the
     * parameter that is gone (B) or new (C); each request stays PENDING, and nothing runs.
     * Guards: once {@code pd-removed} defines [A, B] again its approval is accepted and build #1
     * receives A=approved-A and B=approved-B; on {@code pd-file}, [A] gains a file parameter,
     * which has no default and so no value even in a request made after it, and the approval is
     * accepted.
     */
    @Test
    public void t_05_213_approvalIsRefusedWhenTheJobsParametersChanged() throws Throwable {
        session.then(r -> {
            prepare(r);
            FreeStyleProject removed = job(r, "pd-removed", string("A"), string("B"));
            FreeStyleProject added = job(r, "pd-added", string("A"));
            FreeStyleProject both = job(r, "pd-both", string("A"), string("B"));
            FreeStyleProject file = job(r, "pd-file", string("A"));
            String rRemoved = createAsU1(removed, values(true));
            String rAdded = createAsU1(added, values(false));
            String rBoth = createAsU1(both, values(true));
            String rFile = createAsU1(file, values(false));

            define(removed, string("A"));
            define(added, string("A"), new StringParameterDefinition("C", "c-default"));
            define(both, string("A"), new StringParameterDefinition("C", "c-default"));
            define(file, string("A"), new FileParameterDefinition("UPLOAD", "an optional file"));

            assertRefused(r, removed, rRemoved, "B");
            assertRefused(r, added, rAdded, "C");
            assertRefused(r, both, rBoth, "B");
            assertTrue(refusal(rBoth).contains("C"), "the refusal on pd-both also names C: " + refusal(rBoth));

            define(removed, string("A"), string("B"));
            approveAsA1(rRemoved);
            r.waitUntilNoActivity();
            assertEquals(1, removed.getBuilds().size(), "guard: with [A, B] defined again the approval runs once");
            ParametersAction params = removed.getBuildByNumber(1).getAction(ParametersAction.class);
            assertEquals("approved-A", params.getParameter("A").getValue(), "guard: the build receives the stored A");
            assertEquals("approved-B", params.getParameter("B").getValue(), "guard: the build receives the stored B");

            approveAsA1(rFile);
            r.waitUntilNoActivity();
            assertEquals(1, file.getBuilds().size(), "guard: a new parameter without a default does not refuse the approval");
            assertEquals("approved-A", file.getBuildByNumber(1).getAction(ParametersAction.class).getParameter("A").getValue(),
                    "guard: the pd-file build receives the stored A");
        });
    }

    /**
     * T-05-214 (#164, SPEC 4 recovery): requests on {@code pd-rec} [A, B] and {@code pd-rec-guard}
     * [A, B] are approved while the queue refuses them before the gate (premise: APPROVED, nothing
     * ran). Then {@code pd-rec} is redefined as [A, C]. After a restart, recovery submits the guard
     * exactly once with its stored values, and does not submit {@code pd-rec}: no build, no build
     * number consumed, not EXECUTED, nothing queued.
     */
    @Test
    public void t_05_214_recoveryDoesNotSubmitWhenTheJobsParametersChanged() throws Throwable {
        session.then(r -> {
            prepare(r);
            for (String name : new String[] {"pd-rec", "pd-rec-guard"}) {
                FreeStyleProject job = job(r, name, string("A"), string("B"));
                String id = createAsU1(job, values(true));
                ids.put(name, id);
                QueueRefusalFixtures.refusedBeforeTheGate(job, () -> approveAsA1(id));
                assertEquals(RequestStatus.APPROVED, RunRequestService.get().load(id).getStatus(), "premise: approved, not queued on " + name);
            }
            r.waitUntilNoActivity();
            define(r.jenkins.getItemByFullName("pd-rec", FreeStyleProject.class), string("A"),
                    new StringParameterDefinition("C", "c-default"));
        });
        session.then(r -> {
            RecoveryWaitFixtures.awaitLeftApproved("the unchanged guard request on pd-rec-guard", ids.get("pd-rec-guard"));
            r.waitUntilNoActivity();
            FreeStyleProject guard = r.jenkins.getItemByFullName("pd-rec-guard", FreeStyleProject.class);
            assertEquals(1, guard.getBuilds().size(), "guard: recovery submits the unchanged approval exactly once");
            assertEquals("approved-B", guard.getBuildByNumber(1).getAction(ParametersAction.class).getParameter("B").getValue(),
                    "guard: the recovered run receives its stored B");

            FreeStyleProject job = r.jenkins.getItemByFullName("pd-rec", FreeStyleProject.class);
            assertTrue(job.getBuilds().isEmpty(), "#164: recovery must not submit an approval whose job now defines [A, C]");
            assertEquals(1, job.getNextBuildNumber(), "no build number may have been consumed on pd-rec");
            assertNotEquals(RequestStatus.EXECUTED, RunRequestService.get().load(ids.get("pd-rec")).getStatus(), "pd-rec must never run");
            assertTrue(r.jenkins.getQueue().isEmpty(), "nothing may be queued");
        });
    }

    // ---------------------------------------------------------------- helpers

    private final Map<String, String> refusals = new LinkedHashMap<>();

    private void assertRefused(JenkinsRule r, FreeStyleProject job, String id, String named) throws Exception {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> approveAsA1(id),
                "#164: the approval on " + job.getName() + " must be refused: its parameters changed while it was pending");
        String message = String.valueOf(e.getMessage());
        refusals.put(id, message);
        assertTrue(message.contains("'" + named + "'") || message.contains(named + "]") || message.contains("[" + named),
                "the refusal names the parameter " + named + ": " + message);
        assertEquals(RequestStatus.PENDING, RunRequestService.get().load(id).getStatus(), "the refused request stays PENDING");
        r.waitUntilNoActivity();
        assertTrue(job.getBuilds().isEmpty(), "nothing runs on " + job.getName());
    }

    private String refusal(String id) {
        return refusals.getOrDefault(id, "");
    }

    private static StringParameterDefinition string(String name) {
        return new StringParameterDefinition(name, name.toLowerCase(java.util.Locale.ROOT) + "-default");
    }

    private static List<ParameterValue> values(boolean withB) {
        List<ParameterValue> values = new ArrayList<>();
        values.add(new StringParameterValue("A", "approved-A"));
        if (withB) {
            values.add(new StringParameterValue("B", "approved-B"));
        }
        return values;
    }

    private static FreeStyleProject job(JenkinsRule r, String name, ParameterDefinition... definitions) throws Exception {
        FreeStyleProject job = r.createFreeStyleProject(name);
        job.addProperty(new ParametersDefinitionProperty(definitions));
        setBatchControl(job, new BatchControlJobProperty(true));
        return job;
    }

    private static void define(FreeStyleProject job, ParameterDefinition... definitions) throws Exception {
        job.removeProperty(ParametersDefinitionProperty.class);
        job.addProperty(new ParametersDefinitionProperty(definitions));
    }

    private static String createAsU1(Job<?, ?> job, List<ParameterValue> values) {
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            return RunRequestService.get().create(job, values, "parameters changed while pending (#164)", "a1").getId();
        }
    }

    private static void approveAsA1(String id) {
        try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
            RunRequestService.get().approve(id, "approved");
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
        cfg.setApprovers(Arrays.asList("a1"));
        cfg.save();
    }
}
