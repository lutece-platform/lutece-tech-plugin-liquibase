package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.DirectoryResourceAccessor;

/** {@link StartedChangesets} on HSQLDB, which commits each DDL statement as MySQL and MariaDB do */
public class StartedChangesetsTest
{
    private static final String HEADER = "-- liquibase formatted sql\n-- changeset parts:tables\n-- preconditions onFail:MARK_RAN onError:WARN\n"
            + "-- precondition-sql-check expectedResult:0 SELECT COUNT(1) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'PART_A'\n";
    private static final String GOOD = HEADER + "CREATE TABLE part_a (id int);\nCREATE TABLE part_b (id int);\n";
    private static final String CUT = HEADER + "CREATE TABLE part_a (id int);\nCREATE TABEL part_b (id int);\n";

    /** the steps of the runner on one changelog */
    private static void run( Connection connection, Path dir, String sql ) throws Exception
    {
        Files.writeString( dir.resolve( "parts.sql" ), sql );
        StartedChangesets.check( connection );
        Database database = DatabaseFactory.getInstance( ).findCorrectDatabaseImplementation( new JdbcConnection( connection ) );
        Liquibase liquibase = new Liquibase( "parts.sql", new DirectoryResourceAccessor( dir ), database );
        liquibase.setChangeExecListener( new RunGuard( ) );
        liquibase.update( new Contexts( ) );
        StartedChangesets.runCompleted( connection );
    }

    private static Connection open( String name ) throws SQLException
    {
        return DriverManager.getConnection( "jdbc:hsqldb:mem:" + name, "SA", "" );
    }

    private static int count( Connection connection, String from ) throws SQLException
    {
        try ( Statement statement = connection.createStatement( ); ResultSet result = statement.executeQuery( "SELECT COUNT(*) FROM " + from ) )
        {
            result.next( );
            return result.getInt( 1 );
        }
    }

    private static void sql( Connection connection, String sql ) throws SQLException
    {
        try ( Statement statement = connection.createStatement( ) )
        {
            statement.executeUpdate( sql );
        }
        connection.commit( );
    }

    @Test
    public void changesetStoppedInTheMiddleStopsEveryStartUntilItIsResolved( @TempDir Path dir ) throws Exception
    {
        try ( Connection connection = open( "partscut" ); LogCapture log = new LogCapture( "lutece.init" ) )
        {
            assertThrows( Exception.class, ( ) -> run( connection, dir, CUT ) );
            assertTrue( log.text( ).contains( "fails in the middle" ), log.text( ) );
            assertEquals( 1, count( connection, StartedChangesets.TABLE ) );
            // the content of the file may have changed since : another image
            assertThrows( IllegalStateException.class, ( ) -> run( connection, dir, GOOD ) );
            assertThrows( IllegalStateException.class, ( ) -> run( connection, dir, GOOD ) );
            assertTrue( log.text( ).contains( "the start is stopped, 1 changeset(s)" ), log.text( ) );
            assertEquals( 0, count( connection, "DATABASECHANGELOG" ), "not recorded" );

            sql( connection, "CREATE TABLE part_b (id int)" );
            String text = log.text( );
            String statement = text.substring( text.lastIndexOf( "UPDATE " ), text.lastIndexOf( ';' ) );
            sql( connection, statement );
            run( connection, dir, GOOD );
            assertTrue( log.text( ).contains( "was declared resolved by hand" ), log.text( ) );
            assertTrue( log.text( ).contains( "declared resolved by hand, was NOT executed" ), log.text( ) );
            assertFalse( log.text( ).contains( "was executed from its first statement" ), log.text( ) );
            assertEquals( 1, count( connection, "DATABASECHANGELOG WHERE EXECTYPE = 'MARK_RAN'" ) );
            assertEquals( 0, count( connection, StartedChangesets.TABLE ) );
        }
    }

    @Test
    public void changesetUndoneByHandRunsAgain( @TempDir Path dir ) throws Exception
    {
        try ( Connection connection = open( "partsundone" ); LogCapture log = new LogCapture( "lutece.init" ) )
        {
            assertThrows( Exception.class, ( ) -> run( connection, dir, CUT ) );
            sql( connection, "DROP TABLE part_a" );
            sql( connection, "UPDATE " + StartedChangesets.TABLE + " SET resolved = 1" );
            run( connection, dir, GOOD );
            assertTrue( log.text( ).contains( "declared resolved by hand, was executed from its first statement" ), log.text( ) );
            assertFalse( log.text( ).contains( "was NOT executed" ), log.text( ) );
            assertEquals( 0, count( connection, "part_b" ) );
            assertEquals( 1, count( connection, "DATABASECHANGELOG WHERE EXECTYPE = 'EXECUTED'" ) );
            assertEquals( 0, count( connection, StartedChangesets.TABLE ) );
        }
    }

    @Test
    public void completeChangesetLeavesNoRow( @TempDir Path dir ) throws Exception
    {
        try ( Connection connection = open( "partsgood" ) )
        {
            run( connection, dir, GOOD );
            assertEquals( 0, count( connection, StartedChangesets.TABLE ) );
            assertDoesNotThrow( ( ) -> run( connection, dir, GOOD ) );
        }
    }

    @Test
    public void tableOfAnOldInstallationIsSkippedAsBefore( @TempDir Path dir ) throws Exception
    {
        try ( Connection connection = open( "partsold" ) )
        {
            sql( connection, "CREATE TABLE part_a (id int)" );
            run( connection, dir, GOOD );
            assertEquals( 1, count( connection, "DATABASECHANGELOG WHERE EXECTYPE = 'MARK_RAN'" ) );
            assertFalse( LiquibaseRunnerContext.hasTable( connection, StartedChangesets.TABLE ), "nothing was started" );
        }
    }

    @Test
    public void singleStatementOrNoPreconditionIsNotNoted( @TempDir Path dir ) throws Exception
    {
        try ( Connection connection = open( "partssingle" ) )
        {
            run( connection, dir, HEADER + "CREATE TABLE part_a (id int);\n-- changeset parts:free\n-- preconditions onFail:MARK_RAN onError:WARN\n"
                    + "CREATE TABLE part_c (id int);\nCREATE TABLE part_d (id int);\n" );
            assertFalse( LiquibaseRunnerContext.hasTable( connection, StartedChangesets.TABLE ) );
        }
    }

    @Test
    public void failureAcceptedByTheAuthorLeavesNoRow( @TempDir Path dir ) throws Exception
    {
        try ( Connection connection = open( "partsaccepted" ) )
        {
            run( connection, dir, CUT.replace( "parts:tables", "parts:tables failOnError:false" ) );
            assertEquals( 0, count( connection, StartedChangesets.TABLE ) );
        }
    }
}
