package io.jenkins.plugins.batchcontrol;

import hudson.XmlFile;
import hudson.model.Cause;
import hudson.model.Item;
import hudson.model.Items;
import hudson.model.Result;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import jenkins.model.Jenkins;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

import static io.jenkins.plugins.batchcontrol.ActivationFixtures.isActivated;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.excerpt;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.post;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.assertDiffReplacesTheOldCopy;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.assertOnlyProperty;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.assertTightenedSettingsInForce;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.batchControlProperties;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.configureRecordIds;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.describe;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.describeRecords;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.fieldLines;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.hasValues;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.newConfigureRecords;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.openActivatedJob;
import static io.jenkins.plugins.batchcontrol.PropertiesStepFixtures.tightened;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #205, note 386 (c): a job that holds two Batch Control properties when Jenkins starts, as
 * a Pipeline {@code properties([batchControl(...)])} step left it before the fix (the step appended
 * its copy and left the one the job had). The maintainer's rule: the newest Batch Control property
 * wins, the last one in config.xml, which is the one the configure page showed. After the start the
 * job holds exactly that copy, in memory and in config.xml, its settings are in force, and one
 * CONFIGURE record by SYSTEM records the change (SPEC 9). A job that holds one copy at startup is
 * not rewritten and gets no record.
 *
 * <p>Matrix rows T-06-125 and T-06-126 (note 386). The two copies are written into the job's
 * config.xml while the first Jenkins runs, after its last save, so the second start loads them:
 * the earlier copy is the property the job already carried (approvalRequired, blockTimer and
 * blockUpstream false, no lists, as in T-06-119), the newest is the issue's step values
 * (approvalRequired, blockUpstream, jobApprovers [a2], allowedUpstreamJobs [up]). The newest copy
 * is serialized by XStream and inserted after the earlier copy's element, and the file is read back
 * as a premise, so the rows assume no element names.
 *
 * <p>Users and upstream jobs as in {@link NewJobPropertiesStepTest}: {@code admin}, {@code u1}
 * (Job/Build and BatchControl/Request), {@code a1} and {@code a2} (BatchControl/Approve); {@code up}
 * and {@code other-up} are created while run control is off (activated, no property). Run control
 * is on in both starts; change control stays off (recording is on while either switch is on, SPEC
 * 9).
 *
 * <p>Written from docs/SPEC.md, docs/DECISIONS.md, docs/TEST-MATRIX.md, issue #205 and the
 * maintainer's ruling in note 386 only (no src/main knowledge).
 */
public class NewJobPropertiesStepRestartTest {

    private static final String NO_STEP = "echo 'no properties step'\n";

    @RegisterExtension
    final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    /**
     * T-06-125 (#205, note 386 (c); SPEC 5, 6, 9, 4): before the second start the config.xml of
     * the activated job {@code target} holds two Batch Control properties, the open one first and
     * the step's values last (premise, read back). After the start the job holds exactly one, the
     * newest, in memory and in config.xml; exactly one CONFIGURE record was written for it, by
     * SYSTEM, whose diff removes the values only the earlier copy had and none of the newest; and
     * the newest copy's settings are in force: u1's plain Build is refused (approval guidance,
     * triple), u1 cannot designate a1, other-up's trigger is refused (triple); guards: a2 approves
     * u1's request designating a2 and it runs once, and up triggers a run.
     */
    @Test
    public void t_06_125_jobHoldingTwoCopiesAtStartupKeepsOnlyTheNewestInForce() throws Throwable {
        AtomicReference<Set<String>> recordsBefore = new AtomicReference<>();
        AtomicReference<List<String>> earlierFields = new AtomicReference<>();
        AtomicReference<List<String>> newestFields = new AtomicReference<>();
        sessions.then(r -> {
            firstStart(r);
            WorkflowJob job = openActivatedJob(r, "target", NO_STEP);
            BatchControlJobProperty newest = tightened();
            earlierFields.set(fieldLines(job.getProperty(BatchControlJobProperty.class)));
            newestFields.set(fieldLines(newest));
            writeSecondCopy(job, newest);
            recordsBefore.set(configureRecordIds("target"));
        });
        sessions.then(r -> {
            secure(r);
            assertRunControlKept();
            WorkflowJob job = r.jenkins.getItemByFullName("target", WorkflowJob.class);
            assertNotNull(job, "premise: target exists after the start");
            assertOnlyProperty(job, "#205 (c): after a start with two copies in config.xml", true, false, true,
                    List.of("a2"), List.of("up"));

            List<ChangeRecord> written = newConfigureRecords("target", recordsBefore.get());
            assertEquals(1, written.size(), "#205 (c): keeping the newest copy must write exactly one CONFIGURE record"
                    + " for target, it wrote " + describeRecords(written));
            ChangeRecord record = written.get(0);
            assertEquals("SYSTEM", String.valueOf(record.getUser()).toUpperCase(Locale.ROOT),
                    "#205 (c): the change made at startup is recorded by SYSTEM: " + describeRecords(written));
            assertDiffReplacesTheOldCopy(record, earlierFields.get(), newestFields.get(), false,
                    "#205 (c): the CONFIGURE record of the start");

            assertTrue(isActivated(job), "premise (SPEC 6a): target's activation survived the start");
            WorkflowJob up = r.jenkins.getItemByFullName("up", WorkflowJob.class);
            WorkflowJob otherUp = r.jenkins.getItemByFullName("other-up", WorkflowJob.class);
            assertNotNull(up, "premise: up exists after the start");
            assertNotNull(otherUp, "premise: other-up exists after the start");
            assertTightenedSettingsInForce(r, job, up, otherUp, null, "the start that kept the newest copy");
        });
    }

    /**
     * T-06-126 (#205, note 386 (c), guard of T-06-125): the activated job {@code single} holds one
     * Batch Control property (the open one) when Jenkins starts again. Its config.xml is not
     * rewritten (the same text and the same modification time as before the start), no CONFIGURE
     * record is written for it, it still holds that one copy, and its settings are in force: u1's
     * plain Build is admitted (approvalRequired false; #1, UserIdCause u1, SUCCESS).
     */
    @Test
    public void t_06_126_jobHoldingOneCopyAtStartupIsNotRewrittenAndGetsNoRecord() throws Throwable {
        AtomicReference<Set<String>> recordsBefore = new AtomicReference<>();
        AtomicReference<String> text = new AtomicReference<>();
        AtomicReference<FileTime> modified = new AtomicReference<>();
        sessions.then(r -> {
            firstStart(r);
            WorkflowJob job = openActivatedJob(r, "single", NO_STEP);
            Path config = job.getConfigFile().getFile().toPath();
            text.set(Files.readString(config, StandardCharsets.UTF_8));
            modified.set(Files.getLastModifiedTime(config));
            recordsBefore.set(configureRecordIds("single"));
        });
        sessions.then(r -> {
            secure(r);
            assertRunControlKept();
            WorkflowJob job = r.jenkins.getItemByFullName("single", WorkflowJob.class);
            assertNotNull(job, "premise: single exists after the start");
            Path config = job.getConfigFile().getFile().toPath();
            assertEquals(text.get(), Files.readString(config, StandardCharsets.UTF_8),
                    "#205 (c) guard: the config.xml of a job holding one copy at startup must not be rewritten");
            assertEquals(modified.get(), Files.getLastModifiedTime(config),
                    "#205 (c) guard: the config.xml of a job holding one copy at startup must not be written again");
            List<ChangeRecord> written = newConfigureRecords("single", recordsBefore.get());
            assertTrue(written.isEmpty(), "#205 (c) guard: a job holding one copy at startup gets no CONFIGURE record,"
                    + " it got " + describeRecords(written));
            assertOnlyProperty(job, "#205 (c) guard: after a start with one copy", false, false, false,
                    List.of(), List.of());

            assertEquals(1, job.getNextBuildNumber(), "premise: single has not run yet");
            WebResponse build = post(r, "u1", job.getUrl() + "build", new ArrayList<>());
            assertTrue(build.getStatusCode() < 400, "#205 (c) guard: with approvalRequired false in force, u1's plain"
                    + " Build of single must be admitted, got HTTP " + build.getStatusCode() + ": "
                    + excerpt(build.getContentAsString()));
            r.waitUntilNoActivity();
            WorkflowRun run = job.getBuildByNumber(1);
            assertNotNull(run, "u1's Build must have run as build #1 of single");
            Cause.UserIdCause cause = run.getCause(Cause.UserIdCause.class);
            assertNotNull(cause, "u1's run carries a UserIdCause");
            assertEquals("u1", cause.getUserId(), "u1's run names u1");
            r.assertBuildStatus(Result.SUCCESS, run);
        });
    }

    // ---------------------------------------------------------------- fixtures

    /**
     * The first start: users, approvers [a1, a2, admin], {@code up} and {@code other-up} created
     * while run control is off, then run control on.
     */
    private static void firstStart(JenkinsRule r) throws Exception {
        secure(r);
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setApprovers(List.of("a1", "a2", "admin"));
        cfg.save();
        r.jenkins.createProject(WorkflowJob.class, "up");
        r.jenkins.createProject(WorkflowJob.class, "other-up");
        cfg.setRunControlEnabled(true);
        cfg.save();
        assertTrue(BatchControlGlobalConfiguration.get().isRunControlEnabled(), "fixture: run control must be on");
    }

    /** The security realm and the users' permissions (applied in every start). */
    private static void secure(JenkinsRule r) {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1", "a2"));
    }

    /** Premise of the second start: the global configuration of the first was kept (SPEC 4). */
    private static void assertRunControlKept() {
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        assertTrue(cfg.isRunControlEnabled(), "premise: run control is still on after the start");
        assertEquals(List.of("a1", "a2", "admin"), cfg.getApprovers(), "premise: the approver list was kept");
    }

    /**
     * Writes {@code newest} into the job's config.xml right after the Batch Control property the
     * job holds, without saving the job, so the next start loads two copies, the newest last. The
     * file is read back as a premise.
     */
    private static void writeSecondCopy(WorkflowJob job, BatchControlJobProperty newest) throws Exception {
        XmlFile file = Items.getConfigFile(job);
        String xml = file.asString();
        String second = Items.XSTREAM2.toXML(newest);
        assertTrue(second.startsWith("<"), "fixture: XStream writes the property as an element: " + second);
        int nameEnd = 1;
        while (nameEnd < second.length() && " />".indexOf(second.charAt(nameEnd)) < 0) {
            nameEnd++;
        }
        String close = "</" + second.substring(1, nameEnd) + ">";
        int at = xml.indexOf(close);
        assertTrue(at >= 0 && at == xml.lastIndexOf(close), "fixture: the config.xml of " + job.getFullName()
                + " holds the element " + close + " of its Batch Control property exactly once:\n" + xml);
        int end = at + close.length();
        Files.writeString(file.getFile().toPath(), xml.substring(0, end) + "\n" + second + xml.substring(end),
                StandardCharsets.UTF_8);

        List<BatchControlJobProperty> copies = batchControlProperties((WorkflowJob) file.read());
        assertEquals(2, copies.size(), "premise: the config.xml of " + job.getFullName() + " now holds two Batch Control"
                + " properties, it holds " + describe(copies));
        assertTrue(hasValues(copies.get(0), false, false, false, List.of(), List.of())
                        && hasValues(copies.get(1), true, false, true, List.of("a2"), List.of("up")),
                "premise: the earlier copy is the open property and the newest (last) the step's values: " + describe(copies));
    }
}
