package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.ActivationRequest;
import io.jenkins.plugins.batchcontrol.model.Grant;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.ops.export.ExportCategory;
import io.jenkins.plugins.batchcontrol.policy.ActivationService;
import io.jenkins.plugins.batchcontrol.policy.GrantRequestService;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.about;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.approve;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.as;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.awaitCaughtUp;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.briefAll;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.build;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.cancel;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.category;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.changeControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.controlledJob;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.count;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.data;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.database;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.entity;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventId;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.failingBuild;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.from;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.grantRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.object;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.only;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.op;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.outboxBytes;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.reject;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runRequest;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.text;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.to;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.transition;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 14, first D-89 criterion: "with a record export target configured, every run record and
 * change record, and every change of a run, grant or activation request, grant, activation state or
 * incident, reaches the target as an event with a stable eventId ...; request decisions carry the
 * status transition. With no target no outbox is written and no connection is made", and the
 * categories a target selects (design sections 3, 6 and 8). Matrix rows T-14-04, T-14-05, T-14-11,
 * T-14-12 and T-14-23 (note 408).
 *
 * <p>Every target is a webhook on the loopback receiver of {@link ExportFixtures}, which records the
 * batches it acknowledged.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 3-9 and the
 * frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportCompletenessTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;

    @BeforeAll
    public static void knobs() {
        CLASS_TUNABLES.fast();
    }

    @AfterAll
    public static void restoreKnobs() {
        CLASS_TUNABLES.restore();
    }

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        receiver = new ExportFixtures.Receiver();
        ExportFixtures.secure(j);
        ChannelFixtures.secretText("sig", "export-signing-secret");
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
    }

    /**
     * T-14-04 (criterion 1): with one webhook target (all categories), a workload that changes every
     * kind reaches the target, each as an event whose {@code eventId} has the stream form of design
     * section 6 and whose category follows the entity: a run record and an incident's failed run
     * ({@code runRecord}, RUN, APPEND, {@code runs/...}); the CONFIG_TOGGLE of run control
     * ({@code changeRecord}, CHANGE, APPEND, {@code changes/...}); a run request created, approved
     * and executed, a permission window request created and approved, an activation request created
     * and approved ({@code runRequest}, {@code grantRequest}, {@code activationRequest}, REQUEST,
     * UPSERT, {@code entities/...}); the grant, the activation state and the incident opened,
     * acknowledged and resolved ({@code grant}, {@code activationState}, {@code incident}, ENTITY,
     * UPSERT). Every event names the controller ({@code source.instanceId}). Guard: the requests'
     * stored statuses are the ones the events carry.
     */
    @Test
    public void t_14_04_everyRecordAndEntityChangeReachesTheTarget() throws Exception {
        String m = ChannelFixtures.marker("all");
        ChannelFixtures.secretText("hook", receiver.url(m));
        install(webhook("all-kinds", "hook", "sig"));

        runControl(true);
        changeControl(true);
        String plainRun = build(j, "cmp-plain");
        Incident incident = failingBuild(j, "cmp-failing", "a failing step");
        ExportFixtures.acknowledgeIncident(incident.getId());
        ExportFixtures.resolveIncident(incident.getId());
        FreeStyleProject job = controlledJob(j, "cmp-batch");
        String executed = runRequest(job, "completeness run");
        approve(executed);
        j.waitUntilNoActivity();
        assertEquals(RequestStatus.EXECUTED, RunRequestService.get().load(executed).getStatus(), "premise: the approved request ran");
        String executedRun = RunRequestService.get().load(executed).getExecutedRunId();
        assertNotNull(executedRun, "premise: the executed request names its run");
        String window = grantRequest("cmp-batch");
        Grant grant = ExportFixtures.approveGrant(window);
        FreeStyleProject activated = controlledJob(j, "cmp-activated");
        BatchControlFixtures.activate(activated, "u1", "a1");
        ActivationRequest activation = ActivationService.get().list().stream()
                .filter(r -> "cmp-activated".equals(r.getJobFullName())).findFirst().orElse(null);
        assertNotNull(activation, "premise: the activation request is stored");
        String barrier = build(j, "cmp-barrier");

        receiver.awaitAcknowledged(m, "the barrier run", run(barrier));
        awaitCaughtUp("all-kinds");
        List<Map<String, Object>> events = receiver.acknowledged(m);
        String all = briefAll(events);

        expect(events, "runRecord " + plainRun, run(plainRun), "RUN", "APPEND", "runs", all);
        expect(events, "runRecord of the failed run", run("cmp-failing#1"), "RUN", "APPEND", "runs", all);
        expect(events, "runRecord of the approved run", run(executedRun), "RUN", "APPEND", "runs", all);
        expect(events, "changeRecord CONFIG_TOGGLE", e -> "changeRecord".equals(entity(e))
                && "CONFIG_TOGGLE".equals(text(data(e), "type")), "CHANGE", "APPEND", "changes", all);
        for (String status : new String[] {"PENDING", "APPROVED", "EXECUTED"}) {
            expect(events, "runRequest " + status, transition("runRequest", executed, status), "REQUEST", "UPSERT", "entities", all);
        }
        for (String status : new String[] {"PENDING", "APPROVED"}) {
            expect(events, "grantRequest " + status, transition("grantRequest", window, status), "REQUEST", "UPSERT", "entities", all);
            expect(events, "activationRequest " + status, transition("activationRequest", activation.getId(), status), "REQUEST",
                    "UPSERT", "entities", all);
        }
        expect(events, "grant", about("grant", grant.getId()), "ENTITY", "UPSERT", "entities", all);
        expect(events, "activationState", about("activationState", "cmp-activated"), "ENTITY", "UPSERT", "entities", all);
        for (String status : new String[] {"OPEN", "ACKNOWLEDGED", "RESOLVED"}) {
            expect(events, "incident " + status, transition("incident", incident.getId(), status), "ENTITY", "UPSERT", "entities", all);
        }
        String instanceId = j.jenkins.getLegacyInstanceId();
        for (ExportFixtures.Delivery d : receiver.to(m)) {
            assertEquals(instanceId, text(object(d.json(), "source"), "instanceId"), "every batch names the controller's instance id");
        }
        assertEquals(RequestStatus.APPROVED, GrantRequestService.get().load(window).getStatus(), "guard: the window request is APPROVED");
    }

    /**
     * T-14-05 (criterion 1: "request decisions carry the status transition"): approve, reject and
     * cancel of run requests, reject of a permission window request and approve of an activation
     * request each reach the target as an UPSERT whose {@code transition} is
     * {@code {from: PENDING, to: <decision>}} and whose {@code data.status} is the decision; the
     * creation carries {@code to: PENDING} with no {@code from}. Approve and reject name the decider
     * in {@code data.decidedBy}. Negative twin: a run record and a change record carry
     * {@code transition: null}.
     */
    @Test
    public void t_14_05_requestDecisionsCarryTheTransition() throws Exception {
        String m = ChannelFixtures.marker("decisions");
        ChannelFixtures.secretText("hook", receiver.url(m));
        install(webhook("decisions", "hook", "sig"));
        runControl(true);
        changeControl(true);
        FreeStyleProject job = controlledJob(j, "dec-batch");
        String approved = runRequest(job, "to approve");
        String rejected = runRequest(job, "to reject");
        String cancelled = runRequest(job, "to cancel");
        approve(approved);
        reject(rejected);
        cancel(cancelled);
        String window = grantRequest("dec-batch");
        as("a1", () -> {
            GrantRequestService.get().reject(window, "not now");
            return null;
        });
        FreeStyleProject activated = controlledJob(j, "dec-activated");
        BatchControlFixtures.activate(activated, "u1", "a1");
        j.waitUntilNoActivity();
        String barrier = build(j, "dec-barrier");
        receiver.awaitAcknowledged(m, "the barrier run", run(barrier));
        awaitCaughtUp("decisions");
        List<Map<String, Object>> events = receiver.acknowledged(m);
        String all = briefAll(events);

        Map<String, Object> created = single(events, transition("runRequest", approved, "PENDING"), "creation of " + approved, all);
        assertNull(from(created), "a creation has no from status: " + all);
        decision(events, "runRequest", approved, "APPROVED", "a1", all);
        decision(events, "runRequest", rejected, "REJECTED", "a1", all);
        decision(events, "runRequest", cancelled, "CANCELLED", null, all);
        decision(events, "grantRequest", window, "REJECTED", "a1", all);
        String activationId = ActivationService.get().list().stream()
                .filter(r -> "dec-activated".equals(r.getJobFullName())).findFirst().orElseThrow().getId();
        decision(events, "activationRequest", activationId, "APPROVED", "a1", all);

        Map<String, Object> runEvent = single(events, run(barrier), "the barrier run", all);
        assertTrue(runEvent.containsKey("transition") && runEvent.get("transition") == null,
                "negative twin: a run record carries transition null: " + runEvent);
        Map<String, Object> toggle = events.stream().filter(e -> "changeRecord".equals(entity(e))).findFirst().orElse(null);
        assertNotNull(toggle, "premise: switching run control on wrote a change record: " + all);
        assertTrue(toggle.containsKey("transition") && toggle.get("transition") == null,
                "negative twin: a change record carries transition null: " + toggle);
    }

    /**
     * T-14-11 (criterion 1: "With no target ... no connection is made, so an upgrade changes
     * nothing"): the target list of a fresh controller is empty and not null; a listener on a
     * loopback port and the webhook receiver, whose addresses a database credential's target and a
     * Secret text hold, see no connection while a workload runs, and no outbox file exists. Guard:
     * once a webhook target and a database target pointing at them are saved, the receiver gets a
     * batch, the listener a connection, and the outbox appears with the next entity save.
     */
    @Test
    public void t_14_11_noTargetOpensNoConnection() throws Exception {
        assertNotNull(BatchControlGlobalConfiguration.get().getExportTargets(), "the target list is never null");
        assertTrue(BatchControlGlobalConfiguration.get().getExportTargets().isEmpty(), "no target by default");
        String m = ChannelFixtures.marker("none");
        ChannelFixtures.secretText("hook", receiver.url(m));
        ExportDatabaseFixtures.databaseCredential("db", "writer", "unused");
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                while (!listener.isClosed()) {
                    try (Socket s = listener.accept()) {
                        connections.incrementAndGet();
                    } catch (java.io.IOException e) {
                        return;
                    }
                }
            }, "t-14-11-listener");
            acceptor.setDaemon(true);
            acceptor.start();

            build(j, "none-plain");
            runControl(true);
            FreeStyleProject job = controlledJob(j, "none-batch");
            reject(runRequest(job, "no target"));
            Thread.sleep(2_000); // bounded quiet period: with no target there is no event to use as a barrier
            assertTrue(receiver.all().isEmpty(), "no target, no request: " + receiver.all());
            assertEquals(0, connections.get(), "no target, no connection to the database address");
            assertEquals(0, outboxBytes(), "no target, no outbox");
            assertFalse(Files.exists(ExportFixtures.exportDir()), "no target, no export directory");

            install(webhook("hook-target", "hook", "sig"), database("db-target", "127.0.0.1", listener.getLocalPort(), "audit",
                    "batch_control", "db"));
            reject(runRequest(job, "with targets"));
            receiver.awaitDeliveries(m, 1);
            eventually("guard: the database target connects to its address", () -> connections.get() > 0);
            eventually("guard: an entity save with a target writes the outbox", () -> {
                try {
                    return outboxBytes() > 0;
                } catch (java.io.IOException e) {
                    return false;
                }
            });
        }
    }

    /**
     * T-14-12 (design section 4: the outbox is "written only while at least one target exists"): with
     * a target, entity saves grow the outbox; after the last target is removed, a request created and
     * rejected adds no byte to any outbox file. Guard: the same two saves grew it while the target
     * existed.
     */
    @Test
    public void t_14_12_removingTheLastTargetStopsTheOutbox() throws Exception {
        String m = ChannelFixtures.marker("stop");
        ChannelFixtures.secretText("hook", receiver.url(m));
        runControl(true);
        FreeStyleProject job = controlledJob(j, "stop-batch");
        install(webhook("stop", "hook", "sig"));
        long before = outboxBytes();
        reject(runRequest(job, "while the target exists"));
        long during = outboxBytes();
        assertTrue(during > before, "guard: with a target, a request created and rejected appends to the outbox (" + before + " -> "
                + during + ")");

        install();
        assertTrue(BatchControlGlobalConfiguration.get().getExportTargets().isEmpty(), "premise: the last target is removed");
        reject(runRequest(job, "after the last target is gone"));
        assertEquals(during, outboxBytes(), "with no target left, nothing more is appended to the outbox");
    }

    /**
     * T-14-23 (design sections 3 and 8: "Each target chooses which ones it receives"): a target with
     * categories [RUN] receives only RUN events (and the run records of the workload); a target with
     * [REQUEST, ENTITY] receives no RUN or CHANGE event. Guard: a target with every category receives
     * all four categories from the same workload.
     */
    @Test
    public void t_14_23_targetReceivesOnlyItsCategories() throws Exception {
        String mRuns = ChannelFixtures.marker("runs");
        String mEntities = ChannelFixtures.marker("ents");
        String mAll = ChannelFixtures.marker("all");
        ChannelFixtures.secretText("runs-hook", receiver.url(mRuns));
        ChannelFixtures.secretText("ents-hook", receiver.url(mEntities));
        ChannelFixtures.secretText("all-hook", receiver.url(mAll));
        install(only(webhook("runs-only", "runs-hook", "sig"), ExportCategory.RUN),
                only(webhook("entities-only", "ents-hook", "sig"), ExportCategory.REQUEST, ExportCategory.ENTITY),
                webhook("everything", "all-hook", "sig"));

        runControl(true);
        Incident incident = failingBuild(j, "cat-failing", "category row");
        FreeStyleProject job = controlledJob(j, "cat-batch");
        String request = runRequest(job, "category row");
        reject(request);
        String barrierRun = build(j, "cat-barrier");
        String barrierRequest = runRequest(job, "barrier");
        for (String target : new String[] {"runs-only", "entities-only", "everything"}) {
            awaitCaughtUp(target);
        }
        receiver.awaitAcknowledged(mRuns, "runs-only: the barrier run", run(barrierRun));
        receiver.awaitAcknowledged(mEntities, "entities-only: the barrier request", transition("runRequest", barrierRequest, "PENDING"));
        receiver.awaitAcknowledged(mAll, "everything: the barrier request", transition("runRequest", barrierRequest, "PENDING"));
        receiver.awaitAcknowledged(mAll, "everything: the barrier run", run(barrierRun));
        awaitCaughtUp("everything");

        Set<String> runsOnly = categories(receiver.acknowledged(mRuns));
        assertEquals(Set.of("RUN"), runsOnly, "a [RUN] target receives RUN events only: " + briefAll(receiver.acknowledged(mRuns)));
        assertEquals(1, count(receiver.acknowledged(mRuns), run("cat-failing#1")), "the [RUN] target receives the run records");
        Set<String> entitiesOnly = categories(receiver.acknowledged(mEntities));
        assertEquals(new TreeSet<>(List.of("ENTITY", "REQUEST")), entitiesOnly, "a [REQUEST, ENTITY] target receives those only");
        assertTrue(count(receiver.acknowledged(mEntities), about("incident", incident.getId())) > 0,
                "the [REQUEST, ENTITY] target receives the incident");
        assertEquals(new TreeSet<>(List.of("CHANGE", "ENTITY", "REQUEST", "RUN")), categories(receiver.acknowledged(mAll)),
                "guard: a target with every category receives all four from the same workload");
    }

    // ------------------------------------------------------------------ helpers

    private static void expect(List<Map<String, Object>> events, String what, Predicate<Map<String, Object>> filter,
                               String category, String op, String stream, String all) {
        List<Map<String, Object>> found = events.stream().filter(filter).collect(Collectors.toList());
        assertFalse(found.isEmpty(), what + " must reach the target; it received:" + all);
        for (Map<String, Object> e : found) {
            assertEquals(category, category(e), what + ": category");
            assertEquals(op, op(e), what + ": op");
            String id = eventId(e);
            assertNotNull(id, what + ": every event has an eventId");
            assertTrue(ExportFixtures.STREAM_EVENT_ID.matcher(id).matches() && id.startsWith(stream + "/"),
                    what + ": eventId " + id + " must be " + stream + "/<YYYY-MM>/<12-digit offset>-<8 hex>");
            assertNotNull(data(e), what + ": every event carries data");
        }
    }

    private static Map<String, Object> single(List<Map<String, Object>> events, Predicate<Map<String, Object>> filter, String what,
                                              String all) {
        List<Map<String, Object>> found = events.stream().filter(filter).collect(Collectors.toList());
        assertFalse(found.isEmpty(), what + " must reach the target:" + all);
        return found.get(0);
    }

    private static void decision(List<Map<String, Object>> events, String entity, String id, String status, String decider,
                                 String all) {
        Map<String, Object> e = single(events, transition(entity, id, status), entity + " " + id + " " + status, all);
        assertEquals("PENDING", from(e), entity + " " + id + ": the decision's transition starts at PENDING");
        assertEquals(status, to(e), entity + " " + id + ": the decision's transition ends at the decision");
        assertEquals("REQUEST", category(e), entity + ": category REQUEST");
        assertEquals("UPSERT", op(e), entity + ": op UPSERT");
        assertEquals(status, text(data(e), "status"), entity + " " + id + ": data.status is the decision");
        if (decider != null) {
            assertEquals(decider, text(data(e), "decidedBy"), entity + " " + id + ": data.decidedBy names the decider");
        }
    }

    private static Set<String> categories(List<Map<String, Object>> events) {
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> e : events) {
            out.add(category(e));
        }
        return out;
    }
}
