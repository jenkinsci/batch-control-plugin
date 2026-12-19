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
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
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
 * T-14-02 and T-14-03 (note 408). Unit rows: no Jenkins.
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

    /** A snake-case SQL identifier (design section 11: "every column is the snake-case name of the exported field"). */
    static final Pattern COLUMN = Pattern.compile("[a-z][a-z0-9_]*");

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
     * T-14-03 (design section 11; SPEC item 3): {@code ExportFields.of(c)} has exactly one entry per
     * non-static field of each of the eight model classes (fields inherited from a model superclass
     * included); a value is null (internal) or a snake-case column; no two fields name the same
     * column; a field typed with {@code ParameterValue} (typed values, D-72/D-74) and
     * {@code expiringNotified} (named internal by the design) are internal. The SPEC item 3 fields
     * map to the columns design section 11 lists for their table (for example {@code RunRecord.number}
     * to {@code build_number}, {@code RunRecord.user} to {@code started_by}, {@code ChangeRecord.id}
     * to {@code change_id}, {@code Grant.user} to {@code holder}). Guard: every class has at least
     * one exported field and the pinned fields exist (premise).
     */
    @Test
    public void t_14_03_everyModelFieldIsClassified() {
        Map<Class<?>, Map<String, String>> pinned = pinnedColumns();
        for (Map.Entry<Class<?>, Map<String, String>> entry : pinned.entrySet()) {
            Class<?> model = entry.getKey();
            Map<String, Field> fields = instanceFields(model);
            for (String name : entry.getValue().keySet()) {
                assertTrue(fields.containsKey(name), "premise (SPEC 3): " + model.getSimpleName() + " has the field " + name
                        + "; fields: " + fields.keySet());
            }
            Map<String, String> table = ExportFields.of(model);
            assertNotNull(table, "ExportFields.of(" + model.getSimpleName() + ") must not be null");
            assertEquals(new TreeSet<>(fields.keySet()), new TreeSet<>(table.keySet()),
                    model.getSimpleName() + ": every non-static field must be classified, and nothing else");

            Map<String, String> byColumn = new HashMap<>();
            for (Map.Entry<String, String> f : table.entrySet()) {
                String column = f.getValue();
                if (column == null) {
                    continue;
                }
                assertTrue(COLUMN.matcher(column).matches(), model.getSimpleName() + "." + f.getKey() + " maps to '" + column
                        + "', which is not a snake-case column");
                String other = byColumn.put(column, f.getKey());
                assertNull(other, model.getSimpleName() + ": fields " + other + " and " + f.getKey() + " both map to " + column);
            }
            assertFalse(byColumn.isEmpty(), "guard: " + model.getSimpleName() + " exports at least one field");

            for (Field field : fields.values()) {
                if (field.getGenericType().getTypeName().contains("ParameterValue")) {
                    assertNull(table.get(field.getName()), model.getSimpleName() + "." + field.getName()
                            + " holds typed parameter values, which are never exported (D-72, design section 3)");
                }
            }
            if (fields.containsKey("expiringNotified")) {
                assertNull(table.get("expiringNotified"), model.getSimpleName() + ".expiringNotified is internal (design section 11)");
            }
            for (Map.Entry<String, String> p : entry.getValue().entrySet()) {
                assertEquals(p.getValue(), table.get(p.getKey()), model.getSimpleName() + "." + p.getKey()
                        + " must map to the column design section 11 lists");
            }
        }
    }

    /**
     * The SPEC item 3 fields of each model class and the column design section 11 gives them.
     * ActivationState is pinned by the fields ARCHITECTURE section 5 lists for its file.
     */
    private static Map<Class<?>, Map<String, String>> pinnedColumns() {
        Map<Class<?>, Map<String, String>> out = new LinkedHashMap<>();
        out.put(RunRecord.class, columns("runId=run_id", "jobFullName=job_full_name", "number=build_number",
                "causeType=cause_type", "user=started_by", "parameters=parameters", "result=result", "startedAt=started_at",
                "durationMs=duration_ms", "abortedBy=aborted_by", "runRequestId=run_request_id"));
        out.put(ChangeRecord.class, columns("id=change_id", "type=change_type", "target=target", "user=changed_by", "at=at",
                "grantId=grant_id", "detail=detail"));
        out.put(RunRequest.class, columns("id=id", "jobFullName=job_full_name", "parameters=parameters", "reason=reason",
                "requester=requester", "approvers=approvers", "decidedBy=decided_by", "status=status", "createdAt=created_at",
                "decidedAt=decided_at", "decisionComment=decision_comment", "selfApproved=self_approved",
                "approverChanges=approver_changes", "incidentId=incident_id", "executedRunId=executed_run_id"));
        out.put(GrantRequest.class, columns("id=id", "itemKind=item_kind", "actions=actions", "durationMinutes=duration_minutes",
                "reason=reason", "requester=requester", "approvers=approvers", "decidedBy=decided_by",
                "createNamePattern=create_name_pattern", "status=status", "createdAt=created_at", "decidedAt=decided_at",
                "decisionComment=decision_comment", "approverChanges=approver_changes"));
        out.put(ActivationRequest.class, columns("id=id", "jobFullName=job_full_name", "action=action", "reason=reason",
                "requester=requester", "approvers=approvers", "decidedBy=decided_by", "status=status", "createdAt=created_at",
                "decidedAt=decided_at", "decisionComment=decision_comment", "approverChanges=approver_changes"));
        out.put(Grant.class, columns("id=id", "grantRequestId=grant_request_id", "user=holder", "itemKind=item_kind", "actions=actions",
                "grantedAt=granted_at", "expiresAt=expires_at", "revokedAt=revoked_at", "revokedBy=revoked_by",
                "revokedReason=revoked_reason"));
        out.put(ActivationState.class, columns("activated=activated", "activatedBy=activated_by", "activatedAt=activated_at",
                "requestId=request_id", "deactivatedBy=deactivated_by", "deactivatedAt=deactivated_at"));
        out.put(Incident.class, columns("id=id", "runId=run_id", "jobFullName=job_full_name", "result=result", "status=status",
                "logTail=log_tail", "rerunRequestIds=rerun_request_ids", "resolvedByRunId=resolved_by_run_id"));
        return out;
    }

    private static Map<String, String> columns(String... pairs) {
        Map<String, String> out = new TreeMap<>();
        for (String p : pairs) {
            String[] kv = p.split("=", 2);
            out.put(kv[0], kv[1]);
        }
        return out;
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
