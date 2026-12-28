package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import io.jenkins.plugins.batchcontrol.model.ActivationRequest;
import io.jenkins.plugins.batchcontrol.model.ActivationState;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Grant;
import io.jenkins.plugins.batchcontrol.model.GrantRequest;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.store.ExportJson;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntSupplier;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: the one table of every field of the exported model classes (docs/DESIGN-RECORD-EXPORT.md
 * section 11, "Exported and internal fields"), and the conversion of a record or entity into the
 * {@code data} of an event (section 6).
 *
 * <p>{@link #of(Class)} maps each non-static field to the SQL column of its table (section 11), or
 * to {@code null} for a field the plugin keeps for its own bookkeeping, which is never exported. A
 * test enumerates the model fields by reflection and fails on one missing here, so a new field is
 * never exported (or left out) by accident.
 *
 * <p>The keys of {@code data} are the model's names: the field name, except that a time kept as
 * epoch milliseconds ({@code createdAtMillis}) is exported under the name of its column in camel
 * case ({@code createdAt}) as an ISO-8601 instant. Three fields do not land in a column of their own
 * table: an incident's {@code transitions} become rows of {@code bc_incident_transition}, and the
 * {@code scope} of a grant or grant request fills both {@code scope_type} and
 * {@code scope_full_name}. No field holds a typed parameter value (those are in the separate values
 * file, D-74, which is never exported).
 */
@Restricted(NoExternalUse.class)
public final class ExportFields {

    private static final Map<Class<?>, Map<String, String>> TABLES = tables();

    private ExportFields() {
    }

    private static Map<Class<?>, Map<String, String>> tables() {
        Map<Class<?>, Map<String, String>> t = new LinkedHashMap<>();
        t.put(RunRecord.class, table(
                "runId", "run_id",
                "jobFullName", "job_full_name",
                "number", "build_number",
                "causeType", "cause_type",
                "result", "result",
                "startedAt", "started_at",
                "durationMs", "duration_ms",
                "user", "started_by",
                "parameters", "parameters",
                "abortedBy", "aborted_by",
                "runRequestId", "run_request_id",
                "appendedAt", "appended_at"));
        t.put(ChangeRecord.class, table(
                "id", "change_id",
                "type", "change_type",
                "target", "target",
                "user", "changed_by",
                "at", "at",
                "grantId", "grant_id",
                "diff", "diff",
                "detail", "detail"));
        t.put(RunRequest.class, table(
                "id", "id",
                "jobFullName", "job_full_name",
                "parameters", "parameters",
                "reason", "reason",
                "requester", "requester",
                "approvers", "approvers",
                "decidedBy", "decided_by",
                "expiringNotified", null,
                "status", "status",
                "createdAtMillis", "created_at",
                "decidedAtMillis", "decided_at",
                "decisionComment", "decision_comment",
                "selfApproved", "self_approved",
                "approverChanges", "approver_changes",
                "incidentId", "incident_id",
                "executedRunId", "executed_run_id",
                "executedAtMillis", "executed_at",
                "queuedAtMillis", "queued_at",
                "expiryBaseMillis", null,
                "invalidationReason", "invalidation_reason",
                "queueCancelledAtMillis", null));
        t.put(GrantRequest.class, table(
                "id", "id",
                "scope", "scope_full_name",
                "itemKind", "item_kind",
                "actions", "actions",
                "durationMinutes", "duration_minutes",
                "reason", "reason",
                "requester", "requester",
                "approvers", "approvers",
                "decidedBy", "decided_by",
                "selfApproved", "self_approved",
                "createNamePattern", "create_name_pattern",
                "approverChanges", "approver_changes",
                "expiringNotified", null,
                "status", "status",
                "createdAtMillis", "created_at",
                "decidedAtMillis", "decided_at",
                "decisionComment", "decision_comment"));
        t.put(ActivationRequest.class, table(
                "id", "id",
                "jobFullName", "job_full_name",
                "action", "action",
                "reason", "reason",
                "requester", "requester",
                "approvers", "approvers",
                "decidedBy", "decided_by",
                "selfApproved", "self_approved",
                "approverChanges", "approver_changes",
                "expiringNotified", null,
                "status", "status",
                "createdAtMillis", "created_at",
                "decidedAtMillis", "decided_at",
                "decisionComment", "decision_comment"));
        t.put(Grant.class, table(
                "id", "id",
                "grantRequestId", "grant_request_id",
                "user", "holder",
                "scope", "scope_full_name",
                "itemKind", "item_kind",
                "actions", "actions",
                "grantedAtMillis", "granted_at",
                "expiresAtMillis", "expires_at",
                "revokedAtMillis", "revoked_at",
                "revokedBy", "revoked_by",
                "revokedReason", "revoked_reason",
                "createdItems", "created_items",
                "createNamePattern", "create_name_pattern",
                "changedItems", "changed_items",
                "expiringNotified", null,
                "compiledPattern", null));
        t.put(ActivationState.class, table(
                "jobFullName", "job_full_name",
                "activated", "activated",
                "activatedBy", "activated_by",
                "activatedAtMillis", "activated_at",
                "requestId", "request_id",
                "deactivatedBy", "deactivated_by",
                "deactivatedAtMillis", "deactivated_at",
                "itemIdentity", null));
        t.put(Incident.class, table(
                "id", "id",
                "runId", "run_id",
                "jobFullName", "job_full_name",
                "result", "result",
                "status", "status",
                "transitions", "transitions",
                "logTail", "log_tail",
                "rerunRequestIds", "rerun_request_ids",
                "resolvedByRunId", "resolved_by_run_id",
                "parameters", "parameters",
                "createdAtMillis", "created_at",
                "runTimestampMillis", "run_started_at"));
        return Collections.unmodifiableMap(t);
    }

    private static Map<String, String> table(String... pairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(m);
    }

    /**
     * Every non-static field of {@code modelClass}: field name to SQL column, or to {@code null} for
     * an internal field. Empty for a class that is not exported.
     */
    public static Map<String, String> of(Class<?> modelClass) {
        Map<String, String> table = TABLES.get(modelClass);
        return table == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(table));
    }

    /** The {@code data} key of a field: its name, or for a time kept in milliseconds the camel case of its column. */
    static String dataKey(String field, String column) {
        if (field.endsWith("Millis") && column != null) {
            return camel(column);
        }
        return field;
    }

    /** {@code created_at} to {@code createdAt}. */
    static String camel(String column) {
        StringBuilder b = new StringBuilder();
        boolean upper = false;
        for (char c : column.toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                b.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ the data of an event

    /**
     * The {@code data} of an event (docs/DESIGN-RECORD-EXPORT.md section 6): the exported fields of
     * a record or entity in table order, under their {@code data} names. Everything the plugin
     * stores is already masked text (D-72), so nothing is masked here. A change record's diff is
     * left out (it is added per target, with {@code hasDiff}); an incident's console tail is
     * included and dropped per target.
     *
     * @throws IllegalArgumentException for a class that is not exported
     */
    public static Map<String, Object> data(Object entity) {
        Map<String, String> table = TABLES.get(entity.getClass());
        if (table == null) {
            throw new IllegalArgumentException("Not an exported class: " + entity.getClass().getName());
        }
        boolean change = entity instanceof ChangeRecord;
        Map<String, Object> data = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : table.entrySet()) {
            if (e.getValue() == null || (change && "diff".equals(e.getKey()))) {
                continue;
            }
            Object raw = read(entity, e.getKey());
            data.put(dataKey(e.getKey(), e.getValue()), convert(e.getKey(), raw));
        }
        return data;
    }

    private static Object read(Object target, String fieldName) {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true); // the plugin's own model class
                return f.get(target);
            } catch (NoSuchFieldException e) {
                // look in the superclass
            } catch (IllegalAccessException | RuntimeException e) {
                throw new IllegalStateException("Cannot read " + target.getClass().getSimpleName() + "." + fieldName, e);
            }
        }
        throw new IllegalStateException("No field " + fieldName + " in " + target.getClass().getName());
    }

    /** A field value as JSON: times as ISO instants, enums by name, collections and nested model objects as lists and maps. */
    @CheckForNull
    private static Object convert(String fieldName, @CheckForNull Object raw) {
        if (fieldName.endsWith("Millis")) {
            return raw instanceof Number ? iso(((Number) raw).longValue()) : null;
        }
        return value(raw);
    }

    @CheckForNull
    private static Object value(@CheckForNull Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String || raw instanceof Boolean) {
            return raw;
        }
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof Instant) {
            return ((Instant) raw).toString();
        }
        if (raw instanceof Enum) {
            return ((Enum<?>) raw).name();
        }
        if (raw instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                out.put(String.valueOf(e.getKey()), value(e.getValue()));
            }
            return out;
        }
        if (raw instanceof Collection) {
            List<Object> out = new ArrayList<>();
            for (Object element : (Collection<?>) raw) {
                out.add(value(element));
            }
            return out;
        }
        if (raw.getClass().getName().startsWith("io.jenkins.plugins.batchcontrol.model.")) {
            return nested(raw);
        }
        return raw.toString();
    }

    /** A nested model value (an approver change, an incident transition, an item kind, a scope) as a map. */
    private static Map<String, Object> nested(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Field f : raw.getClass().getDeclaredFields()) {
            int mod = f.getModifiers();
            if (Modifier.isStatic(mod) || Modifier.isTransient(mod) || f.isSynthetic()) {
                continue;
            }
            String name = f.getName();
            Object v = read(raw, name);
            if (name.endsWith("Millis")) {
                out.put(name.substring(0, name.length() - "Millis".length()), v instanceof Number ? iso(((Number) v).longValue()) : null);
            } else {
                out.put(name, value(v));
            }
        }
        return out;
    }

    static String iso(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).toString();
    }

    // ------------------------------------------------------------------ the console tail (design section 6 "Size")

    /** An incident's console tail in {@code data}. */
    public static final String LOG_TAIL = "logTail";

    /** Set to {@code true} in {@code data} when the console tail was cut to fit 1 MiB (contract section 11). */
    public static final String LOG_TAIL_TRUNCATED = "logTailTruncated";

    /** Leaves out the console tail of {@code data} for a target without console tails, and the mark that it was cut. */
    public static void dropLogTail(Map<String, Object> data) {
        data.remove(LOG_TAIL);
        data.remove(LOG_TAIL_TRUNCATED);
    }

    /**
     * Cuts the console tail of {@code data} until {@code size} (the bytes of the JSON that holds
     * {@code data}) is at most {@code limit}, and sets {@code logTailTruncated: true} when it cut
     * anything (docs/DESIGN-RECORD-EXPORT.md section 6 "Size"). Whole lines go first, from the
     * start, so the end of the console is kept; a single line still too long loses its start too.
     * Returns whether it cut.
     */
    public static boolean fitLogTail(Map<String, Object> data, int limit, IntSupplier size) {
        int total = size.getAsInt();
        if (total <= limit || !(data.get(LOG_TAIL) instanceof List)) {
            return false;
        }
        List<String> lines = new ArrayList<>();
        for (Object line : (List<?>) data.get(LOG_TAIL)) {
            lines.add(String.valueOf(line));
        }
        if (lines.isEmpty()) {
            return false; // nothing to cut: something else makes it too large
        }
        int first = 0;
        boolean cut = false;
        while (total > limit) {
            int over = total - limit;
            int removed = 0;
            while (removed < over && lines.size() - first > 1) {
                removed += jsonBytes(lines.get(first)) + 1;
                first++;
            }
            if (removed < over && lines.size() - first == 1) {
                String last = lines.get(first);
                int bytes = jsonBytes(last);
                int keepBytes = Math.max(0, bytes - (over - removed) - 64);
                lines.set(first, endOf(last, bytes == 0 ? 0 : (int) ((long) last.length() * keepBytes / bytes)));
            }
            data.put(LOG_TAIL, new ArrayList<>(lines.subList(first, lines.size())));
            data.put(LOG_TAIL_TRUNCATED, Boolean.TRUE);
            cut = true;
            int now = size.getAsInt();
            if (now >= total) {
                break; // nothing left to cut
            }
            total = now;
        }
        return cut;
    }

    /** The bytes {@code text} takes as a JSON string. */
    private static int jsonBytes(String text) {
        return ExportJson.write(text).getBytes(StandardCharsets.UTF_8).length;
    }

    /** The last {@code chars} characters of {@code text}, never starting inside a surrogate pair. */
    private static String endOf(String text, int chars) {
        if (chars <= 0) {
            return "";
        }
        int start = text.length() - Math.min(chars, text.length());
        if (start > 0 && start < text.length() && Character.isLowSurrogate(text.charAt(start))) {
            start++;
        }
        return text.substring(start);
    }

    /** The entity name of an exported model class, as events name it ({@code runRequest}). */
    public static String entityName(Class<?> modelClass) {
        String simple = modelClass.getSimpleName();
        return simple.substring(0, 1).toLowerCase(Locale.ROOT) + simple.substring(1);
    }
}
