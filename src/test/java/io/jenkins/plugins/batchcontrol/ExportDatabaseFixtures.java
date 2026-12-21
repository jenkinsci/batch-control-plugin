package io.jenkins.plugins.batchcontrol;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The PostgreSQL side of the D-89 rows (matrix note 408): one embedded PostgreSQL per test class
 * (embedded-postgres 2.2.3 with the PostgreSQL 15.20 binaries of the pom; initdb costs seconds and
 * surefire runs a JVM per class), a fresh database per row, readers for the {@code bc_*} tables of
 * design section 11, a Username with password credential for a target, and a TCP proxy that stands
 * for a database that goes down and comes back, or that accepts and never answers.
 *
 * <p>The embedded server listens on {@code localhost} without TLS (except a server from
 * {@link Pg#startWithTls()}) and trusts every local login (the password is not checked), so a
 * target connects with {@code tlsMode: DISABLE} to {@code 127.0.0.1}. The JDBC driver is the one the optional PostgreSQL API plugin bundles
 * (42.7.11); the tests add none.
 *
 * <p>Written from docs/DESIGN-RECORD-EXPORT.md sections 7, 8 and 11 and the frozen D-89 contract; no
 * src/main knowledge.
 */
final class ExportDatabaseFixtures {

    /** The 13 tables of design section 11. */
    static final List<String> TABLES = List.of("bc_event", "bc_source", "bc_run", "bc_change", "bc_request_transition",
            "bc_incident_transition", "bc_run_request", "bc_grant_request", "bc_activation_request", "bc_grant",
            "bc_activation_state", "bc_incident", "bc_schema_version");

    /** The history tables (insert only) of design section 11. */
    static final List<String> HISTORY_TABLES = List.of("bc_run", "bc_change", "bc_request_transition", "bc_incident_transition");

    /** The current tables (one row per entity) of design section 11. */
    static final List<String> CURRENT_TABLES = List.of("bc_run_request", "bc_grant_request", "bc_activation_request", "bc_grant",
            "bc_activation_state", "bc_incident");

    /** The columns of design section 11 (besides {@code instance_id} and, on current tables, {@code last_event_id}, {@code last_event_at}, {@code deleted_at}). */
    static final Map<String, List<String>> COLUMNS = columns();

    private static Map<String, List<String>> columns() {
        Map<String, List<String>> c = new LinkedHashMap<>();
        c.put("bc_event", List.of("event_id", "stream", "stream_month", "stream_offset", "category", "entity", "entity_key", "op",
                "transition_from", "transition_to", "recovered", "at", "payload", "written_at"));
        c.put("bc_source", List.of("root_url", "first_seen_at", "last_seen_at"));
        c.put("bc_run", List.of("run_id", "job_full_name", "build_number", "cause_type", "result", "started_at", "duration_ms",
                "started_by", "parameters", "aborted_by", "run_request_id", "appended_at", "event_id"));
        c.put("bc_change", List.of("change_id", "change_type", "target", "changed_by", "at", "grant_id", "detail", "has_diff", "diff",
                "diff_truncated", "event_id"));
        c.put("bc_request_transition", List.of("event_id", "request_kind", "request_id", "from_status", "to_status", "actor", "at",
                "recovered"));
        c.put("bc_incident_transition", List.of("incident_id", "status", "actor", "at", "comment"));
        c.put("bc_run_request", List.of("id", "job_full_name", "requester", "reason", "parameters", "approvers", "status", "created_at",
                "decided_by", "decided_at", "decision_comment", "self_approved", "approver_changes", "incident_id", "queued_at",
                "executed_run_id", "executed_at", "invalidation_reason"));
        c.put("bc_grant_request", List.of("id", "scope_type", "scope_full_name", "item_kind", "actions", "duration_minutes",
                "create_name_pattern", "requester", "reason", "approvers", "status", "created_at", "decided_by", "decided_at",
                "decision_comment", "self_approved", "approver_changes"));
        c.put("bc_activation_request", List.of("id", "job_full_name", "action", "requester", "reason", "approvers", "status",
                "created_at", "decided_by", "decided_at", "decision_comment", "self_approved", "approver_changes"));
        c.put("bc_grant", List.of("id", "grant_request_id", "holder", "scope_type", "scope_full_name", "item_kind", "actions",
                "create_name_pattern", "granted_at", "expires_at", "revoked_at", "revoked_by", "revoked_reason", "created_items",
                "changed_items"));
        c.put("bc_activation_state", List.of("job_full_name", "activated", "activated_by", "activated_at", "request_id",
                "deactivated_by", "deactivated_at", "previous_key"));
        c.put("bc_incident", List.of("id", "run_id", "job_full_name", "result", "status", "parameters", "rerun_request_ids",
                "resolved_by_run_id", "created_at", "run_started_at", "log_tail"));
        c.put("bc_schema_version", List.of("version"));
        return Collections.unmodifiableMap(c);
    }

    private ExportDatabaseFixtures() {
        // utility class
    }

    /** One embedded PostgreSQL server for a test class. */
    static final class Pg implements AutoCloseable {
        private final EmbeddedPostgres pg;
        private final AtomicInteger seq = new AtomicInteger();

        private Pg(EmbeddedPostgres pg) {
            this.pg = pg;
        }

        static Pg start() throws IOException {
            return new Pg(EmbeddedPostgres.builder().start());
        }

        /**
         * A server whose {@code pg_hba.conf} begins with {@code firstLines}, ahead of the trust lines
         * initdb writes (the first matching line wins), so the named roles must authenticate with
         * the given method while every other login stays trusted (security-42 S-42-02, matrix note
         * 410). The file is changed after initdb and before the server starts.
         */
        static Pg startWithHba(String... firstLines) throws IOException {
            return new Pg(EmbeddedPostgres.builder().setDataDirectoryCustomizer(dir -> {
                Path hba = dir.toPath().resolve("pg_hba.conf");
                try {
                    String original = Files.readString(hba, StandardCharsets.UTF_8);
                    Files.writeString(hba, String.join("\n", firstLines) + "\n" + original, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).start());
        }

        /**
         * A server with {@code ssl=on} (matrix note 415): a self-signed certificate for
         * {@code localhost} and {@code 127.0.0.1} and its key, made by the JDK's {@code keytool},
         * are written to the data directory as {@code server.crt} and {@code server.key} (the
         * server's default file names, key readable by the owner only) after initdb and before the
         * server starts. The trust lines initdb writes are {@code host} lines, which match a
         * connection with TLS and one without, so a target may connect with {@code DISABLE} or with
         * {@code REQUIRE} (design section 8: encrypts without checking the certificate). The two
         * {@code verify} modes cannot connect: the certificate is not in the controller's trust
         * store. The embedded server ships OpenSSL on every platform of the pom (libssl in the
         * Linux, macOS and Windows binaries of 15.20.0).
         */
        static Pg startWithTls() throws Exception {
            Path work = Files.createTempDirectory("export-test-tls");
            try {
                String password = "export-test-" + Long.toHexString(System.nanoTime());
                Path keystore = work.resolve("server.p12");
                String exe = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("windows") ? "keytool.exe" : "keytool";
                Path keytool = Path.of(System.getProperty("java.home"), "bin", exe);
                Process p = new ProcessBuilder(keytool.toString(), "-genkeypair", "-noprompt", "-alias", "server", "-keyalg", "RSA",
                        "-keysize", "2048", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                        "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", password, "-keypass", password)
                        .redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (!p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS) || p.exitValue() != 0) {
                    throw new IOException("fixture: " + keytool + " could not make the server certificate: " + out);
                }
                java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
                try (InputStream in = Files.newInputStream(keystore)) {
                    ks.load(in, password.toCharArray());
                }
                String key = pem("PRIVATE KEY", ks.getKey("server", password.toCharArray()).getEncoded());
                String certificate = pem("CERTIFICATE", ks.getCertificate("server").getEncoded());
                return new Pg(EmbeddedPostgres.builder().setServerConfig("ssl", "on").setDataDirectoryCustomizer(dir -> {
                    try {
                        Files.writeString(dir.toPath().resolve("server.crt"), certificate, StandardCharsets.US_ASCII);
                        Path keyFile = dir.toPath().resolve("server.key");
                        Files.writeString(keyFile, key, StandardCharsets.US_ASCII);
                        if (keyFile.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                            // the server refuses a key file that the group or others may read
                            Files.setPosixFilePermissions(keyFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }).start());
            } finally {
                try (java.util.stream.Stream<Path> files = Files.list(work)) {
                    for (Path f : (Iterable<Path>) files::iterator) {
                        Files.deleteIfExists(f);
                    }
                }
                Files.deleteIfExists(work);
            }
        }

        private static String pem(String type, byte[] der) {
            return "-----BEGIN " + type + "-----\n"
                    + java.util.Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                    + "\n-----END " + type + "-----\n";
        }

        int port() {
            return pg.getPort();
        }

        /** Creates a fresh database named {@code <prefix>_<n>} and returns its name. */
        String newDatabase(String prefix) throws SQLException {
            String name = prefix + "_" + seq.incrementAndGet();
            try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
                s.execute("CREATE DATABASE " + name);
            }
            return name;
        }

        Connection connect(String database) throws SQLException {
            return pg.getDatabase("postgres", database).getConnection();
        }

        void exec(String database, String... statements) throws SQLException {
            try (Connection c = connect(database); Statement s = c.createStatement()) {
                for (String sql : statements) {
                    s.execute(sql);
                }
            }
        }

        /** Rows of a query as column name to text ({@code ResultSet#getString}). */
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
                            row.put(md.getColumnName(k), rs.getString(k));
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

        /** The table names of {@code schema}. */
        Set<String> tables(String database, String schema) throws SQLException {
            Set<String> out = new TreeSet<>();
            for (Map<String, String> row : query(database,
                    "SELECT table_name FROM information_schema.tables WHERE table_schema = ?", schema)) {
                out.add(row.get("table_name"));
            }
            return out;
        }

        /**
         * Every row of {@code schema.table} as one line {@code column=value|...} over the columns not
         * in {@code excluded}, sorted, so two tables compare row by row. Schema and table names are
         * the rows' own constants.
         */
        List<String> rows(String database, String schema, String table, Set<String> excluded) throws SQLException {
            List<String> out = new ArrayList<>();
            for (Map<String, String> row : query(database, "SELECT * FROM " + schema + "." + table)) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> e : new java.util.TreeMap<>(row).entrySet()) {
                    if (!excluded.contains(e.getKey())) {
                        sb.append(e.getKey()).append('=').append(e.getValue()).append('|');
                    }
                }
                out.add(sb.toString());
            }
            Collections.sort(out);
            return out;
        }

        /** The column names of {@code schema.table}. */
        Set<String> columns(String database, String schema, String table) throws SQLException {
            Set<String> out = new TreeSet<>();
            for (Map<String, String> row : query(database,
                    "SELECT column_name FROM information_schema.columns WHERE table_schema = ? AND table_name = ?", schema, table)) {
                out.add(row.get("column_name"));
            }
            return out;
        }

        /** As {@link #rows(String, String, String, Set)}, over the rows matching {@code where} (a constant SQL condition). */
        List<String> rows(String database, String schema, String table, Set<String> excluded, String where) throws SQLException {
            List<String> out = new ArrayList<>();
            for (Map<String, String> row : query(database, "SELECT * FROM " + schema + "." + table + " WHERE " + where)) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> e : new java.util.TreeMap<>(row).entrySet()) {
                    if (!excluded.contains(e.getKey())) {
                        sb.append(e.getKey()).append('=').append(e.getValue()).append('|');
                    }
                }
                out.add(sb.toString());
            }
            Collections.sort(out);
            return out;
        }

        @Override
        public void close() throws IOException {
            pg.close();
        }
    }

    /** Adds a Username with password credential to the system store (a database target's credential, design section 8). */
    static void databaseCredential(String id, String user, String password) throws Exception {
        databaseCredential(id, user, password, CredentialsScope.GLOBAL);
    }

    /** As {@link #databaseCredential(String, String, String)} with the given scope (security-42 S-42-05). */
    static void databaseCredential(String id, String user, String password, CredentialsScope scope) throws Exception {
        SystemCredentialsProvider store = SystemCredentialsProvider.getInstance();
        store.getCredentials().add(new UsernamePasswordCredentialsImpl(scope, id, "D-89 test " + id, user, password));
        store.save();
    }

    /**
     * A TCP proxy on {@code 127.0.0.1:0} in front of a local port that keeps every byte the clients
     * sent (security-42 S-42-02): a connection without TLS carries the PostgreSQL protocol in the
     * clear, so a password sent in clear text is in these bytes, and a SCRAM exchange is not.
     */
    static final class SniffingProxy implements AutoCloseable {
        private final ServerSocket server;
        private final int targetPort;
        private final ByteArrayOutputStream fromClients = new ByteArrayOutputStream();
        private final Set<Socket> open = ConcurrentHashMap.newKeySet();
        final AtomicInteger accepted = new AtomicInteger();

        SniffingProxy(int targetPort) throws IOException {
            this.targetPort = targetPort;
            this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::acceptLoop, "export-test-sniffer-" + server.getLocalPort());
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return server.getLocalPort();
        }

        /** Whether any client sent the UTF-8 bytes of {@code text} since the start or the last {@link #clear()}. */
        boolean clientsSent(String text) {
            byte[] needle = text.getBytes(StandardCharsets.UTF_8);
            byte[] seen;
            synchronized (fromClients) {
                seen = fromClients.toByteArray();
            }
            outer:
            for (int i = 0; i + needle.length <= seen.length; i++) {
                for (int k = 0; k < needle.length; k++) {
                    if (seen[i + k] != needle[k]) {
                        continue outer;
                    }
                }
                return true;
            }
            return false;
        }

        /** The number of bytes the clients sent since the start or the last {@link #clear()}. */
        int clientBytes() {
            synchronized (fromClients) {
                return fromClients.size();
            }
        }

        void clear() {
            synchronized (fromClients) {
                fromClients.reset();
            }
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                Socket client;
                try {
                    client = server.accept();
                } catch (IOException e) {
                    return;
                }
                accepted.incrementAndGet();
                open.add(client);
                try {
                    Socket upstream = new Socket(InetAddress.getLoopbackAddress(), targetPort);
                    open.add(upstream);
                    pump(client, upstream, true);
                    pump(upstream, client, false);
                } catch (IOException e) {
                    quietly(client);
                }
            }
        }

        private void pump(Socket from, Socket to, boolean record) {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[8192];
                try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (record) {
                            synchronized (fromClients) {
                                fromClients.write(buf, 0, n);
                            }
                        }
                        out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (IOException e) {
                    // a side closed
                } finally {
                    quietly(from);
                    quietly(to);
                }
            }, "export-test-sniffer-pump");
            t.setDaemon(true);
            t.start();
        }

        private void quietly(Socket s) {
            open.remove(s);
            try {
                s.close();
            } catch (IOException e) {
                // already closed
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket s : new ArrayList<>(open)) {
                quietly(s);
            }
        }
    }

    /**
     * A TCP proxy on {@code 127.0.0.1:0} in front of a local port. {@link Mode#UP} forwards;
     * {@link Mode#DOWN} closes every open connection and closes each new one at once (a database
     * that is stopped); {@link Mode#HOLD} accepts and never reads or answers (a database that does
     * not respond).
     */
    static final class TcpProxy implements AutoCloseable {
        enum Mode { UP, DOWN, HOLD }

        private final ServerSocket server;
        private final int targetPort;
        private volatile Mode mode;
        private final Set<Socket> open = ConcurrentHashMap.newKeySet();
        final AtomicInteger accepted = new AtomicInteger();
        private final Thread acceptor;

        TcpProxy(int targetPort, Mode mode) throws IOException {
            this.targetPort = targetPort;
            this.mode = mode;
            this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            this.acceptor = new Thread(this::acceptLoop, "export-test-proxy-" + server.getLocalPort());
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return server.getLocalPort();
        }

        void mode(Mode m) {
            this.mode = m;
            if (m != Mode.UP) {
                closeAll();
            }
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                Socket client;
                try {
                    client = server.accept();
                } catch (IOException e) {
                    return;
                }
                accepted.incrementAndGet();
                Mode m = mode;
                if (m == Mode.DOWN) {
                    quietly(client);
                    continue;
                }
                open.add(client);
                if (m == Mode.HOLD) {
                    continue;
                }
                try {
                    Socket upstream = new Socket(InetAddress.getLoopbackAddress(), targetPort);
                    open.add(upstream);
                    pump(client, upstream);
                    pump(upstream, client);
                } catch (IOException e) {
                    quietly(client);
                }
            }
        }

        private void pump(Socket from, Socket to) {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[8192];
                try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (IOException e) {
                    // a side closed
                } finally {
                    quietly(from);
                    quietly(to);
                }
            }, "export-test-proxy-pump");
            t.setDaemon(true);
            t.start();
        }

        private void closeAll() {
            for (Socket s : new ArrayList<>(open)) {
                quietly(s);
            }
        }

        private void quietly(Socket s) {
            open.remove(s);
            try {
                s.close();
            } catch (IOException e) {
                // already closed
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
            closeAll();
        }
    }
}
