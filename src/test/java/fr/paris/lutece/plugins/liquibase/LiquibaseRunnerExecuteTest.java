package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import liquibase.database.core.HsqlDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;
import liquibase.resource.DirectoryResourceAccessor;

/**
 * {@link LiquibaseRunner#execute} : a failure of the closes after a successful run is ignored (pools whose connection is
 * already closed when liquibase closes the database), a failure of the run is not.
 */
public class LiquibaseRunnerExecuteTest
{
    @TempDir
    Path _site;

    /** a database whose close fails, like a pool that already closed the connection */
    static final class ClosedByThePool extends HsqlDatabase
    {
        int _closes;

        @Override
        public void close( ) throws DatabaseException
        {
            _closes++;
            super.close( );
            throw new DatabaseException( "connection already closed by the pool" );
        }
    }

    @AfterEach
    public void restore( )
    {
        LiquibaseContextFixture.restore( );
    }

    private ClosedByThePool site( String name, String coreCreate ) throws Exception
    {
        Files.createDirectories( _site.resolve( "db" ) );
        for ( String changelog : new String [ ] { "changelog.xml", "changelog-pre.xml", "changelog-sync.xml" } )
        {
            try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "db/" + changelog ) )
            {
                if ( in != null )
                {
                    Files.copy( in, _site.resolve( "db" ).resolve( changelog ) );
                }
            }
        }
        Files.createDirectories( _site.resolve( "sql" ) );
        Files.write( _site.resolve( "sql/create_db_lutece_core.sql" ), coreCreate.getBytes( StandardCharsets.UTF_8 ) );
        return database( name );
    }

    private static ClosedByThePool database( String name ) throws Exception
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "core", "8.0.0" );
        Connection connection = DriverManager.getConnection( "jdbc:hsqldb:mem:" + name, "SA", "" );
        ClosedByThePool database = new ClosedByThePool( );
        database.setConnection( new JdbcConnection( connection ) );
        return database;
    }

    @Test
    public void failingCloseAfterASuccessfulRunIsIgnored( ) throws Exception
    {
        ClosedByThePool database = site( "closeok", "--liquibase formatted sql\n--changeset core:1\nCREATE TABLE core_t (id INT);\n" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( LogCapture log = new LogCapture( ) )
        {
            LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
            org.junit.jupiter.api.Assertions.assertTrue( log.text( ).contains( "closing the connection failed after a successful run" ), log.text( ) );
        }
        assertEquals( "8.0.0", LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ), "the run completed" );
        assertEquals( 1, database._closes, "closed by liquibase, not a second time by the caller" );
    }

    @Test
    public void connectionIsClosedOnceWithoutWarning( ) throws Exception
    {
        site( "closeonce", "--liquibase formatted sql\n--changeset core:1\nCREATE TABLE core_t (id INT);\n" );
        Connection connection = DriverManager.getConnection( "jdbc:hsqldb:mem:closeonce", "SA", "" );
        HsqlDatabase database = new HsqlDatabase( );
        database.setConnection( new JdbcConnection( connection ) );
        try ( LogCapture log = new LogCapture( ) )
        {
            LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
            assertEquals( false, log.text( ).contains( "closing the connection failed" ), log.text( ) );
        }
        org.junit.jupiter.api.Assertions.assertTrue( connection.isClosed( ) );
    }

    @Test
    public void summaryCountsWhatTheRunDid( ) throws Exception
    {
        ClosedByThePool database = site( "summary", "--liquibase formatted sql\n--changeset core:1\nCREATE TABLE core_t (id INT);\n--changeset core:2\n"
                + "--preconditions onFail:MARK_RAN\n--precondition-sql-check expectedResult:1 SELECT COUNT(*) FROM core_t\nCREATE TABLE core_u (id INT);\n" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
        assertEquals( "1 changeset(s) executed, 1 recorded without being executed (precondition not met), 1 file(s) included out of 1, "
                + "0 upgrade file(s) given to the changelog sync", LiquibaseRunnerContext.summary( ) );
    }

    @Test
    public void detailsOfTheFilesAreDebugOnTheirOwnLogger( ) throws Exception
    {
        ClosedByThePool database = site( "details", "--liquibase formatted sql\n--changeset core:1\nCREATE TABLE core_t (id INT);\n" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( LogCapture info = new LogCapture( "lutece.init.liquibase", org.apache.logging.log4j.Level.INFO ) )
        {
            LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
            assertEquals( false, info.text( ).contains( "create_db_lutece_core.sql" ), info.text( ) );
        }
        ClosedByThePool second = database( "details2" );
        Connection connection2 = ( (JdbcConnection) second.getConnection( ) ).getUnderlyingConnection( );
        try ( LogCapture debug = new LogCapture( "lutece.init.liquibase", org.apache.logging.log4j.Level.DEBUG ) )
        {
            LiquibaseRunner.execute( connection2, second, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
            org.junit.jupiter.api.Assertions.assertTrue( debug.text( ).contains( "create_db_lutece_core.sql included" ), debug.text( ) );
        }
    }

    @Test
    public void failingRunIsReported( ) throws Exception
    {
        ClosedByThePool database = site( "runfails", "--liquibase formatted sql\n--changeset core:1\nINSERT INTO missing_table (id) VALUES (1);\n" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        assertThrows( Exception.class, ( ) -> LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null ) );
        assertEquals( null, LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ) );
    }

    @Test
    public void dryRunOutputCreatesTheLiquibaseTablesOnceAndLeavesTheDatabaseUntouched( ) throws Exception
    {
        ClosedByThePool database = site( "dryrun", "--liquibase formatted sql\n--changeset core:1\nCREATE TABLE core_t (id INT);\n" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        java.io.StringWriter out = new java.io.StringWriter( );
        Connection check = DriverManager.getConnection( "jdbc:hsqldb:mem:dryrun", "SA", "" );
        LiquibaseRunnerContext.initState( false, true, true, true, true, false );
        LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) out );
        String text = out.toString( );
        assertEquals( 1, text.split( "CREATE TABLE PUBLIC.DATABASECHANGELOG \\(", -1 ).length - 1, text );
        assertEquals( 1, text.split( "CREATE TABLE PUBLIC.DATABASECHANGELOGLOCK \\(", -1 ).length - 1 );
        assertEquals( false, LiquibaseRunnerContext.hasTable( check, "DATABASECHANGELOG" ), "nothing written to the database" );
        assertEquals( false, LiquibaseRunnerContext.hasTable( check, "CORE_T" ) );
        check.close( );
    }

    @Test
    public void connectionIsClosedWhenTheDryRunFileCannotBeOpened( ) throws Exception
    {
        ClosedByThePool database = site( "dryrunfile", "--liquibase formatted sql\n--changeset core:1\nCREATE TABLE core_t (id INT);\n" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        assertThrows( java.io.IOException.class, ( ) -> LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ),
                ( ) -> {
                    throw new java.io.FileNotFoundException( "/readonly/liquibase-dryrun.sql" );
                } ) );
        org.junit.jupiter.api.Assertions.assertTrue( connection.isClosed( ), "the connection goes back to the pool" );
    }
}
