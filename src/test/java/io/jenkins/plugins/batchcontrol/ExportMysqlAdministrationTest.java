package io.jenkins.plugins.batchcontrol;

import com.cloudbees.plugins.credentials.CredentialsScope;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.ops.export.ExportCategory;
import io.jenkins.plugins.batchcontrol.ops.export.ExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.MysqlExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.sf.json.JSONObject;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ChannelFixtures.getQuery;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.postQuery;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.q;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.CONFIG_PAGE;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.adminFormTargets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.casc;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.cascTargets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.configChanges;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.copies;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.crafted;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.install;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.lower;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.paused;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.recordText;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.stored;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.storedNames;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.withExportTargets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.yamlItem;
import static io.jenkins.plugins.batchcontrol.ExportMysqlFixtures.MYSQL_TYPE;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.validationKind;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Administration of the MySQL / MariaDB kind of record export target (SPEC item 14, D-89 criteria
 * 2 and 8, for the third kind of docs/DESIGN-RECORD-EXPORT.md section 11a; design section 8; contract
 * section 12): the kind is offered while the MariaDB API plugin is installed, it round-trips through
 * JCasC under the symbol {@code mysql}, a save refuses a bad database name, TLS off to a host that is
 * not loopback and a blank host or credential, its form methods are for administrators over POST,
 * and a save that changes it records field names only. Matrix rows T-14-97 and T-14-100 .. T-14-104
 * (note 416). No row here needs a database server: targets are paused or never connect.
 *
 * <p>Refusals through the API are {@code setExportTargets} throwing {@code IllegalArgumentException}
 * with the stored list unchanged; through the page they are HTTP 400 with the list unchanged (D-53),
 * as for the two other kinds (T-14-13 .. T-14-16).
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md sections 8 and 11a and the
 * frozen D-89 contract (sections 2, 3 and 12); no src/main knowledge.
 */
@WithJenkins
public class ExportMysqlAdministrationTest {

    static final String[] OTHERS = {"manager", "reader"};

    private JenkinsRule j;
    private String password;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        ExportFixtures.secure(j);
        password = "MYPASS" + UUID.randomUUID().toString().replace("-", "");
        ExportDatabaseFixtures.databaseCredential("my", "writer", password);
        ExportDatabaseFixtures.databaseCredential("my-sys", "writer", password, CredentialsScope.SYSTEM);
    }

    private static BatchControlGlobalConfiguration cfg() {
        return BatchControlGlobalConfiguration.get();
    }

    /** A paused target that verifies the server (so any host is allowed). */
    private static MysqlExportTarget verified(String name, String host, String database, String credentialsId) {
        MysqlExportTarget t = new MysqlExportTarget(name, host, database, credentialsId);
        t.setTlsMode(TlsMode.VERIFY_FULL);
        return paused(t);
    }

    /**
     * The target is built inside the refused call: a constructor that refuses the value refuses the
     * save as well (a page or JCasC save binds through it).
     */
    private static void assertRefused(String what, Supplier<ExportTarget> target) {
        List<String> before = stored();
        assertThrows(IllegalArgumentException.class, () -> cfg().setExportTargets(new ArrayList<>(List.of(target.get()))),
                what + " must be refused");
        assertEquals(before, stored(), what + ": a refused list leaves the stored list unchanged");
    }

    private static void assertAccepted(String what, ExportTarget... targets) {
        cfg().setExportTargets(new ArrayList<>(Arrays.asList(targets)));
        assertEquals(targets.length, cfg().getExportTargets().size(), what + " must be accepted");
    }

    // ================================================================== the kind (design 11a "Driver")

    /**
     * T-14-97 (design 8 "Add target offers the kinds", 11a "Without the plugin the kind is not
     * offered"; contract section 12 display name and {@code isAvailable()}): with the MariaDB API
     * plugin installed (premise), the kind's descriptor is named "Database (MySQL / MariaDB)" and
     * {@code isAvailable()} is true, and the administrator's Batch Control page, before any target of
     * the kind is stored, offers "Database (MySQL / MariaDB)" next to "Database (PostgreSQL)" and
     * "Webhook". A paused target of the kind, once saved, shows its block with its name and "Paused",
     * and the page never shows the credential's password. The negative twin, without the plugin, is
     * T-14-98.
     */
    @Test
    public void t_14_97_kindIsOfferedWithTheMariadbApiPlugin() throws Exception {
        assertNotNull(j.jenkins.getPlugin("mariadb-api"), "premise: the MariaDB API plugin is installed");
        MysqlExportTarget.DescriptorImpl d = j.jenkins.getDescriptorByType(MysqlExportTarget.DescriptorImpl.class);
        assertNotNull(d, "the kind has a descriptor");
        assertEquals("Database (MySQL / MariaDB)", d.getDisplayName(), "the kind's name (contract section 12)");
        assertTrue(d.isAvailable(), "with the MariaDB API plugin the kind is available");

        WebResponse page = ExportFixtures.get(j, "admin", CONFIG_PAGE);
        assertEquals(200, page.getStatusCode(), "the administrator opens the page");
        String html = page.getContentAsString();
        assertTrue(html.contains("Record export"), "premise: the page has the Record export entry");
        assertTrue(html.contains("Database (MySQL / MariaDB)"), "the add menu offers the MySQL / MariaDB kind (no such target is stored yet)");
        assertTrue(html.contains("Database (PostgreSQL)") && html.contains("Webhook"), "the other two kinds are still offered");

        install(verified("shown-my", "db.example.com", "audit", "my"));
        WebResponse after = ExportFixtures.get(j, "admin", CONFIG_PAGE);
        String text = visible(after.getContentAsString());
        assertTrue(after.getContentAsString().contains("shown-my"), "the saved target's block is shown");
        assertTrue(text.contains("Paused"), "a paused target's status line says Paused: " + text);
        assertFalse(after.getContentAsString().contains(password), "the page never shows the password");
    }

    // ================================================================== JCasC (design 8 "round-trips through JCasC")

    /**
     * T-14-100 (design 8 "Configuration round-trips through JCasC"; contract section 12, symbol
     * {@code mysql}, no {@code schema}): a document with one {@code mysql} item, every field away
     * from its default (port 3307, database {@code Audit_DB}, REQUIRE, categories RUN and ENTITY,
     * diffs on, from month 2026-01, paused), is applied: the stored target equals the same target
     * built through the API. The export holds {@code unclassified.batchControl.exportTargets} with
     * one {@code mysql} item carrying those fields, no {@code schema} and no password. Clearing the
     * list and applying the exported item restores the same stored list.
     */
    @Test
    public void t_14_100_mysqlTargetRoundTripsThroughJcasc() throws Exception {
        casc(cascTargets(yamlItem("mysql", "name", "audit-my", "host", "db.example.com", "port", "3307", "database", "Audit_DB",
                "tlsMode", "REQUIRE", "credentialsId", "my", "categories", "[RUN, ENTITY]", "includeDiffs", "true", "startPoint",
                "FROM_MONTH", "startMonth", "\"2026-01\"", "enabled", "false")));
        MysqlExportTarget m = new MysqlExportTarget("audit-my", "db.example.com", "Audit_DB", "my");
        m.setPort(3307);
        m.setTlsMode(TlsMode.REQUIRE);
        m.setCategories(new ArrayList<>(List.of(ExportCategory.RUN, ExportCategory.ENTITY)));
        m.setIncludeDiffs(true);
        m.setStartPoint(StartPoint.FROM_MONTH);
        m.setStartMonth("2026-01");
        m.setEnabled(false);
        List<String> expected = List.of(describe(m));
        assertEquals(expected, stored(), "JCasC binds every field of the mysql kind");
        assertTrue(cfg().getExportTargets().get(0) instanceof MysqlExportTarget, "the symbol mysql binds the MySQL / MariaDB kind");

        String yaml = ChannelFixtures.cascExport();
        List<Map<String, Object>> items = exportedTargets(yaml);
        assertEquals(1, items.size(), "the export holds the target:\n" + yaml);
        Map<String, Object> mysql = attributes(items.get(0), "mysql", yaml);
        assertEquals("audit-my", String.valueOf(mysql.get("name")));
        assertEquals("db.example.com", String.valueOf(mysql.get("host")));
        assertEquals("3307", String.valueOf(mysql.get("port")));
        assertEquals("Audit_DB", String.valueOf(mysql.get("database")));
        assertEquals("REQUIRE", String.valueOf(mysql.get("tlsMode")));
        assertEquals("my", String.valueOf(mysql.get("credentialsId")));
        assertFalse(mysql.containsKey("schema"), "the kind has no schema (the database holds the tables): " + mysql);
        assertFalse(yaml.contains(password), "the export never holds the password");

        cfg().setExportTargets(new ArrayList<>());
        cfg().save();
        assertTrue(stored().isEmpty(), "premise: the list is cleared");
        Map<String, Object> batchControl = new LinkedHashMap<>();
        batchControl.put("exportTargets", items);
        Map<String, Object> unclassified = new LinkedHashMap<>();
        unclassified.put("batchControl", batchControl);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("unclassified", unclassified);
        casc(new org.yaml.snakeyaml.Yaml().dump(root));
        assertEquals(expected, stored(), "the exported item applies back to the same target");
    }

    // ================================================================== refusals on save (criterion 2)

    /**
     * T-14-101 (D-89 criterion 2 for the third kind; design 11a "the database is a validated
     * identifier ({@code [A-Za-z_][A-Za-z0-9_]{0,63}})", design 8 "disable ... is accepted only to a
     * loopback address"; contract section 12 refusals): {@code setExportTargets} refuses, with the
     * stored list unchanged, a target whose database is {@code a;drop}, {@code 1abc}, {@code a-b},
     * {@code a b}, {@code a.b}, {@code a`b}, {@code 감사}, 65 characters, blank or missing; DISABLE to
     * {@code db.example.com}, {@code 10.0.0.5}, {@code 128.0.0.1}, {@code 0.0.0.0} or {@code ::2}; a
     * blank or missing host; a blank or missing credential. JCasC refuses DISABLE to
     * {@code db.example.com}, the database {@code a;drop}, a missing host and a missing credential,
     * each with the list unchanged. Guards: databases {@code A_b9}, {@code _x}, {@code audit} and 64
     * characters, DISABLE to {@code localhost}, {@code 127.0.0.1}, {@code 127.5.6.7} and {@code ::1},
     * and VERIFY_FULL to {@code db.example.com} are accepted; a valid JCasC document applies.
     */
    @Test
    public void t_14_101_saveRefusesBadDatabaseHostTlsAndCredential() throws Exception {
        for (String bad : new String[] {"a;drop", "1abc", "a-b", "a b", "a.b", "a`b", "감사", "d".repeat(65), "", "   ", null}) {
            assertRefused("the database '" + bad + "'", () -> verified("bad-db", "db.example.com", bad, "my"));
        }
        for (String good : new String[] {"A_b9", "_x", "audit", "d".repeat(64)}) {
            assertAccepted("guard: the database '" + good + "'", verified("good-db", "db.example.com", good, "my"));
            assertEquals(good, ((MysqlExportTarget) cfg().getExportTargets().get(0)).getDatabase(), "guard: kept exactly as given");
        }
        for (String host : new String[] {"db.example.com", "10.0.0.5", "128.0.0.1", "0.0.0.0", "::2"}) {
            assertRefused("DISABLE to " + host, () -> paused(ExportMysqlFixtures.mysql("plain", host, 3306, "audit", "my")));
        }
        for (String host : new String[] {"localhost", "127.0.0.1", "127.5.6.7", "::1"}) {
            assertAccepted("guard: DISABLE to the loopback address " + host, paused(ExportMysqlFixtures.mysql("plain", host, 3306, "audit", "my")));
        }
        assertAccepted("guard: VERIFY_FULL to db.example.com", verified("verified", "db.example.com", "audit", "my"));
        for (String host : new String[] {"", "   ", null}) {
            assertRefused("the host '" + host + "'", () -> verified("no-host", host, "audit", "my"));
        }
        for (String credential : new String[] {"", "   ", null}) {
            assertRefused("the credential '" + credential + "'", () -> verified("no-cred", "db.example.com", "audit", credential));
        }

        cfg().setExportTargets(new ArrayList<>());
        cfg().save();
        Map<String, String> bad = new LinkedHashMap<>();
        bad.put("DISABLE to db.example.com", cascTargets(yamlItem("mysql", "name", "plain", "host", "db.example.com", "database", "audit",
                "tlsMode", "DISABLE", "credentialsId", "my", "enabled", "false")));
        bad.put("the database a;drop", cascTargets(yamlItem("mysql", "name", "semi", "host", "db.example.com", "database", "\"a;drop\"",
                "credentialsId", "my", "enabled", "false")));
        bad.put("no host", cascTargets(yamlItem("mysql", "name", "nohost", "database", "audit", "credentialsId", "my", "enabled", "false")));
        bad.put("no credential", cascTargets(yamlItem("mysql", "name", "nocred", "host", "db.example.com", "database", "audit",
                "enabled", "false")));
        for (Map.Entry<String, String> e : bad.entrySet()) {
            assertThrows(Exception.class, () -> casc(e.getValue()), "JCasC must refuse " + e.getKey());
            assertTrue(stored().isEmpty(), e.getKey() + ": a refused document leaves the list unchanged: " + stored());
        }
        casc(cascTargets(yamlItem("mysql", "name", "fine", "host", "db.example.com", "database", "audit", "tlsMode", "VERIFY_FULL",
                "credentialsId", "my", "enabled", "false")));
        assertEquals(List.of("fine"), storedNames(), "guard: a valid document is applied");
    }

    /**
     * T-14-102 (D-89 criterion 2 through the page; D-53; contract section 12 checks): with a paused
     * MySQL / MariaDB target stored, the administrator's crafted saves of the Batch Control page, each
     * changing one field of its item, answer HTTP 400 and leave the stored list unchanged: TLS
     * DISABLE (to {@code db.example.com}), the database {@code a;drop}, a blank host, a blank
     * credential. The administrator's POSTs of {@code checkDatabase} ({@code a;drop}),
     * {@code checkHost} ({@code bad host;x}) and {@code checkTlsMode} (DISABLE with
     * {@code db.example.com}) answer {@code error}. Guards: a crafted save that adds a second valid
     * item of the kind is stored with the posted values; the checks are no error for {@code audit},
     * {@code db.example.com}, VERIFY_FULL, and DISABLE with {@code 127.0.0.1}.
     */
    @Test
    public void t_14_102_pageSaveAndChecksRefuseTheSameValues() throws Exception {
        install(verified("base-my", "db.example.com", "audit", "my"));
        List<String> before = stored();
        List<JSONObject> items = adminFormTargets(j);
        assertEquals(1, items.size(), "premise: the page carries the target: " + items);
        assertEquals(before, stored(), "premise: the administrator's unchanged save keeps the list");

        Map<String, UnaryOperator<JSONObject>> attempts = new LinkedHashMap<>();
        attempts.put("DISABLE to db.example.com", f -> withExportTargets(f, change(items, "tlsMode", "DISABLE")));
        attempts.put("the database a;drop", f -> withExportTargets(f, change(items, "database", "a;drop")));
        attempts.put("a blank host", f -> withExportTargets(f, change(items, "host", "")));
        attempts.put("a blank credential", f -> withExportTargets(f, change(items, "credentialsId", "")));
        for (Map.Entry<String, UnaryOperator<JSONObject>> attempt : attempts.entrySet()) {
            ExportFixtures.Saved saved = crafted(j, "admin", attempt.getValue());
            assertFalse(saved.tap.sent.isEmpty(), "premise: the crafted document was sent (" + attempt.getKey() + ")");
            assertEquals(400, saved.status(), attempt.getKey() + " must answer 400; " + saved.shown());
            assertEquals(before, stored(), attempt.getKey() + " must leave the stored list unchanged");
        }
        ExportFixtures.Saved ok = crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(items);
            JSONObject extra = JSONObject.fromObject(items.get(0).toString());
            extra.put("name", "added-my");
            extra.put("host", "db2.example.com");
            extra.put("database", "Second_DB");
            copy.add(extra);
            return withExportTargets(f, copy);
        });
        ChannelFixtures.assertSaved(ok.answer, "guard: a valid added target is saved");
        MysqlExportTarget added = (MysqlExportTarget) cfg().getExportTargets().stream().filter(t -> "added-my".equals(t.getName()))
                .findFirst().orElseThrow(() -> new AssertionError("guard: the page binds a mysql item: " + storedNames()));
        assertEquals(List.of("db2.example.com", "Second_DB", TlsMode.VERIFY_FULL, "my"),
                List.of(added.getHost(), added.getDatabase(), added.getTlsMode(), added.getCredentialsId()), "guard: stored as posted");

        String[][] checks = {
            {"checkDatabase", "value=" + q("a;drop"), "value=audit"},
            {"checkHost", "value=" + q("bad host;x") + "&tlsMode=VERIFY_FULL", "value=db.example.com&tlsMode=VERIFY_FULL"},
            {"checkTlsMode", "value=DISABLE&host=db.example.com", "value=VERIFY_FULL&host=db.example.com"},
        };
        for (String[] check : checks) {
            String path = "descriptorByName/" + MYSQL_TYPE + "/" + check[0];
            WebResponse bad = postQuery(j, "admin", path, check[1]);
            assertEquals("error", validationKind(bad), path + " " + check[1] + " must be an error: " + visible(bad.getContentAsString()));
            WebResponse good = postQuery(j, "admin", path, check[2]);
            assertNotEquals("error", validationKind(good), path + " " + check[2] + ": guard: no error: " + visible(good.getContentAsString()));
        }
        WebResponse loopback = postQuery(j, "admin", "descriptorByName/" + MYSQL_TYPE + "/checkTlsMode", "value=DISABLE&host=127.0.0.1");
        assertNotEquals("error", validationKind(loopback), "guard: DISABLE to 127.0.0.1 is no error: " + visible(loopback.getContentAsString()));
    }

    // ================================================================== permissions (criterion 8)

    /**
     * T-14-103 (D-89 criterion 8 "only Overall/Administer ... tests a target"; contract sections 3 and
     * 12: "{@code @RequirePOST doTestConnection}; every fill/check POST + Overall/Administer as for the
     * PostgreSQL kind"; the MySQL twin of T-14-48's first half, T-14-71, T-14-74 and T-14-75): a GET of
     * the kind's {@code testConnection} answers 405, the Manage holder's and the reader's POSTs 403.
     * The administrator's POST of {@code fillTlsModeItems} lists exactly the four TLS modes,
     * {@code fillCredentialsIdItems} exactly the Username with password credentials and
     * {@code fillStartPointItems} the three start points; the Manage holder's and the reader's POSTs
     * get none of them (at most the id they sent), and every fill refuses a GET. For
     * {@code checkName} (65 characters), {@code checkStartMonth} (2026-13 from a month),
     * {@code checkHost}, {@code checkDatabase} and {@code checkTlsMode} the administrator gets an
     * {@code error}, the other two get OK without a message, and a GET is refused.
     * {@code checkCredentialsId} warns the administrator about the Global-scoped credential, pointing
     * at the System scope, and is ok for the System-scoped one; the other two get OK without a
     * message. Guards: valid values are no error for the administrator.
     */
    @Test
    public void t_14_103_formMethodsAreForAdministratorsOverPost() throws Exception {
        String query = ExportMysqlFixtures.probe(1, "audit", "DISABLE", "my");
        String testConnection = ExportMysqlFixtures.testConnection();
        assertEquals(405, getQuery(j, "admin", testConnection, query).getStatusCode(), "Test connection requires POST");
        for (String user : OTHERS) {
            assertEquals(403, postQuery(j, user, testConnection, query).getStatusCode(), user + " may not test a target");
        }

        String base = "descriptorByName/" + MYSQL_TYPE + "/";
        assertFill(base + "fillTlsModeItems", "", Set.of("VERIFY_FULL", "VERIFY_CA", "REQUIRE", "DISABLE"), Set.of(), "fillTlsModeItems");
        assertFill(base + "fillCredentialsIdItems", "credentialsId=my", Set.of("my", "my-sys"), Set.of("my"), "fillCredentialsIdItems");
        assertFill(base + "fillStartPointItems", "", Set.of("ALL_RETAINED", "FROM_MONTH", "NOW"), Set.of(), "fillStartPointItems");

        String[][] checks = {
            {"checkName", "value=" + "n".repeat(65), "value=audit-copy"},
            {"checkStartMonth", "value=2026-13&startPoint=FROM_MONTH", "value=2026-01&startPoint=FROM_MONTH"},
            {"checkHost", "value=" + q("bad host;x") + "&tlsMode=VERIFY_FULL", "value=db.example.com&tlsMode=VERIFY_FULL"},
            {"checkDatabase", "value=" + q("a;drop"), "value=audit"},
            {"checkTlsMode", "value=DISABLE&host=db.example.com", "value=VERIFY_FULL&host=db.example.com"},
        };
        for (String[] check : checks) {
            String path = base + check[0];
            WebResponse admin = postQuery(j, "admin", path, check[1]);
            assertEquals(200, admin.getStatusCode(), path + ": the administrator's check answers");
            assertEquals("error", validationKind(admin), path + " " + check[1] + ": the administrator gets an error: "
                    + visible(admin.getContentAsString()));
            WebResponse good = postQuery(j, "admin", path, check[2]);
            assertNotEquals("error", validationKind(good), path + " " + check[2] + ": guard: no error: " + visible(good.getContentAsString()));
            assertSilentForOthers(path, check[1]);
            assertRefusesGet(path, check[1]);
        }

        String credentialCheck = base + "checkCredentialsId";
        WebResponse global = postQuery(j, "admin", credentialCheck, "value=my");
        assertEquals("warning", validationKind(global), "a Global-scoped credential warns the administrator: " + visible(global.getContentAsString()));
        assertTrue(visible(global.getContentAsString()).contains("System"), "the warning points at the System scope: "
                + visible(global.getContentAsString()));
        WebResponse system = postQuery(j, "admin", credentialCheck, "value=my-sys");
        String kind = validationKind(system);
        assertTrue(kind.isEmpty() || "ok".equals(kind), "guard: a System-scoped credential is ok, was " + kind + ": "
                + visible(system.getContentAsString()));
        assertSilentForOthers(credentialCheck, "value=my");
        assertRefusesGet(credentialCheck, "value=my");
    }

    // ================================================================== recording (design 8 "with field names only")

    /**
     * T-14-104 (design 8 "A save that changes a target writes CONFIG_CHANGE (D-52) with field names
     * only", 9 "The CONFIG_CHANGE that records the new target names its start point"; S-42-04; the
     * MySQL twin of T-14-69): the administrator, on the page, (1) adds a MySQL / MariaDB target
     * (VERIFY_CA to a distinctive host, port 33061, database and credential), from now and paused;
     * (2) changes its host, port, TLS mode and credential; (3) changes only its port; (4) changes only
     * its database; (5) removes it. Each save writes CONFIG_CHANGE records by {@code admin} that name
     * the target; the first names the start point; the second names {@code host}, {@code port},
     * {@code tlsMode} and {@code credentialsId}; the fourth names {@code database} more often than the
     * third does (the kind's own label may contain the word); none holds a value, old or new (host,
     * port, database, TLS mode, credential id, password). Premise: each save was stored.
     */
    @Test
    public void t_14_104_configChangeOfAMysqlTargetHoldsFieldNamesOnly() throws Exception {
        String tok = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String host1 = "mydb-" + tok + ".internal";
        String host2 = "mydb2-" + tok + ".internal";
        String db1 = "Audit_" + tok;
        String db2 = "Audit2_" + tok;
        String cred1 = "mycred-" + tok;
        String cred2 = "mycred2-" + tok;
        ExportDatabaseFixtures.databaseCredential(cred1, "writer", "pw-" + tok);
        ExportDatabaseFixtures.databaseCredential(cred2, "writer", "pw-" + tok);
        List<String> values = List.of(host1, host2, "33061", "33062", "33063", db1, db2, cred1, cred2, "pw-" + tok, password, "VERIFY_CA",
                "verify-ca", "VERIFY_FULL", "verify-full");

        install(verified("base-my", "db.example.com", "audit", "my"));
        List<JSONObject> items = adminFormTargets(j);
        JSONObject add = JSONObject.fromObject(items.get(0).toString());
        add.put("name", "rec-my");
        add.put("host", host1);
        add.put("port", "33061");
        add.put("database", db1);
        add.put("tlsMode", "VERIFY_CA");
        add.put("credentialsId", cred1);
        add.put("startPoint", "NOW");
        add.put("enabled", false);
        int before = configChanges().size();
        ChannelFixtures.assertSaved(crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(items);
            copy.add(add);
            return withExportTargets(f, copy);
        }).answer, "premise: the administrator adds the target");
        assertEquals(List.of(host1, 33061, db1, TlsMode.VERIFY_CA, cred1), connection(storedMysql("rec-my")), "premise: stored as added");
        String addText = newRecordsText(before, "adding the target");
        assertTrue(addText.contains("rec-my"), "the record names the target: " + addText);
        assertTrue(addText.contains("NOW") || lower(addText).contains("from now"), "the record names the start point: " + addText);
        assertNoValues(addText, values, "adding the target");

        String changeText = saveChanging("rec-my", Map.of("host", host2, "port", "33062", "tlsMode", "VERIFY_FULL", "credentialsId", cred2));
        assertEquals(List.of(host2, 33062, db1, TlsMode.VERIFY_FULL, cred2), connection(storedMysql("rec-my")), "premise: four fields changed");
        for (String field : new String[] {"host", "tlsMode", "credentialsId"}) {
            assertTrue(lower(changeText).contains(lower(field)), "the record names the changed field " + field + ": " + changeText);
        }
        assertTrue(Pattern.compile("(?i)\\bport\\b").matcher(changeText).find(), "the record names the changed field port: " + changeText);
        assertNoValues(changeText, values, "changing the target");

        String portOnly = saveChanging("rec-my", Map.of("port", "33063"));
        assertEquals(33063, storedMysql("rec-my").getPort(), "premise: only the port changed");
        assertTrue(Pattern.compile("(?i)\\bport\\b").matcher(portOnly).find(), "the record names port: " + portOnly);
        String databaseOnly = saveChanging("rec-my", Map.of("database", db2));
        assertEquals(List.of(host2, 33063, db2, TlsMode.VERIFY_FULL, cred2), connection(storedMysql("rec-my")), "premise: only the database changed");
        assertTrue(words(databaseOnly, "database") > words(portOnly, "database"), "the record of a database change names the field database"
                + " (more often than a port change's record does):\n" + databaseOnly + "\n---\n" + portOnly);
        assertNoValues(portOnly + "\n" + databaseOnly, values, "changing one field");

        List<JSONObject> last = adminFormTargets(j);
        before = configChanges().size();
        ChannelFixtures.assertSaved(crafted(j, "admin", f -> withExportTargets(f, last.stream()
                .filter(item -> !"rec-my".equals(item.optString("name"))).map(item -> JSONObject.fromObject(item.toString()))
                .collect(Collectors.toList()))).answer, "premise: the administrator removes the target");
        assertEquals(List.of("base-my"), storedNames(), "premise: the target is removed");
        String removeText = newRecordsText(before, "removing the target");
        assertTrue(removeText.contains("rec-my"), "the record names the target: " + removeText);
        assertNoValues(removeText, values, "removing the target");
    }

    // ------------------------------------------------------------------ helpers

    /** The administrator's page save changing {@code fields} of the item named {@code name}; returns the new records' text. */
    private String saveChanging(String name, Map<String, String> fields) throws Exception {
        List<JSONObject> current = adminFormTargets(j);
        int before = configChanges().size();
        ChannelFixtures.assertSaved(crafted(j, "admin", f -> {
            List<JSONObject> copy = copies(current);
            for (JSONObject item : copy) {
                if (name.equals(item.optString("name"))) {
                    item.putAll(fields);
                }
            }
            return withExportTargets(f, copy);
        }).answer, "premise: the administrator saves " + fields.keySet());
        return newRecordsText(before, "changing " + fields.keySet());
    }

    private static MysqlExportTarget storedMysql(String name) {
        return (MysqlExportTarget) cfg().getExportTargets().stream().filter(t -> name.equals(t.getName())).findFirst()
                .orElseThrow(() -> new AssertionError("no stored target " + name + ": " + storedNames()));
    }

    private static List<Object> connection(MysqlExportTarget t) {
        return List.of(t.getHost(), t.getPort(), t.getDatabase(), t.getTlsMode(), t.getCredentialsId());
    }

    /** The text of the CONFIG_CHANGE records written since there were {@code before}; fails unless there is one, each by admin. */
    private static String newRecordsText(int before, String what) {
        List<ChangeRecord> all = configChanges();
        assertTrue(all.size() > before, what + " writes a CONFIG_CHANGE");
        List<ChangeRecord> fresh = all.subList(before, all.size());
        for (ChangeRecord r : fresh) {
            assertEquals("admin", r.getUser(), what + ": the record names the administrator: " + recordText(r));
        }
        return fresh.stream().map(ExportFixtures::recordText).collect(Collectors.joining("\n"));
    }

    private static void assertNoValues(String text, List<String> values, String what) {
        for (String value : values) {
            assertFalse(text.toLowerCase(Locale.ROOT).contains(value.toLowerCase(Locale.ROOT)),
                    what + ": a CONFIG_CHANGE holds field names only, never the value '" + value + "': " + text);
        }
    }

    private static int words(String text, String word) {
        Matcher m = Pattern.compile("(?i)\\b" + Pattern.quote(word) + "\\b").matcher(text);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    /** A copy of {@code items} with {@code key} of the first item set to {@code value}. */
    private static List<JSONObject> change(List<JSONObject> items, String key, Object value) {
        List<JSONObject> copy = copies(items);
        copy.get(0).put(key, value);
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> exportedTargets(String yaml) {
        Object root = new org.yaml.snakeyaml.Yaml().load(yaml);
        Object unclassified = root instanceof Map ? ((Map<String, Object>) root).get("unclassified") : null;
        Object batchControl = unclassified instanceof Map ? ((Map<String, Object>) unclassified).get("batchControl") : null;
        Object targets = batchControl instanceof Map ? ((Map<String, Object>) batchControl).get("exportTargets") : null;
        assertTrue(targets instanceof List, "the export carries unclassified.batchControl.exportTargets:\n" + yaml);
        return (List<Map<String, Object>>) targets;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> attributes(Map<String, Object> item, String symbol, String yaml) {
        assertTrue(item.size() == 1 && item.get(symbol) instanceof Map, "the item is one '" + symbol + "' symbol: " + item + "\n" + yaml);
        return (Map<String, Object>) item.get(symbol);
    }

    /** The Manage holder's and the reader's POSTs answer 200 with OK and no message at all. */
    private void assertSilentForOthers(String path, String query) throws Exception {
        for (String user : OTHERS) {
            WebResponse r = postQuery(j, user, path, query);
            assertEquals(200, r.getStatusCode(), path + ": " + user + " gets an answer");
            String kind = validationKind(r);
            assertTrue(kind.isEmpty() || "ok".equals(kind), path + " " + query + ": " + user + " must get OK, was " + kind + ": "
                    + visible(r.getContentAsString()));
            assertEquals("", visible(r.getContentAsString()), path + " " + query + ": " + user + " must get no message");
        }
    }

    private void assertRefusesGet(String path, String query) throws Exception {
        WebResponse get = getQuery(j, "admin", path, query);
        assertTrue(get.getStatusCode() >= 400, path + ": POST only; a GET must be refused, got " + get.getStatusCode());
    }

    /** As T-14-74: the administrator's POST lists exactly {@code adminValues}; the others at most {@code othersMayList}; GET refused. */
    private void assertFill(String path, String query, Set<String> adminValues, Set<String> othersMayList, String what) throws Exception {
        WebResponse admin = postQuery(j, "admin", path, query);
        assertEquals(200, admin.getStatusCode(), what + ": the administrator's list is served");
        assertEquals(adminValues, values(admin, what), what + ": the administrator's list");
        for (String user : OTHERS) {
            WebResponse r = postQuery(j, user, path, query);
            assertEquals(200, r.getStatusCode(), what + ": " + user + " gets an answer");
            Set<String> listed = values(r, what + " (" + user + ")");
            assertTrue(othersMayList.containsAll(listed), what + ": without Administer at most " + othersMayList + " (" + user + "), got " + listed);
        }
        WebResponse get = getQuery(j, "admin", path, query);
        assertTrue(get.getStatusCode() >= 400, what + ": POST only; a GET must be refused, got " + get.getStatusCode());
        for (String v : adminValues) {
            if (!othersMayList.contains(v)) {
                assertFalse(get.getContentAsString().contains("\"" + v + "\""), what + ": a GET must not list " + v);
            }
        }
    }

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
