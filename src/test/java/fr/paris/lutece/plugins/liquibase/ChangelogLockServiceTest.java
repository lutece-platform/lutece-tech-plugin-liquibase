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
        ShutdownSignal.reset( );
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
            assertStatementAloneOnItsLine( text );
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
            assertEquals( 2, count( text, "\n" + HSQLDB_RELEASE + ";" ), "in the first WARN and in the ERROR : " + text );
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
        String [ ] lines = ChangelogLockService.failureMessage( holder, "", 5, "postgresql", "public.databasechangeloglock" ).split( "\n", -1 );
        assertEquals( 2, lines.length );
        assertTrue( lines [0].contains( "held by " + HOLDER + " since 2026-12-19 02:00:00 (2 h 0 min)" ), lines [0] );
        assertTrue( lines [0].endsWith( "then release the lock with the statement below and start again (see the README):" ), lines [0] );
        assertEquals( "UPDATE public.databasechangeloglock SET locked = false, lockgranted = NULL, lockedby = NULL WHERE id = 1;", lines [1] );
        lines = ChangelogLockService.failureMessage( holder, "", 5, "mariadb", "lutece.DATABASECHANGELOGLOCK" ).split( "\n", -1 );
        assertEquals( "UPDATE lutece.DATABASECHANGELOGLOCK SET locked = 0, lockgranted = NULL, lockedby = NULL WHERE id = 1;", lines [1] );
    }

    /** After a failover the row names a server that is not the one of this start : the messages say so, and the statement stays alone */
    @Test
    public void messagesNameTheOtherDatabaseServer( )
    {
        String strLockedBy = "lutece-0 (10.1.2.3) [db=db-0:3306;session=73;changeset=0d619f5f2023c189]";
        LockMark mark = LockMark.parse( strLockedBy );
        assertEquals( "", ChangelogLockService.otherServerHint( mark, "db-0:3306" ) );
        assertEquals( "", ChangelogLockService.otherServerHint( null, "db-1:3306" ) );
        String strHint = ChangelogLockService.otherServerHint( mark, "db-1:3306" );
        assertTrue( strHint.startsWith( " It was taken on the database server db-0:3306 (session 73) and this start is on db-1:3306: " ), strHint );
        ChangelogLockService.LockHolder holder = new ChangelogLockService.LockHolder( true, strLockedBy, null, null );
        String [ ] lines = ChangelogLockService.failureMessage( holder, strHint, 5, "mariadb", "DATABASECHANGELOGLOCK" ).split( "\n", -1 );
        assertEquals( 2, lines.length );
        assertTrue( lines [0].contains( "until it is released." + strHint + " Check first that no other instance" ), lines [0] );
        assertEquals( "UPDATE DATABASECHANGELOGLOCK SET locked = 0, lockgranted = NULL, lockedby = NULL WHERE id = 1;", lines [1] );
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
            assertEquals( 2, count( text, "\n" + HSQLDB_RELEASE + ";" ), "in the first WARN and in the ERROR : " + text );
        }
        assertEquals( null, LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ), "nothing ran" );
    }

    @Test
    public void failureNamesTheChangesetAndTheStatement( ) throws Exception
    {
        Database database = site( "lockreason" );
        Files.write( _site.resolve( "sql/create_db_lutece_core.sql" ),
                "--liquibase formatted sql\n--changeset core:1\nINSERT INTO not_there VALUES (1);\n".getBytes( StandardCharsets.UTF_8 ) );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        Exception failure = assertThrows( Exception.class,
                ( ) -> LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null ) );
        String reason = LiquibaseRunner.failureReason( failure );
        assertTrue( reason.contains( "create_db_lutece_core.sql::1::core" ), reason );
        assertTrue( reason.contains( "INSERT INTO not_there VALUES (1)" ), reason );
        assertFalse( reason.contains( "\n" ), reason );
        assertEquals( "java.lang.IllegalStateException", LiquibaseRunner.failureReason( new IllegalStateException( ) ) );
    }

    /** @return the connection, running an action just before it executes a statement that starts with a text */
    private static Connection onStatement( Connection connection, String start, Runnable action )
    {
        ClassLoader loader = ChangelogLockServiceTest.class.getClassLoader( );
        return (Connection) java.lang.reflect.Proxy.newProxyInstance( loader, new Class<?> [ ] {
                Connection.class
        }, ( proxy, method, args ) -> {
            Object result = call( connection, method, args );
            if ( !"createStatement".equals( method.getName( ) ) )
            {
                return result;
            }
            return java.lang.reflect.Proxy.newProxyInstance( loader, new Class<?> [ ] {
                    Statement.class
            }, ( statement, statementMethod, statementArgs ) -> {
                if ( statementArgs != null && statementArgs [0] instanceof String && ( (String) statementArgs [0] ).startsWith( start ) )
                {
                    action.run( );
                }
                return call( result, statementMethod, statementArgs );
            } );
        } );
    }

    private static Object call( Object target, java.lang.reflect.Method method, Object [ ] args ) throws Throwable
    {
        try
        {
            return method.invoke( target, args );
        }
        catch( java.lang.reflect.InvocationTargetException e )
        {
            throw e.getCause( );
        }
    }

    /** the stop of the server, received by a run while it executes a changeset */
    private static void stopServer( )
    {
        ShutdownSignal.onShutdown( new java.util.concurrent.CountDownLatch( 0 ) );
    }

    @Test
    public void stopOfTheServerEndsTheRunBetweenTwoChangesetsAndTheNextStartGoesOn( ) throws Exception
    {
        Database database = site( "lockstop" );
        Files.write( _site.resolve( "sql/create_db_lutece_core.sql" ),
                ( "--liquibase formatted sql\n--changeset core:1\nCREATE TABLE core_t (id INT);\n"
                        + "--changeset core:2\nCREATE TABLE core_u (id INT);\nINSERT INTO core_u VALUES (1);\n"
                        + "--changeset core:3\nCREATE TABLE core_v (id INT);\n" ).getBytes( StandardCharsets.UTF_8 ) );
        Connection connection = onStatement( ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( ), "CREATE TABLE core_u",
                ChangelogLockServiceTest::stopServer );
        database.setConnection( new JdbcConnection( connection ) );
        Exception stopped = assertThrows( Exception.class,
                ( ) -> LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null ) );
        assertTrue( ShutdownSignal.isStop( stopped ), String.valueOf( stopped ) );

        Database next = database( "lockstop" );
        assertEquals( Boolean.FALSE, lockRow( next, "LOCKED" ), "the lock is given back" );
        assertEquals( 2, rows( next, "DATABASECHANGELOG" ), "the changeset in progress is recorded, the next one did not start" );
        assertEquals( 1, rows( next, "core_u" ), "the changeset in progress ran to its end" );
        assertEquals( null, LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ), "the run is not complete" );

        ShutdownSignal.reset( );
        LiquibaseRunnerContext.initState( false, false, true, true, false, false );
        Connection nextConnection = ( (JdbcConnection) next.getConnection( ) ).getUnderlyingConnection( );
        LiquibaseRunner.execute( nextConnection, next, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
        Database check = database( "lockstop" );
        assertEquals( 3, rows( check, "DATABASECHANGELOG" ), "the next start ran the remaining changeset only" );
        assertEquals( 0, rows( check, "core_v" ) );
        assertEquals( "8.0.0", LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ), "the run completed" );
        check.close( );
    }

    @Test
    public void stopOfTheServerEndsTheWaitForTheLock( ) throws Exception
    {
        Database database = database( "lockstopwait" );
        killedRun( database );
        stopServer( );
        ChangelogLockService service = new ChangelogLockService( );
        service.setDatabase( database );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            assertThrows( ShutdownSignal.RunStoppedException.class, service::waitForLock );
            assertFalse( log.text( ).contains( "could not acquire" ), log.text( ) );
        }
        assertEquals( HOLDER, lockRow( database, "LOCKEDBY" ), "the lock of the other instance is untouched" );
        database.close( );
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

    private static Object lockRow( Database database, String column ) throws Exception
    {
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( Statement statement = connection.createStatement( );
                java.sql.ResultSet result = statement.executeQuery( "SELECT " + column + " FROM DATABASECHANGELOGLOCK WHERE ID = 1" ) )
        {
            return result.next( ) ? result.getObject( 1 ) : null;
        }
        finally
        {
            connection.commit( );
        }
    }

    private static int rows( Database database, String table ) throws Exception
    {
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( Statement statement = connection.createStatement( ); java.sql.ResultSet result = statement.executeQuery( "SELECT COUNT(*) FROM " + table ) )
        {
            result.next( );
            return result.getInt( 1 );
        }
        finally
        {
            connection.commit( );
        }
    }

    @Test
    public void lockHeldForTheRunIsReentrantAcrossInstancesAndReleasedOnce( ) throws Exception
    {
        Database database = database( "lockrunheld" );
        System.setProperty( ChangelogLockService.LIQUIBASE_LOCK_WAIT, "0" );
        System.setProperty( POLL_RATE, "0" );
        try ( ChangelogLockService.RunLock runLock = ChangelogLockService.lockForRun( database ) )
        {
            assertEquals( Boolean.TRUE, lockRow( database, "LOCKED" ), "the run holds the lock" );
            assertTrue( ChangelogLockService.isHeldByRunner( database ) );
            // liquibase resets its factory after each update : a new instance does not know that the run holds the lock
            LockServiceFactory.getInstance( ).resetAll( );
            ChangelogLockService fresh = (ChangelogLockService) LockServiceFactory.getInstance( ).getLockService( database );
            fresh.waitForLock( );
            assertTrue( fresh.hasChangeLogLock( ), "the update gets the lock of the run at once" );
            fresh.releaseLock( );
            assertEquals( Boolean.TRUE, lockRow( database, "LOCKED" ), "the end of an update does not release the lock of the run" );
            // another instance of the application, on its own connection, waits for it
            Database other = database( "lockrunheld" );
            ChangelogLockService otherService = new ChangelogLockService( );
            otherService.setDatabase( other );
            assertFalse( otherService.acquireLock( ), "another instance does not get the lock while the run holds it" );
            other.close( );
        }
        assertFalse( ChangelogLockService.isHeldByRunner( database ) );
        assertEquals( Boolean.FALSE, lockRow( database, "LOCKED" ), "released at the end of the run" );
        database.close( );
    }

    @Test
    public void runWaitsForTheLockOfAnotherInstanceBeforeReadingTheDatabase( ) throws Exception
    {
        Database database = site( "lockrunwait" );
        killedRun( database );
        System.setProperty( ChangelogLockService.LIQUIBASE_LOCK_WAIT, "0" );
        System.setProperty( POLL_RATE, "0" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        assertThrows( LockException.class,
                ( ) -> LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null ) );
        Connection check = DriverManager.getConnection( "jdbc:hsqldb:mem:lockrunwait", "SA", "" );
        assertFalse( LiquibaseRunnerContext.hasTable( check, "DATABASECHANGELOG" ), "nothing read nor created before the lock" );
        check.close( );
    }

    @Test
    public void runHoldsOneLockAndReplaysNothingOnAnInstalledDatabase( ) throws Exception
    {
        Database database = site( "lockrunonce" );
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
        assertEquals( "8.0.0", LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ), "the run completed" );
        Database again = database( "lockrunonce" );
        assertEquals( Boolean.FALSE, lockRow( again, "LOCKED" ), "released at the end of the run" );
        int nRows = rows( again, "DATABASECHANGELOG" );
        assertEquals( 1, nRows );
        Connection againConnection = ( (JdbcConnection) again.getConnection( ) ).getUnderlyingConnection( );
        LiquibaseRunnerContext.initState( false, false, true, true, false, false );
        LiquibaseRunner.execute( againConnection, again, new DirectoryResourceAccessor( _site ), (java.io.Writer) null );
        Database check = database( "lockrunonce" );
        assertEquals( nRows, rows( check, "DATABASECHANGELOG" ), "nothing replayed" );
        assertEquals( Boolean.FALSE, lockRow( check, "LOCKED" ) );
        check.close( );
    }

    @Test
    public void lockTableInitializationKeepsTheRowOfAnotherInstance( ) throws Exception
    {
        Database database = database( "lockinit" );
        killedRun( database );
        // the table and its locked row exist : a new instance initializing the table leaves them
        ChangelogLockService service = new ChangelogLockService( );
        service.setDatabase( database );
        service.init( );
        assertEquals( Boolean.TRUE, lockRow( database, "LOCKED" ) );
        assertEquals( HOLDER, lockRow( database, "LOCKEDBY" ) );
        // an empty table gets its row, unlocked
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( Statement statement = connection.createStatement( ) )
        {
            statement.executeUpdate( "DELETE FROM DATABASECHANGELOGLOCK" );
        }
        connection.commit( );
        ChangelogLockService next = new ChangelogLockService( );
        next.setDatabase( database );
        next.init( );
        assertEquals( 1, rows( database, "DATABASECHANGELOGLOCK" ) );
        assertEquals( Boolean.FALSE, lockRow( database, "LOCKED" ) );
        database.close( );
    }
}
