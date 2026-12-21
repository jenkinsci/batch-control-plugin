package io.jenkins.plugins.batchcontrol.ops.export;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import hudson.util.FormValidation;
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
import io.jenkins.plugins.batchcontrol.store.ExportJson;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;

/**
 * D-89: applies batches to the tables of docs/DESIGN-RECORD-EXPORT.md section 11 in PostgreSQL,
 * one transaction per batch (the commit is the acknowledgement). Only prepared statements are
 * used; table names are fixed and the schema is a validated identifier, so no event value is ever
 * part of SQL text. At connect the table version is checked: missing tables are created (when the
 * role may), a version newer than this plugin knows stops the target.
 *
 * <p>The driver is reached only through {@link PostgresConnector}, after the PostgreSQL API plugin
 * was found. The connection properties are fixed keys set here; the password is never logged or
 * returned.
 *
 * <p>PostgreSQL {@code text} and {@code jsonb} cannot hold U+0000 (security-42 S-42-01). Every value
 * bound here, every array element and every JSON text has it replaced by U+FFFD first
 * ({@link #storable(Object)}), so one such character in a record already on disk never stops the
 * target. The event id is left alone, so a resend is still a duplicate.
 */
final class DatabaseWriter implements BatchWriter {

    private static final Logger LOGGER = Logger.getLogger(DatabaseWriter.class.getName());

    /** The table version this plugin writes. */
    static final int KNOWN_VERSION = 1;

    static final String NO_DRIVER = "the PostgreSQL API plugin is not installed";
    static final String CANNOT_CONNECT = "cannot connect";
    static final String NO_CREDENTIAL = "credential not found";
    static final String NOT_USERNAME_PASSWORD = "not a Username with password credential";
    static final String OLD_DRIVER = "the PostgreSQL driver cannot refuse a clear-text password (it needs 42.7.11 or later)";

    private static final Set<String> TIME_COLUMNS = Set.of("created_at", "decided_at", "queued_at", "executed_at",
            "granted_at", "expires_at", "revoked_at", "activated_at", "deactivated_at", "run_started_at", "started_at",
            "appended_at", "at");
    private static final Set<String> JSON_COLUMNS = Set.of("parameters", "approver_changes");
    private static final Set<String> ARRAY_COLUMNS = Set.of("approvers", "actions", "created_items", "changed_items",
            "rerun_request_ids");
    private static final Set<String> INT_COLUMNS = Set.of("build_number", "duration_minutes");
    private static final Set<String> LONG_COLUMNS = Set.of("duration_ms");
    private static final Set<String> BOOLEAN_COLUMNS = Set.of("self_approved", "activated", "has_diff", "diff_truncated");

    /** A current table: its name, its key column, its model class. */
    private record Current(String table, String key, Class<?> type) {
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
    private static final char REPLACEMENT = '\uFFFD';

    private final DatabaseExportTarget target;
    @CheckForNull
    private Connection connection;

    DatabaseWriter(DatabaseExportTarget target) {
        this.target = target;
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

    /** {@code "<schema>"}: the validated identifier, quoted. */
    static String quoted(String schema) {
        if (!DatabaseExportTarget.SCHEMA.matcher(schema).matches()) {
            throw new IllegalArgumentException("Invalid schema");
        }
        return "\"" + schema + "\"";
    }

    /**
     * The fixed {@code requireAuth} value (security-42 S-42-02; design section 8, "the plugin never
     * sends the password in clear text, whatever the mode"). pgjdbc 42.7.11 checks it as soon as the
     * server names its authentication method and before it answers, so a server (or a machine in
     * the middle, with {@code require} or {@code verify-ca}) that asks for the password in clear
     * text ({@code password}) gets a refusal (SQL state 08004) and never the password. GSSAPI and
     * SSPI are refused as well: they would log in with the controller's own Kerberos or Windows
     * identity, not with the configured credential. SCRAM, md5 and a trusted login are accepted.
     */
    static final String REQUIRE_AUTH = "!password,!gss,!sspi";

    /** No GSSAPI encryption is ever negotiated: TLS is the only transport encryption (design section 8). */
    static final String GSS_ENC_MODE = "disable";

    /**
     * Opens a connection with the fixed properties of the contract (section 2, "Driver rules"),
     * {@link #REQUIRE_AUTH} and {@link #GSS_ENC_MODE} among them. None of them comes from the user.
     */
    static Connection open(String host, int port, String database, TlsMode tls, @CheckForNull String credentialsId)
            throws SQLException, SetupProblem {
        String id = Util.fixEmptyAndTrim(credentialsId);
        StandardCredentials found = id == null ? null : ExportBridge.find(id);
        if (found == null) {
            throw new SetupProblem(NO_CREDENTIAL);
        }
        if (!(found instanceof StandardUsernamePasswordCredentials)) {
            throw new SetupProblem(NOT_USERNAME_PASSWORD);
        }
        StandardUsernamePasswordCredentials credentials = (StandardUsernamePasswordCredentials) found;
        if (!PostgresConnector.knows("requireAuth") || !PostgresConnector.knows("gssEncMode")) {
            // An older driver ignores a property it does not know, and would then send the password
            // to a server that asks for it in clear text: no connection is made at all.
            throw new SetupProblem(OLD_DRIVER);
        }
        Properties p = new Properties();
        p.setProperty("user", credentials.getUsername());
        p.setProperty("password", credentials.getPassword().getPlainText());
        p.setProperty("sslmode", tls.sslMode());
        if (tls.sslFactory() != null) {
            p.setProperty("sslfactory", tls.sslFactory());
        }
        p.setProperty("requireAuth", REQUIRE_AUTH);
        p.setProperty("gssEncMode", GSS_ENC_MODE);
        p.setProperty("connectTimeout", "10");
        p.setProperty("socketTimeout", "60");
        p.setProperty("ApplicationName", "Jenkins Batch Control");
        String h = host.trim();
        String hostPart = h.indexOf(':') >= 0 && !h.startsWith("[") ? "[" + h + "]" : h;
        String url = "jdbc:postgresql://" + hostPart + ":" + port + "/"
                + URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
        Connection c = PostgresConnector.connect(url, p);
        try (Statement s = c.createStatement()) {
            s.execute("SET statement_timeout = 30000");
        } catch (SQLException e) {
            closeQuietly(c);
            throw e;
        }
        return c;
    }

    /** The table version in the schema: 0 when there are no tables. */
    static int version(Connection c, String schema) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            ps.setString(1, quoted(schema) + ".bc_schema_version");
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !rs.getBoolean(1)) {
                    return 0;
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT max(version) FROM " + quoted(schema) + ".bc_schema_version");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /** {@code tables are version 2; this plugin knows 1}. */
    static String newerVersion(int version) {
        return "tables are version " + version + "; this plugin knows " + KNOWN_VERSION;
    }

    /** Creates or migrates the tables up to {@link #KNOWN_VERSION} in one transaction. */
    static void migrate(Connection c, String schema, int from) throws SQLException {
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            for (int v = from + 1; v <= KNOWN_VERSION; v++) {
                for (String sql : script(v, schema)) {
                    try (Statement s = c.createStatement()) {
                        s.execute(sql);
                    }
                }
            }
            c.commit();
        } catch (SQLException | RuntimeException e) {
            rollbackQuietly(c);
            throw e;
        } finally {
            c.setAutoCommit(auto);
        }
    }

    /** The statements of {@code V<version>__*.sql}, with the quoted schema in place of {@code ${schema}}. */
    static List<String> script(int version, String schema) {
        String resource = "/io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V" + version + "__tables.sql";
        String text;
        try (InputStream in = DatabaseWriter.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing " + resource);
            }
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + resource, e);
        }
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (!line.trim().startsWith("--")) {
                body.append(line).append('\n');
            }
        }
        List<String> statements = new ArrayList<>();
        for (String part : body.toString().replace("${schema}", quoted(schema)).split(";\\s*\n")) {
            if (!part.trim().isEmpty()) {
                statements.add(part.trim());
            }
        }
        return statements;
    }

    private Connection connection() throws SQLException, SetupProblem, VersionProblem {
        Connection c = connection;
        if (c != null) {
            return c;
        }
        c = open(target.getHost(), target.getPort(), target.getDatabase(), target.getTlsMode(), target.getCredentialsId());
        try {
            int version = version(c, target.getSchema());
            if (version > KNOWN_VERSION) {
                throw new VersionProblem(newerVersion(version));
            }
            if (version < KNOWN_VERSION) {
                migrate(c, target.getSchema(), version);
            }
        } catch (SQLException | VersionProblem | RuntimeException e) {
            closeQuietly(c);
            throw e;
        }
        connection = c;
        return c;
    }

    // ------------------------------------------------------------------ delivering

    @Override
    public Result deliver(List<Map<String, Object>> events) {
        if (!DatabaseExportTarget.isDriverAvailable()) {
            // Retried on the backoff: the PostgreSQL API plugin may be installed meanwhile.
            return Result.failed(NO_DRIVER);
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
            LOGGER.log(Level.FINE, "Record export target {0}: {1}", new Object[] {target.getName(), describe(e)});
            return Result.failed(describe(e));
        } catch (RuntimeException e) {
            close();
            LOGGER.log(Level.FINE, "Record export target {0}: {1}", new Object[] {target.getName(), e.getClass().getName()});
            return Result.failed(CANNOT_CONNECT);
        }
    }

    /** {@code SQL state 08001}, or {@code cannot connect} when the driver names no state. */
    static String describe(SQLException e) {
        String state = e.getSQLState();
        return state == null || state.isEmpty() ? CANNOT_CONNECT : "SQL state " + state;
    }

    private void apply(Connection c, List<Map<String, Object>> events) throws SQLException {
        String s = quoted(target.getSchema());
        Jenkins jenkins = Jenkins.get();
        String instance = jenkins.getLegacyInstanceId();
        Instant now = BatchClock.now();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + s + ".bc_source (instance_id, root_url, first_seen_at,"
                + " last_seen_at) VALUES (?, ?, ?, ?) ON CONFLICT (instance_id) DO UPDATE SET root_url = EXCLUDED.root_url,"
                + " last_seen_at = EXCLUDED.last_seen_at")) {
            ps.setString(1, instance);
            setText(ps, 2, jenkins.getRootUrl());
            ps.setObject(3, time(now));
            ps.setObject(4, time(now));
            ps.executeUpdate();
        }
        for (Map<String, Object> event : events) {
            Map<String, Object> e = map(storable(event));
            if (!insertEvent(c, s, instance, e, now)) {
                continue; // rule 1: a duplicate changes nothing
            }
            String entity = text(e.get("entity"));
            String op = text(e.get("op"));
            Map<String, Object> data = map(e.get("data"));
            if ("runRecord".equals(entity)) {
                // e2e-24 F-2: a job created again reuses its run ids, so a run row is keyed by its event.
                insertHistory(c, s, "bc_run", "event_id", RunRecord.class, instance, data, e, Map.of());
            } else if ("changeRecord".equals(entity)) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("has_diff", Boolean.TRUE.equals(data.get("hasDiff")));
                extra.put("diff", data.get("diff"));
                extra.put("diff_truncated", Boolean.TRUE.equals(data.get("diffTruncated")));
                insertHistory(c, s, "bc_change", "change_id", ChangeRecord.class, instance, data, e, extra);
            } else if (CURRENT.containsKey(entity)) {
                Current table = CURRENT.get(entity);
                if ("DELETE".equals(op)) {
                    markDeleted(c, s, table, instance, text(e.get("key")), e);
                } else {
                    upsertCurrent(c, s, table, instance, data, e);
                }
                if (REQUEST_KIND.containsKey(entity)) {
                    insertRequestTransition(c, s, instance, entity, data, e);
                }
                if ("incident".equals(entity)) {
                    insertIncidentTransitions(c, s, instance, text(e.get("key")), data);
                }
            }
        }
    }

    private static boolean insertEvent(Connection c, String s, String instance, Map<String, Object> e, Instant now)
            throws SQLException {
        Map<String, Object> position = map(e.get("position"));
        Map<String, Object> transition = map(e.get("transition"));
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + s + ".bc_event (instance_id, event_id, stream,"
                + " stream_month, stream_offset, category, entity, entity_key, op, transition_from, transition_to, recovered,"
                + " at, payload, written_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)"
                + " ON CONFLICT (instance_id, event_id) DO NOTHING")) {
            setText(ps, 1, instance);
            setText(ps, 2, e.get("eventId"));
            setText(ps, 3, position.get("stream"));
            setText(ps, 4, position.get("month"));
            if (position.get("offset") instanceof Number) {
                ps.setLong(5, ((Number) position.get("offset")).longValue());
            } else {
                ps.setNull(5, Types.BIGINT);
            }
            setText(ps, 6, e.get("category"));
            setText(ps, 7, e.get("entity"));
            setText(ps, 8, e.get("key"));
            setText(ps, 9, e.get("op"));
            setText(ps, 10, transition.get("from"));
            setText(ps, 11, transition.get("to"));
            ps.setBoolean(12, Boolean.TRUE.equals(e.get("recovered")));
            ps.setObject(13, time(e.get("at")));
            ps.setString(14, ExportJson.write(storable(e)));
            ps.setObject(15, time(now));
            return ps.executeUpdate() > 0;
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

    // ------------------------------------------------------------------ statements
    //
    // The statements are built from the plugin's own identifiers only: the schema, checked against
    // DatabaseExportTarget.SCHEMA and quoted, and the fixed table and column names of section 11
    // (ExportFields and the Current tables), each checked again by identifier(). Every value is a
    // bound parameter.

    private static final java.util.regex.Pattern IDENTIFIER = java.util.regex.Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    /** One of the plugin's table or column names; anything else is refused. */
    private static String identifier(String name) {
        if (name == null || !IDENTIFIER.matcher(name).matches()) {
            throw new IllegalStateException("Not a table or column name of the record export tables");
        }
        return name;
    }

    /** {@code "schema".table}. */
    private static String qualified(String quotedSchema, String table) {
        if (!quotedSchema.startsWith("\"") || !quotedSchema.endsWith("\"")
                || !IDENTIFIER.matcher(quotedSchema.substring(1, quotedSchema.length() - 1)).matches()) {
            throw new IllegalStateException("Not a quoted schema name");
        }
        return quotedSchema + "." + identifier(table);
    }

    /** Rule 1 and 3 of a history table: a row already there under its key ({@code instance_id, key}) changes nothing. */
    private static String insertHistorySql(String s, String table, String key, List<String> names) {
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(qualified(s, table)).append(" (instance_id");
        StringBuilder values = new StringBuilder(" VALUES (?");
        for (String n : names) {
            sql.append(", ").append(identifier(n));
            values.append(JSON_COLUMNS.contains(n) ? ", ?::jsonb" : ", ?");
        }
        return sql.append(')').append(values).append(") ON CONFLICT (instance_id, ").append(identifier(key))
                .append(") DO NOTHING").toString();
    }

    private static String upsertSql(String s, Current table, List<String> names) {
        String name = identifier(table.table());
        String key = identifier(table.key());
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(qualified(s, name)).append(" (instance_id, ").append(key);
        StringBuilder values = new StringBuilder(" VALUES (?, ?");
        StringBuilder update = new StringBuilder();
        for (String n : names) {
            String column = identifier(n);
            sql.append(", ").append(column);
            values.append(JSON_COLUMNS.contains(column) ? ", ?::jsonb" : ", ?");
            update.append(column).append(" = ").append("previous_key".equals(column)
                    ? "COALESCE(EXCLUDED.previous_key, " + name + ".previous_key)" : "EXCLUDED." + column).append(", ");
        }
        return sql.append(", last_event_id, last_event_at, deleted_at)").append(values).append(", ?, ?, NULL)")
                .append(" ON CONFLICT (instance_id, ").append(key).append(") DO UPDATE SET ").append(update)
                .append("last_event_id = EXCLUDED.last_event_id, last_event_at = EXCLUDED.last_event_at, deleted_at = NULL")
                .append(String.format(java.util.Locale.ROOT, NEWER, name)).toString();
    }

    private static String renamedSql(String s, Current table) {
        return "UPDATE " + qualified(s, table.table()) + " SET deleted_at = ? WHERE instance_id = ? AND job_full_name = ?"
                + " AND deleted_at IS NULL";
    }

    private void insertHistory(Connection c, String s, String table, String key, Class<?> type, String instance,
                               Map<String, Object> data, Map<String, Object> e, Map<String, Object> extra) throws SQLException {
        Map<String, String> cols = columns(type);
        List<String> names = new ArrayList<>(cols.keySet());
        names.addAll(extra.keySet());
        names.add("event_id");
        try (PreparedStatement ps = c.prepareStatement(insertHistorySql(s, table, key, names))) {
            int i = 1;
            ps.setString(i++, instance);
            for (String n : names) {
                Object v;
                if (extra.containsKey(n)) {
                    v = extra.get(n);
                } else if ("event_id".equals(n)) {
                    v = e.get("eventId");
                } else {
                    v = value(n, cols.get(n), data);
                }
                bind(c, ps, i++, n, v);
            }
            ps.executeUpdate();
        }
    }

    private static final String NEWER = " WHERE %1$s.last_event_at < EXCLUDED.last_event_at OR (%1$s.last_event_at ="
            + " EXCLUDED.last_event_at AND %1$s.last_event_id < EXCLUDED.last_event_id)";

    private void upsertCurrent(Connection c, String s, Current table, String instance, Map<String, Object> data,
                               Map<String, Object> e) throws SQLException {
        Map<String, String> cols = columns(table.type());
        List<String> names = new ArrayList<>(cols.keySet());
        names.remove(table.key());
        boolean activation = "bc_activation_state".equals(table.table());
        Object previousKey = activation ? e.get("previousKey") : null;
        if (activation) {
            names.add("previous_key");
        }
        try (PreparedStatement ps = c.prepareStatement(upsertSql(s, table, names))) {
            int i = 1;
            ps.setString(i++, instance);
            ps.setString(i++, text(e.get("key")));
            for (String n : names) {
                bind(c, ps, i++, n, "previous_key".equals(n) ? previousKey : value(n, cols.get(n), data));
            }
            ps.setString(i++, text(e.get("eventId")));
            ps.setObject(i, time(e.get("at")));
            ps.executeUpdate();
        }
        if (previousKey instanceof String && !previousKey.equals(e.get("key"))) {
            // Rule 4: the old key of a rename or move keeps its row, marked deleted.
            try (PreparedStatement ps = c.prepareStatement(renamedSql(s, table))) {
                ps.setObject(1, time(e.get("at")));
                ps.setString(2, instance);
                ps.setString(3, (String) previousKey);
                ps.executeUpdate();
            }
        }
    }

    private static void markDeleted(Connection c, String s, Current table, String instance, String key, Map<String, Object> e)
            throws SQLException {
        String qualified = s + "." + table.table();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + qualified + " (instance_id, " + table.key()
                + ", last_event_id, last_event_at, deleted_at) VALUES (?, ?, ?, ?, ?) ON CONFLICT (instance_id, " + table.key()
                + ") DO UPDATE SET last_event_id = EXCLUDED.last_event_id, last_event_at = EXCLUDED.last_event_at,"
                + " deleted_at = EXCLUDED.deleted_at" + String.format(java.util.Locale.ROOT, NEWER, table.table()))) {
            ps.setString(1, instance);
            ps.setString(2, key);
            ps.setString(3, text(e.get("eventId")));
            ps.setObject(4, time(e.get("at")));
            ps.setObject(5, time(e.get("at")));
            ps.executeUpdate();
        }
    }

    private static void insertRequestTransition(Connection c, String s, String instance, String entity, Map<String, Object> data,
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
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + s + ".bc_request_transition (instance_id, event_id,"
                + " request_kind, request_id, from_status, to_status, actor, at, recovered) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                + " ON CONFLICT (instance_id, event_id) DO NOTHING")) {
            ps.setString(1, instance);
            ps.setString(2, text(e.get("eventId")));
            ps.setString(3, REQUEST_KIND.get(entity));
            ps.setString(4, text(e.get("key")));
            setText(ps, 5, from);
            ps.setString(6, (String) to);
            setText(ps, 7, actor);
            ps.setObject(8, time(e.get("at")));
            ps.setBoolean(9, Boolean.TRUE.equals(e.get("recovered")));
            ps.executeUpdate();
        }
    }

    private static void insertIncidentTransitions(Connection c, String s, String instance, String incidentId,
                                                  Map<String, Object> data) throws SQLException {
        Object raw = data.get("transitions");
        if (!(raw instanceof List)) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + s + ".bc_incident_transition (instance_id, incident_id,"
                + " status, actor, at, comment) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
            for (Object o : (List<?>) raw) {
                Map<String, Object> t = map(o);
                if (t.get("status") == null || t.get("at") == null) {
                    continue;
                }
                ps.setString(1, instance);
                ps.setString(2, incidentId);
                ps.setString(3, text(t.get("status")));
                setText(ps, 4, t.get("by"));
                ps.setObject(5, time(t.get("at")));
                setText(ps, 6, t.get("comment"));
                ps.executeUpdate();
            }
        }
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

    private static void bind(Connection c, PreparedStatement ps, int i, String column, @CheckForNull Object v) throws SQLException {
        if (TIME_COLUMNS.contains(column)) {
            if (v == null) {
                ps.setNull(i, Types.TIMESTAMP_WITH_TIMEZONE);
            } else {
                ps.setObject(i, time(v));
            }
        } else if (JSON_COLUMNS.contains(column)) {
            if (v == null) {
                ps.setNull(i, Types.VARCHAR);
            } else {
                ps.setString(i, ExportJson.write(storable(v)));
            }
        } else if (ARRAY_COLUMNS.contains(column)) {
            if (v instanceof List) {
                List<?> list = (List<?>) v;
                String[] items = new String[list.size()];
                for (int k = 0; k < items.length; k++) {
                    items[k] = list.get(k) == null ? null : storable(String.valueOf(list.get(k)));
                }
                Array array = c.createArrayOf("text", items);
                ps.setArray(i, array);
            } else {
                ps.setNull(i, Types.ARRAY);
            }
        } else if (INT_COLUMNS.contains(column)) {
            if (v instanceof Number) {
                ps.setInt(i, ((Number) v).intValue());
            } else {
                ps.setNull(i, Types.INTEGER);
            }
        } else if (LONG_COLUMNS.contains(column)) {
            if (v instanceof Number) {
                ps.setLong(i, ((Number) v).longValue());
            } else {
                ps.setNull(i, Types.BIGINT);
            }
        } else if (BOOLEAN_COLUMNS.contains(column)) {
            if (v instanceof Boolean) {
                ps.setBoolean(i, (Boolean) v);
            } else {
                ps.setNull(i, Types.BOOLEAN);
            }
        } else {
            setText(ps, i, v instanceof Map || v instanceof List ? ExportJson.write(storable(v)) : v);
        }
    }

    private static void setText(PreparedStatement ps, int i, @CheckForNull Object v) throws SQLException {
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

    @CheckForNull
    private static OffsetDateTime time(@CheckForNull Object v) {
        if (v instanceof Instant) {
            return OffsetDateTime.ofInstant((Instant) v, ZoneOffset.UTC);
        }
        if (v instanceof String) {
            return OffsetDateTime.ofInstant(Instant.parse((String) v), ZoneOffset.UTC);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(@CheckForNull Object v) {
        return v instanceof Map ? (Map<String, Object>) v : Map.of();
    }

    @CheckForNull
    private static String text(@CheckForNull Object v) {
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

    /** What a role may do with one table. */
    private record Rights(boolean select, boolean insert, boolean update, boolean delete, boolean truncate) {
    }

    /**
     * Test connection (design section 8): connects with the given values and reports the TLS mode,
     * the table version (or "none yet") and whether the role may create the tables, or has exactly
     * the rights the writer uses (design section 11 "Privileges"): USAGE on the schema, SELECT on
     * every {@code bc_*} table, INSERT on every {@code bc_*} table except {@code bc_schema_version},
     * and UPDATE on the current tables. Each missing right is named with its table, a missing
     * SELECT on {@code bc_schema_version} included, rather than the SQL state of a refused read
     * (e2e-24 F-4, F-5). A role that may also delete or truncate rows of any table, or update
     * {@code bc_event} or a history table, gets a warning naming those rights: past rows could be
     * changed through it (design section 12, security-42 S-42-05). Writes nothing; never shows the
     * password.
     */
    static FormValidation test(String host, int port, String database, String schema, TlsMode tls,
                               @CheckForNull String credentialsId) {
        String mode = "TLS mode " + tls.getDisplayName();
        Connection c;
        try {
            c = open(host, port, database, tls, credentialsId);
        } catch (SetupProblem e) {
            return FormValidation.error("Could not connect (" + mode + "): " + e.getMessage() + ".");
        } catch (SQLException e) {
            return FormValidation.error("Could not connect (" + mode + "): " + describe(e) + "." + hint(e));
        } catch (RuntimeException e) {
            return FormValidation.error("Could not connect (" + mode + "): " + CANNOT_CONNECT + ".");
        }
        try {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM pg_namespace WHERE nspname = ?")) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return FormValidation.error("Connected (" + mode + "), but the schema " + schema + " does not exist."
                                + " Ask a database administrator to create it.");
                    }
                }
            }
            // Without USAGE no table of the schema can even be named, so it is asked for first.
            if (!privilege(c, "SELECT has_schema_privilege(?, 'USAGE')", schema)) {
                return FormValidation.warning("Connected (" + mode + "). This role lacks USAGE on schema " + schema
                        + ", which the plugin needs to reach its tables. Ask a database administrator to grant it.");
            }
            if (!exists(c, schema, "bc_schema_version")) {
                if (!privilege(c, "SELECT has_schema_privilege(?, 'CREATE')", schema)) {
                    return FormValidation.warning("Connected (" + mode + "). Tables: none yet, and this role may not create"
                            + " them in schema " + schema + ". Ask a database administrator to create the tables, or to grant"
                            + " CREATE on the schema.");
                }
                return FormValidation.ok("Connected (" + mode + "). Tables: none yet; this role may create them in schema "
                        + schema + ".");
            }
            Map<String, Rights> rights = new LinkedHashMap<>();
            List<String> absent = new ArrayList<>();
            for (String table : ALL_TABLES) {
                if (exists(c, schema, table)) {
                    rights.put(table, rights(c, schema + "." + table));
                } else {
                    absent.add(table);
                }
            }
            Map<String, List<String>> missing = new LinkedHashMap<>();
            Map<String, List<String>> excess = new LinkedHashMap<>();
            for (Map.Entry<String, Rights> r : rights.entrySet()) {
                String table = r.getKey();
                Rights has = r.getValue();
                boolean versionTable = table.equals("bc_schema_version");
                boolean updated = UPDATED_TABLES.contains(table);
                note(missing, "SELECT", table, !has.select());
                note(missing, "INSERT", table, !versionTable && !has.insert());
                note(missing, "UPDATE", table, updated && !has.update());
                note(excess, "UPDATE", table, !updated && !versionTable && has.update());
                note(excess, "DELETE", table, has.delete());
                note(excess, "TRUNCATE", table, has.truncate());
            }
            // The version is read only with the right to read it: a missing SELECT is named below.
            Rights versionRights = rights.get("bc_schema_version");
            Integer version = versionRights != null && versionRights.select() ? version(c, schema) : null;
            if (version != null && version > KNOWN_VERSION) {
                return FormValidation.error("Connected (" + mode + "), but the " + newerVersion(version) + ".");
            }
            String state = "Connected (" + mode + "). Tables: " + (version == null ? "present, version not readable"
                    : "version " + version + (version < KNOWN_VERSION ? " (this plugin migrates them to " + KNOWN_VERSION
                            + ", which needs the right to create and alter them)" : ""));
            if (missing.isEmpty() && excess.isEmpty() && absent.isEmpty()) {
                return FormValidation.ok(state + "; this role may insert and update them, and may not delete or change past"
                        + " rows.");
            }
            StringBuilder text = new StringBuilder(state).append('.');
            if (!absent.isEmpty()) {
                text.append(" Missing tables: ").append(String.join(", ", absent)).append('.');
            }
            if (!missing.isEmpty()) {
                text.append(" This role lacks ").append(rightsText(missing)).append(", which the plugin needs to write.");
            }
            if (!excess.isEmpty()) {
                text.append(" This role may also ").append(rightsText(excess)).append(", so past rows could be changed or"
                        + " removed through it. The writing role needs no DELETE or TRUNCATE, and no UPDATE on bc_event or"
                        + " the history tables; ask a database administrator to revoke these rights.");
            }
            return FormValidation.warning(text.toString());
        } catch (SQLException e) {
            return FormValidation.error("Connected (" + mode + "), but the check failed: " + describe(e) + ".");
        } finally {
            closeQuietly(c);
        }
    }

    /** Whether table {@code table} exists in {@code schema} (both identifiers of the plugin). */
    private static boolean exists(Connection c, String schema, String table) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            ps.setString(1, quoted(schema) + "." + identifier(table));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /** What a refused connection (SQL state 08004) may mean, for Test connection; {@code ""} otherwise. */
    private static String hint(SQLException e) {
        return "08004".equals(e.getSQLState()) ? " The server refused the connection: it may not offer TLS, or it asked for"
                + " the password in clear text, which this plugin never sends (use scram-sha-256 on the server)." : "";
    }

    /** Adds {@code table} under {@code right} when {@code applies}. */
    private static void note(Map<String, List<String>> rights, String right, String table, boolean applies) {
        if (applies) {
            rights.computeIfAbsent(right, k -> new ArrayList<>()).add(table);
        }
    }

    /** {@code DELETE on bc_run, bc_grant; UPDATE on bc_event}. */
    private static String rightsText(Map<String, List<String>> rights) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, List<String>> r : rights.entrySet()) {
            parts.add(r.getKey() + " on " + String.join(", ", r.getValue()));
        }
        return String.join("; ", parts);
    }

    /** The rights of the connected role on {@code table} ({@code schema.table}, both identifiers of the plugin). */
    private static Rights rights(Connection c, String table) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT has_table_privilege(?, 'SELECT'), has_table_privilege(?, 'INSERT'),"
                + " has_table_privilege(?, 'UPDATE'), has_table_privilege(?, 'DELETE'), has_table_privilege(?, 'TRUNCATE')")) {
            for (int i = 1; i <= 5; i++) {
                ps.setString(i, table);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new Rights(false, false, false, false, false);
                }
                return new Rights(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4), rs.getBoolean(5));
            }
        }
    }

    private static boolean privilege(Connection c, String sql, String object) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, object);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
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
