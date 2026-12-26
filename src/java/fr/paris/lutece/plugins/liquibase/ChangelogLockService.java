package fr.paris.lutece.plugins.liquibase;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import liquibase.GlobalConfiguration;
import liquibase.Scope;
import liquibase.changelog.ChangeLogHistoryServiceFactory;
import liquibase.database.Database;
import liquibase.database.ObjectQuotingStrategy;
import liquibase.database.core.DB2Database;
import liquibase.database.core.DerbyDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;
import liquibase.exception.LockException;
import liquibase.executor.Executor;
import liquibase.executor.ExecutorService;
import liquibase.executor.jvm.ChangelogJdbcMdcListener;
import liquibase.lockservice.LockService;
import liquibase.lockservice.LockServiceFactory;
import liquibase.lockservice.StandardLockService;
import liquibase.statement.core.CreateDatabaseChangeLogLockTableStatement;
import liquibase.statement.core.InsertStatement;

/**
 * The liquibase lock service of the runner (LUT-36273) : the standard one, which also tells on the lutece.init logger who
 * holds the changelog lock when a run has to wait for it, and how to release it when the wait gives up.
 *
 * A run killed in the middle (SIGKILL of a pod, a startup probe) leaves the lock row of DATABASECHANGELOGLOCK locked : every
 * later start waits for it (changelogLockWaitTimeInMinutes, 5 minutes by default), then fails, at every start. Liquibase
 * only logs "Waiting for changelog lock...." at INFO, and the startup probe may kill the pod before the final error.
 *
 * It is declared in META-INF/services/liquibase.lockservice.LockService, with a priority above the standard lock service :
 * liquibase resets its lock service factory after each update and loads the lock services again from the service loader, a
 * lock service registered by code would be lost after the first update of the run.
 *
 * One lock for the whole run (LUT-36317) : the runner takes the lock with {@link #lockForRun(Database)} before it reads the state of
 * the database, and keeps it through the pre-execution update, the main update, the changelog sync and the datastore update. Liquibase
 * takes the lock of an update only after it has parsed the changelog, and the parsing creates DATABASECHANGELOG when it is missing
 * (DatabaseChangeLog.include calls ChangeLogHistoryService.init, liquibase 5.0.4) : two instances started together on an empty
 * database both created it, and the second failed. Each update of the run asks liquibase's lock service again, a new instance after
 * each reset of the factory : the instances of this class answer that the lock is held, without a query, and do not release it, while
 * the runner holds it for the database. The holding is kept per Database object, out of the instances.
 */
public class ChangelogLockService extends StandardLockService
{
    /** the property of the plugin giving the wait for the changelog lock, in minutes (the liquibase default when unset) */
    static final String PROPERTY_LOCK_WAIT = "liquibase.changelogLockWaitTimeInMinutes";
    /** the system property liquibase reads for its changelogLockWaitTimeInMinutes setting */
    static final String LIQUIBASE_LOCK_WAIT = "liquibase.changelogLockWaitTimeInMinutes";
    /** the WARN is repeated at this interval while the run waits for the lock */
    static final long WARN_INTERVAL_MILLIS = 60_000L;
    private static final Logger LOG_INIT = LogManager.getLogger( "lutece.init" );
    private static final long SECOND = 1000L;
    private static final long MINUTE = 60 * SECOND;
    private static final long HOUR = 60 * MINUTE;
    private static final long DAY = 24 * HOUR;

    /** the attempts to create and initialize the lock table, as liquibase does */
    private static final int INIT_ATTEMPTS = 10;
    /** the databases whose changelog lock the runner holds for its whole run, by identity */
    private static final Set<Database> HELD_BY_RUNNER = Collections.synchronizedSet( Collections.newSetFromMap( new IdentityHashMap<>( ) ) );

    /** when the current wait started, 0 when the run does not wait */
    private long _lWaitStart;
    /** when the WARN of the current wait was last logged */
    private long _lLastWarn;

    /**
     * Public constructor, liquibase instantiates its lock services by reflection
     */
    public ChangelogLockService( )
    {
        super( );
    }

    @Override
    public int getPriority( )
    {
        return PRIORITY_DEFAULT + 1;
    }

    /**
     * Tries to take the lock ; when it is held, logs who holds it at the first attempt of the wait, with the statement that releases
     * the lock (a startup probe may kill the instance before the wait gives up), then every {@link #WARN_INTERVAL_MILLIS} ms while the
     * wait goes on
     */
    @Override
    public boolean acquireLock( ) throws LockException
    {
        if ( isHeldByRunner( database ) )
        {
            if ( !hasChangeLogLock )
            {
                // what the standard service does once it holds the lock : the history is read again
                hasChangeLogLock = true;
                Scope.getCurrentScope( ).getSingleton( ChangeLogHistoryServiceFactory.class ).resetDatabase( database );
                database.setCanCacheLiquibaseTableInfo( true );
            }
            return true;
        }
        // the server is stopping : neither start a run nor go on waiting for the lock
        ShutdownSignal.check( );
        boolean bAcquired = super.acquireLock( );
        if ( bAcquired )
        {
            _lWaitStart = 0;
            return true;
        }
        long lNow = System.currentTimeMillis( );
        if ( _lWaitStart == 0 || lNow - _lLastWarn >= WARN_INTERVAL_MILLIS )
        {
            boolean bFirst = _lWaitStart == 0;
            if ( bFirst )
            {
                _lWaitStart = lNow;
            }
            _lLastWarn = lNow;
            LockHolder holder = readHolder( database );
            if ( holder != null && holder.isLocked( ) )
            {
                LOG_INIT.warn( bFirst ? waitMessage( holder ) + releaseHint( database ) : waitMessage( holder ) );
            }
        }
        return false;
    }

    /**
     * Waits for the lock as liquibase does ; when the wait gives up while the lock is still held, logs who holds it and the
     * statement that releases it, then fails as before
     */
    @Override
    public void waitForLock( ) throws LockException
    {
        try
        {
            super.waitForLock( );
        }
        catch( LockException e )
        {
            LockHolder holder = readHolder( database );
            if ( holder != null && holder.isLocked( ) )
            {
                LOG_INIT.error( failureMessage( holder, getChangeLogLockWaitTime( ), database.getShortName( ), lockTableName( database ) ) );
            }
            throw e;
        }
        finally
        {
            _lWaitStart = 0;
        }
    }

    /**
     * Releases the lock, unless the runner holds it for its whole run : the update that asks for the release is then one step of the
     * run, the runner releases the lock when the run ends
     */
    @Override
    public void releaseLock( ) throws LockException
    {
        if ( isHeldByRunner( database ) )
        {
            hasChangeLogLock = false;
            return;
        }
        super.releaseLock( );
    }

    @Override
    public void reset( )
    {
        super.reset( );
        _lWaitStart = 0;
    }

    /**
     * Creates and initializes the lock table as liquibase does, except that the lock row is inserted alone : liquibase deletes the
     * rows of the table before it inserts its row, so an instance that found the table empty could delete the row another instance
     * has just inserted and locked, on a database where several instances start together. A failure (the table or the row created by
     * another instance meanwhile) is retried, as liquibase does. The dry run output, Derby and DB2 keep the initialization of liquibase.
     */
    @Override
    public void init( ) throws DatabaseException
    {
        Executor executor = Scope.getCurrentScope( ).getSingleton( ExecutorService.class ).getExecutor( "jdbc", database );
        if ( !executor.updatesDatabase( ) || database instanceof DerbyDatabase || database instanceof DB2Database )
        {
            super.init( );
            return;
        }
        for ( int i = 1;; i++ )
        {
            try
            {
                if ( !isDatabaseChangeLogLockTableCreated( true ) )
                {
                    ChangelogJdbcMdcListener.execute( database, ex -> ex.execute( new CreateDatabaseChangeLogLockTableStatement( ) ) );
                    database.commit( );
                    hasDatabaseChangeLogLockTable = true;
                }
                if ( !isDatabaseChangeLogLockTableInitialized( false, true ) )
                {
                    insertLockRow( );
                    database.commit( );
                    isDatabaseChangeLogLockTableInitialized = true;
                }
                return;
            }
            catch( DatabaseException | RuntimeException e )
            {
                if ( i >= INIT_ATTEMPTS )
                {
                    throw e;
                }
                LOG_INIT.debug( "LiquibaseRunner : creating or initializing the lock table failed, attempt {} of {} : {}", i, INIT_ATTEMPTS,
                        e.getMessage( ) );
                database.rollback( );
                try
                {
                    Thread.sleep( random.nextInt( 1000 ) );
                }
                catch( InterruptedException ie )
                {
                    Thread.currentThread( ).interrupt( );
                }
            }
        }
    }

    /**
     * Inserts the lock row, unlocked, with the quoting liquibase uses for its tables
     *
     * @throws DatabaseException
     *             if the row cannot be inserted, another instance inserted it for instance
     */
    private void insertLockRow( ) throws DatabaseException
    {
        InsertStatement insert = new InsertStatement( database.getLiquibaseCatalogName( ), database.getLiquibaseSchemaName( ),
                database.getDatabaseChangeLogLockTableName( ) ).addColumnValue( "ID", 1 ).addColumnValue( "LOCKED", Boolean.FALSE );
        ObjectQuotingStrategy current = database.getObjectQuotingStrategy( );
        database.setObjectQuotingStrategy( ObjectQuotingStrategy.LEGACY );
        try
        {
            ChangelogJdbcMdcListener.execute( database, ex -> ex.execute( insert ) );
        }
        finally
        {
            database.setObjectQuotingStrategy( current );
        }
    }

    /**
     * @param database
     *            a database
     * @return whether the runner holds the changelog lock of this database for its whole run
     */
    static boolean isHeldByRunner( Database database )
    {
        return database != null && HELD_BY_RUNNER.contains( database );
    }

    /**
     * Takes the changelog lock of the database for the whole run of the runner (LUT-36317), waiting for it as an update does : every
     * update of the run then finds it held, and leaves it held. Taken before the runner reads the state of the database, given back by
     * {@link RunLock#close()} at the end of the run, whatever its outcome.
     *
     * @param database
     *            the database of the run
     * @return the lock, to close at the end of the run
     * @throws LockException
     *             if the lock cannot be taken within the wait
     */
    static RunLock lockForRun( Database database ) throws LockException
    {
        LockService service = LockServiceFactory.getInstance( ).getLockService( database );
        if ( !( service instanceof ChangelogLockService ) )
        {
            // another lock service took precedence : each update takes and releases the lock on its own, as before LUT-36317
            LOG_INIT.warn( "LiquibaseRunner : the liquibase lock service is {}, not the one of the plugin : the changelog lock is taken by each update, "
                    + "not for the whole run", service.getClass( ).getName( ) );
            return ( ) -> {
            };
        }
        service.waitForLock( );
        HELD_BY_RUNNER.add( database );
        return ( ) -> releaseForRun( database );
    }

    /**
     * Gives back the lock taken by {@link #lockForRun(Database)}. A failure is logged with the statement that releases the lock by
     * hand, it does not hide the outcome of the run.
     *
     * @param database
     *            the database of the run
     */
    private static void releaseForRun( Database database )
    {
        if ( !HELD_BY_RUNNER.remove( database ) )
        {
            return;
        }
        try
        {
            // a failed run may leave a transaction open, aborted on PostgreSQL : the release reads the database first
            database.rollback( );
        }
        catch( DatabaseException | RuntimeException e )
        {
            LOG_INIT.debug( "LiquibaseRunner : rollback before the release of the changelog lock failed : {}", e.getMessage( ) );
        }
        try
        {
            LockServiceFactory.getInstance( ).getLockService( database ).releaseLock( );
        }
        catch( LockException | RuntimeException e )
        {
            LOG_INIT.error( "LiquibaseRunner : the changelog lock could not be released at the end of the run, the next start will wait for it. "
                    + "Release it with the statement below once no instance runs (see the README):\n"
                    + releaseStatement( database.getShortName( ), lockTableName( database ) ) + ";", e );
        }
        finally
        {
            LockServiceFactory.getInstance( ).resetAll( );
        }
    }

    /**
     * The changelog lock held by the runner for its run
     */
    @FunctionalInterface
    interface RunLock extends AutoCloseable
    {
        /** Gives the lock back */
        @Override
        void close( );
    }

    /**
     * Sets the wait for the changelog lock from the property of the plugin : the liquibase setting is left as it is (5
     * minutes by default, or a system property) when the property is not set, and when it is not a positive number of minutes
     *
     * @param strMinutes
     *            the value of the property, null when it is not set
     */
    static void configureWaitTime( String strMinutes )
    {
        if ( StringUtils.isBlank( strMinutes ) )
        {
            return;
        }
        long lMinutes;
        try
        {
            lMinutes = Long.parseLong( strMinutes.trim( ) );
        }
        catch( NumberFormatException e )
        {
            lMinutes = 0;
        }
        if ( lMinutes <= 0 )
        {
            LOG_INIT.warn( "LiquibaseRunner : {}={} is not a positive number of minutes, the wait for the changelog lock stays {} min", PROPERTY_LOCK_WAIT,
                    strMinutes, GlobalConfiguration.CHANGELOGLOCK_WAIT_TIME.getCurrentValue( ) );
            return;
        }
        System.setProperty( LIQUIBASE_LOCK_WAIT, Long.toString( lMinutes ) );
        LOG_INIT.info( "LiquibaseRunner : the run waits at most {} min for the changelog lock ({})", lMinutes, PROPERTY_LOCK_WAIT );
    }

    /**
     * @param holder
     *            the lock row
     * @return the WARN logged while the run waits for the lock
     */
    static String waitMessage( LockHolder holder )
    {
        return "LiquibaseRunner : waiting for the changelog lock held by " + holder.describe( )
                + "; a run killed in the middle leaves it held, see the README";
    }

    /**
     * @param database
     *            the database
     * @return the end of the first WARN of a wait : when and how to release the lock, the statement alone on the last line
     */
    static String releaseHint( Database database )
    {
        return ". If no instance is migrating this database (check the other replicas and a rolling update), release the lock with:\n"
                + releaseStatement( database.getShortName( ), lockTableName( database ) ) + ";";
    }

    /**
     * @param holder
     *            the lock row
     * @param lWaitMinutes
     *            the wait that gave up
     * @param strDbShortName
     *            the liquibase short name of the database (postgresql, mariadb, mysql, hsqldb)
     * @param strLockTable
     *            the name of the lock table, as given to the database
     * @return the ERROR logged when the wait gives up : the release statement is alone on the last line, ended by a semicolon, to be
     *         copied as it is
     */
    static String failureMessage( LockHolder holder, long lWaitMinutes, String strDbShortName, String strLockTable )
    {
        return "LiquibaseRunner : could not acquire the changelog lock within " + lWaitMinutes + " min (" + PROPERTY_LOCK_WAIT + "), it is held by "
                + holder.describe( ) + ". A run killed in the middle (SIGKILL, startup probe) leaves it held and every start fails until it is released. "
                + "Check first that no other instance is migrating this database (another replica, a rolling update), then release the lock with the "
                + "statement below and start again (see the README):\n" + releaseStatement( strDbShortName, strLockTable ) + ";";
    }

    /**
     * The statement that releases the changelog lock by hand
     *
     * @param strDbShortName
     *            the liquibase short name of the database (postgresql, mariadb, mysql, hsqldb)
     * @param strLockTable
     *            the name of the lock table, as given to the database
     * @return the statement
     */
    static String releaseStatement( String strDbShortName, String strLockTable )
    {
        String strFalse;
        switch( StringUtils.defaultString( strDbShortName ).toLowerCase( Locale.ROOT ) )
        {
            case "postgresql":
            case "hsqldb":
            case "h2":
                strFalse = "false";
                break;
            default:
                // mysql, mariadb : LOCKED is a BIT(1) / TINYINT
                strFalse = "0";
        }
        return "UPDATE " + strLockTable + " SET locked = " + strFalse + ", lockgranted = NULL, lockedby = NULL WHERE id = 1";
    }

    /**
     * @param database
     *            the database
     * @return the name of the lock table as liquibase gives it to the database : liquibase schema, configured name and case
     */
    static String lockTableName( Database database )
    {
        return database.escapeTableName( database.getLiquibaseCatalogName( ), database.getLiquibaseSchemaName( ),
                database.getDatabaseChangeLogLockTableName( ) );
    }

    /**
     * Reads the lock row, with the current time of the database (LOCKGRANTED is written with it)
     *
     * @param database
     *            the database
     * @return the lock row, null when it cannot be read
     */
    static LockHolder readHolder( Database database )
    {
        if ( database == null || !( database.getConnection( ) instanceof JdbcConnection ) )
        {
            return null;
        }
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        String strCatalog = database.getLiquibaseCatalogName( );
        String strSchema = database.getLiquibaseSchemaName( );
        String strTable = database.getDatabaseChangeLogLockTableName( );
        String strSql = "SELECT " + database.escapeColumnName( strCatalog, strSchema, strTable, "LOCKED" ) + ", "
                + database.escapeColumnName( strCatalog, strSchema, strTable, "LOCKGRANTED" ) + ", "
                + database.escapeColumnName( strCatalog, strSchema, strTable, "LOCKEDBY" ) + ", " + database.getCurrentDateTimeFunction( ) + " FROM "
                + lockTableName( database ) + " WHERE " + database.escapeColumnName( strCatalog, strSchema, strTable, "ID" ) + " = 1";
        try ( Statement statement = connection.createStatement( ); ResultSet result = statement.executeQuery( strSql ) )
        {
            if ( !result.next( ) )
            {
                return null;
            }
            Object locked = result.getObject( 1 );
            boolean bLocked = locked instanceof Number ? ( (Number) locked ).intValue( ) == 1 : Boolean.TRUE.equals( locked );
            return new LockHolder( bLocked, result.getString( 3 ), result.getTimestamp( 2 ), result.getTimestamp( 4 ) );
        }
        catch( SQLException e )
        {
            LOG_INIT.debug( "LiquibaseRunner : the changelog lock row cannot be read : {}", e.getMessage( ) );
            return null;
        }
    }

    /**
     * @param lMillis
     *            a duration
     * @return the duration, in days, hours, minutes and seconds (the two largest units)
     */
    static String formatAge( long lMillis )
    {
        long lRest = Math.max( 0, lMillis );
        long [ ] units = {
                DAY, HOUR, MINUTE, SECOND
        };
        String [ ] names = {
                "d", "h", "min", "s"
        };
        StringBuilder sb = new StringBuilder( );
        int nShown = 0;
        for ( int i = 0; i < units.length && nShown < 2; i++ )
        {
            long lCount = lRest / units [i];
            lRest -= lCount * units [i];
            if ( lCount > 0 || ( nShown > 0 ) )
            {
                if ( sb.length( ) > 0 )
                {
                    sb.append( ' ' );
                }
                sb.append( lCount ).append( ' ' ).append( names [i] );
                nShown++;
            }
        }
        return sb.length( ) == 0 ? "0 s" : sb.toString( );
    }

    /**
     * The lock row of DATABASECHANGELOGLOCK
     */
    static final class LockHolder
    {
        private final boolean _bLocked;
        private final String _strLockedBy;
        private final Timestamp _granted;
        private final Timestamp _now;

        /**
         * @param bLocked
         *            the LOCKED column
         * @param strLockedBy
         *            the LOCKEDBY column : host name and address of the holder
         * @param granted
         *            the LOCKGRANTED column
         * @param now
         *            the current time of the database, null if unknown
         */
        LockHolder( boolean bLocked, String strLockedBy, Timestamp granted, Timestamp now )
        {
            _bLocked = bLocked;
            _strLockedBy = strLockedBy;
            _granted = granted;
            _now = now;
        }

        /** @return whether the lock is held */
        boolean isLocked( )
        {
            return _bLocked;
        }

        /** @return the holder, since when and for how long */
        String describe( )
        {
            String strHolder = StringUtils.isBlank( _strLockedBy ) ? "an unknown holder" : _strLockedBy;
            if ( _granted == null )
            {
                return strHolder + " since an unknown time";
            }
            String strSince = _granted.toString( );
            int nDot = strSince.lastIndexOf( '.' );
            if ( nDot > 0 )
            {
                strSince = strSince.substring( 0, nDot );
            }
            String strAge = _now == null ? "" : " (" + formatAge( _now.getTime( ) - _granted.getTime( ) ) + ")";
            return strHolder + " since " + strSince + strAge;
        }
    }
}
