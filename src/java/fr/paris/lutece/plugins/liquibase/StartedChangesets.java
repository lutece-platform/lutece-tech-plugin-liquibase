package fr.paris.lutece.plugins.liquibase;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import liquibase.change.Change;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.ChangeSet.ExecType;
import liquibase.database.Database;
import liquibase.database.core.PostgresDatabase;
import liquibase.database.jvm.JdbcConnection;

/**
 * The changesets with preconditions that a run has started and not finished, in a table of the plugin.
 *
 * MySQL and MariaDB commit each DDL statement. A changeset of several statements that stops in the middle (killed server, SQL error) keeps
 * what it has done, and its own precondition may then fail at the next start : "the table must not exist", and the first table exists.
 * With onFail:MARK_RAN, liquibase would record the changeset without executing the rest, and the site would start with tables or columns
 * missing, without any error.
 *
 * The run therefore writes a row once the preconditions have passed, before the first statement, and deletes it in the transaction that
 * commits the changes. A start that finds a row stops, whatever the state of the changelog lock : the lock row is often released by hand
 * by reflex, so it cannot hold this information. An operator completes or undoes the changeset, then sets the row as resolved.
 *
 * Nothing is written for a changeset without precondition (it runs again), for a single statement (it is applied or not), nor on
 * PostgreSQL in a transaction, which undoes the whole changeset.
 */
final class StartedChangesets
{
    static final String TABLE = "liquibase_started_changeset";
    private static final Logger LOG_INIT = LogManager.getLogger( "lutece.init" );
    private static final int MAX_LENGTH = 255;

    private StartedChangesets( )
    {
    }

    /**
     * Stops the start when a changeset is left in the middle ; names in a WARN the ones an operator has declared resolved.
     *
     * @param connection
     *            the connection of the run
     * @throws SQLException
     *             if the table cannot be read
     */
    static void check( Connection connection ) throws SQLException
    {
        // a transaction left open by the wait for the lock would read the rows as they were when it started (REPEATABLE READ)
        commit( connection );
        if ( !LiquibaseRunnerContext.hasTable( connection, TABLE ) )
        {
            return;
        }
        List<String> listLeft = new ArrayList<>( );
        StringBuilder message = new StringBuilder( );
        try ( Statement statement = connection.createStatement( );
                ResultSet result = statement.executeQuery( "SELECT digest, changeset, started_at, resolved FROM " + TABLE + " ORDER BY started_at" ) )
        {
            while ( result.next( ) )
            {
                String strChangeset = result.getString( 2 );
                if ( result.getInt( 4 ) == 0 )
                {
                    listLeft.add( strChangeset );
                    message.append( "\n" ).append( strChangeset ).append( ", started at " ).append( result.getTimestamp( 3 ) ).append( " :\n" )
                            .append( resolveStatement( result.getString( 1 ) ) ).append( ";" );
                }
                else
                {
                    LOG_INIT.warn( "LiquibaseRunner : the changeset {}, left in the middle by a former run, was declared resolved by hand : its precondition "
                            + "is evaluated again, the result is logged when the run reaches it", strChangeset );
                }
            }
        }
        if ( !listLeft.isEmpty( ) )
        {
            LOG_INIT.error( "LiquibaseRunner : the start is stopped, {} changeset(s) with preconditions stopped in the middle, the database holds only a part "
                    + "of their changes. On a first installation, empty the schema and start again. Otherwise compare the database with the SQL file, "
                    + "complete what is missing or undo what was done, then run the statement given for the changeset and start again (see the README) :{}",
                    listLeft.size( ), message );
            throw new IllegalStateException( "changeset(s) stopped in the middle by a former run, to complete or undo by hand : " + listLeft );
        }
    }

    /**
     * The preconditions of a changeset have passed, its first change is about to run
     *
     * @param database
     *            the database of the run
     * @param changeSet
     *            the changeset
     * @return whether a row was written, to delete with {@link #finished}
     */
    static boolean starts( Database database, ChangeSet changeSet )
    {
        if ( !mayStayInTheMiddle( database, changeSet ) )
        {
            return false;
        }
        Connection connection = connection( database );
        try
        {
            if ( !LiquibaseRunnerContext.hasTable( connection, TABLE ) )
            {
                try ( Statement statement = connection.createStatement( ) )
                {
                    statement.executeUpdate( "CREATE TABLE " + TABLE + " (digest VARCHAR(16) NOT NULL, changeset VARCHAR(255) NOT NULL, "
                            + "started_at TIMESTAMP NOT NULL, resolved SMALLINT DEFAULT 0 NOT NULL, PRIMARY KEY (digest))" );
                }
            }
            // a row declared resolved, whose precondition passes again : the changeset was undone
            delete( connection, changeSet );
            try ( PreparedStatement statement = connection
                    .prepareStatement( "INSERT INTO " + TABLE + " (digest, changeset, started_at, resolved) VALUES (?, ?, ?, 0)" ) )
            {
                statement.setString( 1, ChangelogLockService.digest( changeSet ) );
                statement.setString( 2, name( changeSet ) );
                statement.setTimestamp( 3, new Timestamp( System.currentTimeMillis( ) ) );
                statement.executeUpdate( );
            }
            commit( connection );
            return true;
        }
        catch( SQLException e )
        {
            throw new IllegalStateException( "the start of the changeset could not be written in " + TABLE, e );
        }
    }

    /**
     * The changes of a changeset are applied : deletes its row, in the transaction in progress
     *
     * @param database
     *            the database of the run
     * @param changeSet
     *            the changeset
     */
    static void finished( Database database, ChangeSet changeSet )
    {
        try
        {
            delete( connection( database ), changeSet );
        }
        catch( SQLException e )
        {
            throw new IllegalStateException( "the end of the changeset could not be written in " + TABLE, e );
        }
    }

    /**
     * A changeset fails after its first change has started : says that the next start will stop, and what to do
     *
     * @param changeSet
     *            the changeset
     */
    static void failed( ChangeSet changeSet )
    {
        LOG_INIT.error( "LiquibaseRunner : the changeset {} fails in the middle, the database may hold a part of its changes : every start stops until it is "
                + "completed or undone by hand. On a first installation, empty the schema and start again. Otherwise compare the database with the SQL "
                + "file, then run this statement and start again (see the README) :\n{};", changeSet, resolveStatement( ChangelogLockService.digest( changeSet ) ) );
    }

    /**
     * All the changesets of the run are recorded : the rows declared resolved have served
     *
     * @param connection
     *            the connection of the run
     * @throws SQLException
     *             if the rows cannot be deleted
     */
    static void runCompleted( Connection connection ) throws SQLException
    {
        if ( LiquibaseRunnerContext.hasTable( connection, TABLE ) )
        {
            try ( Statement statement = connection.createStatement( ) )
            {
                statement.executeUpdate( "DELETE FROM " + TABLE + " WHERE resolved <> 0" );
            }
            commit( connection );
        }
    }

    /**
     * @param database
     *            the database of the run
     * @return the names of the changesets an operator has declared resolved
     */
    static Set<String> resolved( Database database )
    {
        Set<String> setResolved = new HashSet<>( );
        Connection connection = connection( database );
        try
        {
            if ( LiquibaseRunnerContext.hasTable( connection, TABLE ) )
            {
                try ( Statement statement = connection.createStatement( );
                        ResultSet result = statement.executeQuery( "SELECT changeset FROM " + TABLE + " WHERE resolved <> 0" ) )
                {
                    while ( result.next( ) )
                    {
                        setResolved.add( result.getString( 1 ) );
                    }
                }
            }
            return setResolved;
        }
        catch( SQLException e )
        {
            throw new IllegalStateException( TABLE + " could not be read", e );
        }
    }

    /**
     * A changeset declared resolved is recorded : says whether it was executed, so that the operator can check it is what they expected
     *
     * @param changeSet
     *            the changeset
     * @param execType
     *            how liquibase recorded it
     */
    static void resolvedRecorded( ChangeSet changeSet, ExecType execType )
    {
        if ( execType == ExecType.MARK_RAN )
        {
            LOG_INIT.warn( "LiquibaseRunner : the changeset {}, declared resolved by hand, was NOT executed : its precondition is not met, it is recorded as "
                    + "MARK_RAN. This is right only if everything it creates or changes is in the database", changeSet );
        }
        else
            if ( execType == ExecType.EXECUTED || execType == ExecType.RERAN )
            {
                LOG_INIT.warn( "LiquibaseRunner : the changeset {}, declared resolved by hand, was executed from its first statement", changeSet );
            }
    }

    /** the name of a changeset in the table, whatever its content : the image may have changed since */
    static String name( ChangeSet changeSet )
    {
        return StringUtils.left( changeSet.toString( ), MAX_LENGTH );
    }

    private static boolean mayStayInTheMiddle( Database database, ChangeSet changeSet )
    {
        // liquibase answers that MySQL and MariaDB support the DDL in a transaction (supportsDDLInTransaction), they commit each statement
        if ( database instanceof PostgresDatabase && changeSet.isRunInTransaction( ) )
        {
            return false;
        }
        if ( changeSet.getPreconditions( ) == null || changeSet.getPreconditions( ).getNestedPreconditions( ).isEmpty( ) )
        {
            return false;
        }
        int nStatements = 0;
        for ( Change change : changeSet.getChanges( ) )
        {
            nStatements += change.generateStatements( database ).length;
        }
        return nStatements > 1;
    }

    private static String resolveStatement( String strDigest )
    {
        return "UPDATE " + TABLE + " SET resolved = 1 WHERE digest = '" + strDigest + "'";
    }

    private static void delete( Connection connection, ChangeSet changeSet ) throws SQLException
    {
        try ( PreparedStatement statement = connection.prepareStatement( "DELETE FROM " + TABLE + " WHERE digest = ?" ) )
        {
            statement.setString( 1, ChangelogLockService.digest( changeSet ) );
            statement.executeUpdate( );
        }
    }

    private static void commit( Connection connection ) throws SQLException
    {
        if ( !connection.getAutoCommit( ) )
        {
            connection.commit( );
        }
    }

    private static Connection connection( Database database )
    {
        return ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
    }
}
