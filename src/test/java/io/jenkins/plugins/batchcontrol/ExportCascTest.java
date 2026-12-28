package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.ops.export.DatabaseExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.ExportCategory;
import io.jenkins.plugins.batchcontrol.ops.export.StartPoint;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import io.jenkins.plugins.batchcontrol.ops.export.WebhookExportTarget;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ExportFixtures.casc;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.cascTargets;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.stored;
import static io.jenkins.plugins.batchcontrol.ExportFixtures.yamlItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Record export targets in JCasC (design section 8 "Configuration round-trips through JCasC";
 * contract section 2, symbols {@code database} and {@code webhook}; SPEC item 14 D-89 criterion 2
 * for the refusals). Matrix rows T-14-16 and T-14-62 (note 408). The restart half of JCasC (a
 * startup apply never applies a start point again) is T-14-22.
 *
 * <p>Every target here is paused ({@code enabled: false}), so no row depends on a connection.
 *
 * <p>Written from docs/SPEC.md item 14 (D-89), docs/DESIGN-RECORD-EXPORT.md section 8 and the frozen
 * D-89 contract; no src/main knowledge.
 */
@WithJenkins
public class ExportCascTest {

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        ChannelFixtures.secretText("hook", "https://receiver.example.com/hook");
        ChannelFixtures.secretText("sig", "casc-signing-secret");
        ExportDatabaseFixtures.databaseCredential("db", "writer", "casc-password");
    }

    /**
     * T-14-16 (criterion 2 through JCasC): documents with a database target with
     * {@code tlsMode: DISABLE} to {@code db.example.com}, a webhook target without
     * {@code signingCredentialsId}, two targets of one name, and a schema {@code a;drop} each fail,
     * and the stored list is unchanged (empty). Guard: the same document with valid values applies.
     */
    @Test
    public void t_14_16_jcascRefusesWhatTheFormRefuses() throws Exception {
        Map<String, String> bad = new LinkedHashMap<>();
        bad.put("DISABLE to db.example.com", cascTargets(yamlItem("database", "name", "plain", "host", "db.example.com", "database",
                "audit", "tlsMode", "DISABLE", "credentialsId", "db", "enabled", "false")));
        bad.put("a webhook without a signing secret", cascTargets(yamlItem("webhook", "name", "unsigned", "credentialsId", "hook",
                "enabled", "false")));
        bad.put("two targets of one name", cascTargets(
                yamlItem("webhook", "name", "twice", "credentialsId", "hook", "signingCredentialsId", "sig", "enabled", "false"),
                yamlItem("webhook", "name", "TWICE", "credentialsId", "hook", "signingCredentialsId", "sig", "enabled", "false")));
        bad.put("the schema a;drop", cascTargets(yamlItem("database", "name", "schema", "host", "db.example.com", "database", "audit",
                "schema", "\"a;drop\"", "credentialsId", "db", "enabled", "false")));
        for (Map.Entry<String, String> e : bad.entrySet()) {
            assertThrows(Exception.class, () -> casc(e.getValue()), "JCasC must refuse " + e.getKey());
            assertTrue(stored().isEmpty(), e.getKey() + ": a refused document leaves the list unchanged: " + stored());
        }
        casc(cascTargets(yamlItem("database", "name", "fine", "host", "db.example.com", "database", "audit", "tlsMode", "VERIFY_FULL",
                "credentialsId", "db", "enabled", "false"),
                yamlItem("webhook", "name", "signed", "credentialsId", "hook", "signingCredentialsId", "sig", "enabled", "false")));
        assertEquals(List.of("fine", "signed"), ExportFixtures.storedNames(), "guard: valid targets are applied");
    }

    /**
     * T-14-62 (design section 8; contract section 2 JCasC example): a document with a database
     * target and a webhook target, every field set away from its default, is applied: the stored
     * targets equal the same targets built through the API. The export holds
     * {@code unclassified.batchControl.exportTargets} with one {@code database} and one
     * {@code webhook} item carrying those fields and no password or secret. Clearing the list and
     * applying the exported items restores the same stored list.
     */
    @Test
    public void t_14_62_bothKindsRoundTripThroughJcasc() throws Exception {
        casc(cascTargets(
                yamlItem("database", "name", "audit-copy", "host", "db.example.com", "port", "6543", "database", "audit", "schema",
                        "bc_audit", "tlsMode", "REQUIRE", "credentialsId", "db", "categories", "[RUN, CHANGE]", "includeDiffs", "true",
                        "startPoint", "FROM_MONTH", "startMonth", "\"2026-01\"", "enabled", "false"),
                yamlItem("webhook", "name", "siem", "credentialsId", "hook", "signingCredentialsId", "sig", "categories",
                        "[REQUEST, ENTITY]", "startPoint", "NOW", "enabled", "false")));
        DatabaseExportTarget d = new DatabaseExportTarget("audit-copy", "db.example.com", "audit", "db");
        d.setPort(6543);
        d.setSchema("bc_audit");
        d.setTlsMode(TlsMode.REQUIRE);
        d.setCategories(new ArrayList<>(List.of(ExportCategory.RUN, ExportCategory.CHANGE)));
        d.setIncludeDiffs(true);
        d.setStartPoint(StartPoint.FROM_MONTH);
        d.setStartMonth("2026-01");
        d.setEnabled(false);
        WebhookExportTarget w = new WebhookExportTarget("siem", "hook", "sig");
        w.setCategories(new ArrayList<>(List.of(ExportCategory.REQUEST, ExportCategory.ENTITY)));
        w.setStartPoint(StartPoint.NOW);
        w.setEnabled(false);
        List<String> expected = List.of(describe(d), describe(w));
        assertEquals(expected, stored(), "JCasC binds every field of both kinds");

        String yaml = ChannelFixtures.cascExport();
        List<Map<String, Object>> items = exportedTargets(yaml);
        assertEquals(2, items.size(), "the export holds both targets:\n" + yaml);
        Map<String, Object> database = attributes(items.get(0), "database", yaml);
        Map<String, Object> webhook = attributes(items.get(1), "webhook", yaml);
        assertEquals("audit-copy", String.valueOf(database.get("name")));
        assertEquals("db.example.com", String.valueOf(database.get("host")));
        assertEquals("REQUIRE", String.valueOf(database.get("tlsMode")));
        assertEquals("db", String.valueOf(database.get("credentialsId")));
        assertEquals("siem", String.valueOf(webhook.get("name")));
        assertEquals("sig", String.valueOf(webhook.get("signingCredentialsId")));
        assertTrue(!yaml.contains("casc-password") && !yaml.contains("casc-signing-secret") && !yaml.contains("receiver.example.com"),
                "the export never holds a password, a secret or a URL");

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setExportTargets(new ArrayList<>());
        cfg.save();
        assertTrue(stored().isEmpty(), "premise: the list is cleared");
        Map<String, Object> batchControl = new LinkedHashMap<>();
        batchControl.put("exportTargets", items);
        Map<String, Object> unclassified = new LinkedHashMap<>();
        unclassified.put("batchControl", batchControl);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("unclassified", unclassified);
        casc(new org.yaml.snakeyaml.Yaml().dump(root));
        assertEquals(expected, stored(), "the exported items apply back to the same targets");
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
}
