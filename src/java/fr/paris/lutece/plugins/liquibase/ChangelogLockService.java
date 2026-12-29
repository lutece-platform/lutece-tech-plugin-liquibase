package fr.paris.lutece.plugins.liquibase;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import liquibase.ChecksumVersion;
import liquibase.GlobalConfiguration;
import liquibase.Scope;
import liquibase.changelog.ChangeLogHistoryServiceFactory;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.changelog.visitor.ChangeExecListener;
import liquibase.database.Database;
import liquibase.database.ObjectQuotingStrategy;
import liquibase.database.core.DB2Database;
import liquibase.database.core.DerbyDatabase;
import liquibase.database.core.PostgresDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;
import liquibase.exception.LockException;
import liquibase.exception.PreconditionFailedException;
import liquibase.executor.Executor;
import liquibase.executor.ExecutorService;
import liquibase.executor.jvm.ChangelogJdbcMdcListener;
import liquibase.lockservice.LockService;
import liquibase.lockservice.LockServiceFactory;
import liquibase.lockservice.StandardLockService;
import liquibase.precondition.core.PreconditionContainer;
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
 *
 * A run killed in the middle does not block the next ones : besides the row, the run holds a lock of its database session (see
 * {@link SessionLock}), and says so in LOCKEDBY (see {@link LockMark}). A run that waits takes the row over when it gets the session lock
 * its holder had : the database gave it back because the connection of the holder is dead. A holder alive keeps the row, however slow. A
 * row without mark, or marked on another database server, is waited for as before.
 *
 * Liquibase commits the changes of a changeset, then records it in DATABASECHANGELOG in a second transaction. A run that dies between the
 * two leaves a changeset applied and not recorded, which cannot run again (duplicate key). The mark of the row therefore says, in the
 * transaction of the changes, that the changeset is done : the run that takes the row over records it instead of running it again.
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
    /** the attempts to take the session lock once the row is taken : the former holder gives it back just after the row */
    private static final int SESSION_LOCK_ATTEMPTS = 5;
    /** the property of the plugin : false to only use the row of the lock table */
    static final String PROPERTY_SESSION_LOCK = "liquibase.changelogLock.sessionLock.enabled";
    /** the databases whose changelog lock the runner holds for its whole run, by identity */
    private static final Map<Database, Holding> HELD_BY_RUNNER = Collections.synchronizedMap( new IdentityHashMap<>( ) );
    private static volatile boolean _bSessionLockEnabled = true;

    /** when the current wait started, 0 when the run does not wait */
    private long _lWaitStart;
    /** when the WARN of the current wait was last logged */
    private long _lLastWarn;
    /** the session lock of the connection, once asked for ; null when the database has none */
    private SessionLock _sessionLock;
    private boolean _bSessionLockRead;
    /** whether the database session of the holder was alive at the last attempt */
    private boolean _bHolderAlive;
    /** the row this instance took over from a dead run, null otherwise */
    private LockMark _takenOver;

    /** What the runner holds for a run : the session lock and the mark of the row, null for the row alone */
    private static final class Holding
    {
        private final SessionLock _lock;
        private LockMark _mark;
        /** the mark noted in the transaction of the changes in progress, null until then and once they are recorded */
        private LockMark _completed;
        /** the digest of the changeset a dead run left in the middle, null if none */
        private final String _strInterrupted;
        /** set once this run executes that changeset again */
        private boolean _bInterruptedRunsAgain;
        /** the digest of the changeset a dead run committed, perhaps without recording it, null if none or once this run has recorded it */
        private String _strDone;
        /** whether the row was taken over from a dead run */
        private final boolean _bTakenOver;

        Holding( SessionLock lock, LockMark mark, LockMark takenOver )
        {
            _lock = lock;
            _mark = mark;
            _bTakenOver = takenOver != null;
            _strInterrupted = _bTakenOver ? takenOver.changeset( ) : null;
            _strDone = _bTakenOver ? takenOver.done( ) : null;
        }
    }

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
        // an attempt that fails says nothing of the holder
        _bHolderAlive = false;
        // the server is stopping : neither start a run nor go on waiting for the lock
        ShutdownSignal.check( );
        if ( super.acquireLock( ) )
        {
            _lWaitStart = 0;
            return true;
        }
        LockHolder held = readHolder( database );
        LockMark mark = held != null && held.isLocked( ) ? LockMark.parse( held.getLockedBy( ) ) : null;
        boolean bAlive = false;
        if ( mark != null && sessionLock( ) != null && mark.server( ).equals( sessionLock( ).getServer( ) )
                // the number of this session : either this connection holds the lock for another object, or the holder is dead and the database
                // server gave its number again, which MariaDB and MySQL do after a restart
                && ( mark.session( ) != sessionLock( ).getSession( ) || !sessionLock( ).isHeldBySession( ) ) )
        {
            if ( sessionLock( ).tryAcquire( ) )
            {
                if ( takeOver( held.getLockedBy( ), mark ) )
                {
                    _lWaitStart = 0;
                    return true;
                }
                sessionLock( ).release( );
            }
            else
            {
                bAlive = true;
            }
        }
        _bHolderAlive = bAlive;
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
                if ( bAlive )
                {
                    LOG_INIT.warn( aliveMessage( holder, killStatement( LockMark.parse( holder.getLockedBy( ) ), sessionLock( ).getHolderSession( ) ) ) );
                }
                else
                {
                    LOG_INIT.warn( bFirst ? waitMessage( holder ) + otherServerHint( holder ) + releaseHint( database ) : waitMessage( holder ) );
                }
            }
        }
        return false;
    }

    /** @return the session lock of the connection, read once ; null when there is none */
    private SessionLock sessionLock( )
    {
        if ( !_bSessionLockRead )
        {
            _bSessionLockRead = true;
            _sessionLock = _bSessionLockEnabled ? SessionLock.of( database ) : null;
        }
        return _sessionLock;
    }

    /**
     * Takes the row of a run whose database session is dead, the session lock of that run being taken : releases the row if it is still
     * the one of that run, then takes it as any run does
     *
     * @param strLockedBy
     *            the LOCKEDBY column read
     * @param mark
     *            the mark it holds
     * @return whether the row is taken ; false when another run was faster
     * @throws LockException
     *             if the row cannot be taken
     */
    private boolean takeOver( String strLockedBy, LockMark mark ) throws LockException
    {
        if ( !updateRow( database, releaseAssignment( database.getShortName( ) ), strLockedBy ) || !super.acquireLock( ) )
        {
            return false;
        }
        _takenOver = mark;
        LOG_INIT.warn( "LiquibaseRunner : the changelog lock is taken over from {} : its database session has ended, the run was killed or stopped in the middle",
                mark.host( ) );
        return true;
    }

    /**
     * Updates the lock row if LOCKEDBY still has the value expected, and commits
     *
     * @param database
     *            the database
     * @param strAssignment
     *            the SET clause ; its only parameter, if any, is the new LOCKEDBY
     * @param strExpected
     *            the LOCKEDBY expected
     * @param strNew
     *            the parameter of the SET clause, if any
     * @return whether the row was updated
     */
    private static boolean updateRow( Database database, String strAssignment, String strExpected, String... strNew )
    {
        try
        {
            boolean bUpdated = executeUpdate( database, strAssignment, strExpected, strNew );
            database.commit( );
            return bUpdated;
        }
        catch( SQLException | DatabaseException e )
        {
            LOG_INIT.debug( "LiquibaseRunner : the changelog lock row could not be updated : {}", e.getMessage( ) );
            return false;
        }
    }

    /** Same, in the transaction in progress, without a commit */
    private static boolean executeUpdate( Database database, String strAssignment, String strExpected, String... strNew ) throws SQLException
    {
        Connection connection = ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
        try ( PreparedStatement statement = connection
                .prepareStatement( "UPDATE " + lockTableName( database ) + " SET " + strAssignment + " WHERE id = 1 AND lockedby = ?" ) )
        {
            int nIndex = 1;
            for ( String strValue : strNew )
            {
                statement.setString( nIndex++, strValue );
            }
            statement.setString( nIndex, strExpected );
            return statement.executeUpdate( ) == 1;
        }
    }

    /**
     * Takes the session lock of the run once its row is taken, and marks the row with it
     *
     * @return what the run holds
     */
    private Holding hold( )
    {
        SessionLock lock = sessionLock( );
        LockHolder row = lock == null ? null : readHolder( database );
        if ( row == null )
        {
            return new Holding( null, null, _takenOver );
        }
        for ( int i = 1; !lock.tryAcquire( ) && i < SESSION_LOCK_ATTEMPTS; i++ )
        {
            try
            {
                Thread.sleep( SECOND );
            }
            catch( InterruptedException e )
            {
                Thread.currentThread( ).interrupt( );
                break;
            }
        }
        LockMark mark = new LockMark( row.getLockedBy( ), lock.getServer( ), lock.getSession( ),
                _takenOver == null ? null : _takenOver.changeset( ), _takenOver == null ? null : _takenOver.done( ) );
        if ( lock.isHeld( ) && updateRow( database, "lockedby = ?", row.getLockedBy( ), mark.toString( ) ) )
        {
            return new Holding( lock, mark, _takenOver );
        }
        lock.release( );
        LOG_INIT.warn( "LiquibaseRunner : the session lock of the run could not be taken : if this run is killed, its lock will have to be released by hand" );
        return new Holding( null, null, _takenOver );
    }

    /**
     * Ends the run if it no longer holds its lock : its connection died and was replaced, another run may have started
     *
     * @param database
     *            the database of the run
     */
    static void checkStillHeld( Database database )
    {
        Holding holding = HELD_BY_RUNNER.get( database );
        if ( holding != null && holding._mark != null && !holding._lock.isStillHeld( ) )
        {
            throw new IllegalStateException( "the database session that held the changelog lock of this run has ended, another run may have started" );
        }
    }

    /**
     * A changeset of the run starts : notes it in the lock row, for the run that would take the lock over. Says it when it is the one a dead
     * run left in the middle.
     *
     * @param database
     *            the database of the run
     * @param changeSet
     *            the changeset
     */
    static void changesetStarts( Database database, ChangeSet changeSet )
    {
        checkStillHeld( database );
        Holding holding = HELD_BY_RUNNER.get( database );
        if ( holding == null )
        {
            return;
        }
        holding._completed = null;
        if ( holding._mark != null )
        {
            LockMark mark = holding._mark.during( changeSet.toString( ), holding._strDone );
            if ( !mark.equals( holding._mark ) && !updateRow( database, "lockedby = ?", holding._mark.toString( ), mark.toString( ) ) )
            {
                throw new IllegalStateException( "the changelog lock row is no longer the one of this run" );
            }
            holding._mark = mark;
        }
        if ( holding._strDone != null && digest( changeSet ).equals( holding._strDone ) )
        {
            LOG_INIT.warn( "LiquibaseRunner : the former run applied and committed the changeset {} and ended before it was recorded : it is recorded "
                    + "(MARK_RAN), not run again", changeSet );
            changeSet.setPreconditions( new AlreadyApplied( ) );
            return;
        }
        holding._bInterruptedRunsAgain = SessionLock.hash( changeSet.toString( ) ).equals( holding._strInterrupted );
        if ( holding._bInterruptedRunsAgain )
        {
            // liquibase answers that MySQL and MariaDB support the DDL in a transaction (supportsDDLInTransaction), they commit each statement
            if ( database instanceof PostgresDatabase && changeSet.isRunInTransaction( ) )
            {
                LOG_INIT.info( "LiquibaseRunner : the changeset {} was in progress when the former run ended, the database undid it : it runs again", changeSet );
            }
            else
            {
                LOG_INIT.warn( "LiquibaseRunner : the changeset {} was in progress when the former run ended, it may be applied in part : it runs again", changeSet );
            }
        }
    }

    /** The precondition of a changeset a dead run applied : liquibase records it as MARK_RAN, and does not execute it */
    private static final class AlreadyApplied extends PreconditionContainer
    {
        AlreadyApplied( )
        {
            setOnFail( FailOption.MARK_RAN );
        }

        @Override
        public void check( Database database, DatabaseChangeLog changeLog, ChangeSet changeSet, ChangeExecListener listener )
                throws PreconditionFailedException
        {
            throw new PreconditionFailedException( "applied and committed by the former run, which ended before it was recorded", changeLog, this );
        }
    }

    /** the digest of a changeset and of its content : a changeset modified since is not the one the dead run applied */
    static String digest( ChangeSet changeSet )
    {
        return SessionLock.hash( changeSet + "::" + changeSet.generateCheckSum( ChecksumVersion.latest( ) ) );
    }

    /**
     * The changes of a changeset are applied, liquibase is about to commit them : notes it in the lock row, in the same transaction.
     *
     * @param database
     *            the database of the run
     * @param changeSet
     *            the changeset
     */
    static void changesCompleted( Database database, ChangeSet changeSet )
    {
        Holding holding = HELD_BY_RUNNER.get( database );
        if ( holding == null || holding._mark == null )
        {
            return;
        }
        LockMark completed = holding._mark.completed( digest( changeSet ) );
        boolean bNoted;
        try
        {
            bNoted = executeUpdate( database, "lockedby = ?", holding._mark.toString( ), completed.toString( ) );
        }
        catch( SQLException e )
        {
            throw new IllegalStateException( "the end of the changeset could not be noted in the changelog lock row", e );
        }
        if ( !bNoted )
        {
            throw new IllegalStateException( "the changelog lock row is no longer the one of this run" );
        }
        holding._completed = completed;
    }

    /**
     * A changeset is recorded in DATABASECHANGELOG : its changes are committed, and the mark noted with them.
     *
     * @param database
     *            the database of the run
     * @param changeSet
     *            the changeset
     */
    static void changesetRecorded( Database database, ChangeSet changeSet )
    {
        Holding holding = HELD_BY_RUNNER.get( database );
        if ( holding == null )
        {
            return;
        }
        if ( holding._completed != null )
        {
            holding._mark = holding._completed;
            holding._completed = null;
        }
        if ( holding._strDone != null && digest( changeSet ).equals( holding._strDone ) )
        {
            holding._strDone = null;
        }
    }

    /**
     * All the changesets are recorded : nothing is left of the run taken over, if any.
     *
     * @param database
     *            the database of the run
     */
    static void runCompleted( Database database )
    {
        Holding holding = HELD_BY_RUNNER.get( database );
        if ( holding != null )
        {
            holding._strDone = null;
        }
    }

    /**
     * @param database
     *            the database of the run
     * @return whether the run took the lock over from a run that died
     */
    static boolean isTakenOver( Database database )
    {
        Holding holding = HELD_BY_RUNNER.get( database );
        return holding != null && holding._bTakenOver;
    }

    /**
     * A changeset of the run failed : when a dead run had left it in the middle, says what to do
     *
     * @param database
     *            the database of the run
     * @param changeSet
     *            the changeset
     */
    static void changesetFailed( Database database, ChangeSet changeSet )
    {
        Holding holding = HELD_BY_RUNNER.get( database );
        if ( holding != null && holding._bInterruptedRunsAgain )
        {
            LOG_INIT.error( "LiquibaseRunner : the changeset {} fails after a run that ended in the middle of it, which applied it in part. On a first "
                    + "installation, empty the schema and start again. Otherwise complete or undo it by hand, then start again (see the README)", changeSet );
        }
    }

    /**
     * Sets whether the runs use the session lock, from the property of the plugin
     *
     * @param bEnabled
     *            false to only use the row of the lock table
     */
    static void enableSessionLock( boolean bEnabled )
    {
        _bSessionLockEnabled = bEnabled;
    }

    /**
     * Waits for the lock as liquibase does, and goes on after the wait of liquibase as long as the database session of the holder is alive :
     * its migration is in progress. Otherwise, when the wait gives up while the lock is still held, logs who holds it and the statement that
     * releases it, then fails as before
     */
    @Override
    public void waitForLock( ) throws LockException
    {
        try
        {
            boolean bWait = true;
            while ( bWait )
            {
                bWait = !waitOnce( );
            }
        }
        catch( LockException e )
        {
            // interrupted while the holder works : its lock must not be released
            LockHolder holder = _bHolderAlive ? null : readHolder( database );
            if ( holder != null && holder.isLocked( ) )
            {
                LOG_INIT.error( failureMessage( holder, otherServerHint( holder ), getChangeLogLockWaitTime( ), database.getShortName( ),
                        lockTableName( database ) ) );
            }
            throw e;
        }
        finally
        {
            _lWaitStart = 0;
        }
    }

    /**
     * Waits for the lock during the wait of liquibase
     *
     * @return true if the lock is taken, false if its holder was still alive at the last attempt
     * @throws LockException
     *             if the lock is not taken and nothing says that its holder is alive, or if the thread is interrupted
     */
    private boolean waitOnce( ) throws LockException
    {
        try
        {
            super.waitForLock( );
            return true;
        }
        catch( LockException e )
        {
            // an interrupted thread no longer sleeps between two attempts
            if ( !_bHolderAlive || Thread.currentThread( ).isInterrupted( ) )
            {
                throw e;
            }
            return false;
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
        return database != null && HELD_BY_RUNNER.containsKey( database );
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
        HELD_BY_RUNNER.put( database, ( (ChangelogLockService) service ).hold( ) );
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
        Holding holding = HELD_BY_RUNNER.remove( database );
        if ( holding == null )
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
        if ( holding._mark != null )
        {
            releaseMarked( database, holding );
            return;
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
     * Gives back the row and the session lock of a run : the row only if it is still the one of this run, and first, so that a run that gets
     * the session lock finds the row free. When it fails, the connection is dead : the next run takes the lock over.
     */
    private static void releaseMarked( Database database, Holding holding )
    {
        try
        {
            if ( holding._strDone != null )
            {
                // this run ends before the changeset a dead run left to record : the row keeps its mark, the next run takes it over
                LOG_INIT.info( "LiquibaseRunner : a changeset of a former run is still to record, the changelog lock row is left to the next run" );
            }
            else
                if ( !updateRow( database, releaseAssignment( database.getShortName( ) ), holding._mark.toString( ) ) )
                {
                    LOG_INIT.warn( "LiquibaseRunner : the changelog lock could not be given back at the end of the run, its database session has ended : "
                            + "the next run takes it over" );
                }
            holding._lock.release( );
        }
        finally
        {
            database.setCanCacheLiquibaseTableInfo( false );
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
                + "; a run killed in the middle leaves it held, see the README.";
    }

    /**
     * @param holder
     *            the lock row
     * @param strKill
     *            the statement that ends the session of its holder
     * @return the WARN logged while the run waits for a holder whose database session is alive : its lock must not be released
     */
    static String aliveMessage( LockHolder holder, String strKill )
    {
        if ( strKill == null )
        {
            return "LiquibaseRunner : waiting for the changelog lock, another instance is taking it over from " + holder.describe( );
        }
        return "LiquibaseRunner : waiting for the changelog lock held by " + holder.describe( )
                + "; its database session is alive, the migration is in progress. Only if that instance is known to be lost (node down), end its session: "
                + strKill + ";";
    }

    /**
     * The statement that ends the session of the holder, only when the row names the session that really holds the lock : an instance that
     * takes the lock over has the session lock before it changes the row, which still names the dead session, whose number may be the one of
     * another connection by now
     *
     * @param mark
     *            the mark of the row
     * @param lHolderSession
     *            the session that holds the session lock, 0 if it is not known
     * @return the statement, null when the row and the session lock do not name the same session
     */
    private String killStatement( LockMark mark, long lHolderSession )
    {
        return mark != null && mark.session( ) == lHolderSession ? sessionLock( ).killStatement( lHolderSession ) : null;
    }

    /** @return what {@link #otherServerHint(LockMark, String)} says of the holder for the connection of this start */
    private String otherServerHint( LockHolder holder )
    {
        SessionLock lock = sessionLock( );
        return lock == null ? "" : otherServerHint( LockMark.parse( holder.getLockedBy( ) ), lock.getServer( ) );
    }

    /**
     * The row is replicated, the session lock is not : after a failover the row names a server this start cannot ask. It is not taken over,
     * a server that accepts writes does not prove that the holder is dead (the other nodes of a Galera cluster accept them too).
     *
     * @param mark
     *            the mark of the holder, null when it has none
     * @param strServer
     *            the database server of this start
     * @return a sentence to add to a message, after a space ; empty when the holder has no mark or is on the same server
     */
    static String otherServerHint( LockMark mark, String strServer )
    {
        if ( mark == null || mark.server( ).equals( strServer ) )
        {
            return "";
        }
        return " It was taken on the database server " + mark.server( ) + " (session " + mark.session( ) + ") and this start is on " + strServer
                + ": a failover of the database or a new database node during the migration leaves it held, and it is not taken over by itself. "
                + "If several nodes accept writes (Galera), check on " + mark.server( ) + " that this session has ended.";
    }

    /**
     * @param database
     *            the database
     * @return the end of the first WARN of a wait : when and how to release the lock, the statement alone on the last line
     */
    static String releaseHint( Database database )
    {
        return " If no instance is migrating this database (check the other replicas and a rolling update), release the lock with:\n"
                + releaseStatement( database.getShortName( ), lockTableName( database ) ) + ";";
    }

    /**
     * @param holder
     *            the lock row
     * @param strOtherServer
     *            what {@link #otherServerHint(LockMark, String)} says of the holder, empty when it is on the server of this start
     * @param lWaitMinutes
     *            the wait that gave up
     * @param strDbShortName
     *            the liquibase short name of the database (postgresql, mariadb, mysql, hsqldb)
     * @param strLockTable
     *            the name of the lock table, as given to the database
     * @return the ERROR logged when the wait gives up : the release statement is alone on the last line, ended by a semicolon, to be
     *         copied as it is
     */
    static String failureMessage( LockHolder holder, String strOtherServer, long lWaitMinutes, String strDbShortName, String strLockTable )
    {
        return "LiquibaseRunner : could not acquire the changelog lock within " + lWaitMinutes + " min (" + PROPERTY_LOCK_WAIT + "), it is held by "
                + holder.describe( ) + ". A run killed in the middle (SIGKILL, startup probe) leaves it held and every start fails until it is released." + strOtherServer
                + " Check first that no other instance is migrating this database (another replica, a rolling update), then release the lock with the "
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
        return "UPDATE " + strLockTable + " SET " + releaseAssignment( strDbShortName ) + " WHERE id = 1";
    }

    private static String releaseAssignment( String strDbShortName )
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
        return "locked = " + strFalse + ", lockgranted = NULL, lockedby = NULL";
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

        /** @return the LOCKEDBY column */
        String getLockedBy( )
        {
            return _strLockedBy;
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
