package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.model.ActivationRequest;
import io.jenkins.plugins.batchcontrol.model.ActivationState;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Grant;
import io.jenkins.plugins.batchcontrol.model.GrantRequest;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.ops.export.ExportFields;
import io.jenkins.plugins.batchcontrol.store.ExportingStore;
import io.jenkins.plugins.batchcontrol.store.Store;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Design section 5 ("Every {@code Store} method is classified in one table ... A test lists the
 * methods of {@code Store} by reflection and fails on one that is not in the table, so a new write
 * method cannot bypass export") and section 11 ("The code keeps one table of every model field, as
 * exported (with its column) or internal, and a test fails on a field in neither"), for SPEC item
 * 14, first D-89 criterion ("every run record and change record, and every change of a run, grant or
 * activation request, grant, activation state or incident, reaches the target"). Matrix rows
 * T-14-02 and T-14-03 (notes 408, 409). Unit rows: no Jenkins.
 *
 * <p>Written from docs/SPEC.md items 3 and 14, docs/DESIGN-RECORD-EXPORT.md sections 5 and 11 and the
 * frozen D-89 contract (section 4: {@code ExportingStore.classification()},
 * {@code ExportFields.of(Class)}); no src/main knowledge. The method and field lists are read by
 * reflection at run time.
 */
public class ExportClassificationTest {

    /** The six entity types whose saves go to the outbox (design section 2, "Mutable entities"). */
    static final List<Class<?>> ENTITIES = List.of(RunRequest.class, GrantRequest.class, ActivationRequest.class, Grant.class,
            ActivationState.class, Incident.class);

    /** The design section 11 table that holds the rows of each model class. */
    static final Map<Class<?>, String> TABLE_OF = tables();

    /**
     * Columns that carry the event or the controller, never a model field (design section 11: "Every
     * table has {@code instance_id}"; "Every current table also has {@code last_event_id},
     * {@code last_event_at} and {@code deleted_at}", rules 3 and 4; {@code event_id} names the event
     * that carried a {@code bc_run} or {@code bc_change} row, design section 6).
     */
    static final Set<String> EVENT_COLUMNS = Set.of("instance_id", "event_id", "last_event_id", "last_event_at", "deleted_at");

    /**
     * Columns of design section 11 that a model field may supply but need not, because the design
     * fills them from something other than the record or entity file (matrix note 409):
     * <ul>
     * <li>{@code bc_run.appended_at}: the time the line was appended, a property of the stream line
     * (ARCHITECTURE section 5, D-81: "each line carries {@code appendedAt}");</li>
     * <li>{@code bc_change.diff}: the diff lives in {@code changes/diff/<id>.patch}, not on the record
     * line (ARCHITECTURE section 5), and is exported only when the target includes diffs (design
     * section 6); {@code bc_change.has_diff}: says a diff exists, set also when the target leaves the
     * diff out (design section 6); {@code bc_change.diff_truncated}: set by the exporter for an event
     * above 1 MiB (design section 6, "Size");</li>
     * <li>{@code bc_activation_state.job_full_name}: the entity key, the job the state file is named
     * after (ARCHITECTURE section 5, activation store; design section 11 key); and
     * {@code bc_activation_state.previous_key}: written by the UPSERT of a rename or move (design
     * section 5, rule 4).</li>
     * </ul>
     */
    static final Map<String, Set<String>> DERIVED = Map.of(
            "bc_run", Set.of("appended_at"),
            "bc_change", Set.of("diff", "has_diff", "diff_truncated"),
            "bc_activation_state", Set.of("job_full_name", "previous_key"));

    /**
     * Column pairs filled from one structured field: SPEC item 3's {@code scope{type, fullName}} of a
     * grant request and a grant becomes {@code scope_type} and {@code scope_full_name}. A field maps
     * to one column ({@code ExportFields.of}), so at least one of the pair is a field's column and the
     * other may be taken from the same field (matrix note 409).
     */
    static final Map<String, Set<String>> ONE_OF = Map.of(
            "bc_grant_request", Set.of("scope_type", "scope_full_name"),
            "bc_grant", Set.of("scope_type", "scope_full_name"));

    /**
     * Export names whose content design section 11 writes as rows of a history table instead of a
     * column of the current table: an incident's transitions (SPEC item 3:
     * {@code transitions[{status, by, at, comment}]}) become {@code bc_incident_transition} rows
     * (rule 3: "An incident event inserts the transitions that {@code bc_incident_transition} does not
     * have yet"). The incident event must therefore carry them in {@code data} under that name
     * (design section 6: {@code data} keys are the model names, the columns their snake case), so the
     * field is exported, not internal, and holds a list (matrix note 409).
     */
    static final Map<String, Set<String>> HISTORY_ROWS = Map.of("bc_incident", Set.of("transitions"));

    private static Map<Class<?>, String> tables() {
        Map<Class<?>, String> out = new LinkedHashMap<>();
        out.put(RunRecord.class, "bc_run");
        out.put(ChangeRecord.class, "bc_change");
        out.put(RunRequest.class, "bc_run_request");
        out.put(GrantRequest.class, "bc_grant_request");
        out.put(ActivationRequest.class, "bc_activation_request");
        out.put(Grant.class, "bc_grant");
        out.put(ActivationState.class, "bc_activation_state");
        out.put(Incident.class, "bc_incident");
        return out;
    }

    /**
     * T-14-02 (design section 5): {@code ExportingStore.classification()} has an entry for every
     * non-static method of {@code Store} and for nothing else, and no entry is null. The two
     * append-only streams are the only {@code STREAM} entries ({@code appendRunRecord},
     * {@code appendChangeRecord}); every save of one of the six entities is {@code OUTBOX}; every
     * method about {@code *.values.xml} or configuration snapshots, and every read ({@code load},
     * {@code list}, {@code read}, {@code find}, {@code count}, {@code exists}, {@code has},
     * {@code is}, {@code get}), is {@code NOT_EXPORTED}. Guard: each of the six entity types has an
     * {@code OUTBOX} method that takes it, so the table is not "everything NOT_EXPORTED".
     */
    @Test
    public void t_14_02_everyStoreMethodIsClassified() {
        List<Method> methods = Arrays.stream(Store.class.getMethods())
                .filter(m -> !Modifier.isStatic(m.getModifiers()) && !m.isSynthetic())
                .collect(Collectors.toList());
        assertFalse(methods.isEmpty(), "premise: Store has methods");
        Map<Method, ExportingStore.Capture> table = ExportingStore.classification();
        assertNotNull(table, "classification() must not be null");

        List<String> missing = methods.stream().filter(m -> !table.containsKey(m)).map(ExportClassificationTest::signature)
                .sorted().collect(Collectors.toList());
        assertTrue(missing.isEmpty(), "every Store method must be classified, so a new write cannot bypass export; missing: " + missing);
        List<String> stale = table.keySet().stream().filter(m -> !methods.contains(m)).map(ExportClassificationTest::signature)
                .sorted().collect(Collectors.toList());
        assertTrue(stale.isEmpty(), "the table must classify Store methods only: " + stale);
        List<String> unclassified = table.entrySet().stream().filter(e -> e.getValue() == null).map(e -> signature(e.getKey()))
                .collect(Collectors.toList());
        assertTrue(unclassified.isEmpty(), "no entry may be null: " + unclassified);

        Set<String> streams = new TreeSet<>();
        for (Map.Entry<Method, ExportingStore.Capture> e : table.entrySet()) {
            if (e.getValue() == ExportingStore.Capture.STREAM) {
                streams.add(e.getKey().getName());
            }
        }
        assertEquals(new TreeSet<>(List.of("appendRunRecord", "appendChangeRecord")), streams,
                "the two append-only streams (runs, changes) are the only STREAM captures");

        for (Method m : methods) {
            String name = m.getName();
            ExportingStore.Capture capture = table.get(m);
            if (name.startsWith("save") && takesEntity(m)) {
                assertEquals(ExportingStore.Capture.OUTBOX, capture, signature(m) + " saves an entity, so it must go to the outbox");
            }
            if (name.contains("Values") || name.contains("Snapshot")) {
                assertEquals(ExportingStore.Capture.NOT_EXPORTED, capture,
                        signature(m) + ": *.values.xml and configuration snapshots are never exported");
            }
            if (name.matches("(load|list|read|find|count|exists|has|is|get)([A-Z].*)?")) {
                assertEquals(ExportingStore.Capture.NOT_EXPORTED, capture, signature(m) + " is a read, which is never exported");
            }
        }

        for (Class<?> entity : ENTITIES) {
            boolean outbox = table.entrySet().stream().anyMatch(e -> e.getValue() == ExportingStore.Capture.OUTBOX
                    && Arrays.asList(e.getKey().getParameterTypes()).contains(entity));
            assertTrue(outbox, "guard: some OUTBOX method must take a " + entity.getSimpleName() + ", or its changes are never exported");
        }
    }

    /**
     * T-14-03 (design section 11, "Exported and internal fields": "The code keeps one table of every
     * model field, as exported (with its column) or internal, and a test fails on a field in
     * neither"). The fields are read by reflection only; no field name is assumed (the stored model
     * fields keep the names their released XStream files use, matrix note 409). For each of the eight
     * model classes, {@code ExportFields.of(c)}:
     * <ul>
     * <li>has exactly one entry per non-static field of the class and of its plugin superclasses, and
     * nothing else (guard: a field added later and classified nowhere fails here);</li>
     * <li>maps each field to null (internal) or to a column that design section 11 lists for the
     * class's table, never to a column that carries the event or the controller
     * ({@link #EVENT_COLUMNS}), and no two fields to the same column; the one exception is an
     * incident's transition list, which design section 11 writes as {@code bc_incident_transition}
     * rows and which maps to {@code transitions} ({@link #HISTORY_ROWS}) on a field that holds a
     * list;</li>
     * <li>covers every column design section 11 lists for that table, and {@code transitions} for
     * incidents, except the event's own columns, the {@link #DERIVED} ones, and one of each
     * {@link #ONE_OF} pair: each is the column of some field, so a column the design promises is
     * never left without a source;</li>
     * <li>keeps a field typed with {@code ParameterValue} (typed values, D-72, D-74) and a field named
     * {@code expiringNotified} (named internal by the design) internal.</li>
     * </ul>
     * Which field fills which column is pinned by behaviour, not here: T-14-57 reads the actors,
     * holders and statuses back from the tables.
     */
    @Test
    public void t_14_03_everyModelFieldIsClassified() {
        Map<String, List<String>> design = ExportDatabaseFixtures.COLUMNS;
        for (Map.Entry<Class<?>, String> entry : TABLE_OF.entrySet()) {
            Class<?> model = entry.getKey();
            String name = model.getSimpleName();
            String tableName = entry.getValue();
            Map<String, Field> fields = instanceFields(model);
            assertFalse(fields.isEmpty(), "premise: " + name + " has instance fields");
            Map<String, String> table = ExportFields.of(model);
            assertNotNull(table, "ExportFields.of(" + name + ") must not be null");

            List<String> unclassified = fields.keySet().stream().filter(f -> !table.containsKey(f)).sorted()
                    .collect(Collectors.toList());
            assertTrue(unclassified.isEmpty(), name + ": every non-static field must be classified as exported (with its column)"
                    + " or internal; not in ExportFields.of: " + unclassified);
            List<String> stale = table.keySet().stream().filter(f -> !fields.containsKey(f)).sorted().collect(Collectors.toList());
            assertTrue(stale.isEmpty(), name + ": ExportFields.of names fields the class does not have: " + stale);

            Set<String> allowed = new TreeSet<>(design.get(tableName));
            allowed.removeAll(EVENT_COLUMNS);
            Set<String> historyRows = HISTORY_ROWS.getOrDefault(tableName, Set.of());
            allowed.addAll(historyRows);
            Map<String, String> byColumn = new TreeMap<>();
            for (Map.Entry<String, String> f : new TreeMap<>(table).entrySet()) {
                String column = f.getValue();
                if (column == null) {
                    continue;
                }
                assertTrue(allowed.contains(column), name + "." + f.getKey() + " maps to '" + column + "', which is not a column"
                        + " design section 11 lists for " + tableName + " (the event's own columns excluded) nor the rows of"
                        + " its history table: " + allowed);
                String other = byColumn.put(column, f.getKey());
                assertNull(other, name + ": fields " + other + " and " + f.getKey() + " both map to " + column);
                if (historyRows.contains(column)) {
                    Class<?> type = fields.get(f.getKey()).getType();
                    assertTrue(Collection.class.isAssignableFrom(type) || type.isArray(), name + "." + f.getKey() + " maps to '"
                            + column + "', whose elements are the rows of a history table, so it must hold a list; it is " + type);
                }
            }
            assertFalse(byColumn.isEmpty(), "guard: " + name + " exports at least one field");

            Set<String> required = new TreeSet<>(allowed);
            required.removeAll(DERIVED.getOrDefault(tableName, Set.of()));
            Set<String> pair = ONE_OF.getOrDefault(tableName, Set.of());
            required.removeAll(pair);
            List<String> uncovered = required.stream().filter(c -> !byColumn.containsKey(c)).collect(Collectors.toList());
            assertTrue(uncovered.isEmpty(), name + ": every column design section 11 lists for " + tableName
                    + " (besides the event's own and the derived ones) must be the column of some field; no field fills "
                    + uncovered + "; the table is " + new TreeMap<>(table));
            if (!pair.isEmpty()) {
                assertTrue(pair.stream().anyMatch(byColumn::containsKey), name + ": the scope field must name one of " + pair
                        + "; the table is " + new TreeMap<>(table));
            }

            for (Field field : fields.values()) {
                if (field.getGenericType().getTypeName().contains("ParameterValue")) {
                    assertNull(table.get(field.getName()), name + "." + field.getName()
                            + " holds typed parameter values, which are never exported (D-72, design section 3)");
                }
            }
            if (fields.containsKey("expiringNotified")) {
                assertNull(table.get("expiringNotified"), name + ".expiringNotified is internal (design section 11)");
            }
        }
    }

    /** Non-static, non-synthetic fields of {@code model} and of its superclasses in the plugin's packages. */
    private static Map<String, Field> instanceFields(Class<?> model) {
        Map<String, Field> out = new TreeMap<>();
        for (Class<?> c = model; c != null && c.getName().startsWith("io.jenkins.plugins.batchcontrol."); c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) {
                    out.putIfAbsent(f.getName(), f);
                }
            }
        }
        return out;
    }

    private static boolean takesEntity(Method m) {
        for (Class<?> p : m.getParameterTypes()) {
            if (ENTITIES.contains(p)) {
                return true;
            }
        }
        return false;
    }

    private static String signature(Method m) {
        List<String> params = new ArrayList<>();
        for (Class<?> p : m.getParameterTypes()) {
            params.add(p.getSimpleName());
        }
        return m.getName() + "(" + String.join(", ", params) + ")";
    }
}
