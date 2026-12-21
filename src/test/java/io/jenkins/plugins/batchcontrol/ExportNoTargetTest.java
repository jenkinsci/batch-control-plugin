package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Result;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.CauseType;
import io.jenkins.plugins.batchcontrol.model.GrantAction;
import io.jenkins.plugins.batchcontrol.model.GrantScope;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.ops.IncidentService;
import io.jenkins.plugins.batchcontrol.ops.RetentionPeriodicWork;
import io.jenkins.plugins.batchcontrol.policy.GrantRequestService;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import io.jenkins.plugins.batchcontrol.store.Store;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * SPEC item 14, first D-89 criterion, second sentence: "With no target no outbox is written and no
 * connection is made, so an upgrade changes nothing." and the capture point of design section 5
 * ("{@code Store.get()} returns an {@code ExportingStore} that wraps {@code FileStore}"). Matrix rows
 * T-14-01 and T-14-10 (note 408).
 *
 * <p>This class deliberately references no class the record export adds: it compiles against the
 * plugin as it was before D-89, so T-14-01 is red by assertion (the decorator is missing) rather
 * than by a compile error, and T-14-10 pins today's behaviour (no export files, no writer thread)
 * as the negative twin of T-14-11, where a target makes them appear.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 4, 5 and 7
 * and the frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportNoTargetTest {

    /** The decorator the contract names (section 1). */
    static final String EXPORTING_STORE = "io.jenkins.plugins.batchcontrol.store.ExportingStore";

    /** The writer thread name of contract section 7, without the target name. */
    static final String THREAD_PREFIX = "Batch Control record export";

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST,
                        BatchControlPermissions.REQUEST_GRANT).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1"));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setApprovers(Arrays.asList("a1"));
        cfg.save();
    }

    /**
     * T-14-01 (design section 5, contract section 1): {@code Store.get()} is the
     * {@code store.ExportingStore} decorator, a {@link Store}, and it wraps the file store: a run
     * record appended through it is the one {@code FileStore} lists, and a record appended through
     * {@code FileStore} is listed through it. Guard: the two stores are different objects (the
     * decorator is not the file store renamed).
     */
    @Test
    public void t_14_01_storeGetIsTheExportingDecorator() throws Exception {
        Class<?> decorator;
        try {
            decorator = Class.forName(EXPORTING_STORE, false, Store.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            fail("design section 5: the capture point " + EXPORTING_STORE + " must exist");
            return;
        }
        assertTrue(Store.class.isAssignableFrom(decorator), EXPORTING_STORE + " must implement Store");
        Store store = Store.get();
        assertEquals(EXPORTING_STORE, store.getClass().getName(), "Store.get() must return the decorator, so no caller bypasses export");
        assertFalse(store == (Object) FileStore.get(), "guard: the decorator is not the file store itself");

        YearMonth month = YearMonth.now(BatchClock.clock());
        Instant at = BatchClock.clock().instant();
        store.appendRunRecord(new RunRecord("t1401-through-decorator#1", "t1401-through-decorator", 1, CauseType.USER, "SUCCESS", at, 5L));
        assertTrue(FileStore.get().listRunRecords(month).stream().anyMatch(r -> "t1401-through-decorator#1".equals(r.getRunId())),
                "a record appended through the decorator must reach the file store");
        FileStore.get().appendRunRecord(new RunRecord("t1401-through-file#1", "t1401-through-file", 1, CauseType.USER, "SUCCESS", at, 5L));
        assertTrue(store.listRunRecords(month).stream().anyMatch(r -> "t1401-through-file#1".equals(r.getRunId())),
                "the decorator must read the file store");
    }

    /**
     * T-14-10 (SPEC 14 D-89 criterion 1: "With no target no outbox is written and no connection is
     * made"): on a fresh controller, with the default (empty) target list, a workload that touches
     * every exported kind (a run record, an incident acknowledged, run control and change control
     * switched on, a run request approved and executed, another rejected, a permission window
     * approved, a job activated, a retention run) leaves no {@code batch-control/export} path at all
     * and no thread named "Batch Control record export...". Guard (the premise that the writes
     * happened, so an outbox would have been written): the run, change, request, grant, incident
     * and activation files exist.
     */
    @Test
    public void t_14_10_noTargetWritesNoExportFilesAndStartsNoWriter() throws Exception {
        FreeStyleProject plain = BatchControlFixtures.uncontrolled(j.createFreeStyleProject("nt-plain"));
        j.buildAndAssertSuccess(plain);
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setChangeControlEnabled(true);
        cfg.save();
        FreeStyleProject failing = BatchControlFixtures.uncontrolled(j.createFreeStyleProject("nt-failing"));
        BatchControlFixtures.activateAsAdmin(failing); // created under run control: a cause-less build needs an activation (D-46)
        failing.getBuildersList().add(new TestBuilder() {
            @Override
            public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
                listener.getLogger().println("no target here");
                return false;
            }
        });
        j.buildAndAssertStatus(Result.FAILURE, failing);
        j.waitUntilNoActivity(); // the incident is opened when the run is finalized
        Incident incident = IncidentService.get().list(YearMonth.now(BatchClock.clock())).stream()
                .filter(i -> "nt-failing#1".equals(i.getRunId())).findFirst().orElse(null);
        assertNotNull(incident, "fixture: the failed run opens an incident");
        as("admin", () -> {
            IncidentService.get().acknowledge(incident.getId(), "looking");
            return null;
        });

        FreeStyleProject job = j.createFreeStyleProject("nt-batch");
        BatchControlFixtures.setBatchControl(job, new BatchControlJobProperty(true));
        String approved = as("u1", () -> RunRequestService.get().create(job, new LinkedHashMap<>(), "no target run", "a1").getId());
        as("a1", () -> {
            RunRequestService.get().approve(approved, "ok");
            return null;
        });
        String rejected = as("u1", () -> RunRequestService.get().create(job, new LinkedHashMap<>(), "no target reject", "a1").getId());
        as("a1", () -> {
            RunRequestService.get().reject(rejected, "no");
            return null;
        });
        j.waitUntilNoActivity();
        assertEquals(RequestStatus.EXECUTED, RunRequestService.get().load(approved).getStatus(), "premise: the approved request ran");
        String window = as("u1", () -> GrantRequestService.get().create(new GrantScope(GrantScope.Type.ITEM, "nt-batch"),
                List.of(GrantAction.CONFIGURE), 30, "no target window", "a1").getId());
        as("a1", () -> GrantRequestService.get().approve(window, "ok"));
        FreeStyleProject activated = j.createFreeStyleProject("nt-activated");
        BatchControlFixtures.setBatchControl(activated, new BatchControlJobProperty(true));
        BatchControlFixtures.activate(activated, "u1", "a1");
        ExtensionList.lookupSingleton(RetentionPeriodicWork.class).doRun();

        Path store = j.jenkins.getRootDir().toPath().resolve("batch-control");
        for (String written : new String[] {"runs", "changes", "requests/run", "requests/grant", "grants", "incidents",
                "activations", "activation-requests"}) {
            Path dir = store.resolve(written);
            assertTrue(Files.isDirectory(dir) && nonEmpty(dir), "premise (ARCHITECTURE 5): the workload wrote " + dir);
        }
        assertFalse(Files.exists(store.resolve("export")), "with no target nothing may be written under batch-control/export");
        List<String> writers = Thread.getAllStackTraces().keySet().stream().map(Thread::getName)
                .filter(n -> n.startsWith(THREAD_PREFIX)).collect(Collectors.toList());
        assertTrue(writers.isEmpty(), "with no target no record export thread may run: " + writers);
    }

    private static boolean nonEmpty(Path dir) throws java.io.IOException {
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            return s.findAny().isPresent();
        }
    }

    private static <T> T as(String user, Callable<T> action) throws Exception {
        try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
            return action.call();
        }
    }
}
