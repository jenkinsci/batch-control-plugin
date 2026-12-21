package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89b (docs/DESIGN-RECORD-EXPORT.md section 11a): the SQL of one kind of database target. The
 * shared {@link DatabaseWriter} decides what an event becomes (the mapping rules of section 11, the
 * values of each column, U+0000 as U+FFFD); a dialect only writes it: how it connects, checks and
 * creates the tables, binds a value of a column, and expresses "a duplicate changes nothing" and
 * "write the current row only for a newer event". {@link PostgresDialect} is the PostgreSQL writer
 * of D-89, {@link MysqlDialect} the MySQL / MariaDB one.
 *
 * <p>A dialect builds SQL text from the plugin's own identifiers only (the fixed table and column
 * names of section 11, checked by {@link DatabaseWriter#identifier}); every value is a bound
 * parameter.
 */
@Restricted(NoExternalUse.class)
abstract class SqlDialect {

    /** Whether the plugin that carries the driver is installed. */
    abstract boolean driverAvailable();

    /** The fixed failure text while it is not ("the ... API plugin is not installed"). */
    abstract String noDriver();

    /** Opens a connection to the target with the dialect's fixed properties, ready for writing. */
    abstract Connection open() throws SQLException, DatabaseWriter.SetupProblem;

    /** The version of the tables: 0 when there are none. */
    abstract int version(Connection c) throws SQLException;

    /**
     * Creates or migrates the tables from version {@code from} up to
     * {@link DatabaseWriter#KNOWN_VERSION}. Throws {@link DatabaseWriter.VersionProblem} when it
     * finds a newer version meanwhile.
     */
    abstract void migrate(Connection c, int from)
            throws SQLException, DatabaseWriter.SetupProblem, DatabaseWriter.VersionProblem;

    /** The fixed text of a failed attempt, for the status line: never the driver's message. */
    String describe(SQLException e) {
        return DatabaseWriter.describe(e);
    }

    /** {@code bc_source}: the controller's row, written first or seen again at {@code now}. */
    abstract void source(Connection c, String instance, @CheckForNull String rootUrl, Instant now) throws SQLException;

    /**
     * Rule 1 and the {@code bc_event} row: whether {@code e} was new. A duplicate
     * {@code (instance_id, event_id)} changes nothing and gives {@code false}.
     */
    abstract boolean insertEvent(Connection c, String instance, Map<String, Object> e, Instant now) throws SQLException;

    /**
     * Rule 2: a row of a history table, {@code names} bound to {@code values} besides
     * {@code instance_id}. A row already there under {@code (instance_id, key)} changes nothing.
     */
    abstract void insertHistory(Connection c, String table, String key, String instance, List<String> names,
                                List<Object> values) throws SQLException;

    /**
     * Rule 3: the current row of {@code key}, written only when the event ({@code eventId},
     * {@code at}) is newer than the row's last event; a written row is live ({@code deleted_at}
     * null). A {@code previous_key} of {@code null} keeps the stored one.
     */
    abstract void upsertCurrent(Connection c, DatabaseWriter.Current table, String instance, @CheckForNull String key,
                                List<String> names, List<Object> values, @CheckForNull String eventId,
                                @CheckForNull Object at) throws SQLException;

    /** Rule 4 for a rename or move: the live row of the old key is marked deleted at {@code at}. */
    abstract void markRenamed(Connection c, DatabaseWriter.Current table, String instance, String previousKey,
                              @CheckForNull Object at) throws SQLException;

    /** Rule 4: {@code deleted_at} of {@code key} is set, when the event is newer; the row is kept. */
    abstract void markDeleted(Connection c, DatabaseWriter.Current table, String instance, @CheckForNull String key,
                              @CheckForNull String eventId, @CheckForNull Object at) throws SQLException;

    /** A {@code bc_request_transition} row; one already there for the event changes nothing. */
    abstract void insertRequestTransition(Connection c, String instance, DatabaseWriter.RequestTransition t)
            throws SQLException;

    /** The {@code bc_incident_transition} rows of an incident; one already there changes nothing. */
    abstract void insertIncidentTransitions(Connection c, String instance, String incidentId,
                                            List<DatabaseWriter.IncidentTransition> rows) throws SQLException;
}
