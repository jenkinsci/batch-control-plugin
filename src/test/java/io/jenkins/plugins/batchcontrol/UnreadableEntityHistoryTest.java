package io.jenkins.plugins.batchcontrol;

import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Result;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.GrantAction;
import io.jenkins.plugins.batchcontrol.model.GrantScope;
import io.jenkins.plugins.batchcontrol.ops.RetentionPeriodicWork;
import io.jenkins.plugins.batchcontrol.policy.GrantRequestService;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jenkins.model.Jenkins;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.FailureBuilder;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.excerpt;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.get;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #165: one request or incident file that cannot be read costs only itself, on the History
 * pages and exports and in the retention pass. Matrix rows T-12-18 and T-04-76 (note 422).
 *
 * <p>Basis: ARCHITECTURE section 5 (an entity file that cannot be read is skipped with a
 * warning), LIMITATIONS 32 (an unreadable request file is skipped with a warning instead of
 * breaking a listing), SPEC 4 (the screens and the exports never silently disagree), SPEC 6
 * usability (a page is not broken by one record), SPEC 4 (closed requests past the retention
 * period are deleted by retention) and SPEC 12 (the deletion is recorded as a RETENTION change
 * record).
 *
 * <p>Fault injection only through the store on disk: a file replaced with the first half of its
 * own XML (premise: not readable XML), as UnreadableOpenRequestGapTest does.
 *
 * <p>Written from docs/SPEC.md, docs/ARCHITECTURE.md section 5, docs/LIMITATIONS.md, issue #165
 * and the existing history and retention rows only (no src/main knowledge).
 */
@WithJenkins
public class UnreadableEntityHistoryTest {

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.VIEW_HISTORY).everywhere().to("viewer")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST, BatchControlPermissions.REQUEST_GRANT)
                .everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1"));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setChangeControlEnabled(true);
        cfg.setApprovers(Arrays.asList("a1"));
        cfg.setRetentionMonths(1);
        cfg.save();
    }

    @AfterEach
    public void tearDown() {
        BatchClock.reset();
    }

    /**
     * T-12-18 (#165): rejected run requests R1 and R2 on {@code ue-req}; failed builds of
     * {@code ue-inc-1} and {@code ue-inc-2}, one incident each. R1's file and the incident file
     * of {@code ue-inc-1} are replaced with damaged XML. As viewer: {@code requests.csv} answers
     * 200 and lists R2; {@code incidents.csv} answers 200 and names {@code ue-inc-2};
     * {@code summary} of this month answers 200; {@code history/monthly} answers 200; the History
     * Requests tab answers 200 and lists R2; the Incidents screen still names {@code ue-inc-2}.
     * Guard: before the damage, every one of them listed R1 and R2 or both jobs.
     */
    @Test
    public void t_12_18_anUnreadableRequestOrIncidentCostsTheHistoryOnlyItself() throws Exception {
        FreeStyleProject job = controlled("ue-req");
        String r1 = rejected(job, "ue one");
        String r2 = rejected(job, "ue two");
        failOnce("ue-inc-1");
        failOnce("ue-inc-2");
        String month = YearMonth.now(BatchClock.clock()).toString();

        String requestsCsv = ok("history/requests.csv");
        assertTrue(requestsCsv.contains(r1) && requestsCsv.contains(r2), "guard: requests.csv lists R1 and R2: " + excerpt(requestsCsv));
        String incidentsCsv = ok("history/incidents.csv");
        assertTrue(incidentsCsv.contains("ue-inc-1") && incidentsCsv.contains("ue-inc-2"),
                "guard: incidents.csv names both failed jobs: " + excerpt(incidentsCsv));
        String tab = ok("history/?kind=requests");
        assertTrue(tab.contains(r1) && tab.contains(r2), "guard: the Requests tab lists R1 and R2: " + excerpt(tab));
        String monthlyBefore = ok("history/monthly");
        assertTrue(monthlyBefore.contains("<td"), "guard: the monthly page shows a table with rows: " + excerpt(monthlyBefore));

        damage(StoreDataFixtures.storeDir().resolve("requests/run/" + r1 + ".xml"));
        damage(incidentFile("ue-inc-1"));

        requestsCsv = ok("history/requests.csv");
        assertTrue(requestsCsv.contains(r2), "requests.csv still lists the readable R2: " + excerpt(requestsCsv));
        incidentsCsv = ok("history/incidents.csv");
        assertTrue(incidentsCsv.contains("ue-inc-2"), "incidents.csv still names ue-inc-2: " + excerpt(incidentsCsv));
        ok("history/summary?month=" + month);
        String monthly = ok("history/monthly");
        assertTrue(monthly.contains("<td"), "the monthly page still shows its rows: " + excerpt(monthly));
        tab = ok("history/?kind=requests");
        assertTrue(tab.contains(r2), "the Requests tab still lists the readable R2: " + excerpt(tab));
        String incidents = ok("incidents/");
        assertTrue(incidents.contains("ue-inc-2"), "the Incidents screen names ue-inc-2, as incidents.csv must: " + excerpt(incidents));
    }

    /**
     * T-04-76 (#165): run requests R1, R2 and R3 on {@code ue-ret} and a change request G1 are
     * rejected three months ago; R2's file is then replaced with damaged XML. One retention pass:
     * the files of R1, R3 and G1 are deleted, R2's file is kept byte for byte, and this month
     * holds a RETENTION change record that counts 2 closed run requests and 1 closed grant
     * request. Guard: before the pass all four files are stored.
     */
    @Test
    public void t_04_76_anUnreadableClosedRequestDoesNotStopTheRetentionPass() throws Exception {
        FreeStyleProject job = controlled("ue-ret");
        BatchClock.setForTest(Clock.fixed(YearMonth.now(ZoneOffset.UTC).minusMonths(3).atDay(15).atTime(12, 0)
                .toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
        String r1 = rejected(job, "ret one");
        String r2 = rejected(job, "ret two");
        String r3 = rejected(job, "ret three");
        String g1;
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            g1 = GrantRequestService.get().create(new GrantScope(GrantScope.Type.ITEM, "ue-ret"),
                    List.of(GrantAction.CONFIGURE), 30, "ret grant", "a1").getId();
        }
        try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
            GrantRequestService.get().reject(g1, "no");
        }
        BatchClock.reset();

        Path store = StoreDataFixtures.storeDir();
        Path f1 = store.resolve("requests/run/" + r1 + ".xml");
        Path f2 = store.resolve("requests/run/" + r2 + ".xml");
        Path f3 = store.resolve("requests/run/" + r3 + ".xml");
        Path fg = store.resolve("requests/grant/" + g1 + ".xml");
        for (Path f : List.of(f1, f2, f3, fg)) {
            assertTrue(Files.isRegularFile(f), "guard: " + f + " is stored before the pass");
        }
        byte[] damaged = damage(f2);

        ExtensionList.lookupSingleton(RetentionPeriodicWork.class).doRun();

        assertFalse(Files.exists(f1), "R1, past retention, is deleted although R2 cannot be read");
        assertFalse(Files.exists(f3), "R3, past retention, is deleted although R2 cannot be read");
        assertFalse(Files.exists(fg), "G1, past retention, is deleted although R2 cannot be read");
        assertTrue(Files.isRegularFile(f2), "R2's unreadable file is kept, not deleted unread");
        assertArrayEquals(damaged, Files.readAllBytes(f2), "R2's file is left byte for byte");
        List<String> retention = FileStore.get().listChangeRecords(YearMonth.now(BatchClock.clock())).stream()
                .filter(r -> r.getType() != null && "RETENTION".equals(r.getType().name()))
                .map(r -> r.getTarget() + " " + r.getDetail())
                .collect(Collectors.toList());
        assertTrue(retention.stream().anyMatch(d -> d.contains("2 closed run requests") && d.contains("1 closed grant request")),
                "SPEC 12: the pass records what it deleted (2 run requests, 1 grant request): " + retention);
    }

    private FreeStyleProject controlled(String name) throws Exception {
        FreeStyleProject job = j.createFreeStyleProject(name);
        setBatchControl(job, new BatchControlJobProperty(true));
        return job;
    }

    private String rejected(FreeStyleProject job, String reason) {
        String id;
        try (ACLContext ignored = ACL.as2(User.getById("u1", true).impersonate2())) {
            id = RunRequestService.get().create(job, new LinkedHashMap<>(), reason, "a1").getId();
        }
        try (ACLContext ignored = ACL.as2(User.getById("a1", true).impersonate2())) {
            RunRequestService.get().reject(id, "not now");
        }
        return id;
    }

    private void failOnce(String name) throws Exception {
        FreeStyleProject job = BatchControlFixtures.uncontrolled(j.createFreeStyleProject(name));
        job.getBuildersList().add(new FailureBuilder());
        BatchControlFixtures.activateAsAdmin(job);
        j.buildAndAssertStatus(Result.FAILURE, job);
        j.waitUntilNoActivity();
    }

    /** The one incident file naming {@code job} (ARCHITECTURE 5: {@code incidents/<id>.xml}). */
    private Path incidentFile(String job) throws Exception {
        Path dir = StoreDataFixtures.storeDir().resolve("incidents");
        List<Path> found = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 10_000;
        while (found.isEmpty() && System.currentTimeMillis() < deadline) {
            if (Files.isDirectory(dir)) {
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".xml")).collect(Collectors.toList())) {
                        if (Files.readString(f, StandardCharsets.UTF_8).contains("<jobFullName>" + job + "</jobFullName>")) {
                            found.add(f);
                        }
                    }
                }
            }
            if (found.isEmpty()) {
                Thread.sleep(100);
            }
        }
        assertEquals(1, found.size(), "premise: one incident file names " + job + ": " + found);
        return found.get(0);
    }

    private String ok(String path) throws Exception {
        WebResponse rsp = get(j, "viewer", "batch-control/" + path);
        String body = rsp.getContentAsString();
        assertEquals(200, rsp.getStatusCode(), path + " must answer 200: " + excerpt(body));
        UsabilityFixtures.assertPlainRefusal(path, body, null);
        return body;
    }

    private static byte[] damage(Path file) throws Exception {
        assertTrue(Files.isRegularFile(file), "premise (ARCHITECTURE 5): the entity is stored at " + file);
        String xml = Files.readString(file, StandardCharsets.UTF_8);
        String damaged = xml.substring(0, xml.length() / 2);
        assertThrows(RuntimeException.class, () -> Jenkins.XSTREAM2.fromXML(damaged), "premise: the damaged copy is not readable XML");
        Files.writeString(file, damaged, StandardCharsets.UTF_8);
        return Files.readAllBytes(file);
    }
}
