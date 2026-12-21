package io.jenkins.plugins.batchcontrol.ops.export;

import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.util.FormValidation;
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
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.ALL_TABLES;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.ARRAY_COLUMNS;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.BOOLEAN_COLUMNS;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.CANNOT_CONNECT;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.INT_COLUMNS;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.JSON_COLUMNS;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.KNOWN_VERSION;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.LONG_COLUMNS;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.TIME_COLUMNS;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.UPDATED_TABLES;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.closeQuietly;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.identifier;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.map;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.newerVersion;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.note;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.rightsText;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.rollbackQuietly;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.setText;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.storable;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.text;

/**
 * D-89: the PostgreSQL dialect of the record export writer (docs/DESIGN-RECORD-EXPORT.md sections
 * 7, 8 and 11): the tables live in a schema, a validated identifier the plugin quotes; "a duplicate
 * changes nothing" is {@code ON CONFLICT DO NOTHING}, and "only for a newer event" is an
 * {@code ON CONFLICT DO UPDATE ... WHERE}. The tables are created or migrated in one transaction.
 *
 * <p>The driver is reached only through {@link PostgresConnector}, after the PostgreSQL API plugin
 * was found. The connection properties are fixed keys set here; the password is never logged or
 * returned.
 */
@Restricted(NoExternalUse.class)
final class PostgresDialect extends SqlDialect {

    static final String NO_DRIVER = "the PostgreSQL API plugin is not installed";
    static final String OLD_DRIVER = "the PostgreSQL driver cannot refuse a clear-text password (it needs 42.7.11 or later)";

    private final DatabaseExportTarget target;

    PostgresDialect(DatabaseExportTarget target) {
        this.target = target;
    }

    // ------------------------------------------------------------------ connecting

    @Override
    boolean driverAvailable() {
        return DatabaseExportTarget.isDriverAvailable();
    }

    @Override
    String noDriver() {
        return NO_DRIVER;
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

    @Override
    Connection open() throws SQLException, DatabaseWriter.SetupProblem {
        return open(target.getHost(), target.getPort(), target.getDatabase(), target.getTlsMode(), target.getCredentialsId());
    }

    /**
     * Opens a connection with the fixed properties of the contract (section 2, "Driver rules"),
     * {@link #REQUIRE_AUTH} and {@link #GSS_ENC_MODE} among them. None of them comes from the user.
     */
    static Connection open(String host, int port, String database, TlsMode tls, @CheckForNull String credentialsId)
            throws SQLException, DatabaseWriter.SetupProblem {
        StandardUsernamePasswordCredentials credentials = DatabaseWriter.credentials(credentialsId);
        if (!PostgresConnector.knows("requireAuth") || !PostgresConnector.knows("gssEncMode")) {
            // An older driver ignores a property it does not know, and would then send the password
            // to a server that asks for it in clear text: no connection is made at all.
            throw new DatabaseWriter.SetupProblem(OLD_DRIVER);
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

    @Override
    int version(Connection c) throws SQLException {
        return version(c, target.getSchema());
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

    @Override
    void migrate(Connection c, int from) throws SQLException {
        migrate(c, target.getSchema(), from);
    }

    /** Creates or migrates the tables up to {@link DatabaseWriter#KNOWN_VERSION} in one transaction. */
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
        try (InputStream in = PostgresDialect.class.getResourceAsStream(resource)) {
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

    // ------------------------------------------------------------------ statements
    //
    // The statements are built from the plugin's own identifiers only: the schema, checked against
    // DatabaseExportTarget.SCHEMA and quoted, and the fixed table and column names of section 11
    // (ExportFields and the Current tables), each checked again by identifier(). Every value is a
    // bound parameter.

    private String s() {
        return quoted(target.getSchema());
    }

    /** {@code "schema".table}. */
    private static String qualified(String quotedSchema, String table) {
        if (!quotedSchema.startsWith("\"") || !quotedSchema.endsWith("\"")
                || !DatabaseWriter.IDENTIFIER.matcher(quotedSchema.substring(1, quotedSchema.length() - 1)).matches()) {
            throw new IllegalStateException("Not a quoted schema name");
        }
        return quotedSchema + "." + identifier(table);
    }

    @Override
    void source(Connection c, String instance, @CheckForNull String rootUrl, Instant now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + s() + ".bc_source (instance_id, root_url, first_seen_at,"
                + " last_seen_at) VALUES (?, ?, ?, ?) ON CONFLICT (instance_id) DO UPDATE SET root_url = EXCLUDED.root_url,"
                + " last_seen_at = EXCLUDED.last_seen_at")) {
            ps.setString(1, instance);
            setText(ps, 2, rootUrl);
            ps.setObject(3, time(now));
            ps.setObject(4, time(now));
            ps.executeUpdate();
        }
    }

    @Override
    boolean insertEvent(Connection c, String instance, Map<String, Object> e, Instant now) throws SQLException {
        Map<String, Object> position = map(e.get("position"));
        Map<String, Object> transition = map(e.get("transition"));
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + s() + ".bc_event (instance_id, event_id, stream,"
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

    private static String upsertSql(String s, DatabaseWriter.Current table, List<String> names) {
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

    private static String renamedSql(String s, DatabaseWriter.Current table) {
        return "UPDATE " + qualified(s, table.table()) + " SET deleted_at = ? WHERE instance_id = ? AND job_full_name = ?"
                + " AND deleted_at IS NULL";
    }

    @Override
    void insertHistory(Connection c, String table, String key, String instance, List<String> names, List<Object> values)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(insertHistorySql(s(), table, key, names))) {
            int i = 1;
            ps.setString(i++, instance);
            for (int k = 0; k < names.size(); k++) {
                bind(c, ps, i++, names.get(k), values.get(k));
            }
            ps.executeUpdate();
        }
    }

    private static final String NEWER = " WHERE %1$s.last_event_at < EXCLUDED.last_event_at OR (%1$s.last_event_at ="
            + " EXCLUDED.last_event_at AND %1$s.last_event_id < EXCLUDED.last_event_id)";

    @Override
    void upsertCurrent(Connection c, DatabaseWriter.Current table, String instance, @CheckForNull String key, List<String> names,
                       List<Object> values, @CheckForNull String eventId, @CheckForNull Object at) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(upsertSql(s(), table, names))) {
            int i = 1;
            ps.setString(i++, instance);
            ps.setString(i++, key);
            for (int k = 0; k < names.size(); k++) {
                bind(c, ps, i++, names.get(k), values.get(k));
            }
            ps.setString(i++, eventId);
            ps.setObject(i, time(at));
            ps.executeUpdate();
        }
    }

    @Override
    void markRenamed(Connection c, DatabaseWriter.Current table, String instance, String previousKey, @CheckForNull Object at)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(renamedSql(s(), table))) {
            ps.setObject(1, time(at));
            ps.setString(2, instance);
            ps.setString(3, previousKey);
            ps.executeUpdate();
        }
    }

    @Override
    void markDeleted(Connection c, DatabaseWriter.Current table, String instance, @CheckForNull String key,
                     @CheckForNull String eventId, @CheckForNull Object at) throws SQLException {
        String qualified = s() + "." + table.table();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + qualified + " (instance_id, " + table.key()
                + ", last_event_id, last_event_at, deleted_at) VALUES (?, ?, ?, ?, ?) ON CONFLICT (instance_id, " + table.key()
                + ") DO UPDATE SET last_event_id = EXCLUDED.last_event_id, last_event_at = EXCLUDED.last_event_at,"
                + " deleted_at = EXCLUDED.deleted_at" + String.format(java.util.Locale.ROOT, NEWER, table.table()))) {
            ps.setString(1, instance);
            ps.setString(2, key);
            ps.setString(3, eventId);
            ps.setObject(4, time(at));
            ps.setObject(5, time(at));
            ps.executeUpdate();
        }
    }

    @Override
    void insertRequestTransition(Connection c, String instance, DatabaseWriter.RequestTransition t) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + s() + ".bc_request_transition (instance_id, event_id,"
                + " request_kind, request_id, from_status, to_status, actor, at, recovered) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                + " ON CONFLICT (instance_id, event_id) DO NOTHING")) {
            ps.setString(1, instance);
            ps.setString(2, t.eventId());
            ps.setString(3, t.kind());
            ps.setString(4, t.requestId());
            setText(ps, 5, t.from());
            ps.setString(6, t.to());
            setText(ps, 7, t.actor());
            ps.setObject(8, time(t.at()));
            ps.setBoolean(9, t.recovered());
            ps.executeUpdate();
        }
    }

    @Override
    void insertIncidentTransitions(Connection c, String instance, String incidentId, List<DatabaseWriter.IncidentTransition> rows)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + s() + ".bc_incident_transition (instance_id, incident_id,"
                + " status, actor, at, comment) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
            for (DatabaseWriter.IncidentTransition t : rows) {
                ps.setString(1, instance);
                ps.setString(2, incidentId);
                ps.setString(3, text(t.status()));
                setText(ps, 4, t.by());
                ps.setObject(5, time(t.at()));
                setText(ps, 6, t.comment());
                ps.executeUpdate();
            }
        }
    }

    // ------------------------------------------------------------------ values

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

    @CheckForNull
    private static OffsetDateTime time(@CheckForNull Object v) {
        Instant t = DatabaseWriter.instant(v);
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    // ------------------------------------------------------------------ Test connection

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
        } catch (DatabaseWriter.SetupProblem e) {
            return FormValidation.error("Could not connect (" + mode + "): " + e.getMessage() + ".");
        } catch (SQLException e) {
            return FormValidation.error("Could not connect (" + mode + "): " + DatabaseWriter.describe(e) + "." + hint(e));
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
            return FormValidation.error("Connected (" + mode + "), but the check failed: " + DatabaseWriter.describe(e) + ".");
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
}
