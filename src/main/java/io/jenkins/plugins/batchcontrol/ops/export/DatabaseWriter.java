package io.jenkins.plugins.batchcontrol.ops.export;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import io.jenkins.plugins.batchcontrol.model.ActivationRequest;
import io.jenkins.plugins.batchcontrol.model.ActivationState;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.Grant;
import io.jenkins.plugins.batchcontrol.model.GrantRequest;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.ops.ExportBridge;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;

/**
 * D-89: applies batches to the tables of docs/DESIGN-RECORD-EXPORT.md section 11, one transaction
 * per batch (the commit is the acknowledgement). This class holds what every database kind shares
 * (design section 11a): which rows an event becomes under the mapping rules, the value of each
 * column, U+0000 as U+FFFD, the connection and its failures. The SQL itself is the target's
 * {@link SqlDialect}: {@link PostgresDialect} or {@link MysqlDialect}. At connect the table version
 * is checked: missing tables are created (when the role may), a version newer than this plugin knows
 * stops the target.
 *
 * <p>PostgreSQL {@code text} and {@code jsonb} cannot hold U+0000 (security-42 S-42-01). Every value
 * bound, every array element and every JSON text has it replaced by U+FFFD first
 * ({@link #storable(Object)}), so one such character in a record already on disk never stops the
 * target; MySQL and MariaDB get the same values, so both kinds hold the same rows. The event id is
 * left alone, so a resend is still a duplicate.
 */
final class DatabaseWriter implements BatchWriter {

    private static final Logger LOGGER = Logger.getLogger(DatabaseWriter.class.getName());

    /** The table version this plugin writes. */
    static final int KNOWN_VERSION = 1;

    static final String CANNOT_CONNECT = "cannot connect";
    static final String NO_CREDENTIAL = "credential not found";
    static final String NOT_USERNAME_PASSWORD = "not a Username with password credential";

    static final Set<String> TIME_COLUMNS = Set.of("created_at", "decided_at", "queued_at", "executed_at",
            "granted_at", "expires_at", "revoked_at", "activated_at", "deactivated_at", "run_started_at", "started_at",
            "appended_at", "at");
    static final Set<String> JSON_COLUMNS = Set.of("parameters", "approver_changes");
    static final Set<String> ARRAY_COLUMNS = Set.of("approvers", "actions", "created_items", "changed_items",
            "rerun_request_ids");
    static final Set<String> INT_COLUMNS = Set.of("build_number", "duration_minutes");
    static final Set<String> LONG_COLUMNS = Set.of("duration_ms");
    static final Set<String> BOOLEAN_COLUMNS = Set.of("self_approved", "activated", "has_diff", "diff_truncated");

    /** A current table: its name, its key column, its model class. */
    record Current(String table, String key, Class<?> type) {
    }

    /** A {@code bc_request_transition} row (rule 3). */
    record RequestTransition(@CheckForNull String eventId, String kind, @CheckForNull String requestId,
                             @CheckForNull Object from, String to, @CheckForNull Object actor, @CheckForNull Object at,
                             boolean recovered) {
    }

    /** A {@code bc_incident_transition} row (rule 3): status and time are set. */
    record IncidentTransition(Object status, @CheckForNull Object by, Object at, @CheckForNull Object comment) {
    }

    private static final Map<String, Current> CURRENT = current();

    private static Map<String, Current> current() {
        Map<String, Current> m = new LinkedHashMap<>();
        m.put("runRequest", new Current("bc_run_request", "id", RunRequest.class));
        m.put("grantRequest", new Current("bc_grant_request", "id", GrantRequest.class));
        m.put("activationRequest", new Current("bc_activation_request", "id", ActivationRequest.class));
        m.put("grant", new Current("bc_grant", "id", Grant.class));
        m.put("activationState", new Current("bc_activation_state", "job_full_name", ActivationState.class));
        m.put("incident", new Current("bc_incident", "id", Incident.class));
        return m;
    }

    private static final Map<String, String> REQUEST_KIND = Map.of("runRequest", "RUN", "grantRequest", "GRANT",
            "activationRequest", "ACTIVATION");

    /** U+0000: PostgreSQL {@code text} and {@code jsonb} cannot hold it (security-42 S-42-01). */
    private static final char NUL = (char) 0;

    /** U+FFFD, the replacement character U+0000 becomes. */
    private static final char REPLACEMENT = '�';

    private final String targetName;
    private final SqlDialect dialect;
    @CheckForNull
    private Connection connection;

    DatabaseWriter(String targetName, SqlDialect dialect) {
        this.targetName = targetName;
        this.dialect = dialect;
    }

    // ------------------------------------------------------------------ connecting

    /** A refusal that stops the target until the tables change (a newer version). */
    static final class VersionProblem extends Exception {
        private static final long serialVersionUID = 1L;

        VersionProblem(String message) {
            super(message, null, false, false);
        }
    }

    /** A credential or driver problem, with a fixed text. */
    static final class SetupProblem extends Exception {
        private static final long serialVersionUID = 1L;

        SetupProblem(String message) {
            super(message, null, false, false);
        }
    }

    /** The Username with password credential {@code credentialsId} names, or a {@link SetupProblem} with a fixed text. */
    static StandardUsernamePasswordCredentials credentials(@CheckForNull String credentialsId) throws SetupProblem {
        String id = Util.fixEmptyAndTrim(credentialsId);
        StandardCredentials found = id == null ? null : ExportBridge.find(id);
        if (found == null) {
            throw new SetupProblem(NO_CREDENTIAL);
        }
        if (!(found instanceof StandardUsernamePasswordCredentials)) {
            throw new SetupProblem(NOT_USERNAME_PASSWORD);
        }
        return (StandardUsernamePasswordCredentials) found;
    }

    /** {@code tables are version 2; this plugin knows 1}. */
    static String newerVersion(int version) {
        return "tables are version " + version + "; this plugin knows " + KNOWN_VERSION;
    }

    private Connection connection() throws SQLException, SetupProblem, VersionProblem {
        Connection c = connection;
        if (c != null) {
            return c;
        }
        c = dialect.open();
        try {
            int version = dialect.version(c);
            if (version > KNOWN_VERSION) {
                throw new VersionProblem(newerVersion(version));
            }
            if (version < KNOWN_VERSION) {
                dialect.migrate(c, version);
            }
        } catch (SQLException | SetupProblem | VersionProblem | RuntimeException e) {
            closeQuietly(c);
            throw e;
        }
        connection = c;
        return c;
    }

    // ------------------------------------------------------------------ delivering

    @Override
    public Result deliver(List<Map<String, Object>> events) {
        if (!dialect.driverAvailable()) {
            // Retried on the backoff: the driver's plugin may be installed meanwhile.
            return Result.failed(dialect.noDriver());
        }
        try {
            Connection c = connection();
            c.setAutoCommit(false);
            try {
                apply(c, events);
                c.commit();
                return Result.OK;
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(c);
                throw e;
            }
        } catch (VersionProblem e) {
            close();
            // Design section 7 (SG-D89-06): a newer table version stops the target; it stays
            // stopped until Retry now, a configuration save or a restart.
            return Result.stopped(e.getMessage(), ExportStatus.StopReason.NEWER_TABLES);
        } catch (SetupProblem e) {
            close();
            return Result.failed(e.getMessage());
        } catch (SQLException e) {
            close();
            String failure = dialect.describe(e);
            LOGGER.log(Level.FINE, "Record export target {0}: {1}", new Object[] {targetName, failure});
            return Result.failed(failure);
        } catch (RuntimeException e) {
            close();
            LOGGER.log(Level.FINE, "Record export target {0}: {1}", new Object[] {targetName, e.getClass().getName()});
            return Result.failed(CANNOT_CONNECT);
        }
    }

    /** {@code SQL state 08001}, or {@code cannot connect} when the driver names no state. */
    static String describe(SQLException e) {
        String state = e.getSQLState();
        return state == null || state.isEmpty() ? CANNOT_CONNECT : "SQL state " + state;
    }

    private void apply(Connection c, List<Map<String, Object>> events) throws SQLException {
        Jenkins jenkins = Jenkins.get();
        String instance = jenkins.getLegacyInstanceId();
        Instant now = BatchClock.now();
        dialect.source(c, instance, jenkins.getRootUrl(), now);
        for (Map<String, Object> event : events) {
            Map<String, Object> e = map(storable(event));
            if (!dialect.insertEvent(c, instance, e, now)) {
                continue; // rule 1: a duplicate changes nothing
            }
            String entity = text(e.get("entity"));
            String op = text(e.get("op"));
            Map<String, Object> data = map(e.get("data"));
            if ("runRecord".equals(entity)) {
                // e2e-24 F-2: a job created again reuses its run ids, so a run row is keyed by its event.
                insertHistory(c, "bc_run", "event_id", RunRecord.class, instance, data, e, Map.of());
            } else if ("changeRecord".equals(entity)) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("has_diff", Boolean.TRUE.equals(data.get("hasDiff")));
                extra.put("diff", data.get("diff"));
                extra.put("diff_truncated", Boolean.TRUE.equals(data.get("diffTruncated")));
                insertHistory(c, "bc_change", "change_id", ChangeRecord.class, instance, data, e, extra);
            } else if (CURRENT.containsKey(entity)) {
                Current table = CURRENT.get(entity);
                if ("DELETE".equals(op)) {
                    dialect.markDeleted(c, table, instance, text(e.get("key")), text(e.get("eventId")), e.get("at"));
                } else {
                    upsertCurrent(c, table, instance, data, e);
                }
                if (REQUEST_KIND.containsKey(entity)) {
                    insertRequestTransition(c, instance, entity, data, e);
                }
                if ("incident".equals(entity)) {
                    insertIncidentTransitions(c, instance, text(e.get("key")), data);
                }
            }
        }
    }

    /** Column to {@code data} key of a model class. */
    private static Map<String, String> columns(Class<?> type) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> f : ExportFields.of(type).entrySet()) {
            String column = f.getValue();
            if (column == null || "transitions".equals(column) || "diff".equals(column)) {
                continue;
            }
            if ("scope_full_name".equals(column)) {
                out.put("scope_type", f.getKey());
            }
            out.put(column, ExportFields.dataKey(f.getKey(), column));
        }
        return out;
    }

    // ------------------------------------------------------------------ rows

    /** Rule 2: a history row of {@code type}, with {@code extra} columns, keyed by {@code (instance_id, key)}. */
    private void insertHistory(Connection c, String table, String key, Class<?> type, String instance,
                               Map<String, Object> data, Map<String, Object> e, Map<String, Object> extra) throws SQLException {
        Map<String, String> cols = columns(type);
        List<String> names = new ArrayList<>(cols.keySet());
        names.addAll(extra.keySet());
        names.add("event_id");
        List<Object> values = new ArrayList<>(names.size());
        for (String n : names) {
            if (extra.containsKey(n)) {
                values.add(extra.get(n));
            } else if ("event_id".equals(n)) {
                values.add(e.get("eventId"));
            } else {
                values.add(value(n, cols.get(n), data));
            }
        }
        dialect.insertHistory(c, table, key, instance, names, values);
    }

    /** Rule 3 for a current table, and rule 4's old key of a rename or move. */
    private void upsertCurrent(Connection c, Current table, String instance, Map<String, Object> data, Map<String, Object> e)
            throws SQLException {
        Map<String, String> cols = columns(table.type());
        List<String> names = new ArrayList<>(cols.keySet());
        names.remove(table.key());
        boolean activation = "bc_activation_state".equals(table.table());
        Object previousKey = activation ? e.get("previousKey") : null;
        if (activation) {
            names.add("previous_key");
        }
        List<Object> values = new ArrayList<>(names.size());
        for (String n : names) {
            values.add("previous_key".equals(n) ? previousKey : value(n, cols.get(n), data));
        }
        dialect.upsertCurrent(c, table, instance, text(e.get("key")), names, values, text(e.get("eventId")), e.get("at"));
        if (previousKey instanceof String && !previousKey.equals(e.get("key"))) {
            // Rule 4: the old key of a rename or move keeps its row, marked deleted.
            dialect.markRenamed(c, table, instance, (String) previousKey, e.get("at"));
        }
    }

    private void insertRequestTransition(Connection c, String instance, String entity, Map<String, Object> data,
                                         Map<String, Object> e) throws SQLException {
        Map<String, Object> transition = map(e.get("transition"));
        Object to = transition.get("to");
        Object from = transition.get("from");
        if (!(to instanceof String) || to.equals(from)) {
            return;
        }
        Object actor = null;
        if (from == null && "PENDING".equals(to)) {
            actor = data.get("requester");
        } else if ("APPROVED".equals(to) || "REJECTED".equals(to) || "CANCELLED".equals(to)) {
            actor = data.get("decidedBy");
        }
        dialect.insertRequestTransition(c, instance, new RequestTransition(text(e.get("eventId")), REQUEST_KIND.get(entity),
                text(e.get("key")), from, (String) to, actor, e.get("at"), Boolean.TRUE.equals(e.get("recovered"))));
    }

    private void insertIncidentTransitions(Connection c, String instance, String incidentId, Map<String, Object> data)
            throws SQLException {
        Object raw = data.get("transitions");
        if (!(raw instanceof List)) {
            return;
        }
        List<IncidentTransition> rows = new ArrayList<>();
        for (Object o : (List<?>) raw) {
            Map<String, Object> t = map(o);
            if (t.get("status") == null || t.get("at") == null) {
                continue;
            }
            rows.add(new IncidentTransition(t.get("status"), t.get("by"), t.get("at"), t.get("comment")));
        }
        dialect.insertIncidentTransitions(c, instance, incidentId, rows);
    }

    // ------------------------------------------------------------------ values

    @CheckForNull
    private static Object value(String column, String key, Map<String, Object> data) {
        Object v = data.get(key);
        switch (column) {
            case "scope_type":
                return map(v).get("type");
            case "scope_full_name":
                return map(v).get("fullName");
            case "item_kind":
                return v instanceof Map ? map(v).get("descriptorId") : v;
            case "log_tail":
                if (v instanceof List) {
                    List<String> lines = new ArrayList<>();
                    for (Object line : (List<?>) v) {
                        lines.add(String.valueOf(line));
                    }
                    return String.join("\n", lines);
                }
                return v;
            default:
                return v;
        }
    }

    // ------------------------------------------------------------------ identifiers
    //
    // A dialect builds its statements from the plugin's own identifiers only: the fixed table and
    // column names of section 11 (ExportFields and the Current tables), each checked again by
    // identifier(). Every value is a bound parameter.

    static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    /** One of the plugin's table or column names; anything else is refused. */
    static String identifier(String name) {
        if (name == null || !IDENTIFIER.matcher(name).matches()) {
            throw new IllegalStateException("Not a table or column name of the record export tables");
        }
        return name;
    }

    // ------------------------------------------------------------------ shared value helpers

    static void setText(PreparedStatement ps, int i, @CheckForNull Object v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.VARCHAR);
        } else {
            ps.setString(i, storable(String.valueOf(v)));
        }
    }

    /** {@code text} with every U+0000 replaced by U+FFFD (S-42-01). */
    static String storable(String text) {
        return text.indexOf(NUL) < 0 ? text : text.replace(NUL, REPLACEMENT);
    }

    /**
     * A copy of a JSON value (a map, list, string, number, boolean or {@code null}) whose strings,
     * keys included, have every U+0000 replaced by U+FFFD (S-42-01). Other values are kept as they
     * are; maps keep their key order.
     */
    @CheckForNull
    static Object storable(@CheckForNull Object v) {
        if (v instanceof String) {
            return storable((String) v);
        }
        if (v instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) v).entrySet()) {
                out.put(storable(String.valueOf(entry.getKey())), storable(entry.getValue()));
            }
            return out;
        }
        if (v instanceof List) {
            List<Object> out = new ArrayList<>(((List<?>) v).size());
            for (Object element : (List<?>) v) {
                out.add(storable(element));
            }
            return out;
        }
        return v;
    }

    /** An instant of an event value: an {@link Instant}, or its ISO-8601 text; {@code null} otherwise. */
    @CheckForNull
    static Instant instant(@CheckForNull Object v) {
        if (v instanceof Instant) {
            return (Instant) v;
        }
        if (v instanceof String) {
            return Instant.parse((String) v);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(@CheckForNull Object v) {
        return v instanceof Map ? (Map<String, Object>) v : Map.of();
    }

    @CheckForNull
    static String text(@CheckForNull Object v) {
        return v == null ? null : String.valueOf(v);
    }

    // ------------------------------------------------------------------ Test connection

    /** The history tables of design section 11: rows are only ever inserted. */
    static final List<String> HISTORY_TABLES = List.of("bc_run", "bc_change", "bc_request_transition", "bc_incident_transition");

    /** The tables whose rows are updated in place: the current tables of design section 11 and {@code bc_source}. */
    static final List<String> UPDATED_TABLES = List.of("bc_run_request", "bc_grant_request", "bc_activation_request", "bc_grant",
            "bc_activation_state", "bc_incident", "bc_source");

    /** Every table of version {@value #KNOWN_VERSION}. */
    static final List<String> ALL_TABLES = allTables();

    private static List<String> allTables() {
        List<String> all = new ArrayList<>();
        all.add("bc_schema_version");
        all.add("bc_event");
        all.addAll(HISTORY_TABLES);
        all.addAll(UPDATED_TABLES);
        return List.copyOf(all);
    }

    /** Adds {@code table} under {@code right} when {@code applies}. */
    static void note(Map<String, List<String>> rights, String right, String table, boolean applies) {
        if (applies) {
            rights.computeIfAbsent(right, k -> new ArrayList<>()).add(table);
        }
    }

    /** {@code DELETE on bc_run, bc_grant; UPDATE on bc_event}. */
    static String rightsText(Map<String, List<String>> rights) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, List<String>> r : rights.entrySet()) {
            parts.add(r.getKey() + " on " + String.join(", ", r.getValue()));
        }
        return String.join("; ", parts);
    }

    // ------------------------------------------------------------------ closing

    static void rollbackQuietly(Connection c) {
        try {
            c.rollback();
        } catch (SQLException | RuntimeException e) {
            LOGGER.log(Level.FINEST, "Rollback failed: {0}", e.getClass().getName());
        }
    }

    static void closeQuietly(@CheckForNull Connection c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (SQLException | RuntimeException e) {
            LOGGER.log(Level.FINEST, "Close failed: {0}", e.getClass().getName());
        }
    }

    @Override
    public void close() {
        Connection c = connection;
        connection = null;
        closeQuietly(c);
    }
}
