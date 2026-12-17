package fr.paris.lutece.plugins.liquibase;

import java.util.Map;
import java.util.TreeMap;

/**
 * Gives the tests of other packages access to the package-private test hooks of {@link LiquibaseRunnerContext}, with an
 * in-memory datastore.
 */
public final class LiquibaseContextFixture
{
    /** the in-memory datastore, read and written by the context */
    public static final Map<String, String> DATASTORE = new TreeMap<>();
    /** the datastore keys in the order they were written */
    public static final java.util.List<String> WRITES = new java.util.ArrayList<>( );
    /** the in-memory properties */
    public static final Map<String, String> PROPERTIES = new TreeMap<>();

    private LiquibaseContextFixture()
    {
    }

    /**
     * Resets the context, the datastore and the declared components
     *
     * @param neverRan       whether liquibase never ran on the database
     * @param empty          whether the database is empty
     * @param acceptSnapshot liquibase.accept.snapshot.versions
     * @param acceptUnstable liquibase.accept.unstable.versions
     * @param dryRun         liquibase.dryrun
     * @param migrationMode  liquibase.migration.mode
     */
    public static void reset(boolean neverRan, boolean empty, boolean acceptSnapshot, boolean acceptUnstable, boolean dryRun, boolean migrationMode)
    {
        reset(neverRan, empty, acceptSnapshot, acceptUnstable, dryRun, migrationMode, false);
    }

    /**
     * Same, with liquibase.safeRun
     */
    public static void reset(boolean neverRan, boolean empty, boolean acceptSnapshot, boolean acceptUnstable, boolean dryRun, boolean migrationMode,
            boolean safeRun)
    {
        DATASTORE.clear();
        WRITES.clear();
        PluginMeta.getPluginsMeta().clear();
        LiquibaseRunnerContext.useStore(new LiquibaseRunnerContext.Store()
        {
            @Override
            public String getProperty(String key)
            {
                return PROPERTIES.get(key);
            }

            @Override
            public String get(String key)
            {
                return DATASTORE.get(key);
            }

            @Override
            public void set(String key, String value)
            {
                DATASTORE.put(key, value);
                WRITES.add(key);
            }
        });
        LiquibaseRunnerContext.initState(neverRan, empty, acceptSnapshot, acceptUnstable, dryRun, migrationMode, safeRun);
    }

    /** Ends the run as the runner does after a successful changelog sync : records upgradesSynced, then writes the datastore */
    public static void closeAfterSync()
    {
        LiquibaseRunnerContext.markUpgradesSynced();
        LiquibaseRunnerContext.close();
    }

    /**
     * Starts a second run of the runner in the same start of the application, on the same datastore : the core runs the
     * initialization of the application again when the first one failed (AppInitListener.initializedServiceFallback)
     */
    public static void rerun(boolean neverRan, boolean empty, boolean acceptSnapshot, boolean acceptUnstable, boolean dryRun, boolean migrationMode)
    {
        LiquibaseRunnerContext.initState(neverRan, empty, acceptSnapshot, acceptUnstable, dryRun, migrationMode, false);
    }

    /** Starts the run of a new start of the application, on the same datastore */
    public static void newStart(boolean neverRan, boolean empty, boolean acceptSnapshot, boolean acceptUnstable, boolean dryRun, boolean migrationMode)
    {
        LiquibaseRunnerContext.forgetThisStart();
        rerun(neverRan, empty, acceptSnapshot, acceptUnstable, dryRun, migrationMode);
    }

    /** Ends the run without changelog sync */
    public static void close()
    {
        LiquibaseRunnerContext.close();
    }

    /** Restores the core datastore */
    public static void restore()
    {
        LiquibaseRunnerContext.useStore(null);
        PluginMeta.getPluginsMeta().clear();
    }

    /** @return the upgrade files of this run whose target version is above the version their component declares */
    public static java.util.List<String> aboveDeclared( )
    {
        return LiquibaseRunnerContext.aboveDeclaredFiles( );
    }

    /** @return the upgrade files refused in this run because their component was never synchronized */
    public static java.util.List<String> refused( )
    {
        return LiquibaseRunnerContext.refusedFiles( );
    }

    /** @param created whether DATABASECHANGELOG records a create script of the core */
    public static void coreCreatedByLiquibase(boolean created)
    {
        LiquibaseRunnerContext.setCoreCreatedByLiquibase(created);
    }
}
