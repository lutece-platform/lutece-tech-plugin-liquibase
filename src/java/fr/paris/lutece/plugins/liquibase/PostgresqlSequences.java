package fr.paris.lutece.plugins.liquibase;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Moves forward, on PostgreSQL, the sequences of the columns whose rows were inserted with explicit ids (LUT-36235).
 *
 * The create and init scripts of the plugins insert rows with explicit ids (INSERT INTO appointment_calendar_template (id_calendar_template, ...)
 * VALUES (1, ...)). On MySQL / MariaDB the AUTO_INCREMENT counter follows these ids ; on PostgreSQL the sequence of a SERIAL or IDENTITY
 * column does not, and the first row the application creates gets an id already used : duplicate key value violates unique constraint.
 *
 * After a start that executed at least one changeset, every sequence owned by a column of a table of the current schema is set so that
 * its next value is above the greatest id of its column. A sequence is only ever moved forward : an empty table, or a sequence already
 * ahead of its column (rows deleted since), is left as it is, which also makes the step idempotent.
 *
 * A failure is logged as an error and does not stop the start : the schema is already up to date, only the first creations of the
 * application in the tables concerned can fail, as they did before this step existed.
 */
final class PostgresqlSequences
{
    private static final Logger LOGGER = LogManager.getLogger( );
    /**
     * The sequences owned by a column of a table of the current schema : SERIAL / BIGSERIAL (pg_depend type 'a', auto) and IDENTITY
     * (type 'i', internal). The names come quoted by PostgreSQL itself (format %I), ready to be put in a statement.
     */
    static final String SQL_OWNED_SEQUENCES = "SELECT format('%I.%I', sn.nspname, s.relname), format('%I.%I', tn.nspname, t.relname), "
            + "quote_ident(a.attname) FROM pg_depend d "
            + "JOIN pg_class s ON s.oid = d.objid AND s.relkind = 'S' "
            + "JOIN pg_namespace sn ON sn.oid = s.relnamespace "
            + "JOIN pg_class t ON t.oid = d.refobjid AND t.relkind IN ('r', 'p') "
            + "JOIN pg_namespace tn ON tn.oid = t.relnamespace "
            + "JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = d.refobjsubid "
            + "WHERE d.classid = 'pg_class'::regclass AND d.refclassid = 'pg_class'::regclass AND d.deptype IN ('a', 'i') "
            + "AND tn.nspname = current_schema() ORDER BY 1";

    /**
     * Sets the sequence %1$s to the greatest value of the column %3$s of the table %2$s, only when its next value would not be above it
     * (last_value is the next value while is_called is false). Returns one row when the sequence was moved, none otherwise.
     */
    static final String SQL_RESET = "SELECT setval(CAST(? AS regclass), m.max_id, true) FROM (SELECT MAX(%3$s) AS max_id FROM %2$s) m, %1$s s "
            + "WHERE m.max_id IS NOT NULL AND m.max_id >= s.last_value + CASE WHEN s.is_called THEN 1 ELSE 0 END";

    /** the changesets executed in the database (not the ones marked as executed by a changelog sync, MARK_RAN) */
    static final String SQL_EXECUTED_CHANGESETS = "SELECT COUNT(*) FROM %s WHERE EXECTYPE = 'EXECUTED'";

    private PostgresqlSequences()
    {
    }

    /**
     * Counts the changesets executed in the database, read before and after the run to know whether it executed any
     *
     * @param connection the connection
     * @return the number of changesets executed, 0 when the liquibase table does not exist yet, -1 when it cannot be read
     */
    static int executedChangesets(Connection connection)
    {
        try
        {
            String table = LiquibaseRunnerContext.changelogTableName();
            if (!LiquibaseRunnerContext.hasTable(connection, table))
            {
                return 0;
            }
            return inSavepoint(connection, () -> {
                try (Statement statement = connection.createStatement();
                        ResultSet resultSet = statement.executeQuery(String.format(SQL_EXECUTED_CHANGESETS, table)))
                {
                    return resultSet.next() ? resultSet.getInt(1) : 0;
                }
            });
        }
        catch (SQLException e)
        {
            LOGGER.error("LiquibaseRunner could not count the changesets executed", e);
            return -1;
        }
    }

    /**
     * Resets the sequences after the run of the changelogs, on PostgreSQL only, when the run executed at least one changeset. Never
     * throws.
     *
     * @param connection the connection
     * @param nBefore    the changesets executed before the run (see {@link #executedChangesets(Connection)})
     * @return the sequences moved, empty when the step did not run or failed
     */
    static List<String> afterRun(Connection connection, int nBefore)
    {
        if (!LiquibaseRunner.isPostgresql(connection))
        {
            return List.of();
        }
        int nAfter = executedChangesets(connection);
        if (nBefore >= 0 && nAfter >= 0 && nAfter <= nBefore)
        {
            LiquibaseLog.DETAILS.debug("LiquibaseRunner : no changeset executed, the PostgreSQL sequences are not checked");
            return List.of();
        }
        try
        {
            List<String> listReset = reset(connection);
            LiquibaseLog.DETAILS.info("LiquibaseRunner : {} PostgreSQL sequence(s) moved to the greatest id of their column", listReset.size());
            LiquibaseLog.DETAILS.debug("LiquibaseRunner : PostgreSQL sequences moved : {}", listReset);
            return listReset;
        }
        catch (SQLException e)
        {
            LOGGER.error("LiquibaseRunner could not move the PostgreSQL sequences to the greatest id of their column : the first "
                    + "creation in a table filled by a script with explicit ids may fail with a duplicate key", e);
            return List.of();
        }
    }

    /**
     * Moves forward every sequence owned by a column of a table of the current schema whose next value is not above the greatest id of
     * the column. Within a transaction, a failure is rolled back to a savepoint so that the transaction stays usable.
     *
     * @param connection a PostgreSQL connection
     * @return the sequences moved
     * @throws SQLException if a statement fails
     */
    static List<String> reset(Connection connection) throws SQLException
    {
        return inSavepoint(connection, () -> {
            List<String[]> listOwned = new ArrayList<>();
            try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery(SQL_OWNED_SEQUENCES))
            {
                while (resultSet.next())
                {
                    listOwned.add(new String[] { resultSet.getString(1), resultSet.getString(2), resultSet.getString(3) });
                }
            }
            List<String> listReset = new ArrayList<>();
            for (String[] owned : listOwned)
            {
                try (PreparedStatement statement = connection.prepareStatement(String.format(SQL_RESET, owned[0], owned[1], owned[2])))
                {
                    statement.setString(1, owned[0]);
                    try (ResultSet resultSet = statement.executeQuery())
                    {
                        if (resultSet.next())
                        {
                            listReset.add(owned[0]);
                        }
                    }
                }
            }
            return listReset;
        });
    }

    /** SQL work returning a value */
    interface SqlWork<T>
    {
        T run() throws SQLException;
    }

    /**
     * Runs SQL work ; within a transaction, a failure is rolled back to a savepoint taken before it, so that the transaction stays
     * usable : on PostgreSQL a failed statement aborts the whole transaction, and the session settings of the run would be lost with it.
     *
     * @param connection the connection
     * @param work       the work
     * @return what the work returns
     * @throws SQLException if the work fails
     */
    static <T> T inSavepoint(Connection connection, SqlWork<T> work) throws SQLException
    {
        if (connection.getAutoCommit())
        {
            return work.run();
        }
        Savepoint savepoint = connection.setSavepoint();
        try
        {
            T result = work.run();
            connection.releaseSavepoint(savepoint);
            return result;
        }
        catch (SQLException e)
        {
            try
            {
                connection.rollback(savepoint);
            }
            catch (SQLException rollback)
            {
                e.addSuppressed(rollback);
            }
            throw e;
        }
    }
}
