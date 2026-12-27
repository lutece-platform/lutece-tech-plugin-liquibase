package fr.paris.lutece.plugins.liquibase;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import fr.paris.lutece.portal.service.database.AppConnectionService;
import fr.paris.lutece.portal.service.init.IEarlyInitializationService;
import fr.paris.lutece.portal.service.init.LuteceInitException;
import fr.paris.lutece.plugins.liquibase.filters.PrerunScripts;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import fr.paris.lutece.portal.service.util.AppPathService;
import fr.paris.lutece.portal.service.util.AppPropertiesService;
import fr.paris.lutece.utils.sql.PluginVersion;
import fr.paris.lutece.utils.sql.SqlRegexpHelper;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;
import liquibase.exception.MigrationFailedException;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.resource.ResourceAccessor;

/**
 * Entry point for plugin early run
 */
public class LiquibaseRunner implements IEarlyInitializationService
{
    private static final Logger LOGGER = LogManager.getLogger( );
    private static final String AT_STARTUP = "liquibase.enabled.at.startup";
    private static final String DRY_RUN_OUTPUT_FILE = "liquibase.dryrun.output.file";
    private static final String DRY_RUN = "liquibase.dryrun";
    private static final String READY_TO_RUN = "liquibase.readyToRun";
    private static final String ANALYTICS_ENABLED = "liquibase.analytics.enabled";
    private static final String SQL_LOG_LEVEL = "liquibase.sql.logLevel";
    private static final String SAFE_RUN = "liquibase.safeRun";
    private static final String LIQUIBASE_FILE_ERRORS="liquibase.fileErrors";
    private static final String FAIL_ON_ERROR = "liquibase.failOnError";
    private static final String SQL_SELECT_SESSION_SQL_MODE = "SELECT @@SESSION.sql_mode";
    private static final String SQL_SET_SESSION_SQL_MODE = "SET SESSION sql_mode = ?";
    private static final String SQL_PG_CURRENT_SETTING = "SELECT current_setting(?)";
    private static final String SQL_PG_SET_CONFIG = "SELECT set_config(?, ?, false)";
    private static final String PG_STANDARD_STRINGS = "standard_conforming_strings";
    private static final String PG_ESCAPE_WARNING = "escape_string_warning";
    private static final String PG_OFF = "off";
    private static final String SQL_PG_DRY_RUN_HEADER = "SET standard_conforming_strings = off;\nSET escape_string_warning = off;\n";

    @Override
    public void process()
    {
    
        // we do not run unless explicitly told to do so
        final boolean enabledAtStartup = AppPropertiesService.getPropertyBoolean(AT_STARTUP, false);
        final boolean enabledDryRun = AppPropertiesService.getPropertyBoolean(DRY_RUN, false);
        final boolean safeRunEnabled = AppPropertiesService.getPropertyBoolean(SAFE_RUN, true);
        //property generated during the build process in the file WEB-INF/classes/sql/microprofile-config.properties
        final boolean readyToRun = AppPropertiesService.getPropertyBoolean(READY_TO_RUN, true);
        final String liquibaseFileErrors=AppPropertiesService.getProperty(LIQUIBASE_FILE_ERRORS,"");


        if (!enabledAtStartup)
        {
            LiquibaseLog.MILESTONES.info("LiquibaseRunner not enabled at startup");
        }else if ( !readyToRun  && safeRunEnabled )
        {
            LOGGER.error("LiquibaseRunner not ready to run stopping startup process");
            LOGGER.error("LiquibaseRunner files not managed by liquibase are {}" ,liquibaseFileErrors );
            throw new RuntimeException("LiquibaseRunner not ready to run stopping startup process");
        }
        else
        {
            if(!readyToRun)
            {
                LOGGER.error("LiquibaseRunner is not ready to run, but safe run is disabled, proceeding with liquibase execution");
                LOGGER.error("LiquibaseRunner files not managed by liquibase are {}" ,liquibaseFileErrors );
            }

            final long startedAt = System.nanoTime();
            try
            {
                PluginMeta.preloadMeta();// load plugin versions from XML files
                // Here we get a default connection from the default pool
                // TODO (or not) :
                // - loop on pools
                // - determine which SQL scripts are for these pools
                // - call liquibase for each pool (OR use liquibase support for multi-DB)
                Connection connection = AppConnectionService.getConnection();
                Database database;
                RegexpFilteringResourceAccessor resourceAccessor;
                try
                {
                    database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
                    LiquibaseLog.MILESTONES.info("LiquibaseRunner starting on {} {}", database.getDatabaseProductName(), database.getDatabaseProductVersion());
                    InputStream buildProperties = getClass().getResourceAsStream("/sql/build.properties");
                    SqlRegexpHelper helper = null;
                    // build.properties is present only if the war was built without SQL processing
                    // so, we process
                    if (buildProperties != null)
                    {
                        String url = database.getConnection().getURL();
                        String dbName = SqlRegexpHelper.findDbName(url);
                        // not the URL : its parameters may hold a password
                        LiquibaseLog.DETAILS.debug("LiquibaseRunner : SQL files adapted at run time to the target database {}", dbName);
                        helper = new SqlRegexpHelper(() -> buildProperties, dbName);
                    }
                    //System.setProperty("liquibase.shouldSendAnalytics", "false");
                    System.setProperty("liquibase.analytics.enabled", AppPropertiesService.getProperty(ANALYTICS_ENABLED, "false"));
                    System.setProperty("liquibase.sql.logLevel", AppPropertiesService.getProperty(SQL_LOG_LEVEL, "DEBUG"));
                    // the wait for the changelog lock (LUT-36273), the liquibase default when the property is not set
                    ChangelogLockService.configureWaitTime(AppPropertiesService.getProperty(ChangelogLockService.PROPERTY_LOCK_WAIT));
                    ChangelogLockService.enableSessionLock(AppPropertiesService.getPropertyBoolean(ChangelogLockService.PROPERTY_SESSION_LOCK, true));

                    boolean forceFailOnErrorFalse = !AppPropertiesService.getPropertyBoolean(FAIL_ON_ERROR, true);
                    resourceAccessor = new RegexpFilteringResourceAccessor(new ClassLoaderResourceAccessor(), helper, forceFailOnErrorFalse);
                }
                catch (Exception e)
                {
                    connection.close();
                    throw e;
                }
                DryRunFile dryRunFile = null;
                if( enabledDryRun )
                {
                    String dryRunOutputFile = AppPropertiesService.getProperty(DRY_RUN_OUTPUT_FILE, "WEB-INF/plugins/liquibase/liquibase-dryrun.sql");
                    LiquibaseLog.MILESTONES.info("LiquibaseRunner running in dry run mode. Output file : {}", dryRunOutputFile);
                    dryRunFile = () -> new OutputStreamWriter(new FileOutputStream( dryRunOutputFile.startsWith("/") ? dryRunOutputFile : AppPathService.getAbsolutePathFromRelativePath("/" + dryRunOutputFile), false), StandardCharsets.UTF_8);
                }
                execute(connection, database, resourceAccessor, dryRunFile);
            } catch (Throwable e)
            {
                if (ShutdownSignal.isStop(e))
                {
                    LiquibaseLog.MILESTONES.info("LiquibaseRunner stopped : the server is stopping, the next start goes on with the remaining changesets");
                    throw new RuntimeException("LiquibaseRunner stopped : the server is stopping");
                }
                String strReason = failureReason(e);
                LOGGER.error("LiquibaseRunner failed : " + strReason, e);
                throw new RuntimeException("LiquibaseRunner failed stopping startup process : " + strReason);
            }
            LiquibaseLog.MILESTONES.info("LiquibaseRunner ended in {} ms : {}", (System.nanoTime() - startedAt) / 1_000_000, LiquibaseRunnerContext.summary());
        }
    }

    /**
     * Gives the reason of a failure on one line : the changeset and the statement that failed when a changeset failed (the message of
     * liquibase holds them, several causes below the exception of the update), the message of the exception otherwise
     *
     * @param failure the failure of the run
     * @return the reason
     */
    static String failureReason(Throwable failure)
    {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause())
        {
            if (cause instanceof MigrationFailedException)
            {
                return oneLine(cause);
            }
        }
        return oneLine(failure);
    }

    private static String oneLine(Throwable cause)
    {
        return String.valueOf(cause.getMessage() == null ? cause : cause.getMessage()).replaceAll("\\s+", " ").trim();
    }

    /**
     * Runs the changelogs, then closes liquibase, the database and the connection.
     *
     * A failure of the closes after a successful run is ignored : with some pools (tomcat for instance) the close()
     * method of the connection might have already been called when the automatic Database.close() (AbstractJdbcDatabase
     * actually) calls connection.setAutoCommit(), which causes the close to fail. Thus we throw only if something REALLY
     * failed. The connection comes from the pool of the application and goes back to it: the SQL mode of its session is
     * restored before liquibase closes the connection, a script that changes it (SET SESSION sql_mode='NO_AUTO_VALUE_ON_ZERO')
     * would change every later SQL run on it.
     *
     * @param connection       the connection
     * @param database         the liquibase database wrapping the connection
     * @param resourceAccessor gives access to the changelogs and the SQL files
     * @param dryRunWriter     the output of the dry run, null to apply the changes to the database
     * @throws Exception if a changelog fails
     */
    static void execute(Connection connection, Database database, ResourceAccessor resourceAccessor, DryRunFile dryRunFile) throws Exception
    {
        if (dryRunFile == null)
        {
            execute(connection, database, resourceAccessor, (Writer) null);
            return;
        }
        Writer writer;
        try
        {
            writer = dryRunFile.open();
        }
        catch (Exception e)
        {
            // the connection is closed by execute() only : close it on this path too
            connection.close();
            throw e;
        }
        try (Writer dryRunWriter = writer)
        {
            execute(connection, database, resourceAccessor, dryRunWriter);
        }
    }

    /** Opens the dry run file */
    interface DryRunFile
    {
        /**
         * @return a writer on the dry run file
         * @throws IOException if the file cannot be opened
         */
        Writer open() throws IOException;
    }

    /**
     * Same, the dry run output being given as a writer, null to apply the changes to the database
     */
    static void execute(Connection connection, Database database, ResourceAccessor resourceAccessor, Writer dryRunWriter) throws Exception
    {
        boolean allWentWell = false;
        try (Connection pooled = connection; AutoCloseable closedLast = () -> closeIfOpen(connection, database))
        {
            try (Liquibase liquibase = new Liquibase("db/changelog.xml", resourceAccessor, database);
                    SessionSqlMode sessionSqlMode = new SessionSqlMode(connection);)
            {
                if (dryRunWriter != null && isPostgresql(connection))
                {
                    // the SQL of the dry run is written for the string literals of MySQL, as the run reads them (see SessionSqlMode)
                    dryRunWriter.write(SQL_PG_DRY_RUN_HEADER);
                }
                DryRunOutput dryRunOutput = dryRunWriter == null ? null : new DryRunOutput(dryRunWriter);
                // closed after the lock : a server that is stopping waits until the lock is given back
                try (ShutdownSignal signal = ShutdownSignal.open();
                        ChangelogLockService.RunLock runLock = lockForRun(connection, database, dryRunWriter == null))
                {
                    if (dryRunWriter == null)
                    {
                        // before anything is read or written : a changeset left in the middle must not be skipped by its own precondition
                        StartedChangesets.check(connection);
                    }
                    // PostgreSQL : the sequences do not follow the explicit ids inserted by the scripts (LUT-36235)
                    boolean bResetSequences = dryRunWriter == null && isPostgresql(connection);
                    // after a run killed in the middle they are always checked : what it executed is not counted here
                    int nExecutedBefore = bResetSequences && !ChangelogLockService.isTakenOver(database)
                            ? PostgresqlSequences.executedChangesets(connection) : -1;
                    runChangelogs(liquibase, database, resourceAccessor, dryRunOutput);
                    ChangelogLockService.runCompleted(database);
                    if (dryRunWriter == null)
                    {
                        StartedChangesets.runCompleted(connection);
                    }
                    if (bResetSequences)
                    {
                        PostgresqlSequences.afterRun(connection, nExecutedBefore);
                    }
                }
                if (dryRunOutput != null)
                {
                    // writes what is left, the dry run file itself is closed by its owner
                    dryRunOutput.close();
                }
                // set before liquibase, the database and the connection are closed
                allWentWell = true;
            }
        } catch (DatabaseException dbe)
        {
            if (!allWentWell)
                throw dbe;
            // everything is committed and the lock is given back
            LOGGER.warn("LiquibaseRunner : closing the connection failed after a successful run, ignored", dbe);
        }
    }

    /**
     * Closes the database if its connection is still open : when liquibase has started, it has closed both already, and closing again a
     * connection given back to the pool fails (the auto commit is restored on a closed connection).
     */
    private static void closeIfOpen(Connection connection, Database database) throws DatabaseException
    {
        try
        {
            if (connection.isClosed())
            {
                return;
            }
        }
        catch (SQLException e)
        {
            LiquibaseLog.DETAILS.debug("LiquibaseRunner : the state of the connection could not be read, it is closed", e);
        }
        database.close();
    }

    /**
     * Takes the changelog lock for the whole run (LUT-36317) : every read of the state of the database (context, pre-execution scripts,
     * executed changesets) and every write of the run (updates, changelog sync, datastore, sequences) is done while it is held, so that
     * instances started together on the same database run one after the other, each one on the state the previous one left. Liquibase
     * alone takes the lock of an update after it has parsed the changelog, and the parsing creates DATABASECHANGELOG when it is missing :
     * on an empty database, the second instance failed on "Table 'DATABASECHANGELOG' already exists".
     *
     * The dry run takes no lock : it writes nothing to the database, the lock statements of liquibase go to its output as before.
     *
     * @param connection the connection
     * @param database   the liquibase database wrapping the connection
     * @param bApply     false for a dry run
     * @return the lock, to close at the end of the run
     * @throws Exception if the lock cannot be taken, or on a takeover start stopped on MyISAM tables
     */
    static ChangelogLockService.RunLock lockForRun(Connection connection, Database database, boolean bApply) throws Exception
    {
        if (!bApply)
        {
            return () -> {
            };
        }
        // a takeover start stopped on MyISAM tables writes nothing, not even the lock table (LUT-36055)
        LiquibaseRunnerContext.checkMyIsamBeforeLock(connection);
        ChangelogLockService.RunLock runLock = ChangelogLockService.lockForRun(database);
        LiquibaseLog.DETAILS.debug("LiquibaseRunner holds the lock of {} until the end of the run", ChangelogLockService.lockTableName(database));
        return runLock;
    }

    /**
     * Runs the changelogs on the database : pre-execution scripts, main changelog, changelog sync of the upgrade scripts the
     * installed schema holds, then the datastore update (component versions, last run script types, upgradesSynced keys).
     * Closes nothing. Called with the changelog lock held for the whole run (see {@link #lockForRun}), apart from the dry run.
     *
     * The three runs share the same Database instance : liquibase caches its changelog history and lock services per
     * Database, and two instances wrapping the same JDBC connection are equal, so a second instance would get the service
     * bound to the first one and to its executor : in dry run mode its DATABASECHANGELOG rows would go to the database
     * instead of the dry run output (liquibase 5.0.4). Each update resets the cached state of the database when it ends.
     *
     * @param liquibase        liquibase on the main changelog
     * @param database         the liquibase database wrapping the connection
     * @param resourceAccessor gives access to the changelogs and the SQL files
     * @param dryRunWriter     the output of the dry run, null to apply the changes to the database
     * @throws Exception if a changelog fails
     */
    static void runChangelogs(Liquibase liquibase, Database database, ResourceAccessor resourceAccessor, Writer dryRunWriter) throws Exception
    {
        Connection connection = ((JdbcConnection) database.getConnection()).getUnderlyingConnection();
        LiquibaseRunnerContext.init(connection);
        // neither the javadoc nor the tutorial are clear about an actual working replacement for update()
        if (dryRunWriter != null)
        {
            runPrerunScripts(database, resourceAccessor, dryRunWriter);
            liquibase.update(new Contexts(), dryRunWriter);
        }
        else
        {
            LiquibaseLog.DETAILS.debug("LiquibaseRunner applying database changes, migration mode : {}", LiquibaseRunnerContext.isEnableMigrationMode());
            runPrerunScripts(database, resourceAccessor, null);
            liquibase.setChangeExecListener(new RunGuard());
            liquibase.update(new Contexts());
        }
        LiquibaseRunnerContext.reportRefused();
        LiquibaseRunnerContext.reportAboveDeclared();
        syncUpgradeScripts(database, resourceAccessor, dryRunWriter);
        // the datastore is written on other connections : not if this run lost its lock with its own
        ChangelogLockService.checkStillHeld(database);
        // closing the context bumps plugin versions in the datastore
        // only if all went as planned
        LiquibaseRunnerContext.close();
    }

    /**
     * Marks as executed in DATABASECHANGELOG, without running them, the upgrade scripts the installed schema already holds
     * (see {@link fr.paris.lutece.plugins.liquibase.filters.UpgradeSyncIncludeAllFilter}), in a liquibase changelog sync of
     * db/changelog-sync.xml run after the main update, on the same Database. In dry run mode the sync statements go to the
     * dry run output. The Liquibase object is not closed here, closing it would close the shared connection.
     */
    static void syncUpgradeScripts(Database database, ResourceAccessor resourceAccessor, Writer dryRunWriter) throws Exception
    {
        if (!LiquibaseRunnerContext.hasUpgradeSync())
        {
            return;
        }
        LiquibaseLog.MILESTONES.info("LiquibaseRunner marking as executed the upgrade scripts covered by the installed schema of {}", LiquibaseRunnerContext.upgradeSyncKeys());
        Liquibase sync = new Liquibase("db/changelog-sync.xml", resourceAccessor, database);
        if (dryRunWriter != null)
        {
            sync.changeLogSync(new Contexts(), new LabelExpression(), dryRunWriter);
        }
        else
        {
            sync.changeLogSync(new Contexts(), new LabelExpression());
            LiquibaseRunnerContext.markUpgradesSynced();
        }
    }

    /**
     * Executes the reserved pre-execution scripts (prerun_db_&lt;component&gt;.sql) in a preliminary liquibase
     * update, BEFORE the main changelog is built and filtered (LUT-33326) : the main run's version
     * resolution then sees the state they leave behind (e.g. datastore keys and DATABASECHANGELOG paths
     * migrated after a plugin rename). Skipped in migration mode, like every script of the main changelog.
     *
     * The update runs on the main Database (see runChangelogs) and resets its cached state when it ends ; the Liquibase
     * object is not closed here, closing it would close the shared connection still needed by the main run.
     */
    private static void runPrerunScripts(Database database, ResourceAccessor resourceAccessor, Writer dryRunWriter) throws Exception
    {
        if (LiquibaseRunnerContext.isEnableMigrationMode() || !PrerunScripts.any())
        {
            return;
        }
        LiquibaseLog.MILESTONES.info("LiquibaseRunner executing prerun_db scripts before the main changelog");
        Liquibase preliminary = new Liquibase("db/changelog-pre.xml", resourceAccessor, database);
        if (dryRunWriter != null)
        {
            preliminary.update(new Contexts(), dryRunWriter);
        }
        else
        {
            preliminary.setChangeExecListener(new RunGuard());
            preliminary.update(new Contexts());
        }
    }

    /**
     * SQL mode of the session of a connection, restored when closed.
     *
     * On PostgreSQL, the run also reads string literals like MySQL / MariaDB, in which the Lutece SQL files are written (a
     * backslash escapes the next character : \' is a quote, \\ a backslash) : standard_conforming_strings is set to off, as the Ant
     * initialization of the database does (init_session_postgresql.sql of build-config). Without it, a file holding \' stops the
     * startup (syntax error) and \\ would be stored as two backslashes.
     */
    static final class SessionSqlMode implements AutoCloseable
    {
        private final Connection _connection;
        private final String _strSqlMode;
        private final String _strStandardStrings;
        private final String _strEscapeWarning;

        /**
         * Reads the SQL mode of the session ; on PostgreSQL, sets the MySQL reading of the string literals
         *
         * @param connection
         *            the connection
         */
        SessionSqlMode(Connection connection)
        {
            _connection = connection;
            _strSqlMode = readSessionSqlMode(connection);
            boolean bPostgresql = isPostgresql(connection);
            _strStandardStrings = bPostgresql ? setPostgresqlSetting(connection, PG_STANDARD_STRINGS, PG_OFF) : null;
            _strEscapeWarning = bPostgresql ? setPostgresqlSetting(connection, PG_ESCAPE_WARNING, PG_OFF) : null;
        }

        /**
         * Restores the SQL mode of the session, and the PostgreSQL settings
         */
        @Override
        public void close()
        {
            restoreSessionSqlMode(_connection, _strSqlMode);
            if (_strStandardStrings != null)
            {
                setPostgresqlSetting(_connection, PG_STANDARD_STRINGS, _strStandardStrings);
            }
            if (_strEscapeWarning != null)
            {
                setPostgresqlSetting(_connection, PG_ESCAPE_WARNING, _strEscapeWarning);
            }
        }
    }

    /**
     * @param connection the connection
     * @return true for a PostgreSQL connection
     */
    static boolean isPostgresql(Connection connection)
    {
        try
        {
            String strUrl = connection.getMetaData().getURL();
            return strUrl != null && strUrl.startsWith("jdbc:postgresql:");
        }
        catch (SQLException e)
        {
            LOGGER.error("LiquibaseRunner could not read the URL of the connection", e);
            return false;
        }
    }

    /**
     * Sets a setting of the PostgreSQL session
     *
     * @param connection the connection
     * @param strName    the setting
     * @param strValue   the new value
     * @return the former value, or null if it cannot be set
     */
    static String setPostgresqlSetting(Connection connection, String strName, String strValue)
    {
        try (PreparedStatement read = connection.prepareStatement(SQL_PG_CURRENT_SETTING);
                PreparedStatement set = connection.prepareStatement(SQL_PG_SET_CONFIG))
        {
            read.setString(1, strName);
            String strFormer;
            try (ResultSet resultSet = read.executeQuery())
            {
                strFormer = resultSet.next() ? resultSet.getString(1) : null;
            }
            set.setString(1, strName);
            set.setString(2, strValue);
            set.execute();
            return strFormer;
        }
        catch (SQLException e)
        {
            LOGGER.error("LiquibaseRunner could not set " + strName + " on the PostgreSQL session", e);
            return null;
        }
    }

    /**
     * Reads the SQL mode of the session of a MySQL or MariaDB connection
     *
     * @param connection
     *            the connection
     * @return the SQL mode, or null for another database or if it cannot be read
     */
    static String readSessionSqlMode(Connection connection)
    {
        try
        {
            String strUrl = connection.getMetaData().getURL();
            if (strUrl == null || !(strUrl.startsWith("jdbc:mysql:") || strUrl.startsWith("jdbc:mariadb:")))
            {
                return null;
            }
            try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery(SQL_SELECT_SESSION_SQL_MODE))
            {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
        catch (SQLException e)
        {
            LOGGER.error("LiquibaseRunner could not read the SQL mode of the session", e);
            return null;
        }
    }

    /**
     * Restores the SQL mode of the session of a MySQL or MariaDB connection, before it goes back to the pool
     *
     * @param connection
     *            the connection
     * @param strSqlMode
     *            the SQL mode read before the run, null to do nothing
     */
    static void restoreSessionSqlMode(Connection connection, String strSqlMode)
    {
        if (strSqlMode == null)
        {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(SQL_SET_SESSION_SQL_MODE))
        {
            statement.setString(1, strSqlMode);
            statement.execute();
        }
        catch (SQLException e)
        {
            LOGGER.error("LiquibaseRunner could not restore the SQL mode of the session", e);
        }
    }

   @Override   
   public boolean isCriticalService()
    {
        return true;
    }
}
