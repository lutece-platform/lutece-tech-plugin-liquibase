package fr.paris.lutece.plugins.liquibase.filters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import fr.paris.lutece.plugins.liquibase.LiquibaseContextFixture;
import fr.paris.lutece.plugins.liquibase.LogCapture;
import fr.paris.lutece.plugins.liquibase.LiquibaseRunnerContext;
import fr.paris.lutece.plugins.liquibase.PluginMeta;

/**
 * Decisions of {@link TestIncludeAllFilter} (main changelog) and {@link UpgradeSyncIncludeAllFilter} (changelog sync of the
 * upgrade scripts covered by the installed schema), on an in-memory datastore.
 *
 * Plugin "alpha" declares 1.1.0-SNAPSHOT unless a test says otherwise ; theme "mytheme" declares 1.1.0-SNAPSHOT through the
 * themes.mytheme.version property.
 */
public class TestIncludeAllFilterTest
{
    private static final String CREATE = "sql/plugins/alpha/plugin/create_db_alpha.sql";
    private static final String INIT = "sql/plugins/alpha/plugin/init_db_alpha.sql";
    /** target equals the declared version */
    private static final String UPDATE_EQUAL = "sql/plugins/alpha/upgrade/update_db_alpha-1.0.0-1.1.0.sql";
    /** target lower than the declared version */
    private static final String UPDATE_LOWER = "sql/plugins/alpha/upgrade/update_db_alpha-0.9.0-1.0.0.sql";
    /** target above the declared version (LUT-33751) */
    private static final String UPDATE_ABOVE = "sql/plugins/alpha/upgrade/update_db_alpha-1.1.0-1.2.0.sql";
    private static final String PRERUN = "sql/plugins/alpha/plugin/prerun_db_alpha.sql";
    private static final String OTHER_UPDATE = "sql/plugins/beta/upgrade/update_db_beta-1.0.0-1.1.0.sql";
    private static final String THEME_CREATE = "sql/themes/mytheme/create_db_mytheme.sql";
    private static final String THEME_UPDATE_EQUAL = "sql/themes/mytheme/upgrade/update_db_mytheme-1.0.0-1.1.0.sql";

    private static final String ALPHA = "core.plugins.status.alpha.";
    private static final String THEME = "core.themes.status.mytheme.";

    private final TestIncludeAllFilter _filter = new TestIncludeAllFilter( );
    private final UpgradeSyncIncludeAllFilter _syncFilter = new UpgradeSyncIncludeAllFilter( );

    @BeforeAll
    public static void declareTheme( )
    {
        LiquibaseContextFixture.PROPERTIES.put( "themes.mytheme.version", "1.1.0-SNAPSHOT" );
    }

    @AfterEach
    public void restore( )
    {
        LiquibaseContextFixture.restore( );
    }

    /** a database where liquibase ran, alpha declared at the given version */
    private void existingDb( boolean acceptSnapshot, boolean acceptUnstable, String declaredVersion )
    {
        LiquibaseContextFixture.reset( false, false, acceptSnapshot, acceptUnstable, false, false );
        PluginMeta.getPluginsMeta( ).put( "alpha", declaredVersion );
        PluginMeta.getPluginsMeta( ).put( "beta", "1.1.0" );
    }

    private void installed( String prefix, String version, String lastRunScriptType, boolean upgradesSynced )
    {
        String versionKey = prefix.startsWith( "core.themes." ) ? "core.theme.status.mytheme.version" : prefix + "version";
        LiquibaseContextFixture.DATASTORE.put( versionKey, version );
        if ( lastRunScriptType != null )
        {
            LiquibaseContextFixture.DATASTORE.put( prefix + "lastRunScriptType", lastRunScriptType );
        }
        if ( upgradesSynced )
        {
            LiquibaseContextFixture.DATASTORE.put( prefix + "upgradesSynced", "true" );
        }
    }

    @Test
    public void emptyDatabaseIncludesCreateScriptsAndSyncsTheUpgradesTheyCover( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );

        assertTrue( _filter.include( CREATE ) );
        assertTrue( _filter.include( INIT ) );
        assertFalse( _filter.include( UPDATE_EQUAL ), "an empty database runs only create and init scripts" );

        assertTrue( _syncFilter.include( UPDATE_EQUAL ), "target = declared version : held by the create script" );
        assertTrue( _syncFilter.include( UPDATE_LOWER ) );
        assertFalse( _syncFilter.include( UPDATE_ABOVE ), "target above the declared version : not held by the create script (LUT-33751)" );
        assertFalse( _syncFilter.include( CREATE ) );
        assertFalse( _syncFilter.include( PRERUN ) );
        assertFalse( _syncFilter.include( OTHER_UPDATE ), "beta was not created in this run" );

        LiquibaseContextFixture.closeAfterSync( );
        assertEquals( "1.1.0-SNAPSHOT", LiquibaseContextFixture.DATASTORE.get( ALPHA + "version" ) );
        assertEquals( LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, LiquibaseContextFixture.DATASTORE.get( ALPHA + "lastRunScriptType" ) );
        assertEquals( "true", LiquibaseContextFixture.DATASTORE.get( ALPHA + "upgradesSynced" ) );
    }

    @Test
    public void upgradesSyncedIsWrittenOnlyAfterASuccessfulSync( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        assertTrue( _filter.include( CREATE ) );
        LiquibaseContextFixture.close( );
        assertNull( LiquibaseContextFixture.DATASTORE.get( ALPHA + "upgradesSynced" ) );
    }

    @Test
    public void dryRunWritesNothingToTheDatastore( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, true, false );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        assertTrue( _filter.include( CREATE ) );
        LiquibaseContextFixture.closeAfterSync( );
        assertTrue( LiquibaseContextFixture.DATASTORE.isEmpty( ) );
    }

    @Test
    public void newPluginOnAnExistingDatabaseIsCreatedAndSynced( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        assertTrue( _filter.include( CREATE ) );
        assertFalse( _filter.include( UPDATE_EQUAL ) );
        assertTrue( _syncFilter.include( UPDATE_EQUAL ) );
    }

    @Test
    public void sameSnapshotAfterCreationWithoutSyncKeepsTheLut32093Guard( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, false );
        assertFalse( _filter.include( UPDATE_EQUAL ), "the create script may hold the update : not replayed" );
        assertFalse( _filter.include( CREATE ) );
        assertFalse( _syncFilter.include( UPDATE_EQUAL ), "no create script included : nothing to sync" );
    }

    @Test
    public void sameSnapshotWithoutLastRunScriptTypeIsStillSkipped( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.1.0-SNAPSHOT", null, false );
        assertFalse( _filter.include( UPDATE_EQUAL ) );
    }

    @Test
    public void sameSnapshotAfterSyncIncludesTheUpdatesOfThatVersion( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, true );
        assertTrue( _filter.include( UPDATE_EQUAL ), "DATABASECHANGELOG decides : synced changesets are skipped, new ones run" );
        assertFalse( _filter.include( UPDATE_LOWER ) );
        assertTrue( _filter.include( UPDATE_ABOVE ) );
        LiquibaseContextFixture.close( );
        assertEquals( LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_UPDATE, LiquibaseContextFixture.DATASTORE.get( ALPHA + "lastRunScriptType" ) );
        assertEquals( "true", LiquibaseContextFixture.DATASTORE.get( ALPHA + "upgradesSynced" ), "kept" );
    }

    @Test
    public void sameSnapshotAfterAnUpdateIsUnchanged( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_UPDATE, false );
        assertTrue( _filter.include( UPDATE_EQUAL ) );
    }

    @Test
    public void snapshotsNotAcceptedIgnoreTheSyncKey( )
    {
        existingDb( false, false, "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, true );
        assertFalse( _filter.include( UPDATE_EQUAL ) );
        assertTrue( _filter.include( UPDATE_ABOVE ) );
    }

    @Test
    public void firstStartOfTheReleaseAfterTheSnapshotIncludesTheUpdatesOfThatVersion( )
    {
        // installed version still the snapshot, declared version the release
        existingDb( true, true, "1.1.0" );
        installed( ALPHA, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, true );
        assertTrue( _filter.include( UPDATE_EQUAL ) );
    }

    @Test
    public void installedReleaseNeverIncludesTheUpdatesOfItsVersion( )
    {
        existingDb( true, true, "1.1.0" );
        installed( ALPHA, "1.1.0", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_UPDATE, true );
        assertFalse( _filter.include( UPDATE_EQUAL ) );
    }

    @Test
    public void unstableVersionsFollowTheirOwnProperty( )
    {
        existingDb( false, true, "1.1.0-beta-02" );
        installed( ALPHA, "1.1.0-beta-01", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, true );
        assertTrue( _filter.include( UPDATE_EQUAL ) );

        existingDb( true, false, "1.1.0-beta-02" );
        installed( ALPHA, "1.1.0-beta-01", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, true );
        assertFalse( _filter.include( UPDATE_EQUAL ) );
    }

    @Test
    public void themesReadTheirOwnLastRunScriptTypeKey( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( THEME, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_UPDATE, false );
        assertTrue( _filter.include( THEME_UPDATE_EQUAL ), "the theme key core.themes.status.<theme>.lastRunScriptType is read" );

        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( THEME, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, true );
        assertTrue( _filter.include( THEME_UPDATE_EQUAL ) );

        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( THEME, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, false );
        assertFalse( _filter.include( THEME_UPDATE_EQUAL ) );
    }

    @Test
    public void themesCreatedOnAnEmptyDatabaseAreSynced( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        assertTrue( _filter.include( THEME_CREATE ) );
        assertTrue( _syncFilter.include( THEME_UPDATE_EQUAL ) );
        LiquibaseContextFixture.closeAfterSync( );
        assertEquals( "true", LiquibaseContextFixture.DATASTORE.get( THEME + "upgradesSynced" ) );
        assertEquals( "1.1.0-SNAPSHOT", LiquibaseContextFixture.DATASTORE.get( "core.theme.status.mytheme.version" ) );
    }

    /** the four takeover cases, first liquibase run (neverRan) or migration mode */
    private void takeover( boolean neverRan, boolean migrationMode )
    {
        // a v7 database : no version stored (the core included) : nothing synchronized, as in 2.0.2
        LiquibaseContextFixture.reset( neverRan, false, true, true, false, migrationMode );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        PluginMeta.getPluginsMeta( ).put( "core", "8.1.0-SNAPSHOT" );
        assertFalse( _filter.include( CREATE ) );
        assertFalse( _filter.include( UPDATE_LOWER ) );
        assertFalse( _filter.include( "sql/upgrade/update_db_lutece_core-7.9.9-8.0.0.sql" ) );
        assertFalse( _syncFilter.include( UPDATE_LOWER ), "v7 database : the takeover must be able to run the upgrades" );
        assertFalse( _syncFilter.include( UPDATE_EQUAL ) );
        assertFalse( _syncFilter.include( "sql/upgrade/update_db_lutece_core-7.9.9-8.0.0.sql" ), "the core v7 -> v8 upgrade stays runnable" );

        // a stored version equal to the declared one (a v8 database, the procedure for existing databases) : everything up to it
        LiquibaseContextFixture.reset( neverRan, false, true, true, false, migrationMode );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.1.0-SNAPSHOT", null, false );
        assertFalse( _filter.include( UPDATE_LOWER ) );
        assertTrue( _syncFilter.include( UPDATE_LOWER ) );
        assertTrue( _syncFilter.include( UPDATE_EQUAL ) );
        assertFalse( _syncFilter.include( UPDATE_ABOVE ) );
        LiquibaseContextFixture.closeAfterSync( );
        assertEquals( "true", LiquibaseContextFixture.DATASTORE.get( ALPHA + "upgradesSynced" ) );

        // a lower stored version (a v7 database brought under plugin-liquibase 1.x) : only up to it, no upgradesSynced
        LiquibaseContextFixture.reset( neverRan, false, true, true, false, migrationMode );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.0.0", null, false );
        assertFalse( _filter.include( UPDATE_LOWER ) );
        assertTrue( _syncFilter.include( UPDATE_LOWER ), "0.9.0-1.0.0 : held by the 1.0.0 schema" );
        assertFalse( _syncFilter.include( UPDATE_EQUAL ), "1.0.0-1.1.0 : not held, left runnable" );
        LiquibaseContextFixture.closeAfterSync( );
        assertNull( LiquibaseContextFixture.DATASTORE.get( ALPHA + "upgradesSynced" ) );
        assertEquals( "1.1.0-SNAPSHOT", LiquibaseContextFixture.DATASTORE.get( ALPHA + "version" ), "the declared version is recorded, as before" );
    }

    @Test
    public void firstLiquibaseRunOnAnExistingDatabaseSyncsOnlyUpToTheStoredVersion( )
    {
        takeover( true, false );
    }

    @Test
    public void migrationModeSyncsOnlyUpToTheStoredVersion( )
    {
        takeover( false, true );
    }

    @Test
    public void migrationModeWarnTellsWhetherThisStartOrAPreviousOneRecordedTheVersion( )
    {
        // a start in migration mode on a v7 database : alpha had no version, the end of the run records the declared one
        LiquibaseContextFixture.reset( false, false, false, false, false, true );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        assertFalse( _filter.include( UPDATE_LOWER ) );
        LiquibaseContextFixture.close( );
        assertEquals( "1.1.0-SNAPSHOT", LiquibaseContextFixture.DATASTORE.get( ALPHA + "migrationModeVersion" ) );

        // the initialization of the application failed after the runner (a plugin that cannot load on the v7 schema) : the core runs
        // it again in the same start, and the runner with it
        try ( LogCapture log = new LogCapture( ) )
        {
            LiquibaseContextFixture.rerun( false, false, false, false, false, true );
            assertFalse( _filter.include( UPDATE_LOWER ) );
            assertFalse( _syncFilter.include( UPDATE_LOWER ), "still nothing recorded as executed" );
            assertTrue( log.text( ).contains( "the version 1.1.0-SNAPSHOT of alpha was recorded in migration mode by an earlier run of this start" ),
                    log.text( ) );
            assertFalse( log.text( ).contains( "previous start" ), log.text( ) );
        }

        // the next start of the application, still in migration mode
        try ( LogCapture log = new LogCapture( ) )
        {
            LiquibaseContextFixture.newStart( false, false, false, false, false, true );
            assertFalse( _filter.include( UPDATE_LOWER ) );
            assertFalse( _syncFilter.include( UPDATE_LOWER ) );
            assertTrue( log.text( ).contains( "the version 1.1.0-SNAPSHOT of alpha was recorded by a previous start in migration mode" ), log.text( ) );
            assertTrue( log.text( ).contains( ALPHA + "migrationModeVersion before the next start" ), log.text( ) );
        }
    }

    @Test
    public void undeclaredComponentIsNeitherIncludedNorSynced( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        assertFalse( _filter.include( CREATE ), "alpha is not declared (liquibase.safeRun=false here)" );
        assertFalse( _syncFilter.include( UPDATE_EQUAL ) );
    }

    @Test
    public void prerunScriptsAreLeftToThePreliminaryChangelog( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        assertFalse( _filter.include( PRERUN ) );
        assertTrue( _filter.include( CREATE ) );
        assertFalse( _syncFilter.include( PRERUN ) );
    }

    @Test
    public void componentWithoutCreateScriptOnAnEmptyDatabaseIsSynced( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        assertFalse( _filter.include( UPDATE_EQUAL ) );
        assertTrue( _syncFilter.include( UPDATE_EQUAL ), "its version is stored at the end of the run : its upgrades are recorded" );
    }

    @Test
    public void componentWithoutStoredVersionIsSyncedEvenWithoutCreateScript( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        assertFalse( _filter.include( UPDATE_EQUAL ) );
        assertTrue( _syncFilter.include( UPDATE_EQUAL ) );
        assertFalse( _syncFilter.include( OTHER_UPDATE ), "beta has no file in this run" );
    }

    @Test
    public void coreWithoutStoredVersionIsSynced( )
    {
        // a run stopped before storing the versions : the absent core version reads as Integer.MAX_VALUE
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        PluginMeta.getPluginsMeta( ).put( "core", "8.0.1-SNAPSHOT" );
        assertTrue( _filter.include( "sql/create_db_lutece_core.sql" ), "liquibase runs the changesets the stopped installation did not reach" );
        assertTrue( _filter.include( "sql/init_db_lutece_core.sql" ) );
        assertFalse( _filter.include( "sql/upgrade/update_db_lutece_core-8.0.0-8.0.1.sql" ) );
        assertTrue( _syncFilter.include( "sql/upgrade/update_db_lutece_core-8.0.0-8.0.1.sql" ) );
    }

    @Test
    public void takenOverCoreWithoutStoredVersionIsNotSynced( )
    {
        // a v7 database whose first v8 run stopped once liquibase created its tables : no core create script recorded
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        LiquibaseContextFixture.coreCreatedByLiquibase( false );
        PluginMeta.getPluginsMeta( ).put( "core", "8.1.0-SNAPSHOT" );
        assertFalse( _filter.include( "sql/create_db_lutece_core.sql" ), "the create script would drop the tables of the v7 database" );
        assertFalse( _filter.include( "sql/upgrade/update_db_lutece_core-7.9.9-8.0.0.sql" ) );
        assertFalse( _syncFilter.include( "sql/upgrade/update_db_lutece_core-7.9.9-8.0.0.sql" ), "the takeover must still run it" );
        assertTrue( _filter.include( CREATE ), "a plugin without version is still a new plugin" );
        assertTrue( _syncFilter.include( UPDATE_EQUAL ) );
    }

    @Test
    public void scriptOfTheInstalledSnapshotRefusedBeforeSyncIsRecorded( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.1.0-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, false );
        assertFalse( _filter.include( UPDATE_EQUAL ) );
        assertFalse( _filter.include( UPDATE_LOWER ), "a lower target is not refused, simply not concerned" );
        assertEquals( 1, LiquibaseContextFixture.refused( ).size( ) );
    }

    @Test
    public void unparsableDeclaredVersionStopsWithAClearError( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-beta-03-SNAPSHOT" );
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows( IllegalStateException.class, ( ) -> _filter.include( CREATE ) );
        assertTrue( e.getMessage( ).contains( "'1.1.0-beta-03-SNAPSHOT'" ) && e.getMessage( ).contains( "alpha" ), e.getMessage( ) );
    }

    @Test
    public void unparsableInstalledVersionStopsWithAClearError( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.1.0-beta-03-SNAPSHOT", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE, false );
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows( IllegalStateException.class, ( ) -> _filter.include( UPDATE_EQUAL ) );
        assertTrue( e.getMessage( ).contains( "installed version '1.1.0-beta-03-SNAPSHOT' of alpha" ), e.getMessage( ) );
    }

    @Test
    public void versionKeysAreWrittenLast( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        PluginMeta.getPluginsMeta( ).put( "beta", "1.1.0-SNAPSHOT" );
        assertTrue( _filter.include( CREATE ) );
        assertTrue( _filter.include( "sql/plugins/beta/plugin/create_db_beta.sql" ) );
        LiquibaseContextFixture.closeAfterSync( );
        java.util.List<String> writes = LiquibaseContextFixture.WRITES;
        int firstVersion = writes.indexOf( writes.stream( ).filter( k -> k.endsWith( ".version" ) ).findFirst( ).get( ) );
        assertTrue( writes.subList( 0, firstVersion ).stream( ).noneMatch( k -> k.endsWith( ".version" ) ) );
        assertTrue( writes.subList( firstVersion, writes.size( ) ).stream( ).allMatch( k -> k.endsWith( ".version" ) ), "version keys last : " + writes );
        assertEquals( 6, writes.size( ) );
    }

    @Test
    public void undeclaredComponentAbortsUnderTheDefaultSafeRun( )
    {
        LiquibaseContextFixture.reset( false, true, true, true, false, false, true );
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows( IllegalStateException.class, ( ) -> _filter.include( CREATE ) );
        assertTrue( e.getMessage( ).contains( "safeRun=true" ), e.getMessage( ) );
        PluginMeta.getPluginsMeta( ).put( "alpha", "1.1.0-SNAPSHOT" );
        assertTrue( _filter.include( CREATE ), "a declared component is unaffected" );
        assertTrue( _syncFilter.include( UPDATE_EQUAL ) );
    }

    private static final String BLOG_UPDATE = "sql/plugins/blog/upgrade/update_db_blog_4.0.1-4.0.2.sql";

    @Test
    public void freshInstallReportsAnUpgradeScriptAboveTheDeclaredVersion( )
    {
        // LUT-33751 : plugin-blog 4.0.1-beta-02 shipped update_db_blog_4.0.1-4.0.2.sql
        LiquibaseContextFixture.reset( false, true, false, false, false, false );
        PluginMeta.getPluginsMeta( ).put( "blog", "4.0.1-beta-02" );
        assertFalse( _filter.include( BLOG_UPDATE ), "an empty database runs only create and init scripts : unchanged" );
        assertEquals( java.util.List.of( BLOG_UPDATE ), LiquibaseContextFixture.aboveDeclared( ) );
    }

    @Test
    public void existingDatabaseReportsAndStillIncludesAnUpgradeScriptAboveTheDeclaredVersion( )
    {
        LiquibaseContextFixture.reset( false, false, false, false, false, false );
        PluginMeta.getPluginsMeta( ).put( "blog", "4.0.1-beta-02" );
        LiquibaseContextFixture.DATASTORE.put( "core.plugins.status.blog.version", "4.0.1-beta-02" );
        assertTrue( _filter.include( BLOG_UPDATE ), "target above the installed version : included, as before" );
        assertEquals( java.util.List.of( BLOG_UPDATE ), LiquibaseContextFixture.aboveDeclared( ) );
    }

    @Test
    public void upgradeScriptsUpToTheDeclaredVersionAreNotReported( )
    {
        existingDb( true, true, "1.1.0-SNAPSHOT" );
        installed( ALPHA, "1.0.0", LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_UPDATE, true );
        assertTrue( _filter.include( UPDATE_EQUAL ) );
        assertFalse( _filter.include( UPDATE_LOWER ) );
        assertFalse( _filter.include( CREATE ) );
        assertTrue( LiquibaseContextFixture.aboveDeclared( ).isEmpty( ), "targets lower than or equal to the declared version" );
        assertTrue( _filter.include( UPDATE_ABOVE ), "target above the installed version : included, as before" );
        assertEquals( java.util.List.of( UPDATE_ABOVE ), LiquibaseContextFixture.aboveDeclared( ) );
    }
}
