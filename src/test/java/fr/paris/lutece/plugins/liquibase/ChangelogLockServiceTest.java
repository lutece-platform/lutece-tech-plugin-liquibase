package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import liquibase.GlobalConfiguration;
import liquibase.database.Database;
import liquibase.database.core.HsqlDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.LockException;
import liquibase.lockservice.LockServiceFactory;
import liquibase.lockservice.StandardLockService;
import liquibase.resource.DirectoryResourceAccessor;

/**
 * {@link ChangelogLockService} (LUT-36273) : a lock left by a run killed in the middle is reported on lutece.init while the run
 * waits for it, with the statement that releases it when the wait gives up, and the wait can be set by a property.
 */
public class ChangelogLockServiceTest
{
    private static final String HOLDER = "lutece-6d9f-abcde (10.1.2.3)";
    private static final String POLL_RATE = "liquibase.changelogLockPollRate";
    private static final String HSQLDB_RELEASE = "UPDATE PUBLIC.DATABASECHANGELOGLOCK SET locked = false, lockgranted = NULL, lockedby = NULL WHERE id = 1";

    @TempDir
    Path _site;

    @AfterEach
    public void restore( )
    {
        System.clearProperty( ChangelogLockService.LIQUIBASE_LOCK_WAIT );
        System.clearProperty( POLL_RATE );
        LiquibaseContextFixture.restore( );
    }

    /** @return a HSQLDB database whose lock table is created by liquibase */
    private static Database database( String name ) throws Exception
    {
        Connection connection = DriverManager.getConnection( "jdbc:hsqldb:mem:" + name, "SA", "" );
        HsqlDatabase database = new HsqlDatabase( );
        database.setConnection( new JdbcConnection( connection ) );
        StandardLockService standard = new StandardLockService( );
        standard.setDatabase( database );
        standard.init( );
        database.commit( );
        return database;
    }

    /** Leaves the lock row as a run killed in the middle leaves it, taken two hours ago */
    private static void killedRun( Database database ) throws Exception
    {
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( Statement statement = connection.createStatement( ) )
        {
            statement.executeUpdate( "UPDATE DATABASECHANGELOGLOCK SET LOCKED = TRUE, LOCKGRANTED = LOCALTIMESTAMP - INTERVAL '2' HOUR - INTERVAL '5' MINUTE, "
                    + "LOCKEDBY = '" + HOLDER + "' WHERE ID = 1" );
        }
        connection.commit( );
    }

    private static int count( String text, String part )
    {
        return text.split( java.util.regex.Pattern.quote( part ), -1 ).length - 1;
    }

    @Test
    public void lockedRowLogsOneWarnWithTheHolder( ) throws Exception
    {
        Database database = database( "lockwarn" );
        killedRun( database );
        ChangelogLockService service = new ChangelogLockService( );
        service.setDatabase( database );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            assertFalse( service.acquireLock( ) );
            assertFalse( service.acquireLock( ), "the next attempt within the interval logs nothing" );
            String text = log.text( );
            assertEquals( 1, count( text, "LiquibaseRunner : waiting for the changelog lock held by " + HOLDER + " since " ), text );
            assertTrue( text.contains( "(2 h 5 min)" ), text );
            assertTrue( text.contains( "; a run killed in the middle leaves it held, see the README" ), text );
        }
        database.close( );
    }

    @Test
    public void waitGivingUpLogsTheErrorWithTheReleaseStatementOfTheDatabase( ) throws Exception
    {
        Database database = database( "lockerror" );
        killedRun( database );
        ChangelogLockService service = new ChangelogLockService( );
        service.setDatabase( database );
        service.setChangeLogLockWaitTime( 0 );
        service.setChangeLogLockRecheckTime( 0 );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            assertThrows( LockException.class, service::waitForLock );
            String text = log.text( );
            assertEquals( 1, count( text, "could not acquire the changelog lock" ), text );
            assertTrue( text.contains( "held by " + HOLDER + " since " ), text );
            assertTrue( text.contains( "Check first that no other instance is migrating this database" ), text );
            assertStatementAloneOnItsLine( text );
        }
        // the statement given releases the lock
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( Statement statement = connection.createStatement( ) )
        {
            assertEquals( 1, statement.executeUpdate( HSQLDB_RELEASE ) );
        }
        connection.commit( );
        ChangelogLockService next = new ChangelogLockService( );
        next.setDatabase( database );
        assertTrue( next.acquireLock( ) );
        next.releaseLock( );
        database.close( );
    }

    /** the release statement is alone on its line, ended by a semicolon : it can be copied as it is */
    private static void assertStatementAloneOnItsLine( String text )
    {
        assertEquals( 1, count( text, HSQLDB_RELEASE ), text );
        assertTrue( java.util.Arrays.asList( text.split( "\n" ) ).contains( HSQLDB_RELEASE + ";" ), text );
    }

    @Test
    public void failureMessageEndsWithTheStatementAloneOnItsLine( )
    {
        ChangelogLockService.LockHolder holder = new ChangelogLockService.LockHolder( true, HOLDER, java.sql.Timestamp.valueOf( "2026-12-19 02:00:00" ),
                java.sql.Timestamp.valueOf( "2026-12-19 04:00:00" ) );
        String [ ] lines = ChangelogLockService.failureMessage( holder, 5, "postgresql", "public.databasechangeloglock" ).split( "\n", -1 );
        assertEquals( 2, lines.length );
        assertTrue( lines [0].contains( "held by " + HOLDER + " since 2026-12-19 02:00:00 (2 h 0 min)" ), lines [0] );
        assertTrue( lines [0].endsWith( "then release the lock with the statement below and start again (see the README):" ), lines [0] );
        assertEquals( "UPDATE public.databasechangeloglock SET locked = false, lockgranted = NULL, lockedby = NULL WHERE id = 1;", lines [1] );
        lines = ChangelogLockService.failureMessage( holder, 5, "mariadb", "lutece.DATABASECHANGELOGLOCK" ).split( "\n", -1 );
        assertEquals( "UPDATE lutece.DATABASECHANGELOGLOCK SET locked = 0, lockgranted = NULL, lockedby = NULL WHERE id = 1;", lines [1] );
    }

    @Test
    public void releaseStatementOfEachEngine( )
    {
        assertEquals( "UPDATE public.databasechangeloglock SET locked = false, lockgranted = NULL, lockedby = NULL WHERE id = 1",
                ChangelogLockService.releaseStatement( "postgresql", "public.databasechangeloglock" ) );
        assertEquals( "UPDATE lutece.DATABASECHANGELOGLOCK SET locked = 0, lockgranted = NULL, lockedby = NULL WHERE id = 1",
                ChangelogLockService.releaseStatement( "mariadb", "lutece.DATABASECHANGELOGLOCK" ) );
        assertEquals( "UPDATE lutece.LQ_LOCK SET locked = 0, lockgranted = NULL, lockedby = NULL WHERE id = 1",
                ChangelogLockService.releaseStatement( "mysql", "lutece.LQ_LOCK" ) );
        assertEquals( HSQLDB_RELEASE, ChangelogLockService.releaseStatement( "hsqldb", "PUBLIC.DATABASECHANGELOGLOCK" ) );
    }

    @Test
    public void ageIsGivenInItsTwoLargestUnits( )
    {
        assertEquals( "0 s", ChangelogLockService.formatAge( 0 ) );
        assertEquals( "0 s", ChangelogLockService.formatAge( -5000 ) );
        assertEquals( "42 s", ChangelogLockService.formatAge( 42_000 ) );
        assertEquals( "3 min 20 s", ChangelogLockService.formatAge( 200_000 ) );
        assertEquals( "2 h 0 min", ChangelogLockService.formatAge( 7_230_000 ) );
        assertEquals( "1 d 3 h", ChangelogLockService.formatAge( ( 27 * 3600 + 59 ) * 1000L ) );
    }

    @Test
    public void propertySetsTheWait( )
    {
        assertEquals( 5L, GlobalConfiguration.CHANGELOGLOCK_WAIT_TIME.getCurrentValue( ), "liquibase default" );
        ChangelogLockService.configureWaitTime( null );
        ChangelogLockService.configureWaitTime( " " );
        assertEquals( 5L, GlobalConfiguration.CHANGELOGLOCK_WAIT_TIME.getCurrentValue( ), "unset : the default stays" );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            ChangelogLockService.configureWaitTime( "abc" );
            ChangelogLockService.configureWaitTime( "0" );
            assertEquals( 5L, GlobalConfiguration.CHANGELOGLOCK_WAIT_TIME.getCurrentValue( ), "invalid : the default stays" );
            assertEquals( 2, count( log.text( ), "is not a positive number of minutes" ), log.text( ) );
        }
        ChangelogLockService.configureWaitTime( " 12 " );
        assertEquals( 12L, GlobalConfiguration.CHANGELOGLOCK_WAIT_TIME.getCurrentValue( ) );
    }

    /** a site whose core create script creates one table */
    private Database site( String name ) throws Exception
    {
        Files.createDirectories( _site.resolve( "db" ) );
        for ( String changelog : new String [ ] {
                "changelog.xml", "changelog-pre.xml", "changelog-sync.xml"
        } )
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
        Files.write( _site.resolve( "sql/create_db_lutece_core.sql" ),
                "--liquibase formatted sql\n--changeset core:1\nCREATE TABLE core_t (id INT);\n".getBytes( StandardCharsets.UTF_8 ) );
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "core", "8.0.0" );
        return database( name );
    }

    @Test
    public void runOnAKilledRunLockReportsTheHolderThenFails( ) throws Exception
    {
        Database database = site( "lockrun" );
        killedRun( database );
        System.setProperty( ChangelogLockService.LIQUIBASE_LOCK_WAIT, "0" );
        System.setProperty( POLL_RATE, "0" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            assertTrue( LockServiceFactory.getInstance( ).getLockService( database ) instanceof ChangelogLockService,
                    "liquibase loads the lock service of the plugin" );
            assertThrows( Exception.class,
                    ( ) -> LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null ) );
            String text = log.text( );
            assertEquals( 1, count( text, "waiting for the changelog lock held by " + HOLDER ), text );
            assertEquals( 1, count( text, "could not acquire the changelog lock" ), text );
            assertStatementAloneOnItsLine( text );
        }
        assertEquals( null, LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ), "nothing ran" );
    }

    @Test
    public void normalRunLogsNoLockMessage( ) throws Exception
    {
        Database database = site( "lockfree" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
            assertFalse( log.text( ).contains( "changelog lock" ), log.text( ) );
        }
        assertEquals( "8.0.0", LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ), "the run completed" );
    }
}
