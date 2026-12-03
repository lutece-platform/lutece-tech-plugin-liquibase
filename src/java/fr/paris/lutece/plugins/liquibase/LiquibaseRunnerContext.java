package fr.paris.lutece.plugins.liquibase;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;

import fr.paris.lutece.portal.service.datastore.DatastoreService;
import fr.paris.lutece.portal.service.plugin.PluginService;
import fr.paris.lutece.portal.service.util.AppLogService;
import fr.paris.lutece.portal.service.util.AppPropertiesService;
import fr.paris.lutece.utils.sql.PluginVersion;
import fr.paris.lutece.utils.sql.SqlPathInfo;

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
    private static final String CHANGELOG_TABLE = "DATABASECHANGELOG";
    private static final String ANY_TABLE = "%";
    private static final String[] TABLE_TYPES = { "TABLE" };

   
    
    private static final String LIQUIBASE_ACCEPT_SNAPSHOT_VERSIONS = "liquibase.accept.snapshot.versions";
    private static final String LIQUIBASE_ACCEPT_UNSTABLE_VERSIONS = "liquibase.accept.unstable.versions";
    private static final String LIQUIBASE_SAFE_RUN = "liquibase.safeRun";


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
     * Determines whether if the db is empty and if liquibase has ever been run or not. Meant to be run once at startup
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
        final String firstRunRequest = store.getProperty(SQL__FIRST_LIQUIBASE_RUN_EVER);
        liquibaseNeverRan = StringUtils.isBlank(firstRunRequest) ? !hasTable(connection, CHANGELOG_TABLE) : runQuery(firstRunRequest, r -> r.getInt(1)) == 0;
        final String emptyDbRequest = store.getProperty(SQL__EMPTY_DB);
        emptyDb = StringUtils.isBlank(emptyDbRequest) ? !hasTable(connection, ANY_TABLE) : runQuery(emptyDbRequest, r -> r.getInt(1)) == 0;
        AppLogService.info("LiquibaseRunnerContext liquibaseNeverRan : {} , emptyDb : {}", liquibaseNeverRan, emptyDb);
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

        AppLogService.info("LiquibaseRunnerContext migration mode enabled update plugin version  in core datastore without running liquibase scripts");
         PluginMeta.getPluginsMeta().entrySet().stream().forEach(entry -> LiquibaseRunnerContext.setComponentVersion(entry.getKey(), entry.getValue(), false));

     }
     
     if(!bEnabledDryRun )
      {
          AppLogService.info(" updating datastore with plugins version and theme versions");
          entries.stream().forEach(entry -> store.set(entry.key, entry.value));
     }
     else 
     {
         AppLogService.info("LiquibaseRunnerContext dry run enabled, not updating datastore with plugin versions");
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
        String version = store.get(info.isTheme()?themeVersionKey(info.getTheme()):pluginVersionKey(info.getFullPluginName()));
        if (!info.isTheme()  && version == null && CORE_PLUGIN_NAME.equals(info.getPlugin()))
            version = "" + Integer.MAX_VALUE;
        return PluginVersion.of(version);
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
     * Replaces the datastore access (tests only)
     *
     * @param testStore the store to use, null for the core datastore
     */
    static void useStore(Store testStore)
    {
        store = testStore == null ? DATASTORE : testStore;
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
     * @param safeRun        liquibase.safeRun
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
        entries.clear();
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
