package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.util.FormValidation;
import io.jenkins.plugins.batchcontrol.store.ExportJson;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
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
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.setText;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.storable;
import static io.jenkins.plugins.batchcontrol.ops.export.DatabaseWriter.text;

/**
 * D-89b: the MySQL / MariaDB dialect of the record export writer (docs/DESIGN-RECORD-EXPORT.md
 * section 11a). The tables live in the target's database and are named without a qualifier; every
 * identifier is one of the plugin's own, checked by {@link DatabaseWriter#identifier} and quoted
 * with back quotes; every value is a bound parameter.
 *
 * <ul>
 *   <li>"A duplicate changes nothing" is a plain {@code INSERT} whose duplicate-key error (1062) is
 *   taken as "already there": on InnoDB that error undoes the statement only, and the transaction
 *   goes on. {@code INSERT ... ON DUPLICATE KEY UPDATE instance_id = instance_id} would need UPDATE
 *   on {@code bc_event} and the history tables, a right the writing account must not have (design
 *   section 11 "Privileges"); {@code INSERT IGNORE} would hide every other error as well.</li>
 *   <li>"Only for a newer event": an insert of a missing row, then an {@code UPDATE ... WHERE} the
 *   stored event is older, in the batch's transaction.</li>
 *   <li>The key of {@code bc_event} and {@code bc_activation_state} is {@code key_sha256}, the
 *   lower-case hex SHA-256 of the UTF-8 bytes of the event id or job full name, so no value is
 *   refused for its length; the value keeps its own column.</li>
 *   <li>An instant is rounded to whole microseconds, half up, as the PostgreSQL driver does, and
 *   bound as a UTC {@link LocalDateTime} for a {@code DATETIME(6)} column; the session time zone is
 *   UTC as well. JSON values and lists are JSON text.</li>
 * </ul>
 *
 * <p>MySQL commits DDL at once, so creating the tables takes a named lock ({@code GET_LOCK}), checks
 * the version again, runs each {@code CREATE TABLE IF NOT EXISTS} of
 * {@code ops/sql/mysql/V1__tables.sql} with the flavour's collation filled in, and writes the
 * version row last; a crash in between is completed by the next connection.
 */
@Restricted(NoExternalUse.class)
final class MysqlDialect extends SqlDialect {

    /** {@code ER_DUP_ENTRY}: the row is already there. */
    static final int DUPLICATE_KEY = 1062;
    /** {@code ER_NO_SUCH_TABLE}. */
    static final int NO_SUCH_TABLE = 1146;
    /** {@code ER_TABLEACCESS_DENIED_ERROR}: the account lacks a right on a table. */
    static final int TABLE_ACCESS_DENIED = 1142;
    /** {@code ER_COLUMNACCESS_DENIED_ERROR}. */
    static final int COLUMN_ACCESS_DENIED = 1143;
    /** {@code ER_DBACCESS_DENIED_ERROR}. */
    static final int DATABASE_ACCESS_DENIED = 1044;
    /** {@code ER_ACCESS_DENIED_ERROR}: wrong user name or password. */
    static final int ACCESS_DENIED = 1045;
    /** {@code ER_BAD_DB_ERROR}: no such database. */
    static final int NO_SUCH_DATABASE = 1049;
    /** {@code ER_NOT_SUPPORTED_AUTH_MODE}, also the driver's refusal of a method not on {@code restrictedAuth}. */
    static final int AUTH_METHOD_REFUSED = 1251;

    /** The tables are created under this lock (seconds to wait for it). */
    static final int LOCK_WAIT_SECONDS = 10;

    static final String TLS_FAILED = "the TLS handshake failed: the server's certificate is not trusted by the Java trust"
            + " store of the controller, or the server's TLS is not usable";
    static final String NO_TLS = "the server does not offer TLS";
    static final String AUTH_REFUSED = "the server asked for an authentication method this plugin does not allow";
    /**
     * A refused {@code caching_sha2_password}: refused only with verify-ca or require to a host that
     * is not a loopback address, where MySQL names it for every account (design 11a "Passwords",
     * e2e-24 F-10).
     */
    static final String AUTH_REFUSED_CACHING_SHA2 = "the server asked for caching_sha2_password, which this plugin allows"
            + " only with verify-full or to a loopback address, so MySQL needs verify-full to this host";
    /** Why, after {@link #AUTH_REFUSED_CACHING_SHA2}, for Test connection. */
    static final String CACHING_SHA2_WHY = " A MySQL server asks for caching_sha2_password first by default, whatever"
            + " method the account uses, and that method can send the password itself to a server whose host name was"
            + " not checked.";
    /** After a refusal that names another method, for Test connection. */
    static final String OTHER_METHOD_HINT = " Give the account a method this plugin allows: mysql_native_password,"
            + " ed25519 or parsec, or caching_sha2_password with verify-full or to a loopback address.";
    /** After a refusal that names no known method, for Test connection. */
    static final String ALLOWED_METHODS = " This plugin allows mysql_native_password, ed25519 and parsec, and"
            + " caching_sha2_password only with verify-full or to a loopback address.";
    static final String NO_CREATE = "the tables do not exist and this account may not create them";
    static final String LOCK_BUSY = "another connection is creating the tables";

    private final MysqlExportTarget target;

    MysqlDialect(MysqlExportTarget target) {
        this.target = target;
    }

    // ------------------------------------------------------------------ connecting

    @Override
    boolean driverAvailable() {
        return MariadbConnector.pluginInstalled();
    }

    @Override
    String noDriver() {
        return MariadbConnector.NO_DRIVER;
    }

    @Override
    Connection open() throws SQLException, DatabaseWriter.SetupProblem {
        return MariadbConnector.connect(target.getHost(), target.getPort(), target.getDatabase(), target.getTlsMode(),
                target.getCredentialsId());
    }

    @Override
    String describe(SQLException e) {
        return describeFailure(e);
    }

    /**
     * The fixed text of a failed attempt: a TLS handshake the trust store refused, a server without
     * TLS, an authentication method that is not allowed (named when the refusal names one of
     * {@link MariadbConnector#REFUSED_METHODS}), or else the SQL state. Never the driver's message,
     * which carries a connection tag and may carry the host.
     */
    static String describeFailure(SQLException e) {
        if (tlsHandshakeFailed(e)) {
            return TLS_FAILED;
        }
        if (serverWithoutTls(e)) {
            return NO_TLS;
        }
        if (e.getErrorCode() == AUTH_METHOD_REFUSED) {
            String method = MariadbConnector.refusedMethod(e);
            if (method == null) {
                return AUTH_REFUSED;
            }
            if (MariadbConnector.CACHING_SHA2.equals(method)) {
                return AUTH_REFUSED_CACHING_SHA2;
            }
            return "the server asked for " + method + ", an authentication method this plugin does not allow";
        }
        return DatabaseWriter.describe(e);
    }

    private static boolean tlsHandshakeFailed(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SSLException) {
                return true;
            }
        }
        return false;
    }

    /** The driver's refusal to go on without TLS when the server offers none (no SQL state of its own). */
    private static boolean serverWithoutTls(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("ssl not enabled in the server")) {
                return true;
            }
        }
        return false;
    }

    @Override
    int version(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT max(`version`) FROM `bc_schema_version`")) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            if (e.getErrorCode() == NO_SUCH_TABLE) {
                return 0;
            }
            throw e;
        }
    }

    /** The name of the lock that guards creating the tables of {@code database}: at most 64 characters. */
    static String lockName(String database) {
        return "batch_control_tables_" + ExportJson.sha256Hex(database).substring(0, 40);
    }

    @Override
    void migrate(Connection c, int from) throws SQLException, DatabaseWriter.SetupProblem, DatabaseWriter.VersionProblem {
        MariadbConnector.Flavour flavour = MariadbConnector.flavour(c);
        String lock = lockName(target.getDatabase());
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(true); // DDL commits at once on MySQL; each statement stands on its own
        try {
            try (PreparedStatement ps = c.prepareStatement("SELECT GET_LOCK(?, ?)")) {
                ps.setString(1, lock);
                ps.setInt(2, LOCK_WAIT_SECONDS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getInt(1) != 1) {
                        throw new DatabaseWriter.SetupProblem(LOCK_BUSY);
                    }
                }
            }
            try {
                // Read again under the lock: another controller may have created the tables meanwhile.
                int version = version(c);
                if (version > KNOWN_VERSION) {
                    throw new DatabaseWriter.VersionProblem(newerVersion(version));
                }
                for (int v = version + 1; v <= KNOWN_VERSION; v++) {
                    for (String sql : script(v, flavour.collation())) {
                        run(c, sql);
                    }
                }
            } finally {
                try (PreparedStatement ps = c.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    ps.setString(1, lock);
                    ps.executeQuery().close();
                }
            }
        } finally {
            c.setAutoCommit(auto);
        }
    }

    /** One statement of a table script: a version row already there is no failure; a refused CREATE has a fixed text. */
    private static void run(Connection c, String sql) throws SQLException, DatabaseWriter.SetupProblem {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (SQLException e) {
            if (e.getErrorCode() == DUPLICATE_KEY && sql.regionMatches(true, 0, "INSERT", 0, 6)) {
                return;
            }
            if (e.getErrorCode() == TABLE_ACCESS_DENIED || e.getErrorCode() == DATABASE_ACCESS_DENIED) {
                throw new DatabaseWriter.SetupProblem(NO_CREATE);
            }
            throw e;
        }
    }

    /** The collations a script may be filled with: the binary NO PAD collation of each flavour. */
    private static final Pattern COLLATION = Pattern.compile("utf8mb4_0900_bin|utf8mb4_nopad_bin");

    /** The statements of {@code ops/sql/mysql/V<version>__tables.sql}, with {@code collation} in place of {@code ${collation}}. */
    static List<String> script(int version, String collation) {
        if (!COLLATION.matcher(collation).matches()) {
            throw new IllegalArgumentException("Not a collation of the record export tables");
        }
        String resource = "/io/jenkins/plugins/batchcontrol/ops/sql/mysql/V" + version + "__tables.sql";
        String text;
        try (InputStream in = MysqlDialect.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing " + resource);
            }
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + resource, e);
        }
        List<String> statements = new ArrayList<>();
        for (String statement : statements(text)) {
            String filled = statement.replace("${collation}", collation);
            if (filled.contains("${")) {
                throw new IllegalStateException("Unknown placeholder in " + resource);
            }
            statements.add(filled);
        }
        return statements;
    }

    /**
     * The statements of a script: split at {@code ;} outside quotes and back-quoted names, with
     * {@code -- }, {@code #} and {@code /* *}{@code /} comments dropped.
     */
    static List<String> statements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int n = script.length();
        int i = 0;
        while (i < n) {
            char ch = script.charAt(i);
            if (ch == '-' && i + 1 < n && script.charAt(i + 1) == '-' && (i + 2 >= n || Character.isWhitespace(script.charAt(i + 2)))
                    || ch == '#') {
                while (i < n && script.charAt(i) != '\n') {
                    i++;
                }
                current.append('\n');
            } else if (ch == '/' && i + 1 < n && script.charAt(i + 1) == '*') {
                int end = script.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
                current.append(' ');
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                int j = i + 1;
                while (j < n && script.charAt(j) != ch) {
                    if (script.charAt(j) == '\\' && ch != '`') {
                        j++;
                    }
                    j++;
                }
                int end = Math.min(j + 1, n);
                current.append(script, i, end);
                i = end;
            } else if (ch == ';') {
                add(out, current);
                i++;
            } else {
                current.append(ch);
                i++;
            }
        }
        add(out, current);
        return out;
    }

    private static void add(List<String> out, StringBuilder current) {
        String statement = current.toString().trim();
        if (!statement.isEmpty()) {
            out.add(statement);
        }
        current.setLength(0);
    }

    // ------------------------------------------------------------------ statements

    /** {@code `name`}: one of the plugin's table or column names, back-quoted. */
    private static String q(String name) {
        return "`" + identifier(name) + "`";
    }

    /** Whether {@code table}'s key is {@code key_sha256} of its key column. */
    private static boolean hashedKey(DatabaseWriter.Current table) {
        return "bc_activation_state".equals(table.table());
    }

    /** The lower-case hex SHA-256 of the UTF-8 bytes of {@code key}, or {@code null}. */
    @CheckForNull
    private static String hash(@CheckForNull String key) {
        return key == null ? null : ExportJson.sha256Hex(key);
    }

    /** Runs an insert; whether it wrote a row ({@code false}: the row was already there). */
    private static boolean insert(PreparedStatement ps) throws SQLException {
        try {
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            if (e.getErrorCode() == DUPLICATE_KEY) {
                return false;
            }
            throw e;
        }
    }

    @Override
    void source(Connection c, String instance, @CheckForNull String rootUrl, Instant now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO `bc_source` (`instance_id`, `root_url`, `first_seen_at`,"
                + " `last_seen_at`) VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE `root_url` = ?, `last_seen_at` = ?")) {
            ps.setString(1, instance);
            setText(ps, 2, rootUrl);
            ps.setObject(3, time(now));
            ps.setObject(4, time(now));
            setText(ps, 5, rootUrl);
            ps.setObject(6, time(now));
            ps.executeUpdate();
        }
    }

    @Override
    boolean insertEvent(Connection c, String instance, Map<String, Object> e, Instant now) throws SQLException {
        Map<String, Object> position = map(e.get("position"));
        Map<String, Object> transition = map(e.get("transition"));
        String eventId = text(e.get("eventId"));
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO `bc_event` (`instance_id`, `key_sha256`, `event_id`, `stream`,"
                + " `stream_month`, `stream_offset`, `category`, `entity`, `entity_key`, `op`, `transition_from`, `transition_to`,"
                + " `recovered`, `at`, `payload`, `written_at`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            setText(ps, 1, instance);
            setText(ps, 2, hash(eventId));
            setText(ps, 3, eventId);
            setText(ps, 4, position.get("stream"));
            setText(ps, 5, position.get("month"));
            if (position.get("offset") instanceof Number) {
                ps.setLong(6, ((Number) position.get("offset")).longValue());
            } else {
                ps.setNull(6, Types.BIGINT);
            }
            setText(ps, 7, e.get("category"));
            setText(ps, 8, e.get("entity"));
            setText(ps, 9, e.get("key"));
            setText(ps, 10, e.get("op"));
            setText(ps, 11, transition.get("from"));
            setText(ps, 12, transition.get("to"));
            ps.setBoolean(13, Boolean.TRUE.equals(e.get("recovered")));
            setTime(ps, 14, e.get("at"));
            ps.setString(15, ExportJson.write(storable(e)));
            ps.setObject(16, time(now));
            return insert(ps);
        }
    }

    @Override
    void insertHistory(Connection c, String table, String key, String instance, List<String> names, List<Object> values)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(insertHistorySql(table, names))) {
            int i = 1;
            ps.setString(i++, instance);
            for (int k = 0; k < names.size(); k++) {
                bind(ps, i++, names.get(k), values.get(k));
            }
            insert(ps); // a row already there under (instance_id, key) changes nothing
        }
    }

    /** Rule 2: {@code INSERT INTO `table` (`instance_id`, names...) VALUES (?, ...)}. */
    private static String insertHistorySql(String table, List<String> names) {
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(q(table)).append(" (`instance_id`");
        StringBuilder marks = new StringBuilder(" VALUES (?");
        for (String n : names) {
            sql.append(", ").append(q(n));
            marks.append(", ?");
        }
        return sql.append(')').append(marks).append(')').toString();
    }

    /** Rule 3, first step: the insert of a missing current row, live ({@code deleted_at} null). */
    private static String insertCurrentSql(DatabaseWriter.Current table, List<String> names) {
        boolean hashed = hashedKey(table);
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(q(table.table())).append(" (`instance_id`, ")
                .append(hashed ? "`key_sha256`, " : "").append(q(table.key()));
        StringBuilder marks = new StringBuilder(" VALUES (?, ").append(hashed ? "?, " : "").append('?');
        for (String n : names) {
            sql.append(", ").append(q(n));
            marks.append(", ?");
        }
        return sql.append(", `last_event_id`, `last_event_at`, `deleted_at`)").append(marks).append(", ?, ?, NULL)").toString();
    }

    /**
     * Rule 3, second step: the update of a row whose last event is older; a {@code previous_key}
     * of {@code null} keeps the stored one.
     */
    private static String updateCurrentSql(DatabaseWriter.Current table, List<String> names) {
        StringBuilder update = new StringBuilder("UPDATE ").append(q(table.table())).append(" SET ");
        for (String n : names) {
            update.append(q(n)).append(" = ").append("previous_key".equals(n) ? "COALESCE(?, `previous_key`)" : "?").append(", ");
        }
        return update.append("`last_event_id` = ?, `last_event_at` = ?, `deleted_at` = NULL WHERE ").append(keyMatch(table))
                .append(OLDER).toString();
    }

    /** Rule 4, first step: a row for a key deleted before its first event arrived. */
    private static String insertDeletedSql(DatabaseWriter.Current table) {
        boolean hashed = hashedKey(table);
        return "INSERT INTO " + q(table.table()) + " (`instance_id`, " + (hashed ? "`key_sha256`, " : "") + q(table.key())
                + ", `last_event_id`, `last_event_at`, `deleted_at`) VALUES (?, " + (hashed ? "?, " : "") + "?, ?, ?, ?)";
    }

    /** Rule 4, second step: {@code deleted_at} of a row whose last event is older. */
    private static String updateDeletedSql(DatabaseWriter.Current table) {
        return "UPDATE " + q(table.table()) + " SET `last_event_id` = ?, `last_event_at` = ?, `deleted_at` = ? WHERE "
                + keyMatch(table) + OLDER;
    }

    /** Rule 4 for a rename or move: the live row of the old key. */
    private static String renamedSql(DatabaseWriter.Current table) {
        return "UPDATE " + q(table.table()) + " SET `deleted_at` = ? WHERE " + keyMatch(table) + " AND `deleted_at` IS NULL";
    }

    /** {@code `instance_id` = ? AND <key> = ?}: the row of a current table's key. */
    private static String keyMatch(DatabaseWriter.Current table) {
        return "`instance_id` = ? AND " + (hashedKey(table) ? "`key_sha256`" : q(table.key())) + " = ?";
    }

    /** The bound value of {@link #keyMatch}'s key. */
    @CheckForNull
    private static String keyValue(DatabaseWriter.Current table, @CheckForNull String key) {
        return hashedKey(table) ? hash(key) : key;
    }

    /** The stored row's last event is older than the event ({@code at}, {@code eventId}). */
    private static final String OLDER = " AND (`last_event_at` < ? OR (`last_event_at` = ? AND `last_event_id` < ?))";

    @Override
    void upsertCurrent(Connection c, DatabaseWriter.Current table, String instance, @CheckForNull String key, List<String> names,
                       List<Object> values, @CheckForNull String eventId, @CheckForNull Object at) throws SQLException {
        boolean hashed = hashedKey(table);
        boolean inserted;
        try (PreparedStatement ps = c.prepareStatement(insertCurrentSql(table, names))) {
            int i = 1;
            ps.setString(i++, instance);
            if (hashed) {
                setText(ps, i++, hash(key));
            }
            setText(ps, i++, key);
            for (int k = 0; k < names.size(); k++) {
                bind(ps, i++, names.get(k), values.get(k));
            }
            setText(ps, i++, eventId);
            setTime(ps, i, at);
            inserted = insert(ps);
        }
        if (inserted) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement(updateCurrentSql(table, names))) {
            int i = 1;
            for (int k = 0; k < names.size(); k++) {
                bind(ps, i++, names.get(k), values.get(k));
            }
            setText(ps, i++, eventId);
            setTime(ps, i++, at);
            ps.setString(i++, instance);
            setText(ps, i++, keyValue(table, key));
            setTime(ps, i++, at);
            setTime(ps, i++, at);
            setText(ps, i, eventId);
            ps.executeUpdate();
        }
    }

    @Override
    void markRenamed(Connection c, DatabaseWriter.Current table, String instance, String previousKey, @CheckForNull Object at)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(renamedSql(table))) {
            setTime(ps, 1, at);
            ps.setString(2, instance);
            setText(ps, 3, keyValue(table, previousKey));
            ps.executeUpdate();
        }
    }

    @Override
    void markDeleted(Connection c, DatabaseWriter.Current table, String instance, @CheckForNull String key,
                     @CheckForNull String eventId, @CheckForNull Object at) throws SQLException {
        boolean hashed = hashedKey(table);
        boolean inserted;
        try (PreparedStatement ps = c.prepareStatement(insertDeletedSql(table))) {
            int i = 1;
            ps.setString(i++, instance);
            if (hashed) {
                setText(ps, i++, hash(key));
            }
            setText(ps, i++, key);
            setText(ps, i++, eventId);
            setTime(ps, i++, at);
            setTime(ps, i, at);
            inserted = insert(ps);
        }
        if (inserted) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement(updateDeletedSql(table))) {
            setText(ps, 1, eventId);
            setTime(ps, 2, at);
            setTime(ps, 3, at);
            ps.setString(4, instance);
            setText(ps, 5, keyValue(table, key));
            setTime(ps, 6, at);
            setTime(ps, 7, at);
            setText(ps, 8, eventId);
            ps.executeUpdate();
        }
    }

    @Override
    void insertRequestTransition(Connection c, String instance, DatabaseWriter.RequestTransition t) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO `bc_request_transition` (`instance_id`, `event_id`,"
                + " `request_kind`, `request_id`, `from_status`, `to_status`, `actor`, `at`, `recovered`)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, instance);
            setText(ps, 2, t.eventId());
            setText(ps, 3, t.kind());
            setText(ps, 4, t.requestId());
            setText(ps, 5, t.from());
            setText(ps, 6, t.to());
            setText(ps, 7, t.actor());
            setTime(ps, 8, t.at());
            ps.setBoolean(9, t.recovered());
            insert(ps);
        }
    }

    @Override
    void insertIncidentTransitions(Connection c, String instance, String incidentId, List<DatabaseWriter.IncidentTransition> rows)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO `bc_incident_transition` (`instance_id`, `incident_id`,"
                + " `status`, `actor`, `at`, `comment`) VALUES (?, ?, ?, ?, ?, ?)")) {
            for (DatabaseWriter.IncidentTransition t : rows) {
                ps.setString(1, instance);
                setText(ps, 2, incidentId);
                setText(ps, 3, t.status());
                setText(ps, 4, t.by());
                setTime(ps, 5, t.at());
                setText(ps, 6, t.comment());
                insert(ps);
            }
        }
    }

    // ------------------------------------------------------------------ values

    private static void bind(PreparedStatement ps, int i, String column, @CheckForNull Object v) throws SQLException {
        if (TIME_COLUMNS.contains(column)) {
            setTime(ps, i, v);
        } else if (JSON_COLUMNS.contains(column)) {
            if (v == null) {
                ps.setNull(i, Types.VARCHAR);
            } else {
                ps.setString(i, ExportJson.write(storable(v)));
            }
        } else if (ARRAY_COLUMNS.contains(column)) {
            // MySQL has no arrays: a list column holds a JSON array of strings (design section 11a).
            if (v instanceof List) {
                List<String> items = new ArrayList<>();
                for (Object item : (List<?>) v) {
                    items.add(item == null ? null : storable(String.valueOf(item)));
                }
                ps.setString(i, ExportJson.write(items));
            } else {
                ps.setNull(i, Types.VARCHAR);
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

    private static void setTime(PreparedStatement ps, int i, @CheckForNull Object v) throws SQLException {
        LocalDateTime t = time(v);
        if (t == null) {
            ps.setNull(i, Types.TIMESTAMP);
        } else {
            ps.setObject(i, t);
        }
    }

    /**
     * An instant of an event value as a UTC {@link LocalDateTime} for a {@code DATETIME(6)} column,
     * rounded to whole microseconds half up, as the PostgreSQL driver rounds a
     * {@code timestamptz} (design section 11a), so both kinds store the same sixth digit. No zone
     * of the controller or the server takes part.
     */
    @CheckForNull
    static LocalDateTime time(@CheckForNull Object v) {
        Instant t = DatabaseWriter.instant(v);
        if (t == null) {
            return null;
        }
        int rest = t.getNano() % 1000;
        Instant micros = t.minusNanos(rest);
        if (rest >= 500) {
            micros = micros.plusNanos(1000);
        }
        return LocalDateTime.ofInstant(micros, ZoneOffset.UTC);
    }

    // ------------------------------------------------------------------ Test connection

    /** What a probe found: the right is held, refused, or the table does not exist. */
    private enum Access {
        YES, NO, ABSENT
    }

    /** What the account may do with one table, from the probes. */
    private record Rights(boolean select, boolean insert, boolean update, boolean delete, boolean drop) {
    }

    /**
     * Runs a probe that writes nothing ({@code SELECT ... WHERE 1 = 0} or {@code EXPLAIN}); which
     * honours the account's rights from every source (the account, its default roles, the database
     * and the table).
     */
    private static Access probe(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
            ResultSet rs = s.getResultSet();
            if (rs != null) {
                rs.close();
            }
            return Access.YES;
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == NO_SUCH_TABLE) {
                return Access.ABSENT;
            }
            if (code == TABLE_ACCESS_DENIED || code == COLUMN_ACCESS_DENIED || code == DATABASE_ACCESS_DENIED) {
                return Access.NO;
            }
            throw e;
        }
    }

    /**
     * Test connection (design sections 8 and 11a): connects with the given values and reports the
     * TLS mode, the table version (or "none yet" and whether the account may create the tables), each
     * right the account lacks of those the writer uses (SELECT on every {@code bc_*} table, INSERT on
     * every {@code bc_*} table except {@code bc_schema_version}, UPDATE on the current tables), and
     * the rights it should not have (DELETE or DROP on any table, UPDATE on {@code bc_event} or a
     * history table). The rights are probed with {@code SELECT ... WHERE 1 = 0} and {@code EXPLAIN},
     * which honour default roles and write nothing; DROP and CREATE, which no {@code EXPLAIN} covers,
     * are read from {@code SHOW GRANTS}, whose lines are never shown (they hold the password hash).
     * A refused right is named with its table, never by the server's error number. Never shows the
     * password.
     */
    static FormValidation test(String host, int port, String database, TlsMode tls, @CheckForNull String credentialsId) {
        String mode = "TLS mode " + tls.getDisplayName();
        Connection c;
        try {
            c = MariadbConnector.connect(host, port, database, tls, credentialsId);
        } catch (DatabaseWriter.SetupProblem e) {
            return FormValidation.error("Could not connect (" + mode + "): " + e.getMessage() + ".");
        } catch (SQLException e) {
            return FormValidation.error("Could not connect (" + mode + "): " + describeFailure(e) + "." + hint(e));
        } catch (RuntimeException e) {
            return FormValidation.error("Could not connect (" + mode + "): " + CANNOT_CONNECT + ".");
        }
        try {
            Integer version;
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT max(`version`) FROM `bc_schema_version`")) {
                version = rs.next() ? rs.getInt(1) : 0;
            } catch (SQLException e) {
                if (e.getErrorCode() == NO_SUCH_TABLE) {
                    Grants grants = Grants.of(c);
                    if (!grants.may("CREATE", database, null)) {
                        return FormValidation.warning("Connected (" + mode + "). Tables: none yet, and this account may not create"
                                + " them in database " + database + ". Ask a database administrator to create the tables with the"
                                + " plugin's MySQL script, or to grant CREATE on the database.");
                    }
                    return FormValidation.ok("Connected (" + mode + "). Tables: none yet; this account may create them in database "
                            + database + ".");
                }
                if (e.getErrorCode() != TABLE_ACCESS_DENIED && e.getErrorCode() != COLUMN_ACCESS_DENIED) {
                    throw e;
                }
                version = null; // a missing SELECT on bc_schema_version is named below
            }
            if (version != null && version > KNOWN_VERSION) {
                return FormValidation.error("Connected (" + mode + "), but the " + newerVersion(version) + ".");
            }
            Grants grants = Grants.of(c);
            Map<String, Rights> rights = new LinkedHashMap<>();
            List<String> absent = new ArrayList<>();
            for (String table : ALL_TABLES) {
                Rights r = rights(c, table, grants, database);
                if (r == null) {
                    absent.add(table);
                } else {
                    rights.put(table, r);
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
                note(excess, "DROP", table, has.drop());
            }
            String state = "Connected (" + mode + "). Tables: " + (version == null ? "present, version not readable"
                    : "version " + version + (version < KNOWN_VERSION ? " (this plugin creates the missing tables, which needs the"
                            + " right to create them)" : ""));
            if (missing.isEmpty() && excess.isEmpty() && absent.isEmpty()) {
                return FormValidation.ok(state + "; this account may insert and update them, and may not delete or change past"
                        + " rows.");
            }
            StringBuilder text = new StringBuilder(state).append('.');
            if (!absent.isEmpty()) {
                text.append(" Missing tables: ").append(String.join(", ", absent)).append('.');
            }
            if (!missing.isEmpty()) {
                text.append(" This account lacks ").append(rightsText(missing)).append(", which the plugin needs to write.");
            }
            if (!excess.isEmpty()) {
                text.append(" This account may also ").append(rightsText(excess)).append(", so past rows could be changed or"
                        + " removed through it. The writing account needs no DELETE or DROP, and no UPDATE on bc_event or the"
                        + " history tables; ask a database administrator to revoke these rights.");
            }
            return FormValidation.warning(text.toString());
        } catch (SQLException e) {
            return FormValidation.error("Connected (" + mode + "), but the check failed: " + describeFailure(e) + ".");
        } finally {
            closeQuietly(c);
        }
    }

    /** The rights of the account on {@code table}, or {@code null} when the table does not exist. */
    @CheckForNull
    private static Rights rights(Connection c, String table, Grants grants, String database) throws SQLException {
        String t = q(table);
        Access select = probe(c, "SELECT 1 FROM " + t + " WHERE 1 = 0");
        if (select == Access.ABSENT) {
            return null;
        }
        boolean versionTable = "bc_schema_version".equals(table);
        // A column every table but bc_schema_version has, set to a value it accepts; nothing runs.
        String column = versionTable ? "`version`" : "`instance_id`";
        String value = versionTable ? "0" : "''";
        boolean insert = probe(c, "EXPLAIN INSERT INTO " + t + " (" + column + ") VALUES (" + value + ")") == Access.YES;
        boolean update = probe(c, "EXPLAIN UPDATE " + t + " SET " + column + " = " + value + " WHERE 1 = 0") == Access.YES;
        boolean delete = probe(c, "EXPLAIN DELETE FROM " + t + " WHERE 1 = 0") == Access.YES;
        return new Rights(select == Access.YES, insert, update, delete, grants.may("DROP", database, table));
    }

    /**
     * What a refused connection may mean, for Test connection; {@code ""} otherwise. For a refused
     * authentication method the advice follows the method the refusal names (e2e-24 F-10, UX-15),
     * not the TLS mode; never the server's message.
     */
    private static String hint(SQLException e) {
        int code = e.getErrorCode();
        if (code == AUTH_METHOD_REFUSED) {
            String method = MariadbConnector.refusedMethod(e);
            if (method == null) {
                return ALLOWED_METHODS;
            }
            return MariadbConnector.CACHING_SHA2.equals(method) ? CACHING_SHA2_WHY : OTHER_METHOD_HINT;
        }
        if (code == ACCESS_DENIED) {
            return " The server refused the user name or the password.";
        }
        if (code == NO_SUCH_DATABASE) {
            return " The database does not exist; ask a database administrator to create it.";
        }
        if (code == DATABASE_ACCESS_DENIED) {
            return " This account has no right on the database.";
        }
        return "";
    }

    /**
     * The account's own grants and those of its active roles, from {@code SHOW GRANTS}, for the two
     * rights no {@code EXPLAIN} covers: CREATE (on the database or every database) and DROP (which
     * also allows {@code TRUNCATE}). Only the privilege names and the database and table each line
     * names are kept; nothing of a line is ever shown or logged (it may hold the password hash).
     */
    static final class Grants {

        /**
         * {@code GRANT <privileges> ON <database>.<table> TO ...}; role grants ({@code GRANT `r` TO}) do not match.
         * A back-quoted name is read up to 256 characters (MySQL's have at most 64, 128 with escapes or
         * doubled back quotes), so a longer one cannot make the match recurse deep enough to overflow the stack.
         */
        private static final Pattern GRANT = Pattern.compile("^GRANT\\s+(.+?)\\s+ON\\s+(?:TABLE\\s+)?(\\*|`(?:[^`]|``){0,256}`)\\."
                + "(\\*|`(?:[^`]|``){0,256}`)\\s+TO\\s", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

        /**
         * The longest {@code SHOW GRANTS} line that is read; a longer one (no real grant line comes
         * near it) is skipped as unreadable, so a line the server sends bounds the work of parsing it.
         */
        static final int MAX_LINE = 4096;

        private record Grant(List<String> privileges, @CheckForNull String database, @CheckForNull String table) {
        }

        private final List<Grant> grants;

        private Grants(List<Grant> grants) {
            this.grants = grants;
        }

        static Grants of(Connection c) throws SQLException {
            List<Grant> out = new ArrayList<>();
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SHOW GRANTS")) {
                while (rs.next()) {
                    Grant g = parse(rs.getString(1));
                    if (g != null) {
                        out.add(g);
                    }
                }
            }
            return new Grants(out);
        }

        @CheckForNull
        static Grant parse(@CheckForNull String line) {
            if (line == null || line.length() > MAX_LINE) {
                return null;
            }
            Matcher m = GRANT.matcher(line.trim());
            if (!m.find()) {
                return null;
            }
            List<String> privileges = new ArrayList<>();
            for (String p : m.group(1).split(",")) {
                String name = p.trim();
                int column = name.indexOf('(');
                if (column >= 0) {
                    name = name.substring(0, column).trim();
                }
                privileges.add(name.toUpperCase(Locale.ROOT));
            }
            return new Grant(privileges, unquote(m.group(2)), unquote(m.group(3)));
        }

        /** The name of a back-quoted identifier, or {@code null} for {@code *}. */
        @CheckForNull
        private static String unquote(String part) {
            return "*".equals(part) ? null : part.substring(1, part.length() - 1).replace("``", "`");
        }

        /**
         * Whether a grant gives {@code privilege} on {@code table} of {@code database}, or on the
         * database itself when {@code table} is {@code null}.
         */
        boolean may(String privilege, String database, @CheckForNull String table) {
            for (Grant g : grants) {
                List<String> privileges = g.privileges();
                if (!privileges.contains(privilege) && !privileges.contains("ALL PRIVILEGES") && !privileges.contains("ALL")) {
                    continue;
                }
                String onDatabase = g.database();
                String onTable = g.table();
                if (onDatabase == null) {
                    return true; // on *.*
                }
                if (onTable == null) {
                    if (like(database, onDatabase)) {
                        return true; // on the database (a pattern of it)
                    }
                } else if (onDatabase.equals(database) && onTable.equals(table)) {
                    return true; // on the table
                }
            }
            return false;
        }

        /** A {@code %} of a pattern, after {@link #tokens}. */
        private static final int ANY_RUN = -1;

        /** A {@code _} of a pattern, after {@link #tokens}. */
        private static final int ANY_ONE = -2;

        /**
         * Whether {@code name} matches a database pattern of a grant, as MySQL's {@code LIKE} does:
         * {@code %} is any run of characters, {@code _} any one character, and {@code \} makes the
         * next character literal. No regex: the greedy match goes back only to the last {@code %},
         * so it takes at most name length times pattern length steps, whatever the server sent.
         */
        static boolean like(String name, String pattern) {
            int[] p = tokens(pattern);
            int i = 0; // in p
            int n = 0; // in name
            int run = -1; // the last % seen, or -1
            int from = 0; // where in name that % now ends
            while (n < name.length()) {
                if (i < p.length && (p[i] == ANY_ONE || p[i] == name.charAt(n))) {
                    i++;
                    n++;
                } else if (i < p.length && p[i] == ANY_RUN) {
                    run = i++;
                    from = n;
                } else if (run >= 0) {
                    i = run + 1;
                    n = ++from;
                } else {
                    return false;
                }
            }
            while (i < p.length && p[i] == ANY_RUN) {
                i++;
            }
            return i == p.length;
        }

        /** The pattern as characters, {@link #ANY_RUN} and {@link #ANY_ONE}; an escaped character is a character. */
        private static int[] tokens(String pattern) {
            int[] out = new int[pattern.length()];
            int k = 0;
            for (int i = 0; i < pattern.length(); i++) {
                char ch = pattern.charAt(i);
                if (ch == '\\' && i + 1 < pattern.length()) {
                    out[k++] = pattern.charAt(++i);
                } else if (ch == '%') {
                    out[k++] = ANY_RUN;
                } else if (ch == '_') {
                    out[k++] = ANY_ONE;
                } else {
                    out[k++] = ch;
                }
            }
            return Arrays.copyOf(out, k);
        }
    }
}
