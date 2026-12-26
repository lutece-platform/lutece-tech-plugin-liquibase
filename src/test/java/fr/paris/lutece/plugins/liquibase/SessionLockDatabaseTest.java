package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import liquibase.changelog.ChangeSet;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.LockException;
import liquibase.lockservice.LockServiceFactory;

/**
 * The takeover of the changelog lock of a dead run, on a real MariaDB, MySQL or PostgreSQL. Opt-in, on an empty schema of its own :
 * mvn test -Dtest=SessionLockDatabaseTest -Dlqlock.url=jdbc:... -Dlqlock.user=... -Dlqlock.password=... ; -Dlqlock.other.url, another
 * schema of the same server.
 */
@EnabledIfSystemProperty( named = "lqlock.url", matches = ".+" )
@Timeout( 120 )
public class SessionLockDatabaseTest
{
    private static final String URL = System.getProperty( "lqlock.url" );
    private static final boolean POSTGRESQL = String.valueOf( URL ).startsWith( "jdbc:postgresql:" );
    // the names of the tables are case sensitive on MySQL and MariaDB on Linux
    private static final String TABLE = POSTGRESQL ? "databasechangeloglock" : "DATABASECHANGELOGLOCK";
    private static final ChangeSet BLOG = new ChangeSet( "create_db_blog.sql", "blog", false, false, "sql/plugins/blog/plugin/create_db_blog.sql", null, null,
            null );

    private static Database open( String url ) throws Exception
    {
        Connection connection = DriverManager.getConnection( url, System.getProperty( "lqlock.user" ), System.getProperty( "lqlock.password" ) );
        return DatabaseFactory.getInstance( ).findCorrectDatabaseImplementation( new JdbcConnection( connection ) );
    }

    private static Connection connection( Database database )
    {
        return ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
    }

    /** the end of a killed instance, as the database sees it : the socket closes, nothing is said */
    private static void kill( Database database ) throws SQLException
    {
        connection( database ).abort( Runnable::run );
    }

    private static String lockedBy( ) throws Exception
    {
        try ( Connection connection = DriverManager.getConnection( URL, System.getProperty( "lqlock.user" ), System.getProperty( "lqlock.password" ) );
                Statement statement = connection.createStatement( );
                ResultSet result = statement.executeQuery( "SELECT lockedby FROM " + TABLE + " WHERE id = 1" ) )
        {
            return result.next( ) ? result.getString( 1 ) : null;
        }
    }

    private static void sql( String sql ) throws Exception
    {
        try ( Connection connection = DriverManager.getConnection( URL, System.getProperty( "lqlock.user" ), System.getProperty( "lqlock.password" ) );
                Statement statement = connection.createStatement( ) )
        {
            statement.executeUpdate( sql );
        }
    }

    @BeforeEach
    public void noWait( ) throws Exception
    {
        System.setProperty( ChangelogLockService.LIQUIBASE_LOCK_WAIT, "0" );
        System.setProperty( "liquibase.changelogLockPollRate", "0" );
        sql( "DROP TABLE IF EXISTS " + TABLE );
        LockServiceFactory.getInstance( ).resetAll( );
    }

    @AfterEach
    public void restore( )
    {
        System.clearProperty( ChangelogLockService.LIQUIBASE_LOCK_WAIT );
        System.clearProperty( "liquibase.changelogLockPollRate" );
        ChangelogLockService.enableSessionLock( true );
        LockServiceFactory.getInstance( ).resetAll( );
    }

    /** waits until the database has noticed the end of the connection */
    private static ChangelogLockService.RunLock lockAfterDeath( Database database ) throws Exception
    {
        for ( int i = 0;; i++ )
        {
            try
            {
                return ChangelogLockService.lockForRun( database );
            }
            catch( LockException e )
            {
                if ( i >= 20 )
                {
                    throw e;
                }
                Thread.sleep( 250 );
            }
        }
    }

    /** a run that waits in its own thread, beyond the wait of liquibase (0 min here) */
    private static CompletableFuture<ChangelogLockService.RunLock> waitForLock( Database waiter )
    {
        System.setProperty( "liquibase.changelogLockPollRate", "1" );
        return CompletableFuture.supplyAsync( ( ) -> {
            try
            {
                return ChangelogLockService.lockForRun( waiter );
            }
            catch( LockException e )
            {
                throw new CompletionException( e );
            }
        } );
    }

    @Test
    public void aliveHolderIsWaitedForBeyondTheWaitOfLiquibase( ) throws Exception
    {
        Database holder = open( URL );
        Database waiter = open( URL );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            ChangelogLockService.RunLock lock = ChangelogLockService.lockForRun( holder );
            assertNotNull( LockMark.parse( lockedBy( ) ), lockedBy( ) );
            sql( "UPDATE " + TABLE + " SET lockgranted = '2020-01-01 00:00:00' WHERE id = 1" );
            CompletableFuture<ChangelogLockService.RunLock> waiting = waitForLock( waiter );
            assertThrows( TimeoutException.class, ( ) -> waiting.get( 5, TimeUnit.SECONDS ) );
            assertTrue( log.text( ).contains( "its database session is alive, the migration is in progress" ), log.text( ) );
            assertFalse( log.text( ).contains( "UPDATE" ), "the lock of a run that works must not be released by hand : " + log.text( ) );
            ChangelogLockService.changesetStarts( holder, BLOG );
            assertEquals( SessionLock.hash( BLOG.toString( ) ), LockMark.parse( lockedBy( ) ).changeset( ) );
            lock.close( );
            // the connection of the holder may go back to the pool : it no longer has the session lock
            waiting.get( 20, TimeUnit.SECONDS ).close( );
            assertFalse( log.text( ).contains( "could not acquire" ), log.text( ) );
            assertFalse( log.text( ).contains( "taken over" ), log.text( ) );
        }
        assertNull( lockedBy( ), "given back" );
        holder.close( );
        waiter.close( );
    }

    @Test
    public void holderThatDiesDuringTheWaitIsReplaced( ) throws Exception
    {
        Database killed = open( URL );
        Database waiter = open( URL );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            ChangelogLockService.lockForRun( killed );
            CompletableFuture<ChangelogLockService.RunLock> waiting = waitForLock( waiter );
            assertThrows( TimeoutException.class, ( ) -> waiting.get( 3, TimeUnit.SECONDS ) );
            kill( killed );
            waiting.get( 20, TimeUnit.SECONDS ).close( );
            assertTrue( log.text( ).contains( "the changelog lock is taken over from" ), log.text( ) );
        }
        assertNull( lockedBy( ), "given back" );
        waiter.close( );
    }

    @Test
    public void waitEndsWhenTheDatabaseIsLostOrTheThreadInterrupted( ) throws Exception
    {
        Database holder = open( URL );
        try ( LogCapture log = new LogCapture( "lutece.init" ); ChangelogLockService.RunLock lock = ChangelogLockService.lockForRun( holder ) )
        {
            Database lost = open( URL );
            CompletableFuture<ChangelogLockService.RunLock> waiting = waitForLock( lost );
            assertThrows( TimeoutException.class, ( ) -> waiting.get( 3, TimeUnit.SECONDS ) );
            kill( lost );
            assertThrows( ExecutionException.class, ( ) -> waiting.get( 20, TimeUnit.SECONDS ) );

            Database waiter = open( URL );
            AtomicReference<Throwable> failure = new AtomicReference<>( );
            Thread thread = new Thread( ( ) -> failure.set( assertThrows( LockException.class, ( ) -> ChangelogLockService.lockForRun( waiter ) ) ) );
            thread.start( );
            thread.join( 3000 );
            assertTrue( thread.isAlive( ), "the run waits" );
            thread.interrupt( );
            thread.join( 20000 );
            assertFalse( thread.isAlive( ), "the wait ends" );
            assertNotNull( failure.get( ) );
            assertFalse( log.text( ).contains( "UPDATE" ), "the lock of a run that works must not be released by hand : " + log.text( ) );
            // its open transaction would block the DROP TABLE of the next test
            waiter.close( );
            assertNotNull( LockMark.parse( lockedBy( ) ), "the holder keeps its lock" );
        }
        holder.close( );
    }

    @Test
    public void lockOfADeadRunIsTakenOverAndItsChangesetNamed( ) throws Exception
    {
        Database killed = open( URL );
        ChangelogLockService.lockForRun( killed );
        ChangelogLockService.changesetStarts( killed, BLOG );
        String row = lockedBy( );
        kill( killed );
        assertEquals( row, lockedBy( ), "the row stays locked" );
        Database next = open( URL );
        try ( LogCapture log = new LogCapture( "lutece.init" ); ChangelogLockService.RunLock lock = lockAfterDeath( next ) )
        {
            assertTrue( log.text( ).contains( "the changelog lock is taken over from" ), log.text( ) );
            assertFalse( row.equals( lockedBy( ) ), lockedBy( ) );
            ChangelogLockService.changesetStarts( next, BLOG );
            // PostgreSQL undid it : an INFO, below the level the capture reads
            assertEquals( !POSTGRESQL, log.text( ).contains( BLOG + " was in progress when the former run ended, it may be applied in part" ), log.text( ) );
            ChangelogLockService.changesetFailed( next, BLOG );
            assertTrue( log.text( ).contains( BLOG + " fails after a run that ended in the middle of it" ), log.text( ) );
        }
        assertNull( lockedBy( ), "given back" );
        next.close( );
    }

    @Test
    public void rowThatSaysNothingOfItsSessionIsWaitedFor( ) throws Exception
    {
        Database first = open( URL );
        ChangelogLockService.lockForRun( first ).close( );
        SessionLock mine = SessionLock.of( first );
        String [ ] rows = {
                // another version of the plugin, another tool ; another database server ; the same session, seen through a pooler
                "lutece-0 (10.1.2.3)", new LockMark( "lutece-0", "elsewhere:3306", 1, null ).toString( ),
                new LockMark( "lutece-0", mine.getServer( ), mine.getSession( ), null ).toString( )
        };
        for ( String row : rows )
        {
            sql( "UPDATE " + TABLE + " SET locked = " + ( POSTGRESQL ? "true" : "1" ) + ", lockgranted = CURRENT_TIMESTAMP, lockedby = '"
                    + row + "' WHERE id = 1" );
            assertThrows( LockException.class, ( ) -> ChangelogLockService.lockForRun( first ), row );
            assertEquals( row, lockedBy( ), "left as it is" );
        }
        first.close( );
    }

    @Test
    public void runThatLostItsSessionStopsAndLeavesTheRowOfTheNextOne( ) throws Exception
    {
        Database lost = open( URL );
        ChangelogLockService.RunLock lostLock = ChangelogLockService.lockForRun( lost );
        kill( lost );
        Database next = open( URL );
        try ( ChangelogLockService.RunLock lock = lockAfterDeath( next ) )
        {
            String row = lockedBy( );
            assertThrows( IllegalStateException.class, ( ) -> ChangelogLockService.changesetStarts( lost, BLOG ) );
            assertThrows( IllegalStateException.class, ( ) -> ChangelogLockService.checkStillHeld( lost ) );
            lostLock.close( );
            assertEquals( row, lockedBy( ), "the lock of the next run is untouched" );
            ChangelogLockService.checkStillHeld( next );
        }
        next.close( );
    }

    @Test
    public void disabledSessionLockLeavesTheRowOfLiquibase( ) throws Exception
    {
        ChangelogLockService.enableSessionLock( false );
        Database database = open( URL );
        try ( ChangelogLockService.RunLock lock = ChangelogLockService.lockForRun( database ) )
        {
            assertNull( LockMark.parse( lockedBy( ) ) );
            assertNotNull( lockedBy( ) );
        }
        assertNull( lockedBy( ) );
        database.close( );
    }

    @Test
    @EnabledIfSystemProperty( named = "lqlock.other.url", matches = ".+" )
    public void twoSchemasOfOneServerDoNotShareTheirLock( ) throws Exception
    {
        Database one = open( URL );
        Database two = open( System.getProperty( "lqlock.other.url" ) );
        SessionLock first = SessionLock.of( one );
        SessionLock second = SessionLock.of( two );
        assertTrue( first.tryAcquire( ) );
        assertTrue( second.tryAcquire( ) );
        assertTrue( first.isStillHeld( ) && second.isStillHeld( ) );
        first.release( );
        second.release( );
        one.close( );
        two.close( );
    }
}
