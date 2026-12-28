package io.jenkins.plugins.batchcontrol;

import com.cloudbees.plugins.credentials.CredentialsScope;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.excerpt;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.getQuery;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.postQuery;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.q;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The form methods of the record export target descriptors (SPEC item 14, D-89 criterion 8 "only
 * Overall/Administer adds, changes, removes, tests ... a target"; design section 8 "Permissions";
 * CLAUDE.md: a Stapler method that answers with configuration data is POST and checks the
 * permission first). Each fill and check of the two kinds refuses GET; a {@code BatchControl/Manage}
 * holder's and a reader's POST learn nothing (an empty list, only the value they sent, or OK
 * without a message) where an administrator's POST lists the choices or reports a problem; and the
 * database credential check warns about a Global-scoped credential as the webhook one does
 * (security-42 S-42-05, security-41 S-41-04). Matrix rows T-14-71, T-14-74 and T-14-75 (note 410).
 *
 * <p>The methods are named by core-dev's request after abec8562 ({@code fillTlsModeItems},
 * {@code fillStartPointItems}, {@code checkName}, {@code checkStartMonth}, {@code checkHost},
 * {@code checkSchema}, {@code checkTlsMode}, {@code fillCredentialsIdItems},
 * {@code checkCredentialsId}, and the webhook's {@code fillSigningCredentialsIdItems} and
 * {@code checkSigningCredentialsId}); their URLs are {@code descriptorByName/<class>/<method>}, as for
 * D-88's channels (ChannelConfigurationSecurityTest). The methods common to every target are reached
 * through both kinds.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md section 8, the frozen
 * D-89 contract (section 2: the fields, the TLS modes and the start points), docs/reports/security-42.md
 * and core-dev's request; no src/main knowledge.
 */
@WithJenkins
public class ExportFormSecurityTest {

    static final String DB = ExportFixtures.DATABASE_TYPE;
    static final String HOOK = ExportFixtures.WEBHOOK_TYPE;
    static final String[] OTHERS = {"manager", "reader"};

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        ExportFixtures.secure(j);
        ChannelFixtures.secretText("hook", "http://127.0.0.1:1/export/form-security");
        ChannelFixtures.secretText("hook-sys", "http://127.0.0.1:1/export/form-security-sys", CredentialsScope.SYSTEM);
        ChannelFixtures.secretText("sig", "form-security-signing-secret");
        ExportDatabaseFixtures.databaseCredential("db-global", "writer", "form-security-password");
        ExportDatabaseFixtures.databaseCredential("db-system", "writer", "form-security-password", CredentialsScope.SYSTEM);
    }

    // ================================================================== S-42-05 (P1)

    /**
     * T-14-71 (security-42 S-42-05: "Given a Global-scoped credential g and a System-scoped s, When an
     * administrator POSTs the check, Then g gives WARNING and s gives OK. A Manage-only user gets OK
     * with no message"): the database kind's {@code checkCredentialsId} warns the administrator about
     * the Global-scoped Username with password credential, pointing at the System scope (as D-88's
     * and the webhook kind's check, T-13-91), and is ok for the System-scoped one; the Manage holder
     * and the reader get OK without a message for the Global one; a GET is refused. Guard: the webhook
     * kind's check warns about its Global-scoped Secret text in the same words.
     */
    @Test
    public void t_14_71_databaseCredentialCheckWarnsAboutGlobalScope() throws Exception {
        assertScopeCheck("descriptorByName/" + HOOK + "/checkCredentialsId", "hook", "hook-sys", "guard: webhook URL");
        assertScopeCheck("descriptorByName/" + DB + "/checkCredentialsId", "db-global", "db-system", "database");
    }

    // ================================================================== core-dev's request after abec8562 (P0)

    /**
     * T-14-74 (D-89 criterion 8; core-dev's request after abec8562): every fill of the two kinds
     * refuses a GET (status 400 or above, no choice in the body). An administrator's POST of
     * {@code fillTlsModeItems} lists exactly the four TLS modes {@code VERIFY_FULL},
     * {@code VERIFY_CA}, {@code REQUIRE} and {@code DISABLE}, and {@code fillStartPointItems} (through
     * both kinds) the three start points {@code ALL_RETAINED}, {@code FROM_MONTH} and {@code NOW}
     * (contract section 2); the credential fills list exactly the credentials of their type: the
     * Username with password ones for the database kind, the Secret text ones for the webhook's URL
     * and signing secret. The Manage holder's and the reader's POSTs get no TLS mode and no start
     * point, and from a credential fill at most the id they sent and no other id.
     */
    @Test
    public void t_14_74_fillsAreForAdministratorsOverPost() throws Exception {
        Set<String> tlsModes = Set.of("VERIFY_FULL", "VERIFY_CA", "REQUIRE", "DISABLE");
        Set<String> startPoints = Set.of("ALL_RETAINED", "FROM_MONTH", "NOW");
        Set<String> secretTexts = Set.of("hook", "hook-sys", "sig");
        Set<String> userPasswords = Set.of("db-global", "db-system");

        assertFill("descriptorByName/" + DB + "/fillTlsModeItems", "", tlsModes, Set.of(), "database fillTlsModeItems");
        for (String type : new String[] {DB, HOOK}) {
            assertFill("descriptorByName/" + type + "/fillStartPointItems", "", startPoints, Set.of(), type + " fillStartPointItems");
        }
        assertFill("descriptorByName/" + DB + "/fillCredentialsIdItems", "credentialsId=db-global", userPasswords, Set.of("db-global"),
                "database fillCredentialsIdItems");
        assertFill("descriptorByName/" + HOOK + "/fillCredentialsIdItems", "credentialsId=hook", secretTexts, Set.of("hook"),
                "webhook fillCredentialsIdItems");
        assertFill("descriptorByName/" + HOOK + "/fillSigningCredentialsIdItems", "signingCredentialsId=sig", secretTexts, Set.of("sig"),
                "webhook fillSigningCredentialsIdItems");
    }

    /**
     * T-14-75 (D-89 criterion 8; core-dev's request after abec8562): every check of the two kinds
     * refuses a GET (status 400 or above). For a value the administrator's POST answers with an
     * {@code error} (a name of 65 characters, through both kinds; a start month {@code 2026-13} from a
     * month; a host {@code bad host;x}; a schema {@code a;drop}; TLS {@code DISABLE} to
     * {@code db.example.com}) or with the Global-scope {@code warning} (the webhook's URL and signing
     * credentials), the Manage holder's and the reader's POSTs answer OK without any message. Guard:
     * a valid value ({@code audit-copy}, {@code 2026-01}, {@code db.example.com},
     * {@code batch_control}, {@code VERIFY_FULL}, a System-scoped credential) is not an error for the
     * administrator.
     */
    @Test
    public void t_14_75_checksAreForAdministratorsOverPost() throws Exception {
        Map<String, String[]> checks = new LinkedHashMap<>();
        // path -> {bad query, good query}
        String tooLong = "value=" + "n".repeat(65); // refused since T-14-53, so this row does not depend on S-42-03 (T-14-67)
        checks.put("descriptorByName/" + DB + "/checkName", new String[] {tooLong, "value=audit-copy"});
        checks.put("descriptorByName/" + HOOK + "/checkName", new String[] {tooLong, "value=audit-copy"});
        checks.put("descriptorByName/" + DB + "/checkStartMonth",
                new String[] {"value=2026-13&startPoint=FROM_MONTH", "value=2026-01&startPoint=FROM_MONTH"});
        checks.put("descriptorByName/" + HOOK + "/checkStartMonth",
                new String[] {"value=2026-13&startPoint=FROM_MONTH", "value=2026-01&startPoint=FROM_MONTH"});
        checks.put("descriptorByName/" + DB + "/checkHost",
                new String[] {"value=" + q("bad host;x") + "&tlsMode=VERIFY_FULL", "value=db.example.com&tlsMode=VERIFY_FULL"});
        checks.put("descriptorByName/" + DB + "/checkSchema", new String[] {"value=" + q("a;drop"), "value=batch_control"});
        checks.put("descriptorByName/" + DB + "/checkTlsMode",
                new String[] {"value=DISABLE&host=db.example.com", "value=VERIFY_FULL&host=db.example.com"});
        for (Map.Entry<String, String[]> check : checks.entrySet()) {
            String path = check.getKey();
            String bad = check.getValue()[0];
            WebResponse admin = postQuery(j, "admin", path, bad);
            assertEquals(200, admin.getStatusCode(), path + ": the administrator's check answers");
            assertEquals("error", validationKind(admin), path + " " + bad + ": the administrator gets an error: " + excerpt(admin.getContentAsString()));
            WebResponse good = postQuery(j, "admin", path, check.getValue()[1]);
            assertFalse("error".equals(validationKind(good)), path + " " + check.getValue()[1] + ": guard: a valid value is no error: "
                    + excerpt(good.getContentAsString()));
            assertSilentForOthers(path, bad);
            assertRefusesGet(path, bad);
        }

        for (String[] credential : new String[][] {{"checkCredentialsId", "hook"}, {"checkSigningCredentialsId", "sig"}}) {
            String path = "descriptorByName/" + HOOK + "/" + credential[0];
            String query = "value=" + q(credential[1]);
            WebResponse admin = postQuery(j, "admin", path, query);
            assertEquals("warning", validationKind(admin), path + ": premise: the administrator is warned about the Global scope: "
                    + excerpt(admin.getContentAsString()));
            assertSilentForOthers(path, query);
            assertRefusesGet(path, query);
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Admin: Global warns (with "System"), System is ok; manager and reader: OK with no message; GET refused. */
    private void assertScopeCheck(String path, String globalId, String systemId, String what) throws Exception {
        WebResponse global = postQuery(j, "admin", path, "value=" + q(globalId));
        assertEquals(200, global.getStatusCode(), what + ": the check answers");
        assertEquals("warning", validationKind(global), what + ": a Global-scoped credential warns the administrator: "
                + excerpt(global.getContentAsString()));
        assertTrue(visible(global.getContentAsString()).contains("System"), what + ": the warning points at the System scope: "
                + excerpt(visible(global.getContentAsString())));

        WebResponse system = postQuery(j, "admin", path, "value=" + q(systemId));
        assertEquals(200, system.getStatusCode(), what + ": the check answers (System)");
        String kind = validationKind(system);
        assertTrue(kind.isEmpty() || "ok".equals(kind), what + ": a System-scoped credential is ok, was " + kind + ": "
                + excerpt(system.getContentAsString()));
        assertFalse(visible(system.getContentAsString()).contains("System"), what + ": no scope warning for a System-scoped credential");

        assertSilentForOthers(path, "value=" + q(globalId));
        assertRefusesGet(path, "value=" + q(globalId));
    }

    /** The Manage holder's and the reader's POSTs answer 200 with OK and no message at all. */
    private void assertSilentForOthers(String path, String query) throws Exception {
        for (String user : OTHERS) {
            WebResponse r = postQuery(j, user, path, query);
            assertEquals(200, r.getStatusCode(), path + ": " + user + " gets an answer");
            String kind = validationKind(r);
            assertTrue(kind.isEmpty() || "ok".equals(kind), path + " " + query + ": " + user + " must get OK, was " + kind + ": "
                    + excerpt(r.getContentAsString()));
            assertEquals("", visible(r.getContentAsString()), path + " " + query + ": " + user + " must get no message");
        }
    }

    /** An administrator's GET is refused (status 400 or above). */
    private void assertRefusesGet(String path, String query) throws Exception {
        WebResponse get = getQuery(j, "admin", path, query);
        assertTrue(get.getStatusCode() >= 400, path + ": the method is POST only; a GET must be refused, got " + get.getStatusCode());
    }

    /**
     * Admin's POST lists exactly {@code adminValues}; manager's and reader's POSTs list at most
     * {@code othersMayList} and none of the administrator's other values; an administrator's GET is
     * refused and shows none of the values.
     */
    private void assertFill(String path, String query, Set<String> adminValues, Set<String> othersMayList, String what) throws Exception {
        WebResponse admin = postQuery(j, "admin", path, query);
        assertEquals(200, admin.getStatusCode(), what + ": the administrator's list is served");
        assertEquals(adminValues, values(admin, what), what + ": the administrator's list");
        for (String user : OTHERS) {
            WebResponse r = postQuery(j, user, path, query);
            assertEquals(200, r.getStatusCode(), what + ": " + user + " gets an answer");
            Set<String> listed = values(r, what + " (" + user + ")");
            assertTrue(othersMayList.containsAll(listed), what + ": without Administer at most " + othersMayList + " may be listed ("
                    + user + "), got " + listed);
            for (String v : adminValues) {
                if (!othersMayList.contains(v)) {
                    assertFalse(r.getContentAsString().contains("\"" + v + "\""), what + ": " + user + " must not see " + v);
                }
            }
        }
        WebResponse get = getQuery(j, "admin", path, query);
        assertTrue(get.getStatusCode() >= 400, what + ": the list is POST only; a GET must be refused, got " + get.getStatusCode());
        for (String v : adminValues) {
            if (!othersMayList.contains(v)) {
                assertFalse(get.getContentAsString().contains("\"" + v + "\""), what + ": a GET must not list " + v);
            }
        }
    }

    /** The non-empty values of a ListBoxModel answer. */
    @SuppressWarnings("unchecked")
    private static Set<String> values(WebResponse response, String what) {
        Map<String, Object> json = ChannelFixtures.Json.object(response.getContentAsString());
        List<Object> options = ChannelFixtures.at(json, "values", List.class, what + " list box");
        Set<String> out = new LinkedHashSet<>();
        for (Object o : options) {
            Object value = ((Map<String, Object>) o).get("value");
            if (value != null && !String.valueOf(value).isEmpty()) {
                out.add(String.valueOf(value));
            }
        }
        return out;
    }
}
