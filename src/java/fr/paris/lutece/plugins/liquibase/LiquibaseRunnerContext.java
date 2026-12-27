package fr.paris.lutece.plugins.liquibase;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;

import fr.paris.lutece.portal.service.datastore.DatastoreService;
import fr.paris.lutece.portal.service.util.AppLogService;
import fr.paris.lutece.portal.service.util.AppPropertiesService;
import fr.paris.lutece.utils.sql.PluginVersion;
import fr.paris.lutece.utils.sql.SqlPathInfo;
import liquibase.GlobalConfiguration;
import liquibase.changelog.ChangeSet;

/**
 * Static context holder for shared data during a liquibase run.
 * 
 * This class offers a static API so that filters instantiated by liquibase can access its state.
 */
public class LiquibaseRunnerContext
{
     /** Last run script type (create/init) */
    public static final String LAST_RUN_SCRIPT_TYPE_CREATE="create/init";
    /** Last run script type (update) */
    public static final String LAST_RUN_SCRIPT_TYPE_UPDATE="update";
    /** Value of the upgradesSynced key once the upgrade scripts covered by the installed schema are recorded as executed */
    private static final String UPGRADES_SYNCED = "true";
    private static final String VERSION_SUFFIX = ".version";
    private static final String MIGRATION_MODE_VERSION_SUFFIX = ".migrationModeVersion";
    
    private static final String CORE_PLUGIN_NAME = "core";
    /**
     * Optional request replacing the lookup of the liquibase changelog table in the schema of the connection.
     * 
     * A result of 0 means no liquibase ever run
     */
    private static final String SQL__FIRST_LIQUIBASE_RUN_EVER = "liquibase.first.run.request";
    /**
     * Optional request replacing the lookup of any table in the schema of the connection.
     * 
     * A result of 0 means first run
     */
    private static final String SQL__EMPTY_DB = "liquibase.empty.db.request";
    private static final String ANY_TABLE = "%";
    private static final String[] TABLE_TYPES = { "TABLE" };

   
    
    private static final String LIQUIBASE_ACCEPT_SNAPSHOT_VERSIONS = "liquibase.accept.snapshot.versions";
    private static final String LIQUIBASE_ACCEPT_UNSTABLE_VERSIONS = "liquibase.accept.unstable.versions";
    private static final String LIQUIBASE_SAFE_RUN = "liquibase.safeRun";


    /** whether DATABASECHANGELOG records a create script of the core : the core was created by liquibase, not taken over */
    private static boolean coreCreatedByLiquibase;
    /** every MyISAM base table of the schema of the connection, whatever its prefix */
    private static final String SQL_MYISAM_TABLES = "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() "
            + "AND table_type = 'BASE TABLE' AND engine = 'MyISAM' ORDER BY table_name";
    /** the query that lists the conversion statements, given in the messages */
    static final String SQL_MYISAM_CONVERSION = "SELECT CONCAT('ALTER TABLE `', table_name, '` ENGINE=InnoDB;') FROM information_schema.tables "
            + "WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE' AND engine = 'MyISAM'";
    private static final String SQL_DEFAULT_STORAGE_ENGINE = "SELECT @@default_storage_engine";
    private static final String MYISAM = "MyISAM";
    private static final int MYISAM_TABLES_SHOWN = 10;
    /** true : a takeover start goes on with MyISAM tables, with a WARN, instead of stopping */
    static final String LIQUIBASE_ACCEPT_MYISAM_TABLES = "liquibase.accept.myisam.tables";
    private static final String SQL_CORE_CREATED = "SELECT COUNT(*) FROM %s WHERE FILENAME LIKE '%%create_db_lutece_core.sql'";
    private static boolean liquibaseNeverRan, emptyDb, bAcceptSnapshotVersion, bAcceptUnstableVersion, bEnabledDryRun,bEnableMigrationMode,bSafeRun;
    public static boolean isEmptyDb()
    {
        return emptyDb;
    }

    public static boolean isLiquibaseNeverRan()
    {
        return liquibaseNeverRan;
    }
    public static boolean isAcceptSnapshotVersion()
    {
        return bAcceptSnapshotVersion;
    }
    public static boolean isAcceptUnstableVersion()
    {
        return bAcceptUnstableVersion;
    }

    /** Dry run mode is enabled when the property "liquibase.dryrun" is set to true */
    public static boolean isDryRun()
    {
        return bEnabledDryRun;
    }

    /** Migration mode is enabled when the property "liquibase.migration.mode" is set to true */
    public static boolean isEnableMigrationMode()
    {
        return bEnableMigrationMode;
    }

    private static Connection connection;

    public static Connection getConnection()
    {
        return connection;
    }

    /**
     * Initializes the context.
     * 
     * Determines whether if the db is empty and if liquibase has ever been run or not. Meant to be run once at startup, once the runner
     * holds the changelog lock (LUT-36317) : another instance may be migrating the same database until then.
     *
     * @param connection from the main pool
     * @throws SQLException
     */
    static void init(Connection connection) throws SQLException
    {
        
        bAcceptSnapshotVersion=  propertyBoolean(LIQUIBASE_ACCEPT_SNAPSHOT_VERSIONS, false);
        bAcceptUnstableVersion=  propertyBoolean(LIQUIBASE_ACCEPT_UNSTABLE_VERSIONS, false);
        bEnabledDryRun=  propertyBoolean("liquibase.dryrun", false);
        bEnableMigrationMode=  propertyBoolean("liquibase.migration.mode", false);
        bSafeRun=  propertyBoolean(LIQUIBASE_SAFE_RUN, true);
        LiquibaseRunnerContext.connection = connection;
        entries.clear();
        components.clear();
        blockedSyncs.clear();
        upgradeSyncs.clear();
        fullySynced.clear();
        includedFiles.clear();
        resetCounts();
        syncedFiles.clear();
        refusedFiles.clear();
        refusedByComponent.clear();
        aboveDeclared.clear();
        liquibaseNeverRan = readNeverRan(connection);
        emptyDb = readEmptyDb(connection);
        coreCreatedByLiquibase = !liquibaseNeverRan && coreCreateRecorded();
        if (!emptyDb && !liquibaseNeverRan && !coreCreatedByLiquibase && !bEnableMigrationMode && holdsNoRow(connection))
        {
            // the create script of the core drops each table before it creates it, and none holds anything
            LiquibaseLog.MILESTONES.warn("LiquibaseRunner : a former run stopped while it created the tables of the core, no table holds any row : "
                    + "the installation starts again from the beginning");
            emptyDb = true;
        }
        LiquibaseLog.DETAILS.info("LiquibaseRunnerContext liquibaseNeverRan : {} , emptyDb : {} , coreCreatedByLiquibase : {}", liquibaseNeverRan, emptyDb,
                coreCreatedByLiquibase);
        if (isMysqlOrMariadb(connection))
        {
            if (emptyDb)
            {
                warnMyIsamDefaultEngine(connection);
            }
            else
            {
                checkMyIsamTables(connection, liquibaseNeverRan || bEnableMigrationMode, propertyBoolean(LIQUIBASE_ACCEPT_MYISAM_TABLES, false));
            }
        }
    }

    /**
     * @param connection the connection
     * @return true for a MySQL or MariaDB connection
     */
    static boolean isMysqlOrMariadb(Connection connection)
    {
        try
        {
            String url = connection.getMetaData().getURL();
            return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"));
        }
        catch (SQLException e)
        {
            AppLogService.error("LiquibaseRunner could not read the URL of the connection", e);
            return false;
        }
    }

    /**
     * Checks the MyISAM tables of a MySQL / MariaDB database (LUT-36055) : the Ant initialization of Lutece 7 (init_session_mysql.sql of
     * build-config 2.x) created every table with the MyISAM engine. The v8 upgrade scripts then fail on them : a new InnoDB table cannot
     * reference a MyISAM table (errno 150, Foreign key constraint is incorrectly formed), a unique key longer than 1000 bytes is refused.
     *
     * On a takeover start (first liquibase run, migration mode), a MyISAM base table in the schema of the connection stops the startup :
     * this method is called by {@link #init(Connection)}, before liquibase writes anything (no DATABASECHANGELOG, no datastore key ; the
     * lock table is not created either, a takeover start stops in {@link #checkMyIsamBeforeLock(Connection)} before the runner takes the
     * changelog lock), and its exception goes the way of a failed changeset. Nothing is written, so a restart stops again until the tables
     * are converted. With liquibase.accept.myisam.tables=true, it only warns and the startup goes on. Outside a takeover (site already on
     * v8), it only warns.
     *
     * @param connection the connection
     * @param takeover   whether this start takes over the database (first liquibase run, migration mode)
     * @param accept     liquibase.accept.myisam.tables
     * @throws IllegalStateException on a takeover start, when the schema holds a MyISAM table and the property is false
     */
    static void checkMyIsamTables(Connection connection, boolean takeover, boolean accept)
    {
        List<String> tables = myIsamTables(connection);
        if (tables == null || tables.isEmpty())
        {
            return;
        }
        String shown = shownTables(tables);
        if (!takeover)
        {
            AppLogService.getLogger().warn("LiquibaseRunner : the database holds {} MyISAM table(s) ({}) : an upgrade script that adds a foreign key "
                    + "or a long unique key to one of them will fail. Convert them to InnoDB at the next maintenance (database backed up, application "
                    + "stopped) : the statements are listed by {}", tables.size(), shown, SQL_MYISAM_CONVERSION);
            return;
        }
        if (accept)
        {
            AppLogService.getLogger().warn("LiquibaseRunner : {}=true : the takeover goes on with {} MyISAM table(s) ({}). This does not make the "
                    + "takeover possible, it only moves the failure : an upgrade script that adds a foreign key or a long unique key to one of them "
                    + "will fail. Convert them to InnoDB (step 0 of the takeover in the README of plugin-liquibase), the statements are listed by {}",
                    LIQUIBASE_ACCEPT_MYISAM_TABLES, tables.size(), shown, SQL_MYISAM_CONVERSION);
            return;
        }
        throw myIsamStop(tables);
    }

    /**
     * @param connection the connection
     * @return the MyISAM base tables of the schema of the connection, null when they cannot be listed
     */
    private static List<String> myIsamTables(Connection connection)
    {
        List<String> tables = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(SQL_MYISAM_TABLES))
        {
            while (result.next())
            {
                tables.add(result.getString(1));
            }
        }
        catch (SQLException e)
        {
            AppLogService.error("LiquibaseRunner could not list the MyISAM tables", e);
            return null;
        }
        return tables;
    }

    /**
     * @param tables the MyISAM tables
     * @return the first tables, for the messages
     */
    private static String shownTables(List<String> tables)
    {
        return String.join(", ", tables.subList(0, Math.min(MYISAM_TABLES_SHOWN, tables.size())))
                + (tables.size() > MYISAM_TABLES_SHOWN ? ", ..." : "");
    }

    /**
     * @param tables the MyISAM tables
     * @return the exception that stops a takeover start
     */
    private static IllegalStateException myIsamStop(List<String> tables)
    {
        String shown = shownTables(tables);
        return new IllegalStateException("LiquibaseRunner : startup stopped before any change to the database : the database taken over holds "
                + tables.size() + " MyISAM table(s) (" + shown + "), created by the Lutece 7 Ant initialization. The v8 upgrade scripts that add a "
                + "foreign key or a long unique key to them would fail halfway. Database backed up, application stopped, convert them to InnoDB "
                + "(step 0 of the takeover in the README of plugin-liquibase) : the statements are listed by " + SQL_MYISAM_CONVERSION
                + " . The conversion itself may fail on a table (old FULLTEXT index, key too long, AUTO_INCREMENT column not first in a key) : "
                + "the DBA fixes it by hand. Then start again. Nothing is converted automatically. " + LIQUIBASE_ACCEPT_MYISAM_TABLES
                + "=true only lets the startup go on with a WARN, the failure then comes later");
    }

    /**
     * @param connection the connection
     * @return whether liquibase never ran on the database
     * @throws SQLException if the database cannot be read
     */
    private static boolean readNeverRan(Connection connection) throws SQLException
    {
        final String firstRunRequest = store.getProperty(SQL__FIRST_LIQUIBASE_RUN_EVER);
        return StringUtils.isBlank(firstRunRequest) ? !hasTable(connection, changelogTableName())
                : runQuery(connection, firstRunRequest, r -> r.getInt(1)) == 0;
    }

    /**
     * @param connection the connection
     * @return whether the database is empty, the liquibase tables aside
     * @throws SQLException if the database cannot be read
     */
    private static boolean readEmptyDb(Connection connection) throws SQLException
    {
        final String emptyDbRequest = store.getProperty(SQL__EMPTY_DB);
        return StringUtils.isBlank(emptyDbRequest) ? !hasTableBesides(connection, changelogTableName(), changelogLockTableName(), StartedChangesets.TABLE)
                : runQuery(connection, emptyDbRequest, r -> r.getInt(1)) == 0;
    }

    /**
     * Stops a takeover start on MyISAM tables (see {@link #checkMyIsamTables}) before the runner takes the changelog lock, which
     * creates the lock table on a database that has none (LUT-36317) : such a start still writes nothing. Read only and silent : the
     * WARNs of the other cases are logged by {@link #init(Connection)}, which runs the whole check again once the lock is held.
     *
     * @param connection the connection
     * @throws SQLException if the database cannot be read
     * @throws IllegalStateException on a takeover start, when the schema holds a MyISAM table and liquibase.accept.myisam.tables is false
     */
    static void checkMyIsamBeforeLock(Connection connection) throws SQLException
    {
        if (!isMysqlOrMariadb(connection) || propertyBoolean(LIQUIBASE_ACCEPT_MYISAM_TABLES, false))
        {
            return;
        }
        boolean takeover = readNeverRan(connection) || propertyBoolean("liquibase.migration.mode", false);
        if (!takeover || readEmptyDb(connection))
        {
            return;
        }
        List<String> tables = myIsamTables(connection);
        if (tables != null && !tables.isEmpty())
        {
            throw myIsamStop(tables);
        }
    }

    /**
     * On an empty MySQL / MariaDB database, warns when the default storage engine is MyISAM (LUT-36055) : every table of the v8
     * installation would be created with it.
     *
     * @param connection the connection
     */
    static void warnMyIsamDefaultEngine(Connection connection)
    {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(SQL_DEFAULT_STORAGE_ENGINE))
        {
            if (result.next() && MYISAM.equalsIgnoreCase(result.getString(1)))
            {
                AppLogService.getLogger().warn("LiquibaseRunner : the default storage engine of the server is MyISAM (@@default_storage_engine) : "
                        + "every table of this installation will be created with it, and the upgrade scripts that add a foreign key or a long "
                        + "unique key will fail. Set default_storage_engine=InnoDB on the server (or the session init of the pool) before the first start");
            }
        }
        catch (SQLException e)
        {
            AppLogService.error("LiquibaseRunner could not read the default storage engine", e);
        }
    }

    /**
     * Sets the state {@link #init(Connection)} computes, without a database nor properties (tests only)
     *
     * @param neverRan       whether liquibase never ran on the database
     * @param empty          whether the database is empty
     * @param acceptSnapshot liquibase.accept.snapshot.versions
     * @param acceptUnstable liquibase.accept.unstable.versions
     * @param dryRun         liquibase.dryrun
     * @param migrationMode  liquibase.migration.mode
     */
    static void initState(boolean neverRan, boolean empty, boolean acceptSnapshot, boolean acceptUnstable, boolean dryRun, boolean migrationMode)
    {
        initState(neverRan, empty, acceptSnapshot, acceptUnstable, dryRun, migrationMode, false);
    }

    /**
     * Same, with liquibase.safeRun
     */
    static void initState(boolean neverRan, boolean empty, boolean acceptSnapshot, boolean acceptUnstable, boolean dryRun, boolean migrationMode,
            boolean safeRun)
    {
        liquibaseNeverRan = neverRan;
        emptyDb = empty;
        bAcceptSnapshotVersion = acceptSnapshot;
        bAcceptUnstableVersion = acceptUnstable;
        bEnabledDryRun = dryRun;
        bEnableMigrationMode = migrationMode;
        bSafeRun = safeRun;
        coreCreatedByLiquibase = true;
        entries.clear();
        components.clear();
        blockedSyncs.clear();
        upgradeSyncs.clear();
        fullySynced.clear();
        includedFiles.clear();
        resetCounts();
        syncedFiles.clear();
        refusedFiles.clear();
        refusedByComponent.clear();
        aboveDeclared.clear();
    }

    /**
     * Runs all recorded tasks to set plugin versions.
     * 
     * Must be called when liquibase is done with the SQL files
     */
    static void close()
    {
      if(isEnableMigrationMode())
     {

        LiquibaseLog.MILESTONES.info("LiquibaseRunnerContext migration mode enabled update plugin version  in core datastore without running liquibase scripts");
         PluginMeta.getPluginsMeta().entrySet().stream().forEach(entry -> LiquibaseRunnerContext.setComponentVersion(entry.getKey(), entry.getValue(), false));

     }
     
     if(!bEnabledDryRun )
      {
          if (!isEnableMigrationMode())
          {
              clearMigrationModeVersions();
          }
          LiquibaseLog.DETAILS.debug("LiquibaseRunner updating the versions of the plugins and of the themes in the datastore");
          // the version keys last : a stop in the middle must not leave a version without its lastRunScriptType and upgradesSynced
          // keys, the component would then never be synchronized ; without its version, the next run starts it over
          entries.stream().sorted(Comparator.comparing((DatastoreEntry entry) -> entry.key.endsWith(VERSION_SUFFIX)))
                  .forEach(entry -> store.set(entry.key, entry.value));
          // remembered for a second run in this start, which tells it apart from a previous start in its WARN
          entries.stream().filter(entry -> entry.key.endsWith(MIGRATION_MODE_VERSION_SUFFIX))
                  .forEach(entry -> migrationModeVersionsOfThisStart.put(entry.key, entry.value));
     }
     else 
     {
         LiquibaseLog.MILESTONES.info("LiquibaseRunnerContext dry run enabled, not updating datastore with plugin versions");
     }

    }

    /**
     * 
     * Looks the component version in the DB.
     * 
     * "core" is a special case and always has a version :
     * 
     * Integer.MAX_VALUE if no true version can be found, which is newer than all other versions and ensures that no attempt to run any core scripts is
     * attempted when running liquibase for the first time on a existing DB.
     * 
    
     * @return the version as a string (for example "1.0.1"), or null if not found
     * @throws SQLException
     */
    public static PluginVersion componentVersion(SqlPathInfo info) throws SQLException
    {
        String version = storedVersion(info);
        if (!info.isTheme()  && version == null && CORE_PLUGIN_NAME.equals(info.getPlugin()))
            version = "" + Integer.MAX_VALUE;
        return parseVersion(version, info, "installed");
    }



    /**
     * Reports a SQL file whose path resolves to a component declared by no plugin descriptor
     * (nor themes.&lt;name&gt;.version property).
     *
     * This is a packaging fault (LUT-33232) : the file's directory and the shipping artifact's descriptor disagree.
     * When liquibase.safeRun is true (the default), startup is aborted before any changeset is executed
     * (this method is called while liquibase parses the changelog, before execution).
     * Otherwise the fault is only logged, and the caller excludes the file.
     *
     * @param path          the SQL file path
     * @param componentName the unresolved component name derived from the path
     */
    public static void reportUnresolvedComponent(String path, String componentName)
    {
        AppLogService.error("LiquibaseRunner. SQL file {} resolves to component '{}' which is not declared by any plugin descriptor : file NOT included", path,
                componentName);
        if (bSafeRun)
        {
            throw new IllegalStateException("LiquibaseRunner : SQL file " + path + " resolves to undeclared component '" + componentName
                    + "'. This is a packaging fault (see LUT-33232) : startup aborted because liquibase.safeRun=true. Set liquibase.safeRun=false to only exclude such files.");
        }
    }

    /**
     * Reports a prerun_db_* file that does not sit at its component's expected path
     * (sql/plugins/&lt;plugin&gt;[/modules/&lt;module&gt;]/plugin/prerun_db_&lt;component&gt;.sql), or whose component is
     * declared by no plugin descriptor : a packaging fault, handled like an unresolved component (LUT-33232).
     *
     * @param path the misplaced or misnamed pre-execution SQL file path
     */
    public static void reportInvalidPrerun(String path)
    {
        AppLogService.error("LiquibaseRunner. SQL file {} claims to be a pre-execution script but does not match "
                + "sql/plugins/<plugin>[/modules/<module>]/plugin/prerun_db_<component>.sql for a declared component : file NOT included", path);
        if (bSafeRun)
        {
            throw new IllegalStateException("LiquibaseRunner : SQL file " + path
                    + " claims to be a pre-execution script but does not match its component's expected path (see LUT-33326)."
                    + " This is a packaging fault : startup aborted because liquibase.safeRun=true. Set liquibase.safeRun=false to only exclude such files.");
        }
    }

    /**
     *
     * Looks the type of the last run script (create/init or update) in the DB.
     * 
     * 
     * @param pluginName a name such as 'forms'
     * @return the type of the last run script as a string ("create/init" or "update"), or null if not found
     * @throws SQLException
     */
    public static String  pluginLastRunScriptType(String pluginName) 
    {
        return store.get(pluginLastRunScriptTypeKey(pluginName));
    }

    /**
     * Looks the type of the last run script (create/init or update) of the component (plugin or theme) of a SQL file in the DB.
     *
     * @param info the SQL path info
     * @return the type of the last run script as a string ("create/init" or "update"), or null if not found
     */
    public static String componentLastRunScriptType(SqlPathInfo info)
    {
        return store.get(info.isTheme() ? themeLastRunScriptTypeKey(info.getTheme()) : pluginLastRunScriptTypeKey(info.getFullPluginName()));
    }

    /**
     * Tells whether the upgrade scripts covered by the installed schema of the component of a SQL file are recorded in
     * DATABASECHANGELOG (see {@link #registerUpgradeSync(SqlPathInfo, String)}) : DATABASECHANGELOG then knows which upgrade
     * scripts of the component ran, and the ones it does not know may be run.
     *
     * @param info the SQL path info
     * @return true if the upgrade scripts of the component were synchronized
     */
    public static boolean isComponentUpgradesSynced(SqlPathInfo info)
    {
        return UPGRADES_SYNCED.equals(store.get(upgradesSyncedKey(info)));
    }

    /**
     * Records that the schema of the component of a SQL file is, at the end of this run, assumed to be at the declared
     * version without its upgrade scripts having run : no version of the component is stored yet (fresh install, new plugin,
     * another replica installing it at the same time, a run interrupted before storing the versions), or the plugin takes over
     * an existing database (first liquibase run, migration mode). The upgrade scripts whose target version is lower than or equal to the declared
     * version are then marked as executed in DATABASECHANGELOG without being run (changelog sync), so that an upgrade
     * script added later for the same (snapshot or unstable) version is told apart from the ones the schema already holds.
     *
     * @param info            the SQL path info of a file of the component
     * @param declaredVersion the version declared by the component descriptor
     */
    public static void registerUpgradeSync(SqlPathInfo info, String declaredVersion)
    {
        String key = upgradesSyncedKey(info);
        if (upgradeSyncs.containsKey(key))
        {
            return;
        }
        upgradeSyncs.put(key, parseVersion(declaredVersion, info, "declared"));
        fullySynced.add(key);
    }

    /**
     * Tells whether a component without stored version, on a database where liquibase already ran, may be synchronized up to its
     * declared version. True for a plugin or a theme : its create scripts are included in this run, or ran in a run that stopped
     * before storing the versions. For the core, whose create scripts are never included on such a database, only when
     * DATABASECHANGELOG records a create script of the core : a run that created the core and stopped before storing the versions.
     * Otherwise the core was taken over (a v7 database whose first v8 run stopped once liquibase created its tables) and its v7 -&gt; v8
     * upgrade scripts must stay runnable.
     *
     * @param info the SQL path info
     * @return true if the sync up to the declared version is safe
     */
    public static boolean isSyncableWithoutVersion(SqlPathInfo info)
    {
        return info.isTheme() || !CORE_PLUGIN_NAME.equals(info.getPlugin()) || coreCreatedByLiquibase;
    }

    /**
     * Tells whether the installation of the core stopped in the middle (server stopped, run killed) : DATABASECHANGELOG records its
     * create script and the core has no version, which is stored at the end of a run. Its create and init scripts must be given to
     * liquibase again, which runs the changesets it does not know : without them the core tables or their data are missing for good.
     *
     * @param info the SQL path info
     * @return true for a core whose installation did not end
     */
    public static boolean isCoreInstallInterrupted(SqlPathInfo info)
    {
        return !info.isTheme() && CORE_PLUGIN_NAME.equals(info.getPlugin()) && !liquibaseNeverRan && coreCreatedByLiquibase && !hasStoredVersion(info);
    }

    private static boolean coreCreateRecorded()
    {
        try
        {
            Integer count = runQuery(String.format(SQL_CORE_CREATED, changelogTableName()), r -> r.getInt(1));
            return count != null && count > 0;
        }
        catch (SQLException e)
        {
            AppLogService.error("LiquibaseRunner could not read DATABASECHANGELOG", e);
            return false;
        }
    }

    /**
     * Records the changelog sync of a component when the plugin takes over an existing database (first liquibase run, migration
     * mode) : the schema is only known to hold the upgrades up to the version the datastore already records for the component, not
     * up to the version the war declares (the end of the run records the declared one).
     * <ul>
     * <li>no stored version (a v7 database : the core and plugin-liquibase before 1.0 record none ; the core is not read as
     * Integer.MAX_VALUE here) : no sync, as in plugin-liquibase 2.0.2, so that the v7 -&gt; v8 upgrade scripts stay runnable when the
     * site takeover sets the versions back</li>
     * <li>a stored version : the upgrade scripts whose target is lower than or equal to the lower of the stored and declared versions
     * are recorded ; upgradesSynced is set only when the stored version reaches the declared one, the scripts between them being
     * neither run nor recorded</li>
     * <li>in migration mode, a stored version that a previous start in migration mode recorded while the component had none : no
     * sync either. Migration mode records the declared versions without running anything ; a second start in migration mode (a pod
     * restarted during the takeover of a v7 database, a liveness probe, a second replica) would otherwise find the declared version
     * stored and mark the v7 -&gt; v8 upgrade scripts as executed without running them (LUT-35940). The same happens within one
     * start when the core runs the initialization of the application a second time after a failure (a plugin that cannot load on
     * the schema migration mode left as it was). Such a version is recorded under the migrationModeVersion key too ; a version set
     * by hand afterwards (the takeover procedure) differs from it and is synchronized as above.</li>
     * </ul>
     *
     * @param info            the SQL path info of a file of the component
     * @param declaredVersion the version declared by the component descriptor
     */
    public static void registerTakeoverSync(SqlPathInfo info, String declaredVersion)
    {
        String key = upgradesSyncedKey(info);
        String stored = storedVersion(info);
        if (stored == null)
        {
            if (bEnableMigrationMode)
            {
                entries.add(new DatastoreEntry(migrationModeVersionKey(info), declaredVersion));
            }
            return;
        }
        if (upgradeSyncs.containsKey(key))
        {
            return;
        }
        if (bEnableMigrationMode && stored.equals(store.get(migrationModeVersionKey(info))))
        {
            if (!blockedSyncs.add(key))
            {
                // reported once per component
                return;
            }
            AppLogService.getLogger().warn(blockedSyncMessage(stored, info.isTheme() ? "theme " + info.getTheme() : info.getFullPluginName(),
                    migrationModeVersionKey(info), stored.equals(migrationModeVersionsOfThisStart.get(migrationModeVersionKey(info)))));
            return;
        }
        PluginVersion storedVersion = parseVersion(stored, info, "installed");
        PluginVersion declared = parseVersion(declaredVersion, info, "declared");
        boolean reachesDeclared = storedVersion.compareTo(declared) >= 0;
        upgradeSyncs.put(key, reachesDeclared ? declared : storedVersion);
        if (reachesDeclared)
        {
            fullySynced.add(key);
        }
    }

    /**
     * The WARN of a component whose sync a migrationModeVersion key prevents (see registerTakeoverSync)
     *
     * @param version   the stored version, recorded in migration mode
     * @param component the plugin name, or "theme " followed by the theme name
     * @param key       the migrationModeVersion key of the component
     * @param thisStart true when an earlier run of this start recorded it (the initialization of the application ran a second time
     *                  after a failure), false when a previous start did
     * @return the message
     */
    static String blockedSyncMessage(String version, String component, String key, boolean thisStart)
    {
        String recordedBy = thisStart
                ? "was recorded in migration mode by an earlier run of this start (the initialization of the application ran again after a "
                        + "failure, see the errors above)"
                : "was recorded by a previous start in migration mode";
        return "LiquibaseRunner : the version " + version + " of " + component + " " + recordedBy + ", without any script run since : its "
                + "update scripts are NOT recorded as executed. If the schema does hold them, set the version again or empty the datastore key "
                + key + " before the next start";
    }

    /**
     * Parses a version of the component of a SQL file, failing with a message naming both
     *
     * @param version the version, or null
     * @param info    the SQL path info
     * @param kind    "declared" or "installed"
     * @return the version, or null
     * @throws IllegalStateException if PluginVersion cannot parse it (e.g. 1.0.0-beta-01-SNAPSHOT)
     */
    private static PluginVersion parseVersion(String version, SqlPathInfo info, String kind)
    {
        try
        {
            return PluginVersion.of(version);
        }
        catch (RuntimeException e)
        {
            String component = info.isTheme() ? "theme " + info.getTheme() : info.getFullPluginName();
            throw new IllegalStateException("LiquibaseRunner : the " + kind + " version '" + version + "' of " + component
                    + " cannot be parsed (supported : 1.2.3, 1.2.3-SNAPSHOT, 1.2.3-alpha-01, 1.2.3-beta-01, 1.2.3-rc-01) : startup aborted", e);
        }
    }

    /**
     * Tells whether a version of the component of a SQL file is stored in the datastore (the core has no default here)
     *
     * @param info the SQL path info
     * @return true if a version is stored
     */
    public static boolean hasStoredVersion(SqlPathInfo info)
    {
        return storedVersion(info) != null;
    }

    /**
     * The version of the component of a SQL file stored in the datastore
     *
     * @param info the SQL path info
     * @return the version, or null
     */
    public static String storedVersion(SqlPathInfo info)
    {
        return store.get(info.isTheme() ? themeVersionKey(info.getTheme()) : pluginVersionKey(info.getFullPluginName()));
    }

    /**
     * Tells whether a SQL file is an upgrade script to mark as executed by the changelog sync of this run : its component
     * was registered by {@link #registerUpgradeSync(SqlPathInfo, String)} and its target version is lower than or equal to the
     * declared version.
     *
     * @param info the SQL path info
     * @return true if the file must be synchronized
     */
    public static boolean isUpgradeSyncTarget(SqlPathInfo info)
    {
        if (info.isCreate() || info.getDstVersion() == null)
        {
            return false;
        }
        PluginVersion declaredVersion = upgradeSyncs.get(upgradesSyncedKey(info));
        return declaredVersion != null && info.getDstVersion().compareTo(declaredVersion) <= 0;
    }

    /**
     * Tells whether some component needs the changelog sync of its upgrade scripts in this run
     *
     * @return true if at least one component was registered
     */
    public static boolean hasUpgradeSync()
    {
        return !upgradeSyncs.isEmpty();
    }

    /**
     * Records, for the datastore update done by {@link #close()}, that the changelog sync of the registered components succeeded
     */
    static void markUpgradesSynced()
    {
        fullySynced.forEach(key -> entries.add(new DatastoreEntry(key, UPGRADES_SYNCED)));
    }

    /**
     * The keys of the components registered for the changelog sync, in registration order
     *
     * @return an unmodifiable view
     */
    static Set<String> upgradeSyncKeys()
    {
        return Collections.unmodifiableSet(upgradeSyncs.keySet());
    }

    private static String upgradesSyncedKey(SqlPathInfo info)
    {
        return info.isTheme() ? "core.themes.status." + info.getTheme() + ".upgradesSynced"
                : "core.plugins.status." + info.getFullPluginName() + ".upgradesSynced";
    }


    /** the version a start in migration mode recorded for a component that had none, see registerTakeoverSync */
    private static String migrationModeVersionKey(SqlPathInfo info)
    {
        return info.isTheme() ? migrationModeVersionKey(info.getTheme(), true) : migrationModeVersionKey(info.getFullPluginName(), false);
    }

    private static String migrationModeVersionKey(String componentName, boolean isTheme)
    {
        return (isTheme ? "core.themes.status." : "core.plugins.status.") + componentName + MIGRATION_MODE_VERSION_SUFFIX;
    }

    private static String pluginVersionKey(String pluginName)
    {
        return "core.plugins.status." + pluginName + ".version";
    }

    private static String themeVersionKey(String themeName)
    {
        return "core.theme.status." + themeName + ".version";
    }


    private static String pluginLastRunScriptTypeKey(String pluginName)
    {
        return "core.plugins.status." + pluginName + ".lastRunScriptType";
    }
       private static String themeLastRunScriptTypeKey(String themeName)
    {
        return "core.themes.status." + themeName + ".lastRunScriptType";
    }
    


    /**
     * Holds a key/value pair for later insert into the datastore
     */
    private static class DatastoreEntry
    {
        private final String key, value;

        public DatastoreEntry(String key, String value)
        {
            this.key = key;
            this.value = value;
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(key);
        }

        @Override
        public boolean equals(Object obj)
        {
            if (this == obj)
                return true;
            if (obj == null)
                return false;
            if (getClass() != obj.getClass())
                return false;
            DatastoreEntry other = (DatastoreEntry) obj;
            return Objects.equals(key, other.key);
        }
    }

    private static final Set<DatastoreEntry> entries = new HashSet<>();
    /** the migrationModeVersion keys of the components whose version this run records */
    private static final Set<String> components = new HashSet<>();
    /** the upgradesSynced keys of the components whose sync a migrationModeVersion key prevented in this run, reported once */
    private static final Set<String> blockedSyncs = new HashSet<>();
    /**
     * The migrationModeVersion keys an earlier run of this start wrote, with their value. Kept from one run to the next (not
     * reset by init) : the core runs the initialization of the application, and so this runner, a second time in the same start
     * when the first one failed (AppInitListener.initializedServiceFallback), and that second run finds the keys the first one
     * wrote.
     */
    private static final Map<String, String> migrationModeVersionsOfThisStart = new HashMap<>();

    /** files included by the main changelog filter in this run (included, not necessarily executed) */
    private static final List<String> includedFiles = new ArrayList<>();
    /** number of files examined by the main changelog filter in this run */
    private static int nExaminedFiles;
    /** changesets executed by this run */
    private static int nExecutedChangesets;
    /** changesets recorded by this run without being executed, their precondition not being met */
    private static int nMarkedRanChangesets;
    /** upgrade files given to the changelog sync in this run */
    private static final List<String> syncedFiles = new ArrayList<>();
    /** upgrade files targeting the installed snapshot or unstable version, refused because their component was never synchronized */
    private static final List<String> refusedFiles = new ArrayList<>();

    /** the same, per component : "component (installed version)" -> files */
    private static final Map<String, List<String>> refusedByComponent = new LinkedHashMap<>();

    /**
     * Records an upgrade file targeting the installed snapshot or unstable version, refused because its component was never synchronized
     *
     * @param path             the SQL file path
     * @param componentName    the plugin or theme name
     * @param installedVersion the installed version
     */
    public static void recordRefused(String path, String componentName, String installedVersion)
    {
        refusedFiles.add(path);
        refusedByComponent.computeIfAbsent(componentName + " " + installedVersion, k -> new ArrayList<>()).add(path);
    }

    /**
     * Logs, once per component, the upgrade files targeting its installed snapshot or unstable version that were refused because it
     * was installed before this plugin recorded the upgrades its create scripts hold. A WARN, not an error : on a database created
     * before, it is repeated at every startup for the scripts the create scripts already hold.
     */
    static void reportRefused()
    {
        refusedByComponent.forEach((component, files) -> AppLogService.getLogger().warn(
                "LiquibaseRunner : {} update file(s) of {} target its installed version, which was installed before plugin-liquibase recorded the "
                        + "upgrades its create scripts hold (no upgradesSynced key) : NOT included. If they hold changes the schema lacks, see the "
                        + "procedure for existing databases in the README of plugin-liquibase. Files : {}",
                files.size(), component, files));
    }

    /** upgrade files whose target version is above the version their component declares, with the message parts (LUT-33751) */
    private static final Map<String, String[]> aboveDeclared = new LinkedHashMap<>();

    /**
     * Records an upgrade file whose target version is above the version its component declares : a packaging fault (the script
     * should be named after the release that ships it), included at every start until the installed version reaches its target.
     *
     * @param path            the SQL file path
     * @param componentName   the component name
     * @param targetVersion   the target version of the upgrade file
     * @param declaredVersion the version the component declares
     */
    public static void recordAboveDeclared(String path, String componentName, String targetVersion, String declaredVersion)
    {
        aboveDeclared.putIfAbsent(path, new String[] { componentName, targetVersion, declaredVersion });
    }

    /**
     * Logs one WARN per upgrade file whose target version is above the version its component declares (LUT-33751). The inclusion
     * decision does not change : on an existing database such a file is included at every start until the installed version
     * reaches its target, and an unguarded changeset in it fails from the second start of a fresh install.
     */
    static void reportAboveDeclared()
    {
        aboveDeclared.forEach((path, p) -> AppLogService.getLogger().warn(
                "LiquibaseRunner : upgrade script {} targets {}, above the declared version of {} ({}) : it will be included at every start "
                        + "until the installed version reaches {}. Name an upgrade script after the release that ships it.",
                path, p[1], p[0], p[2], p[1]));
    }

    /** @return the upgrade files of this run whose target version is above the version their component declares */
    static List<String> aboveDeclaredFiles()
    {
        return Collections.unmodifiableList(new ArrayList<>(aboveDeclared.keySet()));
    }

    /** @return the upgrade files refused in this run because their component was never synchronized */
    static List<String> refusedFiles()
    {
        return Collections.unmodifiableList(refusedFiles);
    }

    /**
     * Records a file included by the main changelog filter
     *
     * @param path the SQL file path
     */
    public static void recordIncluded(String path)
    {
        includedFiles.add(path);
    }

    /** Counts a file examined by the main changelog filter */
    public static void recordExamined()
    {
        nExaminedFiles++;
    }

    /**
     * Counts a changeset the run is done with
     *
     * @param execType what liquibase did with it
     */
    static void recordChangeset(ChangeSet.ExecType execType)
    {
        if (execType == ChangeSet.ExecType.EXECUTED || execType == ChangeSet.ExecType.RERAN)
        {
            nExecutedChangesets++;
        }
        else if (execType == ChangeSet.ExecType.MARK_RAN)
        {
            nMarkedRanChangesets++;
        }
    }

    /** @return what the run did, on one line. The changesets are not counted in a dry run, which executes none */
    static String summary()
    {
        return (isDryRun() ? "dry run" : nExecutedChangesets + " changeset(s) executed, " + nMarkedRanChangesets
                + " recorded without being executed (precondition not met)") + ", " + includedFiles.size() + " file(s) included out of "
                + nExaminedFiles + ", " + syncedFiles.size() + " upgrade file(s) given to the changelog sync";
    }

    private static void resetCounts()
    {
        nExaminedFiles = 0;
        nExecutedChangesets = 0;
        nMarkedRanChangesets = 0;
    }

    /**
     * Records an upgrade file given to the changelog sync
     *
     * @param path the SQL file path
     */
    public static void recordSynced(String path)
    {
        syncedFiles.add(path);
    }

    /** @return the files included by the main changelog filter in this run */
    static List<String> includedFiles()
    {
        return Collections.unmodifiableList(includedFiles);
    }

    /** @return the upgrade files given to the changelog sync in this run */
    static List<String> syncedFiles()
    {
        return Collections.unmodifiableList(syncedFiles);
    }

    /** components whose upgrade scripts must be synchronized in this run : upgradesSynced key -> declared version */
    private static final Map<String, PluginVersion> upgradeSyncs = new LinkedHashMap<>();
    /** the components of upgradeSyncs synchronized up to their declared version, which get the upgradesSynced key */
    private static final Set<String> fullySynced = new HashSet<>();

    /**
     * Access to the datastore and the properties. Every datastore read and write and every property read of the run goes
     * through it, so that tests can replace the core services (which need the webapp and the application pool) with their own.
     */
    interface Store
    {
        /**
         * @param key a property name
         * @return the value, or null
         */
        String getProperty(String key);

        /**
         * @param key a datastore key
         * @return the value, or null
         */
        String get(String key);

        /**
         * @param key   a datastore key
         * @param value the value to store
         */
        void set(String key, String value);
    }

    private static final Store DATASTORE = new Store()
    {
        @Override
        public String getProperty(String key)
        {
            return AppPropertiesService.getProperty(key);
        }

        @Override
        public String get(String key)
        {
            return DatastoreService.getDataValue(key, null);
        }

        @Override
        public void set(String key, String value)
        {
            DatastoreService.setDataValue(key, value);
        }
    };

    private static Store store = DATASTORE;

    private static boolean propertyBoolean(String key, boolean defaultValue)
    {
        String value = store.getProperty(key);
        return value == null ? defaultValue : Boolean.parseBoolean(value.trim());
    }

    /**
     * The version a theme declares through the themes.&lt;theme&gt;.version property
     *
     * @param themeName the theme name
     * @return the version, or null if the theme declares none
     */
    public static String themeDeclaredVersion(String themeName)
    {
        return store.getProperty("themes." + themeName + ".version");
    }

    /**
     * Sets whether DATABASECHANGELOG records a create script of the core (tests only)
     *
     * @param created the value
     */
    static void setCoreCreatedByLiquibase(boolean created)
    {
        coreCreatedByLiquibase = created;
    }

    /**
     * Replaces the datastore access (tests only)
     *
     * @param testStore the store to use, null for the core datastore
     */
    static void useStore(Store testStore)
    {
        store = testStore == null ? DATASTORE : testStore;
        // another datastore : what an earlier run of this start recorded is not in it
        forgetThisStart();
    }

    /**
     * Forgets the migrationModeVersion keys the earlier runs of this start wrote, as a new start of the application does (tests only)
     */
    static void forgetThisStart()
    {
        migrationModeVersionsOfThisStart.clear();
    }

    /**
     * Sets the plugin version in the datastore (later, when all SQL files have been executed)
     * 
     * @param pluginName
     * @param version
     */
    public static void setComponentVersion(String componentName, String version, boolean isTheme)
    {
        entries.add(new DatastoreEntry(isTheme?themeVersionKey(componentName): pluginVersionKey(componentName), version));
        components.add(migrationModeVersionKey(componentName, isTheme));
    }

    /**
     * Empties the migrationModeVersion keys of the components of this run, at the end of a run that is neither in migration mode nor a
     * dry run : the key means "version recorded by a start in migration mode, and no real run since" (see registerTakeoverSync). A
     * later start in migration mode then synchronizes the component again up to its stored version.
     */
    private static void clearMigrationModeVersions()
    {
        components.stream().filter(key -> StringUtils.isNotEmpty(store.get(key))).forEach(key -> entries.add(new DatastoreEntry(key, "")));
    }


    /**
     * Sets the type of the last run script (create/init or update) in the datastore (later, when all SQL files have been executed)
     * 
     * @param pluginName
     * @param version
     */
    public static void setPluginLastRunScriptType(String pluginName, String strLastRunTypeScript)
    {
        entries.add(new DatastoreEntry(pluginLastRunScriptTypeKey(pluginName), strLastRunTypeScript));
    }

    /**
     * Sets the type of the last run script (create/init or update) in the datastore (later, when all SQL files have been executed)
     * 
     * @param pluginName
     * @param version
     */
    public static void setThemeLastRunScriptType(String themeName, String strLastRunTypeScript)
    {
        entries.add(new DatastoreEntry(themeLastRunScriptTypeKey(themeName), strLastRunTypeScript));
    }




    /**
     * Tells whether the catalog and schema of the connection hold a table matching a name pattern, the pattern being
     * written in the case the database stores unquoted names in.
     * 
     * @param connection  the connection
     * @param namePattern a table name pattern
     * @return true if such a table exists
     * @throws SQLException if the metadata cannot be read
     */
    static boolean hasTable(Connection connection, String namePattern) throws SQLException
    {
        DatabaseMetaData metaData = connection.getMetaData();
        String pattern = metaData.storesLowerCaseIdentifiers() ? namePattern.toLowerCase(Locale.ROOT)
                : metaData.storesUpperCaseIdentifiers() ? namePattern.toUpperCase(Locale.ROOT) : namePattern;
        try (ResultSet tables = metaData.getTables(connection.getCatalog(), connection.getSchema(), pattern, TABLE_TYPES))
        {
            return tables.next();
        }
    }

    /**
     * Tells whether the catalog and schema of the connection hold a table other than the given ones (LUT-35940) : the liquibase tables
     * do not make a database non empty. Liquibase creates them before it takes its lock, while it reads the changelog : a first
     * startup that stops then (a second replica creating them at the same time, a kill, a timeout) leaves them alone in the schema,
     * and the next startup must still install the core.
     *
     * @param connection the connection
     * @param ignored    the names of the tables to ignore, in any case
     * @return true if another table exists
     * @throws SQLException if the metadata cannot be read
     */
    static boolean hasTableBesides(Connection connection, String... ignored) throws SQLException
    {
        DatabaseMetaData metaData = connection.getMetaData();
        String pattern = metaData.storesLowerCaseIdentifiers() ? ANY_TABLE.toLowerCase(Locale.ROOT)
                : metaData.storesUpperCaseIdentifiers() ? ANY_TABLE.toUpperCase(Locale.ROOT) : ANY_TABLE;
        try (ResultSet tables = metaData.getTables(connection.getCatalog(), connection.getSchema(), pattern, TABLE_TYPES))
        {
            while (tables.next())
            {
                String name = tables.getString("TABLE_NAME");
                if (Arrays.stream(ignored).noneMatch(name::equalsIgnoreCase))
                {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Tells whether no table of the schema holds a row, the liquibase tables aside. MySQL and MariaDB commit each CREATE TABLE : a first
     * installation stopped in the middle of the create script of the core leaves empty tables and no trace in DATABASECHANGELOG, as a v7
     * database does whose first v8 run stopped early. Only the rows tell them apart : the create script inserts none, a v7 database always
     * holds some, and running that script again would drop its tables. Any doubt answers false.
     *
     * @param connection the connection
     * @return true if every table is empty
     * @throws SQLException if the metadata cannot be read
     */
    private static boolean holdsNoRow(Connection connection) throws SQLException
    {
        DatabaseMetaData metaData = connection.getMetaData();
        String quote = StringUtils.trimToEmpty(metaData.getIdentifierQuoteString());
        List<String> names = new ArrayList<>();
        try (ResultSet tables = metaData.getTables(connection.getCatalog(), connection.getSchema(), ANY_TABLE, TABLE_TYPES))
        {
            while (tables.next())
            {
                names.add(tables.getString("TABLE_NAME"));
            }
        }
        names.removeIf(name -> Stream.of(changelogTableName(), changelogLockTableName(), StartedChangesets.TABLE).anyMatch(name::equalsIgnoreCase));
        for (String name : names)
        {
            try (Statement statement = connection.createStatement())
            {
                statement.setMaxRows(1);
                try (ResultSet row = statement.executeQuery("SELECT 1 FROM " + quote + name + quote))
                {
                    if (row.next())
                    {
                        return false;
                    }
                }
            }
            catch (SQLException e)
            {
                LiquibaseLog.DETAILS.debug("LiquibaseRunner : the table {} cannot be read : {}", name, e.getMessage());
                if (!connection.getAutoCommit())
                {
                    connection.rollback();
                }
                return false;
            }
        }
        return true;
    }

    /** @return the name of the liquibase changelog table (liquibase.databaseChangeLogTableName, DATABASECHANGELOG by default) */
    static String changelogTableName()
    {
        return GlobalConfiguration.DATABASECHANGELOG_TABLE_NAME.getCurrentValue();
    }

    /** @return the name of the liquibase lock table (liquibase.databaseChangeLogLockTableName, DATABASECHANGELOGLOCK by default) */
    static String changelogLockTableName()
    {
        return GlobalConfiguration.DATABASECHANGELOGLOCK_TABLE_NAME.getCurrentValue();
    }

    /**
     * Helper function to run queries and extract results.
     * 
     * As it is used early in the app's life, it avoids using existing classes such as DAOUtil which might have unwanted dependencies or behaviours.
     * 
     * @param <T>             result type
     * @param sql             the query
     * @param resultExtractor knows how to extract a T instance from a ResultSet
     * @return an instance, or null
     * @throws SQLException
     */
    private static <T> T runQuery(String sql, ResultSetExtractor<T> resultExtractor) throws SQLException
    {
        return runQuery(connection, sql, resultExtractor);
    }

    /** Same, on the given connection */
    private static <T> T runQuery(Connection connection, String sql, ResultSetExtractor<T> resultExtractor) throws SQLException
    {
        try (Statement firstRunStatement = connection.createStatement(); ResultSet result = firstRunStatement.executeQuery(sql);)
        {
            return result.next() ? resultExtractor.apply(result) : null;
        }

    }

    /** Because Function<ResultSet, T> does not throw */
    public interface ResultSetExtractor<T>
    {
        T apply(ResultSet result) throws SQLException;
    }

}
