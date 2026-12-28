package io.jenkins.plugins.batchcontrol.ops.export;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;

/**
 * D-89: the only class that links {@code org.postgresql.*} (contract section 2, "Driver rules"). It
 * is loaded only after {@link DatabaseExportTarget#isDriverAvailable()} found the PostgreSQL API
 * plugin, which carries the driver, so batch-control loads normally without it. The driver is
 * used directly, never through {@code DriverManager}.
 */
final class PostgresConnector {

    private PostgresConnector() {
    }

    /** Whether the driver knows the connection property {@code name} (an older driver ignores one it does not know). */
    static boolean knows(String name) {
        return org.postgresql.PGProperty.forName(name) != null;
    }

    static Connection connect(String url, Properties properties) throws SQLException {
        Connection c = new org.postgresql.Driver().connect(url, properties);
        if (c == null) {
            throw new SQLException("The driver did not accept the connection", "08001");
        }
        return c;
    }
}
