package io.jenkins.plugins.batchcontrol;

import hudson.model.Item;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import java.util.List;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.excerpt;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.get;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #167: the four CSV exports refuse the dates the History screen refuses. Matrix row
 * T-12-17 (note 421).
 *
 * <p>Basis: SPEC 12 (the period filter applies to the screen and to the CSV exports), SPEC 4
 * (the screen and the exports never silently disagree) and SPEC 6 usability (a refusal says
 * why and what to do instead). The screen already answers an invalid date or a reversed range
 * with a message next to the field and lists nothing (T-12-14); an export of the same query
 * must not answer with the file of another period.
 *
 * <p>Written from docs/SPEC.md, issue #167 and the existing history rows only (no src/main
 * knowledge).
 */
@WithJenkins
public class HistoryCsvDateRefusalTest {

    private static final List<String> EXPORTS = List.of("runs.csv", "incidents.csv", "changes.csv", "requests.csv");

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) {
        this.j = rule;
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.VIEW_HISTORY).everywhere().to("viewer"));
    }

    /**
     * T-12-17 (#167): each export answers 400 with a plain message for {@code to=2025-06-31} (no
     * such day; the message names the input and the form YYYY-MM-DD), for {@code from=1969-12-31}
     * (before the accepted years; the message names the input) and for a reversed range (the
     * message says the start is after the end). Guard: the same export of a valid June 2025 range,
     * and with no dates at all, answers 200 with a CSV.
     */
    @Test
    public void t_12_17_csvExportsRefuseTheDatesTheScreenRefuses() throws Exception {
        for (String export : EXPORTS) {
            String base = "batch-control/history/" + export;

            assertRefused(base + "?from=2025-06-01&to=2025-06-31", "the impossible day 2025-06-31",
                    Pattern.compile("2025-06-31"), Pattern.compile("YYYY-MM-DD"));
            assertRefused(base + "?from=1969-12-31&to=2025-06-30", "the pre-1970 date 1969-12-31",
                    Pattern.compile("1969-12-31"), Pattern.compile("YYYY-MM-DD"));
            assertRefused(base + "?from=2025-06-30&to=2025-06-01", "the reversed range",
                    Pattern.compile("(?i)start date is after the end date"), Pattern.compile("2025-06-30"));

            assertCsv(base + "?from=2025-06-01&to=2025-06-30", "guard: a valid June 2025 range");
            assertCsv(base, "guard: no dates at all (the default period)");
        }
    }

    private void assertRefused(String path, String what, Pattern why, Pattern detail) throws Exception {
        WebResponse rsp = get(j, "viewer", path);
        String body = rsp.getContentAsString();
        assertEquals(400, rsp.getStatusCode(), path + ": " + what + " must be refused with 400, not exported for another period: "
                + excerpt(body));
        assertFalse(rsp.getContentType().contains("csv"), path + ": a refusal is not a CSV file (" + rsp.getContentType() + ")");
        UsabilityFixtures.assertPlainRefusal(path, body, why);
        assertTrue(detail.matcher(body).find(), path + ": the message must also say " + detail.pattern() + ": " + excerpt(body));
    }

    private void assertCsv(String path, String what) throws Exception {
        WebResponse rsp = get(j, "viewer", path);
        assertEquals(200, rsp.getStatusCode(), path + ": " + what + " must be exported: " + excerpt(rsp.getContentAsString()));
        assertTrue(rsp.getContentType().contains("csv"), path + ": " + what + " answers a CSV file (" + rsp.getContentType() + ")");
    }
}
