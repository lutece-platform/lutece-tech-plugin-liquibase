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
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.junit.jupiter.api.io.TempDir;

import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.change.Change;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.LockException;
import liquibase.lockservice.LockServiceFactory;
import liquibase.resource.DirectoryResourceAccessor;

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
    private static final String CHANGELOG = POSTGRESQL ? "databasechangelog" : "DATABASECHANGELOG";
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
        sql( "DROP TABLE IF EXISTS " + CHANGELOG );
        sql( "DROP TABLE IF EXISTS lq_cut" );
        for ( String table : new String [ ] { "lq_mid_a", "lq_mid_b", StartedChangesets.TABLE } )
        {
            sql( "DROP TABLE IF EXISTS " + table );
        }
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

    /** the numbers of the sessions start again after a restart of the server : the new run may have the number of the dead one */
    @Test
    public void deadHolderWithTheNumberOfThisSessionIsReplaced( ) throws Exception
    {
        Database killed = open( URL );
        Database waiter = open( URL );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            ChangelogLockService.lockForRun( killed );
            LockMark mark = LockMark.parse( lockedBy( ) );
            kill( killed );
            long lSession = SessionLock.of( waiter ).getSession( );
            sql( "UPDATE " + TABLE + " SET lockedby = REPLACE( lockedby, ';session=" + mark.session( ) + "', ';session=" + lSession + "' ) WHERE id = 1" );
            assertEquals( lSession, LockMark.parse( lockedBy( ) ).session( ) );
            lockAfterDeath( waiter ).close( );
            assertTrue( log.text( ).contains( "the changelog lock is taken over from" ), log.text( ) );
        }
        assertNull( lockedBy( ), "given back" );
        waiter.close( );
    }

    /** the same number, but the session of this connection does hold the lock : the run in progress keeps it */
    @Test
    public void lockHeldByTheSessionOfThisConnectionIsNotTakenOver( ) throws Exception
    {
        Database holder = open( URL );
        ChangelogLockService.lockForRun( holder );
        String strLockedBy = lockedBy( );
        // another object on the same connection
        Database other = DatabaseFactory.getInstance( ).findCorrectDatabaseImplementation( new JdbcConnection( connection( holder ) ) );
        LockServiceFactory.getInstance( ).resetAll( );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            assertThrows( LockException.class, ( ) -> ChangelogLockService.lockForRun( other ) );
            assertFalse( log.text( ).contains( "taken over" ), log.text( ) );
        }
        assertEquals( strLockedBy, lockedBy( ) );
        holder.close( );
    }

    /** an instance that takes the lock over has the session lock while the row still names the dead session */
    @Test
    public void noKillStatementForADeadSession( ) throws Exception
    {
        Database killed = open( URL );
        Database successor = open( URL );
        Database waiter = open( URL );
        try ( LogCapture log = new LogCapture( "lutece.init" ) )
        {
            ChangelogLockService.lockForRun( killed );
            long lDead = LockMark.parse( lockedBy( ) ).session( );
            kill( killed );
            SessionLock lock = SessionLock.of( successor );
            for ( int i = 0; i < 20 && !lock.tryAcquire( ); i++ )
            {
                Thread.sleep( 250 );
            }
            assertTrue( lock.isHeld( ) );
            assertEquals( lock.getSession( ), SessionLock.of( waiter ).getHolderSession( ) );
            CompletableFuture<ChangelogLockService.RunLock> waiting = waitForLock( waiter );
            assertThrows( TimeoutException.class, ( ) -> waiting.get( 3, TimeUnit.SECONDS ) );
            assertTrue( log.text( ).contains( "another instance is taking it over" ), log.text( ) );
            assertFalse( log.text( ).contains( lock.killStatement( lDead ) ), log.text( ) );
            lock.release( );
            waiting.get( 20, TimeUnit.SECONDS ).close( );
        }
        assertNull( lockedBy( ), "given back" );
        successor.close( );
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
                // another version of the plugin, another tool ; another database server ; the same session, shared through a pooler,
                // which holds the lock of the other run
                "lutece-0 (10.1.2.3)", new LockMark( "lutece-0", "elsewhere:3306", 1, null, null ).toString( ),
                new LockMark( "lutece-0", mine.getServer( ), mine.getSession( ), null, null ).toString( )
        };
        assertTrue( mine.tryAcquire( ) );
        for ( String row : rows )
        {
            sql( "UPDATE " + TABLE + " SET locked = " + ( POSTGRESQL ? "true" : "1" ) + ", lockgranted = CURRENT_TIMESTAMP, lockedby = '"
                    + row + "' WHERE id = 1" );
            assertThrows( LockException.class, ( ) -> ChangelogLockService.lockForRun( first ), row );
            assertEquals( row, lockedBy( ), "left as it is" );
        }
        mine.release( );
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

    private static final String CUT = "-- liquibase formatted sql\n-- changeset cut:table\nCREATE TABLE lq_cut (id int PRIMARY KEY);\n"
            + "-- changeset cut:data\nINSERT INTO lq_cut VALUES (1);\nINSERT INTO lq_cut VALUES (2);\n"
            + "-- changeset cut:next\nINSERT INTO lq_cut VALUES (3);\n";

    private static void update( Database database, Path dir, RunGuard guard ) throws Exception
    {
        Liquibase liquibase = new Liquibase( "cut.sql", new DirectoryResourceAccessor( dir ), database );
        liquibase.setChangeExecListener( guard );
        liquibase.update( new Contexts( ) );
    }

    private static String value( String query ) throws Exception
    {
        try ( Connection connection = DriverManager.getConnection( URL, System.getProperty( "lqlock.user" ), System.getProperty( "lqlock.password" ) );
                Statement statement = connection.createStatement( );
                ResultSet result = statement.executeQuery( query ) )
        {
            return result.next( ) ? result.getString( 1 ) : null;
        }
    }

    /** a run whose connection is cut at the end of the changes of the changeset cut:data, before or after their commit */
    private static void cutRun( Path dir, boolean bCommitted ) throws Exception
    {
        Files.writeString( dir.resolve( "cut.sql" ), CUT );
        Database killed = open( URL );
        ChangelogLockService.lockForRun( killed );
        assertThrows( Exception.class, ( ) -> update( killed, dir, new RunGuard( )
        {
            @Override
            public void ran( Change change, ChangeSet changeSet, DatabaseChangeLog changeLog, Database database )
            {
                super.ran( change, changeSet, changeLog, database );
                if ( "data".equals( changeSet.getId( ) ) )
                {
                    try
                    {
                        if ( bCommitted )
                        {
                            connection( database ).commit( );
                        }
                        kill( database );
                    }
                    catch( SQLException e )
                    {
                        throw new IllegalStateException( e );
                    }
                }
            }
        } ) );
        assertNull( value( "SELECT exectype FROM " + CHANGELOG + " WHERE id = 'data'" ), "not recorded" );
    }

    @Test
    public void changesetCommittedAndNotRecordedIsRecordedByTheNextRun( @TempDir Path dir ) throws Exception
    {
        cutRun( dir, true );
        assertEquals( "2", value( "SELECT COUNT(*) FROM lq_cut" ) );
        assertNotNull( LockMark.parse( lockedBy( ) ).done( ), lockedBy( ) );

        // a run that takes over and ends before that changeset leaves the information to the next one
        Database stopped = open( URL );
        lockAfterDeath( stopped ).close( );
        stopped.close( );
        assertNotNull( LockMark.parse( lockedBy( ) ).done( ), lockedBy( ) );

        Database next = open( URL );
        try ( LogCapture log = new LogCapture( "lutece.init" ); ChangelogLockService.RunLock lock = lockAfterDeath( next ) )
        {
            assertTrue( ChangelogLockService.isTakenOver( next ) );
            update( next, dir, new RunGuard( ) );
            ChangelogLockService.runCompleted( next );
            assertTrue( log.text( ).contains( "ended before it was recorded" ), log.text( ) );
        }
        assertEquals( "MARK_RAN", value( "SELECT exectype FROM " + CHANGELOG + " WHERE id = 'data'" ) );
        assertEquals( "EXECUTED", value( "SELECT exectype FROM " + CHANGELOG + " WHERE id = 'next'" ) );
        assertEquals( "3", value( "SELECT COUNT(*) FROM lq_cut" ) );
        assertNull( lockedBy( ), "given back" );
        // the checksum recorded is the one of the changeset
        update( next, dir, new RunGuard( ) );
        assertEquals( "3", value( "SELECT COUNT(*) FROM lq_cut" ) );
        next.close( );
    }

    @Test
    public void changesetCutBeforeItsCommitIsUndoneAndRunsAgain( @TempDir Path dir ) throws Exception
    {
        cutRun( dir, false );
        Database next = open( URL );
        try ( ChangelogLockService.RunLock lock = lockAfterDeath( next ) )
        {
            assertEquals( "0", value( "SELECT COUNT(*) FROM lq_cut" ), "undone" );
            update( next, dir, new RunGuard( ) );
            ChangelogLockService.runCompleted( next );
        }
        assertEquals( "EXECUTED", value( "SELECT exectype FROM " + CHANGELOG + " WHERE id = 'data'" ) );
        assertEquals( "3", value( "SELECT COUNT(*) FROM lq_cut" ) );
        assertNull( lockedBy( ), "given back" );
        next.close( );
    }

    @Test
    public void changesetModifiedSinceTheCutIsNotTakenForTheOneApplied( @TempDir Path dir ) throws Exception
    {
        cutRun( dir, true );
        Files.writeString( dir.resolve( "cut.sql" ), CUT.replace( "(2)", "(4)" ) );
        Database next = open( URL );
        try ( LogCapture log = new LogCapture( "lutece.init" ); ChangelogLockService.RunLock lock = lockAfterDeath( next ) )
        {
            assertThrows( Exception.class, ( ) -> update( next, dir, new RunGuard( ) ) );
            assertTrue( log.text( ).contains( "fails after a run that ended in the middle of it" ), log.text( ) );
        }
        assertNull( value( "SELECT exectype FROM " + CHANGELOG + " WHERE id = 'data'" ) );
        next.close( );
    }

    private static final String MIDDLE = "-- liquibase formatted sql\n-- changeset cut:middle\n-- preconditions onFail:MARK_RAN onError:WARN\n"
            + "-- precondition-sql-check expectedResult:0 SELECT COUNT(1) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = "
            + ( POSTGRESQL ? "current_schema()" : "database()" ) + " AND TABLE_NAME = 'lq_mid_a'\n" + "CREATE TABLE lq_mid_a (id int PRIMARY KEY);\n"
            + ( POSTGRESQL ? "SELECT pg_sleep(6);\n" : "DO SLEEP(6);\n" ) + "CREATE TABLE lq_mid_b (id int PRIMARY KEY);\n";

    /** a run whose session the database server ends between the two CREATE of a changeset with a precondition */
    private static void killBetweenTwoCreates( Path dir ) throws Exception
    {
        Files.writeString( dir.resolve( "cut.sql" ), MIDDLE );
        Database killed = open( URL );
        long lSession = SessionLock.of( killed ).getSession( );
        ChangelogLockService.lockForRun( killed );
        CompletableFuture<Void> run = CompletableFuture.runAsync( ( ) -> {
            try
            {
                update( killed, dir, new RunGuard( ) );
            }
            catch( Exception e )
            {
                throw new CompletionException( e );
            }
        } );
        String sleeping = POSTGRESQL ? "SELECT COUNT(*) FROM pg_stat_activity WHERE state = 'active' AND query LIKE '%pg_sleep%' AND pid = " + lSession
                : "SELECT COUNT(*) FROM information_schema.processlist WHERE info LIKE '%SLEEP%' AND id = " + lSession;
        for ( int i = 0; !"1".equals( value( sleeping ) ); i++ )
        {
            assertTrue( i < 200 && !run.isDone( ), "the changeset never reached its second statement" );
            Thread.sleep( 50 );
        }
        if ( POSTGRESQL )
        {
            value( "SELECT pg_terminate_backend(" + lSession + ")" );
        }
        else
        {
            sql( "KILL " + lSession );
        }
        assertThrows( ExecutionException.class, ( ) -> run.get( 30, TimeUnit.SECONDS ) );
    }

    private static String tables( ) throws Exception
    {
        return value( "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = " + ( POSTGRESQL ? "current_schema()" : "database()" )
                + " AND table_name IN ('lq_mid_a', 'lq_mid_b')" );
    }

    @Test
    public void changesetKilledBetweenTwoCreatesIsNeverSkippedInSilence( @TempDir Path dir ) throws Exception
    {
        killBetweenTwoCreates( dir );
        Database next = open( URL );
        try ( ChangelogLockService.RunLock lock = lockAfterDeath( next ) )
        {
            if ( POSTGRESQL )
            {
                assertEquals( "0", tables( ), "undone" );
                StartedChangesets.check( connection( next ) );
                update( next, dir, new RunGuard( ) );
                assertEquals( "2", tables( ) );
                assertEquals( "EXECUTED", value( "SELECT exectype FROM " + CHANGELOG + " WHERE id = 'middle'" ) );
                return;
            }
            assertEquals( "1", tables( ), "the first table stays" );
            assertThrows( IllegalStateException.class, ( ) -> StartedChangesets.check( connection( next ) ) );
        }
        finally
        {
            next.close( );
        }
        // the usual release of the lock does not lose it, nor another start
        sql( "UPDATE " + TABLE + " SET locked = 0, lockgranted = NULL, lockedby = NULL WHERE id = 1" );
        Database later = open( URL );
        try ( ChangelogLockService.RunLock lock = ChangelogLockService.lockForRun( later ) )
        {
            assertThrows( IllegalStateException.class, ( ) -> StartedChangesets.check( connection( later ) ) );
            sql( "CREATE TABLE lq_mid_b (id int PRIMARY KEY)" );
            sql( "UPDATE " + StartedChangesets.TABLE + " SET resolved = 1" );
            StartedChangesets.check( connection( later ) );
            update( later, dir, new RunGuard( ) );
            StartedChangesets.runCompleted( connection( later ) );
        }
        assertEquals( "MARK_RAN", value( "SELECT exectype FROM " + CHANGELOG + " WHERE id = 'middle'" ) );
        assertEquals( "0", value( "SELECT COUNT(*) FROM " + StartedChangesets.TABLE ) );
        later.close( );
    }
}
