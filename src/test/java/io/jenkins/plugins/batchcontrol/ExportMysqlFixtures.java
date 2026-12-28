package io.jenkins.plugins.batchcontrol;

import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;
import io.jenkins.plugins.batchcontrol.ops.export.MysqlExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.TlsMode;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MySQL / MariaDB side of the D-89b rows (docs/DESIGN-RECORD-EXPORT.md section 11a; matrix rows
 * T-14-97 .. T-14-128, note 416): one embedded MariaDB per test class (MariaDB4j 3.3.1 with the
 * MariaDB 11.4.5 binaries of the pom; the server starts in well under a second), a fresh database
 * per row, readers for the {@code bc_*} tables, users with chosen rights, the shipped DDL, and the
 * target kind with the values most rows use.
 *
 * <p><b>Platforms.</b> MariaDB4j publishes 11.4.5 for Linux x64, Windows x64 and macOS arm64 only.
 * Elsewhere a class that needs the server is skipped by assumption; on a supported platform a server
 * that does not start is a failure.
 *
 * <p><b>Grant checks.</b> MariaDB4j starts the server with {@code --skip-grant-tables}, under which
 * every login succeeds with every right. {@link Mdb#start} therefore connects once as {@code root},
 * runs {@code FLUSH PRIVILEGES} (which turns the grant checks on for every later connection), drops
 * the anonymous users {@code mysql_install_db} creates ({@code ''@'localhost'} and
 * {@code ''@'<host name>'}; a connection from {@code 127.0.0.1} would otherwise match the anonymous
 * {@code localhost} user before {@code 'name'@'%'} and be refused), and creates the fixture's own
 * administrator {@value #ADMIN}. It then checks that a wrong password is refused, so no row can pass
 * because the server checks nothing. The same happens after {@link Mdb#startAgain()}, since a
 * restarted server skips the grant tables again. Setup and assertions go over JDBC:
 * {@code DB.run(sql)} never reports a failing statement.
 *
 * <p><b>Paths.</b> Each class gets its own base and data directory (surefire runs classes in
 * parallel forks). The Unix socket lives in a short directory under {@code /tmp}: the default under
 * {@code target/tmp} exceeds the 103-byte limit of a socket path and the server dies after a 30 s
 * wait. Windows uses no socket file.
 *
 * <p>The JDBC driver of the fixture is MariaDB Connector/J 4.0.0 from the test classpath, the same
 * driver the plugin sees under {@code JenkinsRule}. The fixture's connections use
 * {@code sslMode=disable} to {@code 127.0.0.1} unless a row says otherwise.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 8, 11 and 11a and the frozen D-89 contract
 * (section 12); no src/main knowledge.
 */
final class ExportMysqlFixtures {

    /** The kind's class name, as in {@code descriptorByName/<class>/<method>} (contract section 12). */
    static final String MYSQL_TYPE = "io.jenkins.plugins.batchcontrol.ops.export.MysqlExportTarget";

    /** The text column collation on MariaDB, keys included (design 11a as amended in c609f137; contract section 12). */
    static final String MARIADB_COLLATION = "utf8mb4_nopad_bin";

    /**
     * The columns design 11a makes {@code JSON} ("{@code JSON} for {@code jsonb} and for the list
     * columns"): section 11's {@code jsonb} and {@code text[]} columns. They are no text columns, so
     * the text column collation rule does not apply to them (on MariaDB a {@code JSON} column is a
     * {@code LONGTEXT} with the server's {@code utf8mb4_bin}).
     */
    static final Set<String> JSON_COLUMNS = Set.of("payload", "parameters", "approver_changes", "approvers", "actions", "created_items",
            "changed_items", "rerun_request_ids");

    /** The shipped DDL, a class path resource (design 11a; contract section 12). */
    static final String DDL_RESOURCE = "io/jenkins/plugins/batchcontrol/ops/sql/mysql/V1__tables.sql";

    /** The placeholder the shipped DDL carries for the flavour's collation (contract section 12). */
    static final String COLLATION_PLACEHOLDER = "${collation}";

    /** The SHA-256 key column where a key value may exceed the key limit (contract section 12). */
    static final String KEY_HASH_COLUMN = "key_sha256";

    /** The fixture's own administrator (all rights, grant option). */
    static final String ADMIN = "bc_fixture_admin";

    private ExportMysqlFixtures() {
        // utility class
    }

    // ------------------------------------------------------------------ platform

    static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /** Linux x64, Windows x64 or macOS arm64: the platforms MariaDB4j publishes 11.4.5 for. */
    static boolean supportedPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean amd64 = "amd64".equals(arch) || "x86_64".equals(arch);
        boolean arm64 = "aarch64".equals(arch) || "arm64".equals(arch);
        return (os.contains("linux") && amd64) || (os.startsWith("windows") && amd64) || ((os.contains("mac") || os.contains("darwin")) && arm64);
    }

    static void assumeSupportedPlatform() {
        Assumptions.assumeTrue(supportedPlatform(), "MariaDB4j 11.4.5 has binaries for Linux x64, Windows x64 and macOS arm64 only; this is "
                + System.getProperty("os.name") + " " + System.getProperty("os.arch"));
    }

    // ------------------------------------------------------------------ the target kind

    /** A MySQL / MariaDB target without TLS ({@code DISABLE}, allowed to a loopback address only). */
    static MysqlExportTarget mysql(String name, String host, int port, String database, String credentialsId) {
        MysqlExportTarget t = new MysqlExportTarget(name, host, database, credentialsId);
        t.setPort(port);
        t.setTlsMode(TlsMode.DISABLE);
        return t;
    }

    /** {@code mysql(...)} with the given TLS mode. */
    static MysqlExportTarget mysql(String name, String host, int port, String database, String credentialsId, TlsMode mode) {
        MysqlExportTarget t = mysql(name, host, port, database, credentialsId);
        t.setTlsMode(mode);
        return t;
    }

    static String testConnection() {
        return "descriptorByName/" + MYSQL_TYPE + "/testConnection";
    }

    /** The Test connection query for a database on {@code 127.0.0.1:port}. */
    static String probe(int port, String database, String tlsMode, String credentialsId) {
        return "host=127.0.0.1&port=" + port + "&database=" + database + "&tlsMode=" + tlsMode + "&credentialsId=" + credentialsId;
    }

    // ------------------------------------------------------------------ the shipped DDL

    /** The shipped {@code ops/sql/mysql/V1__tables.sql}, as text. */
    static String shippedDdl() throws IOException {
        try (InputStream in = MysqlExportTarget.class.getClassLoader().getResourceAsStream(DDL_RESOURCE)) {
            assertNotNull(in, "the plugin ships " + DDL_RESOURCE + " (design 11a)");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The shipped DDL with its collation placeholder filled, as a database administrator runs it. */
    static String ddl(String collation) throws IOException {
        String script = shippedDdl();
        assertTrue(script.contains(COLLATION_PLACEHOLDER), "premise: the shipped DDL carries the placeholder " + COLLATION_PLACEHOLDER);
        return script.replace(COLLATION_PLACEHOLDER, collation);
    }

    /**
     * The statements of a script: split at {@code ;} outside quotes, back-quoted names and comments;
     * comments and empty statements dropped.
     */
    static List<String> statements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int n = script.length();
        for (int i = 0; i < n; i++) {
            char c = script.charAt(i);
            if (c == '-' && i + 1 < n && script.charAt(i + 1) == '-' && (i + 2 >= n || Character.isWhitespace(script.charAt(i + 2)))) {
                while (i < n && script.charAt(i) != '\n') {
                    i++;
                }
                cur.append('\n');
            } else if (c == '#') {
                while (i < n && script.charAt(i) != '\n') {
                    i++;
                }
                cur.append('\n');
            } else if (c == '/' && i + 1 < n && script.charAt(i + 1) == '*') {
                int end = script.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 1;
                cur.append(' ');
            } else if (c == '\'' || c == '"' || c == '`') {
                int j = i + 1;
                while (j < n && script.charAt(j) != c) {
                    if (script.charAt(j) == '\\' && c != '`') {
                        j++;
                    }
                    j++;
                }
                cur.append(script, i, Math.min(j + 1, n));
                i = j;
            } else if (c == ';') {
                if (!cur.toString().isBlank()) {
                    out.add(cur.toString().trim());
                }
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().isBlank()) {
            out.add(cur.toString().trim());
        }
        return out;
    }

    /** The {@code CREATE TABLE} statement of {@code table} in {@code statements}; fails unless there is exactly one. */
    static String createTable(List<String> statements, String table) {
        Pattern p = Pattern.compile("(?is)^CREATE\\s+TABLE\\s+(IF\\s+NOT\\s+EXISTS\\s+)?`?" + Pattern.quote(table) + "`?\\s*\\(.*");
        List<String> found = statements.stream().filter(s -> p.matcher(s).matches()).toList();
        assertEquals(1, found.size(), "the shipped DDL creates " + table + " once: " + found);
        return found.get(0);
    }

    // ------------------------------------------------------------------ the embedded server

    /** One embedded MariaDB for a test class. */
    static final class Mdb implements AutoCloseable {
        private final DB db;
        private final Path work;
        private final Path socketDir;
        private final String adminPassword = "fixture-" + UUID.randomUUID().toString().replace("-", "");
        /** How long a server may take to say it is ready for connections (MariaDB4j's default is 30 s). */
        private static final int START_WAIT_MS = 120_000;

        private final AtomicInteger seq = new AtomicInteger();
        private volatile boolean running;

        private Mdb(DB db, Path work, Path socketDir) {
            this.db = db;
            this.work = work;
            this.socketDir = socketDir;
        }

        /**
         * Starts a server for {@code owner} with extra server arguments (for example
         * {@code --skip-ssl}) and turns the grant checks on. Skips the class on a platform without
         * binaries.
         */
        static Mdb start(Class<?> owner, String... serverArgs) throws Exception {
            assumeSupportedPlatform();
            Path work = Files.createTempDirectory("bcm-" + owner.getSimpleName() + "-");
            DBConfigurationBuilder b = DBConfigurationBuilder.newBuilder();
            b.setPort(0);
            b.setBaseDir(work.resolve("base").toFile());
            b.setDataDir(work.resolve("data").toFile());
            b.setTmpDir(work.resolve("tmp").toString());
            Path socketDir = null;
            if (!windows()) {
                socketDir = Files.createTempDirectory(Path.of("/tmp"), "bcm");
                b.setSocket(socketDir.resolve("m.sock").toString());
            }
            for (String arg : serverArgs) {
                b.addArg(arg);
            }
            DB db = DB.newEmbeddedDB(b.build());
            patientStart(db);
            Mdb m = new Mdb(db, work, socketDir);
            m.up();
            return m;
        }

        /**
         * MariaDB4j waits 30 s for "ready for connections" and has no setting for it. A busy CI runner
         * needed longer: on 2026-12-22 the server did not start in time three times, on Linux (JDK 21 and
         * 25) and on Windows, in classes the change under test did not touch. The protected field is
         * raised on this instance, so a restart of the same server (the outage test) waits as long.
         */
        private static void patientStart(DB db) throws ReflectiveOperationException {
            Field wait = DB.class.getDeclaredField("dbStartMaxWaitInMS");
            wait.setAccessible(true);
            wait.setInt(db, START_WAIT_MS);
        }

        private void up() throws Exception {
            db.start();
            running = true;
            Properties p = props("sslMode", "disable");
            p.setProperty("user", "root");
            p.setProperty("password", "");
            try (Connection root = new org.mariadb.jdbc.Driver().connect(url("mysql"), p); Statement s = root.createStatement()) {
                // the server runs with --skip-grant-tables; FLUSH PRIVILEGES turns the grant checks on for later connections
                s.execute("FLUSH PRIVILEGES");
                List<String> anonymous = new ArrayList<>();
                try (ResultSet r = s.executeQuery("SELECT host FROM mysql.user WHERE user = ''")) {
                    while (r.next()) {
                        anonymous.add(r.getString(1));
                    }
                }
                for (String host : anonymous) {
                    s.execute("DROP USER ''@'" + host.replace("'", "''") + "'");
                }
                s.execute("CREATE USER IF NOT EXISTS '" + ADMIN + "'@'%' IDENTIFIED BY '" + adminPassword + "'");
                s.execute("GRANT ALL PRIVILEGES ON *.* TO '" + ADMIN + "'@'%' WITH GRANT OPTION");
            }
            try (Connection c = connect("mysql")) {
                assertTrue(c.isValid(5), "fixture: the administrator logs in");
            }
            assertThrows(SQLException.class, () -> {
                try (Connection c = connectAs("mysql", ADMIN, adminPassword + "-wrong", props("sslMode", "disable"))) {
                    c.isValid(5);
                }
            }, "fixture: the grant checks are on (a wrong password is refused)");
        }

        int port() {
            return db.getConfiguration().getPort();
        }

        String adminPassword() {
            return adminPassword;
        }

        /** Stops the server (a database that goes down); the data directory is kept. */
        void stop() throws Exception {
            db.stop();
            running = false;
        }

        /** Starts a stopped server again on the same port and data, with the grant checks on. */
        void startAgain() throws Exception {
            up();
        }

        String url(String database) {
            return "jdbc:mariadb://127.0.0.1:" + port() + "/" + database;
        }

        /** Creates a fresh database named {@code bc_<prefix>_<n>} and returns its name. */
        String newDatabase(String prefix) throws SQLException {
            String name = "bc_" + prefix + "_" + seq.incrementAndGet();
            assertTrue(name.matches("[a-z_][a-z0-9_]{0,63}"), "fixture: a database name of the rows' own: " + name);
            exec("mysql", "CREATE DATABASE `" + name + "`");
            return name;
        }

        /** A connection as the fixture's administrator, without TLS. */
        Connection connect(String database) throws SQLException {
            return connectAs(database, ADMIN, adminPassword, props("sslMode", "disable"));
        }

        Connection connectAs(String database, String user, String password, Properties extra) throws SQLException {
            Properties p = new Properties();
            p.putAll(extra);
            p.setProperty("user", user);
            p.setProperty("password", password);
            Connection c = new org.mariadb.jdbc.Driver().connect(url(database), p);
            assertNotNull(c, "fixture: the driver accepts " + url(database));
            return c;
        }

        void exec(String database, String... statements) throws SQLException {
            try (Connection c = connect(database); Statement s = c.createStatement()) {
                for (String sql : statements) {
                    s.execute(sql);
                }
            }
        }

        /** Runs a whole script, statement by statement, as the administrator. */
        void runScript(String database, String script) throws SQLException {
            exec(database, statements(script).toArray(new String[0]));
        }

        /** Rows of a query as column label to text ({@code ResultSet#getString}). */
        List<Map<String, String>> query(String database, String sql, Object... args) throws SQLException {
            try (Connection c = connect(database); PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                List<Map<String, String>> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    while (rs.next()) {
                        Map<String, String> row = new LinkedHashMap<>();
                        for (int k = 1; k <= md.getColumnCount(); k++) {
                            row.put(md.getColumnLabel(k), rs.getString(k));
                        }
                        out.add(row);
                    }
                }
                return out;
            }
        }

        long count(String database, String sql, Object... args) throws SQLException {
            List<Map<String, String>> rows = query(database, sql, args);
            return Long.parseLong(rows.get(0).values().iterator().next());
        }

        /** The table names of {@code database}. */
        Set<String> tables(String database) throws SQLException {
            Set<String> out = new TreeSet<>();
            for (Map<String, String> row : query("information_schema",
                    "SELECT TABLE_NAME AS t FROM information_schema.TABLES WHERE TABLE_SCHEMA = ?", database)) {
                out.add(row.get("t"));
            }
            return out;
        }

        /** The column names of {@code database.table}. */
        Set<String> columns(String database, String table) throws SQLException {
            Set<String> out = new TreeSet<>();
            for (Map<String, String> row : query("information_schema",
                    "SELECT COLUMN_NAME AS c FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?", database, table)) {
                out.add(row.get("c"));
            }
            return out;
        }

        /**
         * Every column of {@code database} that has a collation (every character, text, enum and
         * set column) except {@link #JSON_COLUMNS}, as {@code table.column} to its collation: the
         * text columns of design 11a.
         */
        Map<String, String> textColumnCollations(String database) throws SQLException {
            Map<String, String> out = new TreeMap<>();
            for (Map<String, String> row : query("information_schema",
                    "SELECT TABLE_NAME AS t, COLUMN_NAME AS c, COLLATION_NAME AS k FROM information_schema.COLUMNS"
                            + " WHERE TABLE_SCHEMA = ? AND COLLATION_NAME IS NOT NULL", database)) {
                if (!JSON_COLUMNS.contains(row.get("c"))) {
                    out.put(row.get("t") + "." + row.get("c"), row.get("k"));
                }
            }
            return out;
        }

        /**
         * Every character column of a PRIMARY or UNIQUE key of {@code database}, as
         * {@code table.column} to its collation.
         */
        Map<String, String> uniqueKeyCollations(String database) throws SQLException {
            Map<String, String> out = new TreeMap<>();
            for (Map<String, String> row : query("information_schema",
                    "SELECT s.TABLE_NAME AS t, s.COLUMN_NAME AS c, c.COLLATION_NAME AS k FROM information_schema.STATISTICS s"
                            + " JOIN information_schema.COLUMNS c ON c.TABLE_SCHEMA = s.TABLE_SCHEMA AND c.TABLE_NAME = s.TABLE_NAME"
                            + " AND c.COLUMN_NAME = s.COLUMN_NAME WHERE s.TABLE_SCHEMA = ? AND s.NON_UNIQUE = 0", database)) {
                if (row.get("k") != null) {
                    out.put(row.get("t") + "." + row.get("c"), row.get("k"));
                }
            }
            return out;
        }

        /**
         * Every row of {@code table} as one line {@code column=value|...} over the columns not in
         * {@code excluded}, sorted, so two states compare row by row. Table names are the rows' own
         * constants; {@code where} is a constant SQL condition or null.
         */
        List<String> rows(String database, String table, Set<String> excluded, String where) throws SQLException {
            List<String> out = new ArrayList<>();
            for (Map<String, String> row : query(database, "SELECT * FROM `" + table + "`" + (where == null ? "" : " WHERE " + where))) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> e : new TreeMap<>(row).entrySet()) {
                    if (!excluded.contains(e.getKey())) {
                        sb.append(e.getKey()).append('=').append(e.getValue()).append('|');
                    }
                }
                out.add(sb.toString());
            }
            Collections.sort(out);
            return out;
        }

        /** {@code CREATE USER 'user'@'%' IDENTIFIED BY 'password'} (the server's default method, {@code mysql_native_password}). */
        void createUser(String user, String password) throws SQLException {
            exec("mysql", "CREATE USER '" + user + "'@'%' IDENTIFIED BY '" + password + "'");
        }

        /** The authentication method the server uses for {@code user}. */
        String authPlugin(String user) throws SQLException {
            List<Map<String, String>> rows = query("mysql", "SELECT plugin AS p FROM mysql.user WHERE user = ? AND host = '%'", user);
            assertEquals(1, rows.size(), "fixture: one account " + user + "@%");
            return rows.get(0).get("p");
        }

        @Override
        public void close() throws Exception {
            try {
                if (running) {
                    db.stop();
                    running = false;
                }
            } finally {
                deleteQuietly(work);
                if (socketDir != null) {
                    deleteQuietly(socketDir);
                }
            }
        }

        private static void deleteQuietly(Path root) {
            if (!Files.exists(root)) {
                return;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException e) {
                // left for the build's clean
            }
        }
    }

    static Properties props(String... keyValues) {
        Properties p = new Properties();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            p.setProperty(keyValues[i], keyValues[i + 1]);
        }
        return p;
    }

    /** A random password of the rows' own (letters and digits, so it needs no quoting in SQL). */
    static String password(String label) {
        return label + UUID.randomUUID().toString().replace("-", "");
    }
}
