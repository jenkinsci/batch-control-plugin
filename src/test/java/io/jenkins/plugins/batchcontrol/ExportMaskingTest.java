package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.PasswordParameterDefinition;
import hudson.model.PasswordParameterValue;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.util.Secret;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.ops.IncidentService;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import static io.jenkins.plugins.batchcontrol.ExportFixtures.changeControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.data;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.failingBuild;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.object;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.run;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.runControl;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.text;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.thisMonth;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.transition;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.webhook;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withDiffs;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 14, fifth D-89 criterion: "no exported event contains a typed parameter value, a
 * configuration snapshot or an unmasked sensitive value; a diff or console tail is exported only when
 * the target enables it" (design sections 3 and 6: {@code data} uses the masked text the plugin
 * shows, a change record carries {@code hasDiff: true} and no diff, an incident no {@code logTail},
 * unless "Include diffs and console tails" is on). Matrix rows T-14-33 and T-14-34 (notes 408, 409).
 *
 * <p>One workload feeds two webhook targets at once: {@code masked} (the default, diffs off) and
 * {@code with-diffs}. The run request carries a string parameter and a password parameter; the job's
 * description is changed (a CONFIGURE record with a diff); a failed build prints a marker (an
 * incident with a log tail).
 *
 * <p>Written from docs/SPEC.md items 11, 14 and 6 (D-72), docs/DESIGN-RECORD-EXPORT.md sections 3 and
 * 6 and the frozen D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportMaskingTest {

    private static final ExportFixtures.Tunables CLASS_TUNABLES = new ExportFixtures.Tunables();

    private JenkinsRule j;
    private ExportFixtures.Receiver receiver;
    private String mMasked;
    private String mDiffs;
    private String plain;
    private String secret;
    private String diffMark;
    private String logMark;
    private String request;
    private String executedRun;
    private ChangeRecord configure;
    private Incident incident;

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
        mMasked = ChannelFixtures.marker("masked");
        mDiffs = ChannelFixtures.marker("diffs");
        ChannelFixtures.secretText("masked-hook", receiver.url(mMasked));
        ChannelFixtures.secretText("diffs-hook", receiver.url(mDiffs));
        install(webhook("masked", "masked-hook", "sig"), withDiffs(webhook("with-diffs", "diffs-hook", "sig")));

        String token = UUID.randomUUID().toString().replace("-", "");
        plain = "PLAINMARK" + token;
        secret = "SECRETMARK" + token;
        diffMark = "DIFFMARK" + token;
        logMark = "LOGMARK" + token;

        changeControl(true);
        FreeStyleProject job = j.createFreeStyleProject("mask-batch");
        job.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("PLAIN", ""),
                new PasswordParameterDefinition("PASS", Secret.fromString(""), "a password")));
        as("admin", () -> {
            job.setDescription("before the change");
            return null;
        });
        as("admin", () -> {
            job.setDescription(diffMark);
            return null;
        });
        configure = FileStore.get().listChangeRecords(thisMonth()).stream()
                .filter(r -> "CONFIGURE".equals(r.getType().name()) && "mask-batch".equals(r.getTarget())
                        && r.getDiff() != null && r.getDiff().contains(diffMark))
                .findFirst().orElse(null);
        assertNotNull(configure, "premise (SPEC 9): the description change is a CONFIGURE record whose diff holds the marker");

        runControl(true);
        BatchControlFixtures.setBatchControl(job, new io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty(true));
        request = as("u1", () -> RunRequestService.get().create(job, List.of(new StringParameterValue("PLAIN", plain),
                new PasswordParameterValue("PASS", secret)), "masking row", "a1").getId());
        approve(request);
        j.waitUntilNoActivity();
        assertEquals(RequestStatus.EXECUTED, RunRequestService.get().load(request).getStatus(), "premise: the request ran");
        executedRun = RunRequestService.get().load(request).getExecutedRunId();

        incident = failingBuild(j, "mask-failing", logMark);
        assertTrue(IncidentService.get().load(incident.getId()).getLogTail().contains(logMark),
                "premise (SPEC 11): the incident's log tail holds the printed marker");

        String barrier = build(j, "mask-barrier");
        receiver.awaitAcknowledged(mMasked, "masked: the barrier", run(barrier));
        receiver.awaitAcknowledged(mDiffs, "with-diffs: the barrier", run(barrier));
        awaitCaughtUp("masked");
        awaitCaughtUp("with-diffs");
    }

    @AfterEach
    public void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
    }

    /**
     * T-14-33: the default target ({@code includeDiffs} false) receives the request with its masked
     * {@code parameters} map (PLAIN shown, PASS {@code ********}) and the run record likewise; no
     * batch body anywhere holds the password, a {@code parameterValues} key, a
     * {@code ParameterValue} class name or a complete job configuration ({@code </project>}); the
     * CONFIGURE change record carries {@code hasDiff: true} and no {@code diff}, and its marker
     * appears nowhere; the incident carries no {@code logTail} and its marker appears nowhere.
     * Guards: the string value is exported (so parameters are not simply dropped), and the
     * CONFIGURE record and the incident were delivered.
     */
    @Test
    public void t_14_33_noTypedValueNoSnapshotNoSecretAndNoDiffByDefault() throws Exception {
        List<Map<String, Object>> events = receiver.acknowledged(mMasked);
        String all = briefAll(events);
        assertNoForbiddenContent(mMasked);
        for (ExportFixtures.Delivery d : receiver.to(mMasked)) {
            assertFalse(d.body().contains(diffMark), "a target without diffs never receives the diff's content: " + d);
            assertFalse(d.body().contains(logMark), "a target without console tails never receives the log tail: " + d);
        }

        Map<String, Object> created = events.stream().filter(transition("runRequest", request, "PENDING")).findFirst().orElse(null);
        assertNotNull(created, "the request reaches the target:" + all);
        assertMaskedParameters(object(data(created), "parameters"), "the request's parameters");
        Map<String, Object> runRecord = events.stream().filter(run(executedRun)).findFirst().orElse(null);
        assertNotNull(runRecord, "the approved run reaches the target:" + all);
        assertMaskedParameters(object(data(runRecord), "parameters"), "the run record's parameters");

        Map<String, Object> change = events.stream().filter(about("changeRecord", configure.getId())).findFirst().orElse(null);
        assertNotNull(change, "guard: the CONFIGURE record reaches the target:" + all);
        assertEquals(Boolean.TRUE, data(change).get("hasDiff"), "a change record without its diff says hasDiff: true");
        assertNull(data(change).get("diff"), "a target without diffs receives no diff");

        Map<String, Object> opened = events.stream().filter(about("incident", incident.getId())).findFirst().orElse(null);
        assertNotNull(opened, "guard: the incident reaches the target:" + all);
        assertNull(data(opened).get("logTail"), "a target without console tails receives no logTail");
    }

    /**
     * T-14-34: the target with "Include diffs and console tails" receives the CONFIGURE record with
     * its diff and the incident with its {@code logTail} (holding the printed marker). Every exported
     * {@code data.diff} equals the masked diff the store keeps for that record, which is the text the
     * History screen shows (design section 6: "the same masked diff and log tail the History screens
     * show"; matrix note 404); for the description change it holds the description marker. Nothing
     * that T-14-33 forbids appears: no password and no typed value anywhere in a body, and no
     * configuration document ({@code </project>}) in any field other than a change record's
     * {@code data.diff}, whose context lines may legitimately end with the closing {@code </project>}
     * of the job's {@code config.xml} (matrix note 409). Guard: the same events reached the default
     * target without them (T-14-33), and the scan outside the diffs reads inside {@code data}.
     */
    @Test
    public void t_14_34_diffsAndConsoleTailsOnlyWhenTheTargetEnablesThem() throws Exception {
        List<Map<String, Object>> events = receiver.acknowledged(mDiffs);
        String all = briefAll(events);
        Map<String, Object> change = events.stream().filter(about("changeRecord", configure.getId())).findFirst().orElse(null);
        assertNotNull(change, "the CONFIGURE record reaches the target:" + all);
        String diff = text(data(change), "diff");
        assertNotNull(diff, "a target with diffs receives the diff");
        assertEquals(configure.getDiff(), diff, "the exported diff is the masked diff the History screen shows for the record");
        assertTrue(diff.contains(diffMark), "the exported diff is the description change: " + diff);
        Map<String, ChangeRecord> stored = FileStore.get().listChangeRecords(thisMonth()).stream()
                .collect(Collectors.toMap(ChangeRecord::getId, r -> r, (a, b) -> a));
        for (Map<String, Object> e : events) {
            if ("changeRecord".equals(ExportFixtures.entity(e)) && text(data(e), "diff") != null) {
                ChangeRecord record = stored.get(ExportFixtures.key(e));
                assertNotNull(record, "an exported change record is a stored one: " + ExportFixtures.brief(e));
                assertEquals(record.getDiff(), text(data(e), "diff"),
                        "every exported diff is the masked diff the History screen shows for its record " + record.getId());
            }
        }

        Map<String, Object> withTail = events.stream().filter(about("incident", incident.getId()))
                .filter(e -> text(data(e), "logTail") != null).findFirst().orElse(null);
        assertNotNull(withTail, "a target with console tails receives the incident's logTail:" + all);
        assertTrue(text(data(withTail), "logTail").contains(logMark), "the exported log tail is the stored one");

        assertNoTypedValueOrSecret(mDiffs);
        for (ExportFixtures.Delivery d : receiver.to(mDiffs)) {
            String outside = outsideChangeDiffs(d.json());
            assertFalse(outside.contains("</project>"),
                    "no exported field other than a change record's diff may hold a configuration document: " + d);
        }
        assertTrue(receiver.to(mDiffs).stream().anyMatch(d -> outsideChangeDiffs(d.json()).contains(logMark)),
                "guard: the scan outside the diffs reads the fields of data (the incident's logTail)");
        Map<String, Object> masked = receiver.acknowledged(mMasked).stream().filter(about("changeRecord", configure.getId()))
                .findFirst().orElse(null);
        assertNotNull(masked, "guard: the default target received the same record");
        assertNull(data(masked).get("diff"), "guard: the default target received it without the diff");
    }

    /** A target without diffs: nothing T-14-33 forbids anywhere in a body, a configuration document included. */
    private void assertNoForbiddenContent(String marker) {
        assertNoTypedValueOrSecret(marker);
        for (ExportFixtures.Delivery d : receiver.to(marker)) {
            assertFalse(d.body().contains("</project>"), "no exported event may hold a configuration snapshot: " + d);
        }
    }

    private void assertNoTypedValueOrSecret(String marker) {
        for (ExportFixtures.Delivery d : receiver.to(marker)) {
            String body = d.body();
            assertFalse(body.contains(secret), "no exported event may hold the password parameter's value: " + d);
            assertFalse(body.contains("\"parameterValues\""), "no exported event may hold the typed parameter values: " + d);
            assertFalse(body.contains("ParameterValue"), "no exported event may hold a typed ParameterValue: " + d);
        }
    }

    /**
     * Every key and value of a batch body, one per line, leaving out only the {@code data.diff} of
     * change record events (the one field a target with diffs may fill with configuration text).
     */
    private static String outsideChangeDiffs(Map<String, Object> body) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> top : body.entrySet()) {
            if (!"events".equals(top.getKey())) {
                sb.append(top.getKey()).append('\n');
                flatten(top.getValue(), sb);
            }
        }
        for (Map<String, Object> e : ExportFixtures.eventsOf(body)) {
            boolean change = "changeRecord".equals(ExportFixtures.entity(e));
            for (Map.Entry<String, Object> f : e.entrySet()) {
                sb.append(f.getKey()).append('\n');
                if (change && "data".equals(f.getKey()) && f.getValue() instanceof Map) {
                    for (Map.Entry<?, ?> d : ((Map<?, ?>) f.getValue()).entrySet()) {
                        sb.append(d.getKey()).append('\n');
                        if (!"diff".equals(d.getKey())) {
                            flatten(d.getValue(), sb);
                        }
                    }
                } else {
                    flatten(f.getValue(), sb);
                }
            }
        }
        return sb.toString();
    }

    private static void flatten(Object value, StringBuilder sb) {
        if (value instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                sb.append(e.getKey()).append('\n');
                flatten(e.getValue(), sb);
            }
        } else if (value instanceof List) {
            for (Object o : (List<?>) value) {
                flatten(o, sb);
            }
        } else {
            sb.append(value).append('\n');
        }
    }

    private void assertMaskedParameters(Map<String, Object> parameters, String what) {
        assertNotNull(parameters, what + " are exported as a map");
        assertEquals(plain, text(parameters, "PLAIN"), what + ": a string value is exported as the screens show it");
        assertEquals("********", text(parameters, "PASS"), what + ": a password value is ********");
    }
}
