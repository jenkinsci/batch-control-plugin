package io.jenkins.plugins.batchcontrol;

import hudson.model.Cause;
import hudson.model.Item;
import hudson.model.Items;
import hudson.model.JobProperty;
import hudson.model.User;
import hudson.model.queue.QueueTaskFuture;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.queue.ApprovedCause;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jvnet.hudson.test.JenkinsRule;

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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fixtures and outcomes shared by the issue #205 rows (matrix note 386): {@link NewJobPropertiesStepTest}
 * and {@link NewJobPropertiesStepRestartTest}. The settings of the issue's reproduction are
 * approvalRequired=true, blockTimer=false, blockUpstream=true, jobApprovers [a2] and
 * allowedUpstreamJobs [up]; the upstream job {@code up} is on that list and {@code other-up} is not.
 *
 * <p>Written from docs/SPEC.md, docs/DECISIONS.md, docs/TEST-MATRIX.md and issue #205 only (no
 * src/main knowledge).
 */
final class PropertiesStepFixtures {

    private PropertiesStepFixtures() {
        // utility class
    }

    // ---------------------------------------------------------------- jobs

    /**
     * A Pipeline job created under run control (so it starts with the creation lock, premise),
     * whose property is then set to approvalRequired=false, blockTimer=false, blockUpstream=false
     * and empty lists (the issue's "already carry the property"), with {@code script}, activated.
     */
    static WorkflowJob openActivatedJob(JenkinsRule j, String name, String script) throws Exception {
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

    /** A property with the settings of the issue's reproduction (the tightening step's values). */
    static BatchControlJobProperty tightened() {
        BatchControlJobProperty property = new BatchControlJobProperty(true);
        property.setBlockTimer(false);
        property.setBlockUpstream(true);
        property.setJobApprovers(List.of("a2"));
        property.setAllowedUpstreamJobs(List.of("up"));
        return property;
    }

    // ---------------------------------------------------------------- outcomes

    /**
     * The settings approvalRequired=true, blockUpstream=true, jobApprovers [a2] and
     * allowedUpstreamJobs [up] are in force. {@code pendingBoth} is a pending request designating
     * a1 and a2 made before the change, or null.
     */
    static void assertTightenedSettingsInForce(JenkinsRule j, WorkflowJob job, WorkflowJob up, WorkflowJob otherUp,
                                               String pendingBoth, String how) throws Exception {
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
        assertRefused(j, job, next, builds, "u1's plain Build after " + how);

        if (pendingBoth != null) {
            assertClientError(decideRun(j, "a1", pendingBoth, "approve", "ok"), "SPEC 3 (#205): after " + how
                    + " set jobApprovers [a2], the approval by a1, who is not on the job's list,");
            RunRequest refused = RunRequestService.get().load(pendingBoth);
            assertEquals(RequestStatus.PENDING, refused.getStatus(), "a refused approval leaves the request PENDING");
            assertNull(refused.getDecidedBy(), "a refused approval names no decider");
            assertRefused(j, job, next, builds, "a1's refused approval after " + how);
        }
        Set<String> before = runRequestIds();
        assertClientError(submitRun(j, "u1", job, "designating a1 after the change", "a1"),
                "SPEC 3, T-05-06 (#205): after " + how + " set jobApprovers [a2], u1's request designating a1");
        assertEquals(before, runRequestIds(), "a refused designation stores no request");

        runUpstream(j, otherUp, name);
        assertRefused(j, job, next, builds, "SPEC 6 (#205): after " + how + " set blockUpstream with allowedUpstreamJobs [up],"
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

        runUpstream(j, up, name);
        assertEquals(builds + 2, job.getBuilds().size(), "guard: the allow-listed upstream job up triggers one build of " + name);
        WorkflowRun fromUp = job.getBuildByNumber(next + 1);
        assertNotNull(fromUp, "guard: build #" + (next + 1) + " of " + name + " is up's");
        Cause.UpstreamCause cause = fromUp.getCause(Cause.UpstreamCause.class);
        assertNotNull(cause, "guard: the run carries an UpstreamCause");
        assertEquals("up", cause.getUpstreamProject(), "guard: the UpstreamCause names up");
        j.assertBuildStatusSuccess(fromUp);
    }

    /**
     * The matrix's blocking triple, each part naming {@code what} was refused: the queue is empty,
     * the next build number is unchanged and no build was added after the instance settled.
     */
    static void assertRefused(JenkinsRule j, WorkflowJob job, int nextBefore, int buildsBefore, String what)
            throws Exception {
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
    static void runUpstream(JenkinsRule j, WorkflowJob upstream, String target) throws Exception {
        upstream.setDefinition(new CpsFlowDefinition("build job: '" + target + "', wait: false\n", true));
        QueueTaskFuture<WorkflowRun> run = upstream.scheduleBuild2(0);
        assertNotNull(run, "fixture: " + upstream.getFullName() + " (activated, no property) must start");
        j.waitForCompletion(run.get());
        j.waitUntilNoActivity();
    }

    // ---------------------------------------------------------------- property reads

    /**
     * The job holds exactly one Batch Control property, in memory and in its stored config.xml,
     * it is the one the plugin reads ({@code getProperty}), and it carries the given values.
     */
    static void assertOnlyProperty(WorkflowJob job, String when, boolean approvalRequired, boolean blockTimer,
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

    /** Whether {@code property} carries the given values (for a copy that is not the job's only one). */
    static boolean hasValues(BatchControlJobProperty property, boolean approvalRequired, boolean blockTimer,
                             boolean blockUpstream, List<String> approvers, List<String> upstream) {
        return property.isApprovalRequired() == approvalRequired && property.isBlockTimer() == blockTimer
                && property.isBlockUpstream() == blockUpstream && approvers.equals(orEmpty(property.getJobApprovers()))
                && upstream.equals(orEmpty(property.getAllowedUpstreamJobs()));
    }

    static List<BatchControlJobProperty> batchControlProperties(WorkflowJob job) {
        List<BatchControlJobProperty> out = new ArrayList<>();
        for (JobProperty<? super WorkflowJob> property : job.getAllProperties()) {
            if (property instanceof BatchControlJobProperty batchControl) {
                out.add(batchControl);
            }
        }
        return out;
    }

    static List<String> orEmpty(List<String> list) {
        return list == null ? Collections.emptyList() : list;
    }

    static String describe(List<BatchControlJobProperty> properties) {
        return properties.stream()
                .map(p -> describe(p.isApprovalRequired(), p.isBlockTimer(), p.isBlockUpstream(),
                        orEmpty(p.getJobApprovers()), orEmpty(p.getAllowedUpstreamJobs())))
                .collect(Collectors.joining(", ", "[", "]"));
    }

    static String describe(boolean approvalRequired, boolean blockTimer, boolean blockUpstream,
                           List<String> approvers, List<String> upstream) {
        return "{approvalRequired=" + approvalRequired + ", blockTimer=" + blockTimer + ", blockUpstream="
                + blockUpstream + ", jobApprovers=" + approvers + ", allowedUpstreamJobs=" + upstream + "}";
    }

    // ---------------------------------------------------------------- change records

    /** The ids of the CONFIGURE records of {@code target} (ChangeRecord ids, SPEC 3). */
    static Set<String> configureRecordIds(String target) {
        return recordsFor(ChangeType.CONFIGURE, target).stream().map(ChangeRecord::getId).collect(Collectors.toSet());
    }

    /** The CONFIGURE records of {@code target} whose ids are not in {@code before}, in store order. */
    static List<ChangeRecord> newConfigureRecords(String target, Set<String> before) {
        return recordsFor(ChangeType.CONFIGURE, target).stream()
                .filter(r -> !before.contains(r.getId()))
                .collect(Collectors.toList());
    }

    /** A readable summary of change records for assertion messages. */
    static String describeRecords(List<ChangeRecord> records) {
        return records.stream()
                .map(r -> "{id=" + r.getId() + ", user=" + r.getUser() + ", grantId=" + r.getGrantId()
                        + ", detail=" + r.getDetail() + "}")
                .collect(Collectors.joining(", ", "[", "]"));
    }

    /**
     * The property's own lines as XStream writes them into a job's config.xml, trimmed, without
     * the lines of its root element: one line per field value. Derived from the property object,
     * so the rows assume no element names.
     */
    static List<String> fieldLines(BatchControlJobProperty property) {
        List<String> lines = Items.XSTREAM2.toXML(property).lines().map(String::trim)
                .filter(line -> !line.isEmpty()).collect(Collectors.toList());
        assertTrue(lines.size() >= 3, "fixture: XStream writes the property with its fields: " + lines);
        return new ArrayList<>(lines.subList(1, lines.size() - 1));
    }

    /** The lines of {@code lines} that {@code other} does not hold. */
    static List<String> without(List<String> lines, List<String> other) {
        return lines.stream().filter(line -> !other.contains(line)).collect(Collectors.toList());
    }

    /**
     * The removed ({@code '-'}) or added ({@code '+'}) lines of a unified diff, trimmed after the
     * sign; the {@code ---} and {@code +++} file headers are left out.
     */
    static List<String> changedLines(String diff, char sign) {
        String header = String.valueOf(sign).repeat(3);
        return diff.lines()
                .filter(line -> !line.isEmpty() && line.charAt(0) == sign && !line.startsWith(header))
                .map(line -> line.substring(1).trim())
                .collect(Collectors.toList());
    }

    /**
     * The record's diff removes every line that only the old copy has and removes none that only
     * the newest copy has; with {@code newAdded} it also adds every line that only the newest
     * copy has (a diff from the previous values to the newest values).
     */
    static void assertDiffReplacesTheOldCopy(ChangeRecord record, List<String> oldFields, List<String> newFields,
                                             boolean newAdded, String what) {
        String diff = record.getDiff();
        assertNotNull(diff, what + ": a CONFIGURE record must carry a unified diff (SPEC 9)");
        assertTrue(diff.contains("@@"), what + ": the diff must be in unified format (hunk markers): " + diff);
        List<String> oldOnly = without(oldFields, newFields);
        List<String> newOnly = without(newFields, oldFields);
        assertTrue(!oldOnly.isEmpty() && !newOnly.isEmpty(),
                "fixture: the old and the newest copy differ in field lines: old " + oldFields + ", newest " + newFields);
        List<String> removed = changedLines(diff, '-');
        List<String> added = changedLines(diff, '+');
        for (String line : oldOnly) {
            assertTrue(removed.contains(line), what + ": the diff must remove the old value " + line
                    + " (removed lines " + removed + "):\n" + diff);
        }
        for (String line : newOnly) {
            assertTrue(!removed.contains(line), what + ": the diff must not remove the newest value " + line
                    + ":\n" + diff);
            if (newAdded) {
                assertTrue(added.contains(line), what + ": the diff must add the newest value " + line
                        + " (added lines " + added + "):\n" + diff);
            }
        }
    }
}
