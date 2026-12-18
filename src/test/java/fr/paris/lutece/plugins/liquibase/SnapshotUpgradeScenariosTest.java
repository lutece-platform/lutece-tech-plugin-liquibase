package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Startup scenarios of snapshot, unstable and release versions, run with the real liquibase on a real database, one JVM per
 * application startup (see {@link ScenarioRunner}).
 *
 * Every changeset of the fixtures logs its execution in the lq_log table : a changeset recorded in DATABASECHANGELOG without
 * a log row was marked as executed by the changelog sync, not run.
 *
 * System properties :
 * <ul>
 * <li>lqtest.db : hsqldb (default, an HSQLDB server per scenario), mariadb or postgresql</li>
 * <li>lqtest.admin.url, lqtest.admin.user, lqtest.admin.password : server of the mariadb or postgresql target, where a database
 * is created per scenario (e.g. jdbc:mariadb://127.0.0.1:3399/ or jdbc:postgresql://127.0.0.1:5499/postgres)</li>
 * <li>lqtest.variant : after (default, with assertions) or before (record only, to run on the code without the fix)</li>
 * <li>lqtest.extra.cp : classpath added to the startup JVMs (the postgresql driver)</li>
 * <li>lqtest.before.classes : classes of develop before LUT-35933 for the starts "with 2.0.2" ; without it, the current code runs and
 * the state 2.0.2 leaves is restored after the start</li>
 * </ul>
 * The report goes to target/lqtest/&lt;db&gt;-&lt;variant&gt;/report.md.
 *
 * Opt-in (about 70 JVM startups) : mvn test -Dtest=SnapshotUpgradeScenariosTest -Dlqtest.db=hsqldb ; add
 * -Djunit.jupiter.execution.parallel.enabled=true -Djunit.jupiter.execution.parallel.mode.default=concurrent to run the
 * scenarios concurrently.
 */
@EnabledIfSystemProperty( named = "lqtest.db", matches = ".+" )
@TestMethodOrder( MethodOrderer.MethodName.class )
public class SnapshotUpgradeScenariosTest
{
    private static final String DB = System.getProperty( "lqtest.db", "hsqldb" );
    private static final String VARIANT = System.getProperty( "lqtest.variant", "after" );
    private static final boolean AFTER = "after".equals( VARIANT );
    private static final Path ROOT = Paths.get( "target", "lqtest", DB + "-" + VARIANT ).toAbsolutePath( );
    private static final Map<String, StringBuilder> REPORT = new java.util.concurrent.ConcurrentSkipListMap<>( );

    // fixture paths
    private static final String CORE_CREATE = "sql/create_db_lutece_core.sql";
    private static final String CORE_UP = "sql/upgrade/update_db_lutece_core-7.0.0-8.0.0.sql";
    private static final String ALPHA_CREATE = "sql/plugins/alpha/plugin/create_db_alpha.sql";
    private static final String ALPHA_UP_LOWER = "sql/plugins/alpha/upgrade/update_db_alpha-0.9.0-1.0.0.sql";
    private static final String ALPHA_UP_WX = "sql/plugins/alpha/upgrade/update_db_alpha-1.0.0-1.1.0.sql";
    private static final String ALPHA_UP_NEW = "sql/plugins/alpha/upgrade/update_db_alpha-1.0.5-1.1.0.sql";
    private static final String ALPHA_UP_NEW2 = "sql/plugins/alpha/upgrade/update_db_alpha-1.0.6-1.1.0.sql";
    private static final String ALPHA_UP_ABOVE = "sql/plugins/alpha/upgrade/update_db_alpha-1.1.0-1.2.0.sql";
    private static final String ALPHA_PRERUN = "sql/plugins/alpha/plugin/prerun_db_alpha.sql";

    @BeforeAll
    public static void clean( ) throws IOException
    {
        if ( Files.exists( ROOT ) )
        {
            try ( Stream<Path> walk = Files.walk( ROOT ) )
            {
                walk.sorted( Comparator.reverseOrder( ) ).map( Path::toFile ).forEach( File::delete );
            }
        }
        Files.createDirectories( ROOT );
    }

    @AfterAll
    public static void writeReport( ) throws IOException
    {
        StringBuilder all = new StringBuilder( "# Liquibase snapshot scenarios, database " + DB + ", code " + VARIANT + "\n\n" );
        all.append( "Columns : included = kept by the main filter ; executed = changesets run (lq_log) ; synced = recorded in DATABASECHANGELOG "
                + "without running ; skipped = included but already in DATABASECHANGELOG ; datastore = keys changed by the startup "
                + "(prefix core.plugins.status. / core.theme(s).status. removed).\n\n" );
        REPORT.values( ).forEach( all::append );
        Files.write( ROOT.resolve( "report.md" ), all.toString( ).getBytes( StandardCharsets.UTF_8 ) );
    }

    // ------------------------------------------------------------------ fixtures

    /** A liquibase formatted SQL file, each changeset "id|statement;statement" logging its execution */
    private static String script( String path, String... changesets )
    {
        StringBuilder sql = new StringBuilder( "--liquibase formatted sql\n" );
        for ( String changeset : changesets )
        {
            String [ ] parts = changeset.split( "\\|", 2 );
            sql.append( "--changeset lqtest:" ).append( parts [0] ).append( '\n' );
            for ( String statement : parts [1].split( ";" ) )
            {
                if ( !statement.isBlank( ) )
                {
                    sql.append( statement.trim( ) ).append( statement.trim( ).startsWith( "--" ) ? "\n" : ";\n" );
                }
            }
            sql.append( "INSERT INTO lq_log (script) VALUES ('" ).append( path ).append( '#' ).append( parts [0].split( " " ) [0] ).append( "');\n" );
        }
        return sql.toString( );
    }

    private static final String CORE_CREATE_SQL = script( CORE_CREATE,
            "1|CREATE TABLE core_datastore (entity_key VARCHAR(255) NOT NULL PRIMARY KEY, entity_value VARCHAR(4000));CREATE TABLE lq_log (script VARCHAR(255))" );
    private static final String CORE_UP_SQL = script( CORE_UP, "1|UPDATE core_datastore SET entity_value = entity_value WHERE 1 = 0" );
    /** create script of alpha 1.1.0 : holds the 1.0.0-1.1.0 upgrade (column c2 and its row) */
    private static final String ALPHA_CREATE_X = script( ALPHA_CREATE,
            "1|CREATE TABLE alpha_t (id INT, label VARCHAR(50), c0 INT, c2 INT);INSERT INTO alpha_t (id, label) VALUES (1, 'upgrade-row')" );
    /** create script of alpha 1.0.0 */
    private static final String ALPHA_CREATE_W = script( ALPHA_CREATE, "1|CREATE TABLE alpha_t (id INT, label VARCHAR(50), c0 INT)" );
    /** create script of alpha 1.1.0 NOT up to date with the 1.0.0-1.1.0 upgrade (drift) */
    private static final String ALPHA_CREATE_STALE = script( ALPHA_CREATE, "1|CREATE TABLE alpha_t (id INT, label VARCHAR(50), c0 INT)" );
    private static final String ALPHA_UP_LOWER_SQL = script( ALPHA_UP_LOWER, "1|ALTER TABLE alpha_t ADD c0 INT" );
    /** a data changeset without unique key, then a column added without precondition */
    private static final String ALPHA_UP_WX_SQL = script( ALPHA_UP_WX, "data|INSERT INTO alpha_t (id, label) VALUES (1, 'upgrade-row')",
            "ddl|ALTER TABLE alpha_t ADD c2 INT" );
    private static final String ALPHA_UP_NEW_SQL = script( ALPHA_UP_NEW, "1|ALTER TABLE alpha_t ADD c3 INT" );
    private static final String ALPHA_UP_NEW2_SQL = script( ALPHA_UP_NEW2, "1|ALTER TABLE alpha_t ADD c5 INT" );
    private static final String ALPHA_UP_ABOVE_SQL = script( ALPHA_UP_ABOVE, "1|ALTER TABLE alpha_t ADD c4 INT" );

    // ------------------------------------------------------------------ scenarios

    @Test
    public void s01FreshInstallAtSnapshot( ) throws Exception
    {
        Site site = snapshotSite( "s01", "Fresh install at 1.1.0-SNAPSHOT (create + init), then restart" );
        Start first = site.start( "1 fresh" );
        Start second = site.start( "2 restart" );
        if ( AFTER )
        {
            first.expect( list( CORE_CREATE + "#1", ALPHA_CREATE + "#1" ), list( CORE_UP + "#1", ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) );
            second.expect( list( ), list( ) );
            assertTrue( second.included.contains( ALPHA_UP_WX ), "included, then skipped by DATABASECHANGELOG" );
            assertEquals( "true", second.datastore.get( "core.plugins.status.alpha.upgradesSynced" ) );
            assertEquals( 1, second.rows( "alpha_t" ) );
        }
    }

    @Test
    public void s02NewUpgradeScriptOnTheSameSnapshot( ) throws Exception
    {
        Site site = snapshotSite( "s02", "Database created at 1.1.0-SNAPSHOT, then a new upgrade script 1.0.5-1.1.0 is added (the bench case)" );
        site.start( "1 fresh" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start second = site.start( "2 new script" );
        Start third = site.start( "3 restart" );
        if ( AFTER )
        {
            second.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
            third.expect( list( ), list( ) );
            assertTrue( third.columns( "alpha_t" ).contains( "c3" ) );
        }
    }

    @Test
    public void s03LegacyDatabaseWithoutLastRunScriptType( ) throws Exception
    {
        Site site = snapshotSite( "s03",
                "Database created at 1.1.0-SNAPSHOT by a version without lastRunScriptType nor sync (keys and synced rows removed), then a new script ; "
                        + "then the manual workaround (installed version set back to 1.0.0)" );
        site.start( "1 fresh" );
        site.sql( "DELETE FROM core_datastore WHERE entity_key LIKE 'core.plugins.status.alpha.lastRunScriptType' OR entity_key LIKE '%.upgradesSynced'",
                "DELETE FROM DATABASECHANGELOG WHERE FILENAME LIKE '%upgrade%'" );
        site.note( "state surgery : lastRunScriptType and upgradesSynced removed, upgrade rows removed from DATABASECHANGELOG" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start second = site.start( "2 new script" );
        site.sql( "UPDATE core_datastore SET entity_value = '1.0.0' WHERE entity_key = 'core.plugins.status.alpha.version'" );
        site.note( "workaround : core.plugins.status.alpha.version set to 1.0.0" );
        site.start( "3 workaround" );
        if ( AFTER )
        {
            second.expect( list( ), list( ) );
        }
    }

    @Test
    public void s04ExistingUpdatePathUnchanged( ) throws Exception
    {
        Site site = releaseSite( "s04", "Installed at release 1.0.0, upgraded to 1.1.0-SNAPSHOT (lastRunScriptType=update), then a new script" );
        site.start( "1 fresh 1.0.0" );
        toSnapshot( site );
        Start second = site.start( "2 to 1.1.0-SNAPSHOT" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        Start fourth = site.start( "4 restart" );
        second.expect( list( ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ), list( ) );
        third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        fourth.expect( list( ), list( ) );
    }

    @Test
    public void s05UpgradeFromReleaseToSnapshot( ) throws Exception
    {
        Site site = releaseSite( "s05", "Upgrade from release 1.0.0 to 1.1.0-SNAPSHOT with two 1.1.0 upgrade scripts" );
        Start first = site.start( "1 fresh 1.0.0" );
        toSnapshot( site );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start second = site.start( "2 to 1.1.0-SNAPSHOT" );
        Start third = site.start( "3 restart" );
        if ( AFTER )
        {
            first.expect( list( CORE_CREATE + "#1", ALPHA_CREATE + "#1" ), list( CORE_UP + "#1", ALPHA_UP_LOWER + "#1" ) );
        }
        second.expect( list( ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl", ALPHA_UP_NEW + "#1" ), list( ) );
        third.expect( list( ), list( ) );
        assertEquals( 1, third.rows( "alpha_t" ) );
    }

    @Test
    public void s06SnapshotToRelease( ) throws Exception
    {
        Site site = snapshotSite( "s06", "1.1.0-SNAPSHOT to release 1.1.0 with a script added between the builds, then a script added to the installed release" );
        site.start( "1 fresh SNAPSHOT" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        site.declare( "alpha", "1.1.0" );
        Start second = site.start( "2 first start of the release" );
        Start third = site.start( "3 restart" );
        site.file( ALPHA_UP_NEW2, ALPHA_UP_NEW2_SQL );
        Start fourth = site.start( "4 script added to the release" );
        if ( AFTER )
        {
            second.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
        third.expect( list( ), list( ) );
        fourth.expect( list( ), list( ) );
    }

    @Test
    public void s07SnapshotsNotAccepted( ) throws Exception
    {
        Site site = snapshotSite( "s07", "As s02 with liquibase.accept.snapshot.versions=false and liquibase.accept.unstable.versions=false" );
        site.prop( "liquibase.accept.snapshot.versions", "false" );
        site.prop( "liquibase.accept.unstable.versions", "false" );
        site.start( "1 fresh" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start second = site.start( "2 new script" );
        Start third = site.start( "3 restart" );
        second.expect( list( ), list( ) );
        third.expect( list( ), list( ) );
    }

    @Test
    public void s08UnstableVersions( ) throws Exception
    {
        Site site = snapshotSite( "s08", "Fresh install at 1.1.0-beta-01 (accept.snapshot=false, accept.unstable=true), new script, then 1.1.0-beta-02 with another script" );
        site.prop( "liquibase.accept.snapshot.versions", "false" );
        site.declare( "alpha", "1.1.0-beta-01" );
        site.start( "1 fresh beta-01" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start second = site.start( "2 new script" );
        site.file( ALPHA_UP_NEW2, ALPHA_UP_NEW2_SQL );
        site.declare( "alpha", "1.1.0-beta-02" );
        Start third = site.start( "3 beta-02 + script" );
        Start fourth = site.start( "4 restart" );

        Site refused = snapshotSite( "s08b", "Same with accept.unstable=false" );
        refused.prop( "liquibase.accept.snapshot.versions", "false" );
        refused.prop( "liquibase.accept.unstable.versions", "false" );
        refused.declare( "alpha", "1.1.0-beta-01" );
        refused.start( "1 fresh beta-01" );
        refused.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start refusedSecond = refused.start( "2 new script" );
        if ( AFTER )
        {
            second.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
            third.expect( list( ALPHA_UP_NEW2 + "#1" ), list( ) );
        }
        fourth.expect( list( ), list( ) );
        refusedSecond.expect( list( ), list( ) );
    }

    @Test
    public void s09FirstLiquibaseRunOnAV7Database( ) throws Exception
    {
        Site site = snapshotSite( "s09", "V7 migration : tables already there at 1.1.0, no DATABASECHANGELOG ; restart ; then a new script" );
        v7Tables( site );
        Start first = site.start( "1 first liquibase run" );
        Start second = site.start( "2 restart" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        first.expectExecuted( list( ) );
        second.expectExecuted( list( ) );
        if ( AFTER )
        {
            // no version stored (a v7 database) : nothing synchronized, as in 2.0.2 (takeover fix) ; the new script stays refused
            first.expect( list( ), list( ) );
            third.expect( list( ), list( ) );
            assertTrue( third.refused.contains( ALPHA_UP_NEW ) );
        }
    }

    @Test
    public void s09bFirstLiquibaseRunWithStoredVersions( ) throws Exception
    {
        Site site = snapshotSite( "s09b", "Database without DATABASECHANGELOG whose datastore records the declared versions (core 8.0.0, alpha 1.1.0-SNAPSHOT) ; "
                + "restart ; then a new script" );
        v7Tables( site );
        site.sql( "INSERT INTO core_datastore (entity_key, entity_value) VALUES ('core.plugins.status.core.version', '8.0.0')",
                "INSERT INTO core_datastore (entity_key, entity_value) VALUES ('core.plugins.status.alpha.version', '1.1.0-SNAPSHOT')" );
        site.note( "versions stored : core 8.0.0, alpha 1.1.0-SNAPSHOT" );
        Start first = site.start( "1 first liquibase run" );
        Start second = site.start( "2 restart" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        first.expectExecuted( list( ) );
        second.expectExecuted( list( ) );
        if ( AFTER )
        {
            first.expect( list( ), list( CORE_UP + "#1", ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) );
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    @Test
    public void s10MigrationMode( ) throws Exception
    {
        Site site = snapshotSite( "s10", "Migration mode on a V7 database at 1.1.0, then migration mode off and a new script" );
        v7Tables( site );
        site.prop( "liquibase.migration.mode", "true" );
        Start first = site.start( "1 migration mode" );
        site.prop( "liquibase.migration.mode", "false" );
        Start second = site.start( "2 restart" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        first.expectExecuted( list( ) );
        second.expectExecuted( list( ) );
        if ( AFTER )
        {
            // no version stored (a v7 database) : nothing synchronized, as in 2.0.2 (takeover fix) ; the new script stays refused
            first.expect( list( ), list( ) );
            third.expect( list( ), list( ) );
            assertTrue( third.refused.contains( ALPHA_UP_NEW ) );
        }
    }

    @Test
    public void s11DryRun( ) throws Exception
    {
        Site site = snapshotSite( "s11", "Dry run of a fresh install ; then a real install, a new script and a dry run, then a real start" );
        site.prop( "liquibase.dryrun", "true" );
        Start first = site.start( "1 dry run fresh" );
        String firstOutput = first.dryRunOutput( );
        site.prop( "liquibase.dryrun", "false" );
        site.start( "2 real fresh" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        site.prop( "liquibase.dryrun", "true" );
        Start third = site.start( "3 dry run new script" );
        String thirdOutput = third.dryRunOutput( );
        site.prop( "liquibase.dryrun", "false" );
        Start fourth = site.start( "4 real new script" );
        first.expectExecuted( list( ) );
        assertTrue( first.datastoreChanges.isEmpty( ), "nothing written to the datastore" );
        third.expectExecuted( list( ) );
        assertFalse( third.columns( "alpha_t" ).contains( "c3" ) );
        if ( AFTER )
        {
            assertTrue( firstOutput.contains( "update_db_alpha-1.0.0-1.1.0.sql" ), "the sync goes to the dry run output" );
            assertEquals( 1, firstOutput.toUpperCase( Locale.ROOT ).split( "CREATE TABLE \\S*DATABASECHANGELOG \\(", -1 ).length - 1, "created once" );
            assertEquals( 1, firstOutput.toUpperCase( Locale.ROOT ).split( "CREATE TABLE \\S*DATABASECHANGELOGLOCK \\(", -1 ).length - 1, "created once" );
            assertTrue( thirdOutput.toLowerCase( Locale.ROOT ).contains( "add c3" ) );
            fourth.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    @Test
    public void s12aConcurrentReplicas( ) throws Exception
    {
        Site site = snapshotSite( "s12a", "Two replicas starting at the same time on an empty database, then a restart and a new script" );
        List<Start> replicas = site.concurrentStarts( "1 replica" );
        Start second = site.start( "2 restart" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        assertEquals( 1, second.count( "lq_log", "script = '" + ALPHA_CREATE + "#1'" ), "create run once" );
        assertEquals( 1, second.count( "DATABASECHANGELOG", "FILENAME = '" + ALPHA_CREATE + "'" ) );
        if ( AFTER )
        {
            // a replica may die on the creation of DATABASECHANGELOG, done by liquibase before it takes its lock (a race that
            // exists without the fix) : it then restarts like a failed pod ; the other one completes the creation and the sync
            assertTrue( replicas.stream( ).anyMatch( r -> r.error == null ), "one replica completes" );
            replicas.stream( ).filter( r -> r.error != null )
                    .forEach( r -> assertTrue( r.error.toUpperCase( Locale.ROOT ).contains( "DATABASECHANGELOG" ), "only the known race : " + r.error ) );
            assertEquals( 2, second.count( "DATABASECHANGELOG", "FILENAME = '" + ALPHA_UP_WX + "'" ), "synced once" );
            assertEquals( "true", second.datastore.get( "core.plugins.status.alpha.upgradesSynced" ) );
            second.expect( list( ), list( ) );
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    @Test
    public void s12bCrashBetweenUpdateAndSync( ) throws Exception
    {
        Site site = snapshotSite( "s12b", "Startup killed after the main update, before the sync and the datastore update ; restart ; new script" );
        site.crashAfterUpdate( "1 killed after update" );
        Start second = site.start( "2 restart" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        second.expectExecuted( list( ) );
        if ( AFTER )
        {
            // the core too : its version is absent after the interrupted run
            second.expect( list( ), list( CORE_UP + "#1", ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) );
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    @Test
    public void s13TargetAboveTheDeclaredVersion( ) throws Exception
    {
        Site site = snapshotSite( "s13", "LUT-33751 : upgrade script 1.1.0-1.2.0 while 1.1.0-SNAPSHOT is declared" );
        site.file( ALPHA_UP_ABOVE, ALPHA_UP_ABOVE_SQL );
        Start first = site.start( "1 fresh" );
        Start second = site.start( "2 restart" );
        Start third = site.start( "3 restart" );
        assertFalse( first.synced.contains( ALPHA_UP_ABOVE + "#1" ) );
        second.expect( list( ALPHA_UP_ABOVE + "#1" ), list( ) );
        third.expect( list( ), list( ) );
    }

    @Test
    public void s14PrerunScripts( ) throws Exception
    {
        Site site = snapshotSite( "s14", "A prerun_db script (guarded changeset p1), then a changeset p2 appended to it" );
        site.file( ALPHA_PRERUN, prerun( "p1" ) );
        Start first = site.start( "1 fresh" );
        site.file( ALPHA_PRERUN, prerun( "p1", "p2" ) );
        Start second = site.start( "2 prerun p2" );
        Start third = site.start( "3 restart" );
        assertFalse( first.syncCandidates.contains( ALPHA_PRERUN ) );
        assertFalse( first.included.contains( ALPHA_PRERUN ) );
        assertTrue( first.dbclNew.contains( ALPHA_PRERUN + "#p1 MARK_RAN" ) );
        second.expect( list( ALPHA_PRERUN + "#p2" ), list( ) );
        third.expect( list( ), list( ) );
    }

    private static String prerun( String... ids )
    {
        StringBuilder sql = new StringBuilder( "--liquibase formatted sql\n" );
        for ( String id : ids )
        {
            sql.append( "--changeset lqtest:" ).append( id ).append( "\n--preconditions onFail:MARK_RAN onError:MARK_RAN\n" )
                    .append( "--precondition-sql-check expectedResult:0 SELECT COUNT(*) FROM core_datastore WHERE entity_key = 'none'\n" )
                    .append( "INSERT INTO lq_log (script) VALUES ('" ).append( ALPHA_PRERUN ).append( '#' ).append( id ).append( "');\n" );
        }
        return sql.toString( );
    }

    @Test
    public void s15aChecksumOfAnEditedSyncedChangeset( ) throws Exception
    {
        Site site = snapshotSite( "s15a", "Fresh install at 1.1.0-SNAPSHOT, then the body of changeset 'data' of 1.0.0-1.1.0 edited in place" );
        site.start( "1 fresh" );
        site.file( ALPHA_UP_WX, ALPHA_UP_WX_SQL.replace( "'upgrade-row'", "'edited-row'" ) );
        Start second = site.start( "2 edited in place" );
        if ( AFTER )
        {
            assertTrue( second.error != null && second.error.contains( "check sum" ), "validation fails : " + second.error );
        }
    }

    @Test
    public void s15bChangesetAppendedToASyncedFile( ) throws Exception
    {
        Site site = snapshotSite( "s15b", "Fresh install at 1.1.0-SNAPSHOT, then a changeset 'more' appended to 1.0.0-1.1.0 (the rule : add, never edit)" );
        site.start( "1 fresh" );
        site.file( ALPHA_UP_WX, script( ALPHA_UP_WX, "data|INSERT INTO alpha_t (id, label) VALUES (1, 'upgrade-row')", "ddl|ALTER TABLE alpha_t ADD c2 INT",
                "more|ALTER TABLE alpha_t ADD c6 INT" ) );
        Start second = site.start( "2 changeset appended" );
        Start third = site.start( "3 restart" );
        if ( AFTER )
        {
            second.expect( list( ALPHA_UP_WX + "#more" ), list( ) );
        }
        third.expect( list( ), list( ) );
    }

    @Test
    public void s15cChecksumOnTheUpdatePath( ) throws Exception
    {
        Site site = releaseSite( "s15c", "Existing behaviour : 1.0.0 to 1.1.0-SNAPSHOT (update path), then the executed changeset 'ddl' edited in place" );
        site.start( "1 fresh 1.0.0" );
        toSnapshot( site );
        site.start( "2 to 1.1.0-SNAPSHOT" );
        site.file( ALPHA_UP_WX, ALPHA_UP_WX_SQL.replace( "ADD c2 INT", "ADD c2 BIGINT" ) );
        Start third = site.start( "3 edited in place" );
        assertTrue( third.error != null && third.error.contains( "check sum" ), "validation fails : " + third.error );
    }

    @Test
    public void s16OptionOneReplay( ) throws Exception
    {
        Site site = snapshotSite( "s16",
                "What option 1 (no lastRunScriptType guard, no sync) does : fresh install at 1.1.0-SNAPSHOT, then lastRunScriptType forced to update, "
                        + "upgradesSynced and synced rows removed" );
        site.start( "1 fresh" );
        site.sql( "UPDATE core_datastore SET entity_value = 'update' WHERE entity_key = 'core.plugins.status.alpha.lastRunScriptType'",
                "DELETE FROM core_datastore WHERE entity_key LIKE '%.upgradesSynced'", "DELETE FROM DATABASECHANGELOG WHERE FILENAME LIKE '%upgrade%'" );
        site.note( "state surgery : lastRunScriptType=update, no upgradesSynced, no synced row = what option 1 sees" );
        Start second = site.start( "2 restart (option 1)" );
        assertTrue( second.error != null, "the column added without precondition fails" );
        assertEquals( 2, second.rows( "alpha_t" ), "the data changeset ran a second time" );
    }

    @Test
    public void s17aThemeFreshInstall( ) throws Exception
    {
        Site site = themeSite( "s17a", "Theme mytheme installed at 1.1.0-SNAPSHOT, then a new theme script" );
        site.prop( "themes.mytheme.version", "1.1.0-SNAPSHOT" );
        site.file( THEME_CREATE, THEME_CREATE_X );
        site.file( THEME_UP_WX, THEME_UP_WX_SQL );
        Start first = site.start( "1 fresh" );
        site.file( THEME_UP_NEW, THEME_UP_NEW_SQL );
        Start second = site.start( "2 new script" );
        if ( AFTER )
        {
            first.expect( list( CORE_CREATE + "#1", THEME_CREATE + "#1" ), list( CORE_UP + "#1", THEME_UP_WX + "#1" ) );
            assertEquals( "true", first.datastore.get( "core.themes.status.mytheme.upgradesSynced" ) );
            second.expect( list( THEME_UP_NEW + "#1" ), list( ) );
        }
    }

    @Test
    public void s17bThemeUpdatePath( ) throws Exception
    {
        Site site = themeSite( "s17b", "Theme mytheme 1.0.0 upgraded to 1.1.0-SNAPSHOT (theme lastRunScriptType=update), then a new theme script" );
        site.prop( "themes.mytheme.version", "1.0.0" );
        site.file( THEME_CREATE, script( THEME_CREATE, "1|CREATE TABLE theme_t (id INT)" ) );
        site.start( "1 fresh 1.0.0" );
        site.prop( "themes.mytheme.version", "1.1.0-SNAPSHOT" );
        site.file( THEME_CREATE, THEME_CREATE_X );
        site.file( THEME_UP_WX, THEME_UP_WX_SQL );
        Start second = site.start( "2 to 1.1.0-SNAPSHOT" );
        site.file( THEME_UP_NEW, THEME_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        second.expect( list( THEME_UP_WX + "#1" ), list( ) );
        if ( AFTER )
        {
            third.expect( list( THEME_UP_NEW + "#1" ), list( ) );
        }
    }

    private static final String THEME_CREATE = "sql/themes/mytheme/create_db_mytheme.sql";
    private static final String THEME_UP_WX = "sql/themes/mytheme/upgrade/update_db_mytheme-1.0.0-1.1.0.sql";
    private static final String THEME_UP_NEW = "sql/themes/mytheme/upgrade/update_db_mytheme-1.0.5-1.1.0.sql";
    private static final String THEME_CREATE_X = script( THEME_CREATE, "1|CREATE TABLE theme_t (id INT, t2 INT)" );
    private static final String THEME_UP_WX_SQL = script( THEME_UP_WX, "1|ALTER TABLE theme_t ADD t2 INT" );
    private static final String THEME_UP_NEW_SQL = script( THEME_UP_NEW, "1|ALTER TABLE theme_t ADD t3 INT" );

    @Test
    public void s18SeveralComponentsInOneRun( ) throws Exception
    {
        Site site = new Site( "s18", "One run : alpha created (new plugin), beta upgraded 1.0.0 to 1.1.0-SNAPSHOT, gamma already at 1.1.0-SNAPSHOT gets a new script" );
        site.core( );
        site.declare( "beta", "1.0.0" );
        site.file( "sql/plugins/beta/plugin/create_db_beta.sql", script( "sql/plugins/beta/plugin/create_db_beta.sql", "1|CREATE TABLE beta_t (id INT)" ) );
        site.declare( "gamma", "1.1.0-SNAPSHOT" );
        site.file( "sql/plugins/gamma/plugin/create_db_gamma.sql", script( "sql/plugins/gamma/plugin/create_db_gamma.sql", "1|CREATE TABLE gamma_t (id INT, g2 INT)" ) );
        site.file( "sql/plugins/gamma/upgrade/update_db_gamma-1.0.0-1.1.0.sql",
                script( "sql/plugins/gamma/upgrade/update_db_gamma-1.0.0-1.1.0.sql", "1|ALTER TABLE gamma_t ADD g2 INT" ) );
        site.start( "1 fresh beta 1.0.0 + gamma" );
        site.declare( "alpha", "1.1.0-SNAPSHOT" );
        site.file( ALPHA_CREATE, ALPHA_CREATE_X );
        site.file( ALPHA_UP_LOWER, ALPHA_UP_LOWER_SQL );
        site.file( ALPHA_UP_WX, ALPHA_UP_WX_SQL );
        site.declare( "beta", "1.1.0-SNAPSHOT" );
        site.file( "sql/plugins/beta/upgrade/update_db_beta-1.0.0-1.1.0.sql",
                script( "sql/plugins/beta/upgrade/update_db_beta-1.0.0-1.1.0.sql", "1|ALTER TABLE beta_t ADD b2 INT" ) );
        site.file( "sql/plugins/gamma/upgrade/update_db_gamma-1.0.5-1.1.0.sql",
                script( "sql/plugins/gamma/upgrade/update_db_gamma-1.0.5-1.1.0.sql", "1|ALTER TABLE gamma_t ADD g3 INT" ) );
        Start second = site.start( "2 alpha new, beta upgraded, gamma new script" );
        Start third = site.start( "3 restart" );
        if ( AFTER )
        {
            second.expect(
                    list( ALPHA_CREATE + "#1", "sql/plugins/beta/upgrade/update_db_beta-1.0.0-1.1.0.sql#1",
                            "sql/plugins/gamma/upgrade/update_db_gamma-1.0.5-1.1.0.sql#1" ),
                    list( ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) );
        }
        third.expect( list( ), list( ) );
    }

    @Test
    public void s19CreateScriptNotUpToDate( ) throws Exception
    {
        Site site = snapshotSite( "s19", "Drift : the create script of 1.1.0-SNAPSHOT lacks column c2 that 1.0.0-1.1.0 adds" );
        site.file( ALPHA_CREATE, ALPHA_CREATE_STALE );
        Start first = site.start( "1 fresh" );
        Start second = site.start( "2 restart" );
        assertFalse( second.columns( "alpha_t" ).contains( "c2" ), "the upgrade is never applied" );
        if ( AFTER )
        {
            assertTrue( first.synced.contains( ALPHA_UP_WX + "#ddl" ) );
            second.expect( list( ), list( ) );
        }
    }

    // ------------------------------------------------------------------ scenarios of the review (20-31, 12c)

    @Test
    public void s12cReplicaKilledBetweenSyncAndClose( ) throws Exception
    {
        Site site = snapshotSite( "s12c", "Two replicas on an empty database, the first one killed between the sync and close() ; restart ; new script" );
        List<Start> replicas = site.concurrentStarts( "1 replica", "crashAfterSync", "normal" );
        Start second = site.start( "2 restart" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        assertEquals( 1, second.count( "lq_log", "script = '" + ALPHA_CREATE + "#1'" ), "create run once" );
        if ( AFTER )
        {
            assertTrue( replicas.stream( ).anyMatch( r -> r.error == null ), "one replica completes" );
            assertEquals( 2, second.count( "DATABASECHANGELOG", "FILENAME = '" + ALPHA_UP_WX + "'" ), "synced once" );
            assertEquals( "true", second.datastore.get( "core.plugins.status.alpha.upgradesSynced" ) );
            second.expect( list( ), list( ) );
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    private static final String ALPHA_UP_REWRITE = "sql/plugins/alpha/upgrade/update_db_alpha-1.0.7-1.1.0.sql";

    /** a site whose synced script holds statements the build.properties regexps rewrite (LONG VARCHAR, int(11), datetime) */
    private Site rewriteSite( String name, String title, boolean buildProperties, boolean failOnError ) throws Exception
    {
        Site site = snapshotSite( name, title );
        site.file( ALPHA_UP_REWRITE, script( ALPHA_UP_REWRITE, "1|ALTER TABLE alpha_t ADD c7 LONG VARCHAR", "2|ALTER TABLE alpha_t ADD c8 int(11)",
                "3|ALTER TABLE alpha_t ADD c9 datetime" ) );
        if ( buildProperties )
        {
            try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "lqtest/build.properties" ) )
            {
                site.file( "sql/build.properties", new String( in.readAllBytes( ), StandardCharsets.UTF_8 ) );
            }
        }
        site.prop( "liquibase.failOnError", String.valueOf( failOnError ) );
        return site;
    }

    private void rewriteScenario( Site site, boolean rewritableNewScript ) throws Exception
    {
        Start first = site.start( "1 fresh" );
        Start second = site.start( "2 restart (checksums validated)" );
        site.file( ALPHA_UP_NEW, rewritableNewScript ? script( ALPHA_UP_NEW, "1|ALTER TABLE alpha_t ADD c3 LONG VARCHAR" ) : ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        Start fourth = site.start( "4 restart" );
        if ( AFTER )
        {
            assertTrue( first.synced.contains( ALPHA_UP_REWRITE + "#1" ) );
            second.expect( list( ), list( ) );
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
            fourth.expect( list( ), list( ) );
        }
    }

    @Test
    public void s20aChecksumsWithBuildProperties( ) throws Exception
    {
        rewriteScenario( rewriteSite( "s20a", "sql/build.properties present (SQL rewritten per database) : sync then restart, new rewritten script", true, true ), true );
    }

    @Test
    public void s20bChecksumsWithoutBuildProperties( ) throws Exception
    {
        rewriteScenario( rewriteSite( "s20b", "sql/build.properties absent : sync then restart, new script", false, true ), false );
    }

    @Test
    public void s20cChecksumsWithFailOnErrorForced( ) throws Exception
    {
        rewriteScenario( rewriteSite( "s20c", "sql/build.properties present and liquibase.failOnError=false (failOnError:false added to every changeset)", true, false ), true );
    }

    @Test
    public void s21NewPluginOnAnExistingSnapshotSite( ) throws Exception
    {
        Site site = new Site( "s21", "Existing site (core, beta at 1.1.0-SNAPSHOT), then plugin alpha 1.1.0-SNAPSHOT added ; then a new alpha script" );
        site.core( );
        site.declare( "beta", "1.1.0-SNAPSHOT" );
        site.file( "sql/plugins/beta/plugin/create_db_beta.sql", script( "sql/plugins/beta/plugin/create_db_beta.sql", "1|CREATE TABLE beta_t (id INT, b2 INT)" ) );
        site.file( "sql/plugins/beta/upgrade/update_db_beta-1.0.0-1.1.0.sql",
                script( "sql/plugins/beta/upgrade/update_db_beta-1.0.0-1.1.0.sql", "1|ALTER TABLE beta_t ADD b2 INT" ) );
        site.start( "1 fresh core + beta" );
        site.declare( "alpha", "1.1.0-SNAPSHOT" );
        site.file( ALPHA_CREATE, ALPHA_CREATE_X );
        site.file( ALPHA_UP_LOWER, ALPHA_UP_LOWER_SQL );
        site.file( ALPHA_UP_WX, ALPHA_UP_WX_SQL );
        Start second = site.start( "2 alpha added" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new alpha script" );
        assertTrue( second.dbclNew.stream( ).noneMatch( r -> r.contains( "beta" ) || r.contains( "core" ) ), "the other components are untouched" );
        if ( AFTER )
        {
            second.expect( list( ALPHA_CREATE + "#1" ), list( ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) );
            assertTrue( second.datastoreChanges.keySet( ).containsAll( list( "core.plugins.status.alpha.upgradesSynced", "core.plugins.status.alpha.version" ) ) );
            // beta : only lastRunScriptType=update, its 1.0.0-1.1.0 being included then skipped ; no version, no sync key change
            assertTrue( second.datastoreChanges.keySet( ).stream( ).noneMatch( k -> k.contains( ".beta.version" ) || k.contains( ".beta.upgradesSynced" ) || k.contains( "core.plugins.status.core." ) ) );
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    private static final String DELTA_UP = "sql/plugins/delta/upgrade/update_db_delta-1.0.0-1.1.0.sql";
    private static final String DELTA_UP_NEW = "sql/plugins/delta/upgrade/update_db_delta-1.0.5-1.1.0.sql";
    private static final String EPSILON_INIT = "sql/plugins/epsilon/plugin/init_db_epsilon.sql";
    private static final String EPSILON_UP = "sql/plugins/epsilon/upgrade/update_db_epsilon-1.0.0-1.1.0.sql";
    private static final String EPSILON_UP_NEW = "sql/plugins/epsilon/upgrade/update_db_epsilon-1.0.5-1.1.0.sql";

    @Test
    public void s22ComponentsWithoutCreateScript( ) throws Exception
    {
        Site site = snapshotSite( "s22", "Empty database : delta ships only upgrade scripts, epsilon only an init_ script and an upgrade ; then a new script for each" );
        site.declare( "delta", "1.1.0-SNAPSHOT" );
        site.file( DELTA_UP, script( DELTA_UP, "1|ALTER TABLE alpha_t ADD d1 INT" ) );
        site.declare( "epsilon", "1.1.0-SNAPSHOT" );
        site.file( EPSILON_INIT, script( EPSILON_INIT, "1|UPDATE alpha_t SET label = label WHERE 1 = 0" ) );
        site.file( EPSILON_UP, script( EPSILON_UP, "1|ALTER TABLE alpha_t ADD e1 INT" ) );
        Start first = site.start( "1 fresh" );
        site.file( DELTA_UP_NEW, script( DELTA_UP_NEW, "1|ALTER TABLE alpha_t ADD d3 INT" ) );
        site.file( EPSILON_UP_NEW, script( EPSILON_UP_NEW, "1|ALTER TABLE alpha_t ADD e3 INT" ) );
        Start second = site.start( "2 new scripts" );
        Start third = site.start( "3 restart" );
        assertFalse( first.executed.contains( DELTA_UP + "#1" ), "an upgrade script never runs on an empty database" );
        assertEquals( "1.1.0-SNAPSHOT", first.datastore.get( "core.plugins.status.delta.version" ) );
        if ( AFTER )
        {
            assertTrue( first.synced.containsAll( list( DELTA_UP + "#1", EPSILON_UP + "#1" ) ) );
            second.expect( list( DELTA_UP_NEW + "#1", EPSILON_UP_NEW + "#1" ), list( ) );
        }
        third.expect( list( ), list( ) );
    }

    @Test
    public void s23aRestartAfterAFailureBetweenSyncAndClose( ) throws Exception
    {
        Site site = snapshotSite( "s23a", "Startup killed after the sync, before close() : restart (versions absent), then a new script" );
        Start first = site.crashAfterSync( "1 killed after the sync" );
        Start second = site.start( "2 restart" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        second.expectExecuted( list( ) );
        assertTrue( second.error == null, "restart : " + second.error );
        if ( AFTER )
        {
            assertTrue( first.synced.contains( ALPHA_UP_WX + "#ddl" ) );
            assertTrue( second.dbclNew.isEmpty( ), "no duplicate row : " + second.dbclNew );
            assertEquals( "true", second.datastore.get( "core.plugins.status.alpha.upgradesSynced" ) );
            assertEquals( "true", second.datastore.get( "core.plugins.status.core.upgradesSynced" ), "the core too" );
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    @Test
    public void s23bCreateScriptFailingHalfway( ) throws Exception
    {
        Site site = snapshotSite( "s23b", "Create script whose second changeset fails (startup aborted), fixed, restart ; then a new script" );
        site.file( ALPHA_CREATE, script( ALPHA_CREATE, "1|CREATE TABLE alpha_t (id INT, label VARCHAR(50), c0 INT, c2 INT)",
                "2|INSERT INTO missing_table (id) VALUES (1)" ) );
        Start first = site.start( "1 fresh, create fails" );
        site.file( ALPHA_CREATE, script( ALPHA_CREATE, "1|CREATE TABLE alpha_t (id INT, label VARCHAR(50), c0 INT, c2 INT)",
                "2|INSERT INTO alpha_t (id, label) VALUES (1, 'upgrade-row')" ) );
        Start second = site.start( "2 fixed, restart" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        assertTrue( first.error != null );
        assertTrue( second.error == null, "restart : " + second.error );
        assertEquals( list( ALPHA_CREATE + "#2" ), second.executed, "changeset 1 skipped, changeset 2 run" );
        if ( AFTER )
        {
            assertTrue( second.synced.containsAll( list( CORE_UP + "#1", ALPHA_UP_WX + "#ddl" ) ), "core and alpha synced : " + second.synced );
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    @Test
    public void s24DatabaseCreatedWith202( ) throws Exception
    {
        Site site = snapshotSite( "s24", "Database created at 1.1.0-SNAPSHOT by plugin-liquibase 2.0.2, then the fixed jar, nothing else changed ; then a new script" );
        site.startWith202( "1 fresh (2.0.2)" );
        Start second = site.start( "2 fixed jar" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        second.expect( list( ), list( ) );
        assertTrue( second.dbclNew.isEmpty( ) );
        third.expect( list( ), list( ) );
        if ( AFTER )
        {
            assertTrue( third.refused.contains( ALPHA_UP_NEW ), "refused with a log line" );
            assertTrue( third.log( ).contains( "WARN" ) && third.log( ).contains( "update file(s) of alpha 1.1.0-SNAPSHOT target its installed version" ),
                    "the log explains it, once for the component" );
            assertEquals( 1, third.log( ).split( "target its installed version", -1 ).length - 1, "one line for the component, not one per file" );
        }
    }

    @Test
    public void s25aProductionReleaseInstall( ) throws Exception
    {
        Site site = snapshotSite( "s25a", "Production : accept.snapshot=false, accept.unstable=false, release 1.1.0 installed ; restart" );
        site.prop( "liquibase.accept.snapshot.versions", "false" );
        site.prop( "liquibase.accept.unstable.versions", "false" );
        site.declare( "alpha", "1.1.0" );
        Start first = site.start( "1 fresh 1.1.0" );
        Start second = site.start( "2 restart" );
        first.expectExecuted( list( CORE_CREATE + "#1", ALPHA_CREATE + "#1" ) );
        second.expect( list( ), list( ) );
        assertTrue( second.included.isEmpty( ) );
    }

    @Test
    public void s25bSnapshotFlagTurnedOnLater( ) throws Exception
    {
        Site site = snapshotSite( "s25b", "1.1.0-SNAPSHOT installed with accept.snapshot=false, then the flag turned on ; then a new script" );
        site.prop( "liquibase.accept.snapshot.versions", "false" );
        site.start( "1 fresh, flag off" );
        site.prop( "liquibase.accept.snapshot.versions", "true" );
        Start second = site.start( "2 flag on" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start third = site.start( "3 new script" );
        second.expect( list( ), list( ) );
        assertEquals( 1, second.rows( "alpha_t" ), "nothing replayed" );
        if ( AFTER )
        {
            third.expect( list( ALPHA_UP_NEW + "#1" ), list( ) );
        }
    }

    private static final String ALPHA_UP_MULTI_A = "1|ALTER TABLE alpha_t ADD m1 INT";
    private static final String ALPHA_UP_MULTI_ROC = "roc runOnChange:true|UPDATE alpha_t SET label = label WHERE 1 = 0";
    private static final String ALPHA_UP_MULTI_RA = "ra runAlways:true|UPDATE alpha_t SET label = label WHERE 1 = 0";
    private static final String ALPHA_UP_MULTI_PG = "pg dbms:postgresql|UPDATE alpha_t SET label = label WHERE 1 = 0";
    private static final String ALPHA_UP_MULTI_MY = "my dbms:mariadb,mysql|UPDATE alpha_t SET label = label WHERE 1 = 0";
    private static final String ALPHA_UP_MULTI = "sql/plugins/alpha/upgrade/update_db_alpha-1.0.8-1.1.0.sql";

    @Test
    public void s26SeveralChangesetsAndAttributes( ) throws Exception
    {
        Site site = snapshotSite( "s26", "update 1.0.8-1.1.0 with a plain, a runOnChange, a runAlways and two dbms-restricted changesets : fresh install, restart, "
                + "a changeset appended, the runOnChange body edited" );
        site.file( ALPHA_UP_MULTI, script( ALPHA_UP_MULTI, ALPHA_UP_MULTI_A, ALPHA_UP_MULTI_ROC, ALPHA_UP_MULTI_RA, ALPHA_UP_MULTI_PG, ALPHA_UP_MULTI_MY ) );
        Start first = site.start( "1 fresh" );
        Start second = site.start( "2 restart" );
        site.file( ALPHA_UP_MULTI, script( ALPHA_UP_MULTI, ALPHA_UP_MULTI_A, ALPHA_UP_MULTI_ROC, ALPHA_UP_MULTI_RA, ALPHA_UP_MULTI_PG, ALPHA_UP_MULTI_MY,
                "late|ALTER TABLE alpha_t ADD m2 INT" ) );
        Start third = site.start( "3 changeset appended" );
        site.file( ALPHA_UP_MULTI, script( ALPHA_UP_MULTI, ALPHA_UP_MULTI_A, ALPHA_UP_MULTI_ROC.replace( "1 = 0", "2 = 0" ), ALPHA_UP_MULTI_RA,
                ALPHA_UP_MULTI_PG, ALPHA_UP_MULTI_MY, "late|ALTER TABLE alpha_t ADD m2 INT" ) );
        Start fourth = site.start( "4 runOnChange edited" );
        assertTrue( first.error == null && second.error == null && third.error == null && fourth.error == null );
        if ( AFTER )
        {
            assertTrue( third.executed.contains( ALPHA_UP_MULTI + "#late" ) );
            assertFalse( third.executed.contains( ALPHA_UP_MULTI + "#1" ) );
            assertTrue( fourth.executed.contains( ALPHA_UP_MULTI + "#roc" ), "runOnChange runs again on change" );
        }
    }

    private static final String CORE_UP_801 = "sql/upgrade/update_db_lutece_core-8.0.0-8.0.1.sql";

    @Test
    public void s27CoreAtSnapshot( ) throws Exception
    {
        Site site = new Site( "s27", "Core created at 8.0.1-SNAPSHOT, then a changeset appended to update_db_lutece_core-8.0.0-8.0.1 (the 16/03 comment of LUT-32093)" );
        site.declare( "core", "8.0.1-SNAPSHOT" );
        site.file( CORE_CREATE, CORE_CREATE_SQL );
        site.file( CORE_UP_801, script( CORE_UP_801, "a|UPDATE core_datastore SET entity_value = entity_value WHERE 1 = 0" ) );
        Start first = site.start( "1 fresh" );
        site.file( CORE_UP_801, script( CORE_UP_801, "a|UPDATE core_datastore SET entity_value = entity_value WHERE 1 = 0",
                "b|CREATE TABLE core_new_t (id INT)" ) );
        Start second = site.start( "2 changeset appended" );
        Start third = site.start( "3 restart" );
        if ( AFTER )
        {
            first.expect( list( CORE_CREATE + "#1" ), list( CORE_UP_801 + "#a" ) );
            second.expect( list( CORE_UP_801 + "#b" ), list( ) );
        }
        third.expect( list( ), list( ) );
    }

    @Test
    public void s27bCoreAtSnapshotKilledBeforeClose( ) throws Exception
    {
        Site site = new Site( "s27b", "Core 8.0.1-SNAPSHOT : first startup killed after the update (no version stored), restart, then a changeset appended" );
        site.declare( "core", "8.0.1-SNAPSHOT" );
        site.file( CORE_CREATE, CORE_CREATE_SQL );
        site.file( CORE_UP_801, script( CORE_UP_801, "a|UPDATE core_datastore SET entity_value = entity_value WHERE 1 = 0" ) );
        site.crashAfterUpdate( "1 killed after the update" );
        Start second = site.start( "2 restart" );
        site.file( CORE_UP_801, script( CORE_UP_801, "a|UPDATE core_datastore SET entity_value = entity_value WHERE 1 = 0",
                "b|CREATE TABLE core_new_t (id INT)" ) );
        Start third = site.start( "3 changeset appended" );
        second.expectExecuted( list( ) );
        if ( AFTER )
        {
            second.expect( list( ), list( CORE_UP_801 + "#a" ) );
            assertEquals( "true", second.datastore.get( "core.plugins.status.core.upgradesSynced" ) );
            third.expect( list( CORE_UP_801 + "#b" ), list( ) );
        }
        else
        {
            third.expectExecuted( list( ) );
        }
    }

    private static final String OLD_CREATE = "sql/plugins/oldp/plugin/create_db_oldp.sql";
    private static final String OLD_UP = "sql/plugins/oldp/upgrade/update_db_oldp-1.0.0-1.1.0.sql";
    private static final String NEW_CREATE = "sql/plugins/newp/plugin/create_db_newp.sql";
    private static final String NEW_UP = "sql/plugins/newp/upgrade/update_db_newp-1.0.0-1.1.0.sql";
    private static final String NEW_UP_NEW = "sql/plugins/newp/upgrade/update_db_newp-1.0.5-1.1.0.sql";
    private static final String NEW_PRERUN = "sql/plugins/newp/plugin/prerun_db_newp.sql";

    /** same content whatever the directory, so that the checksums survive the rename */
    private static String labeled( String label, String id, String sql )
    {
        return "--liquibase formatted sql\n--changeset lqtest:" + id + "\n" + sql + ";\nINSERT INTO lq_log (script) VALUES ('" + label + "#" + id + "');\n";
    }

    @Test
    public void s28aRenamedPluginWithPrerun( ) throws Exception
    {
        renamed( "s28a", "REPLACE(FILENAME,'oldp','newp')", "the prerun_db fix-up rewriting directory and file names (README corrected)", true );
    }

    @Test
    public void s28bRenamedPluginWithTheFormerReadmeExample( ) throws Exception
    {
        renamed( "s28b", "REPLACE(FILENAME,'sql/plugins/oldp/','sql/plugins/newp/')", "the former README example (directory only, file names keep oldp)", false );
    }

    private void renamed( String name, String filenameRewrite, String title, boolean complete ) throws Exception
    {
        Site site = new Site( name, "Plugin oldp installed at 1.1.0-SNAPSHOT, renamed newp with " + title + " ; then a new newp script" );
        site.core( );
        site.declare( "oldp", "1.1.0-SNAPSHOT" );
        site.file( OLD_CREATE, labeled( "p-create", "1", "CREATE TABLE oldp_t (id INT, o2 INT)" ) );
        site.file( OLD_UP, labeled( "p-up", "1", "ALTER TABLE oldp_t ADD o2 INT" ) );
        site.start( "1 fresh oldp" );
        site.delete( OLD_CREATE );
        site.delete( OLD_UP );
        site.undeclare( "oldp" );
        site.declare( "newp", "1.1.0-SNAPSHOT" );
        site.file( NEW_CREATE, labeled( "p-create", "1", "CREATE TABLE oldp_t (id INT, o2 INT)" ) );
        site.file( NEW_UP, labeled( "p-up", "1", "ALTER TABLE oldp_t ADD o2 INT" ) );
        site.file( NEW_PRERUN, "--liquibase formatted sql\n--changeset newp:prerun-rename-oldp\n--preconditions onFail:MARK_RAN onError:MARK_RAN\n"
                + "--precondition-sql-check expectedResult:1 SELECT COUNT(DISTINCT 1) FROM DATABASECHANGELOG WHERE FILENAME LIKE 'sql/plugins/oldp/%'\n"
                + "UPDATE core_datastore SET entity_key = REPLACE(entity_key,'core.plugins.status.oldp.','core.plugins.status.newp.') WHERE entity_key LIKE '%core.plugins.status.oldp.%';\n"
                + "UPDATE DATABASECHANGELOG SET FILENAME = " + filenameRewrite + " WHERE FILENAME LIKE 'sql/plugins/oldp/%';\n" );
        Start second = site.start( "2 renamed" );
        site.file( NEW_UP_NEW, labeled( "p-up-new", "1", "ALTER TABLE oldp_t ADD o3 INT" ) );
        Start third = site.start( "3 new newp script" );
        assertEquals( "1.1.0-SNAPSHOT", second.datastore.get( "core.plugins.status.newp.version" ) );
        if ( !complete )
        {
            if ( AFTER )
            {
                // the rows keep update_db_oldp-... : update_db_newp-1.0.0-1.1.0 is unknown to DATABASECHANGELOG and runs again
                assertTrue( second.error != null, "replayed : " + second.executed );
            }
            return;
        }
        assertTrue( second.error == null, "rename : " + second.error );
        second.expectExecuted( list( ) );
        if ( AFTER )
        {
            assertEquals( "true", second.datastore.get( "core.plugins.status.newp.upgradesSynced" ), "migrated by the prefix REPLACE" );
            // the fixtures of this scenario log a label, not their path
            assertTrue( third.error == null, "new script : " + third.error );
            third.expectExecuted( list( "p-up-new#1" ) );
        }
    }

    @Test
    public void s29OlderWarRedeployed( ) throws Exception
    {
        Site site = snapshotSite( "s29", "1.1.0-SNAPSHOT installed + new script run, then the 1.0.0 war redeployed, then the 1.1.0-SNAPSHOT war again" );
        site.start( "1 fresh" );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        site.start( "2 new script" );
        site.declare( "alpha", "1.0.0" );
        site.file( ALPHA_CREATE, ALPHA_CREATE_W );
        site.delete( ALPHA_UP_WX );
        site.delete( ALPHA_UP_NEW );
        Start third = site.start( "3 older war 1.0.0" );
        toSnapshot( site );
        site.file( ALPHA_UP_NEW, ALPHA_UP_NEW_SQL );
        Start fourth = site.start( "4 newer war again" );
        Start fifth = site.start( "5 restart" );
        third.expect( list( ), list( ) );
        assertEquals( "1.0.0", third.datastore.get( "core.plugins.status.alpha.version" ) );
        if ( AFTER )
        {
            fourth.expect( list( ), list( ) );
            assertEquals( 1, fourth.rows( "alpha_t" ) );
            fifth.expect( list( ), list( ) );
        }
    }

    @Test
    public void s30VersionWithBothSuffixes( ) throws Exception
    {
        Site site = snapshotSite( "s30", "alpha declared 1.1.0-beta-03-SNAPSHOT (next to s08) : fresh install, restart" );
        site.declare( "alpha", "1.1.0-beta-03-SNAPSHOT" );
        Start first = site.start( "1 fresh" );
        Start second = site.start( "2 restart" );
        if ( AFTER )
        {
            // the report shows the root cause (the NumberFormatException), the log the message of the startup failure
            assertTrue( first.error != null && first.log( ).contains( "declared version '1.1.0-beta-03-SNAPSHOT' of alpha cannot be parsed" ),
                    "clear error at the first startup : " + first.error );
        }
        else
        {
            assertTrue( second.error != null && second.error.contains( "For input string" ), "raw NumberFormatException at the second startup : " + second.error );
        }
    }

    private static String wxWith( String... extra )
    {
        List<String> changesets = new ArrayList<>( list( "data|INSERT INTO alpha_t (id, label) VALUES (1, 'upgrade-row')", "ddl|ALTER TABLE alpha_t ADD c2 INT" ) );
        changesets.addAll( list( extra ) );
        return script( ALPHA_UP_WX, changesets.toArray( new String [ 0 ] ) );
    }

    @Test
    public void s32aProcedureForExistingDatabases( ) throws Exception
    {
        Site site = snapshotSite( "s32a", "Procedure for a database created by 2.0.2 at 1.1.0-SNAPSHOT : changeset 'more' appended ; a) normal start, "
                + "b) 'more' applied by hand, c) one start in migration mode, d) flag back to false ; then changeset 'more2' appended" );
        site.startWith202( "0 fresh (2.0.2)" );
        site.file( ALPHA_UP_WX, wxWith( "more|ALTER TABLE alpha_t ADD c6 INT" ) );
        Start a = site.start( "a normal start" );
        site.sql( "ALTER TABLE alpha_t ADD c6 INT" );
        site.note( "b : ALTER TABLE alpha_t ADD c6 INT applied by hand (the changeset 'more' the WARN line reports)" );
        site.prop( "liquibase.migration.mode", "true" );
        Start c = site.start( "c migration mode" );
        site.prop( "liquibase.migration.mode", "false" );
        Start d = site.start( "d flag back to false" );
        site.file( ALPHA_UP_WX, wxWith( "more|ALTER TABLE alpha_t ADD c6 INT", "more2|ALTER TABLE alpha_t ADD c7 INT" ) );
        Start e = site.start( "e changeset more2 appended" );
        Start f = site.start( "f restart" );
        a.expect( list( ), list( ) );
        c.expectExecuted( list( ) );
        if ( AFTER )
        {
            assertTrue( a.refused.contains( ALPHA_UP_WX ) );
            assertTrue( c.synced.containsAll( list( ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl", ALPHA_UP_WX + "#more" ) ), "recorded : " + c.synced );
            assertEquals( "true", c.datastore.get( "core.plugins.status.alpha.upgradesSynced" ) );
            d.expect( list( ), list( ) );
            e.expect( list( ALPHA_UP_WX + "#more2" ), list( ) );
            f.expect( list( ), list( ) );
            assertTrue( f.columns( "alpha_t" ).containsAll( list( "c6", "c7" ) ) );
            assertEquals( 1, f.rows( "alpha_t" ), "nothing replayed" );
        }
    }

    @Test
    public void s32bProcedureInTheWrongOrder( ) throws Exception
    {
        Site site = snapshotSite( "s32b", "Same database, the migration mode start done first (step c before a and b) ; then 'more2' appended" );
        site.startWith202( "0 fresh (2.0.2)" );
        site.file( ALPHA_UP_WX, wxWith( "more|ALTER TABLE alpha_t ADD c6 INT" ) );
        site.prop( "liquibase.migration.mode", "true" );
        Start c = site.start( "c migration mode first" );
        site.prop( "liquibase.migration.mode", "false" );
        Start d = site.start( "d normal start" );
        site.file( ALPHA_UP_WX, wxWith( "more|ALTER TABLE alpha_t ADD c6 INT", "more2|ALTER TABLE alpha_t ADD c7 INT" ) );
        Start e = site.start( "e changeset more2 appended" );
        c.expectExecuted( list( ) );
        d.expectExecuted( list( ) );
        assertFalse( e.columns( "alpha_t" ).contains( "c6" ), "the change 'more' is never applied" );
        if ( AFTER )
        {
            assertTrue( c.synced.contains( ALPHA_UP_WX + "#more" ), "'more' recorded as executed while the schema lacks it" );
            e.expect( list( ALPHA_UP_WX + "#more2" ), list( ) );
        }
    }

    @Test
    public void s33FirstStartDyingAfterTheLiquibaseTables( ) throws Exception
    {
        Site site = snapshotSite( "s33", "A first startup dies once liquibase created DATABASECHANGELOG(LOCK), before the core tables ; restart twice "
                + "(LUT-35940)" );
        site.liquibaseTablesOnly( "1 dies after the liquibase tables" );
        Start second = site.start( "2 restart" );
        Start third = site.start( "3 restart" );
        if ( AFTER )
        {
            // the liquibase tables do not make the database non empty : the restart installs everything, as a first startup
            assertTrue( second.included.contains( CORE_CREATE ), "core create included : " + second.included );
            second.expect( list( CORE_CREATE + "#1", ALPHA_CREATE + "#1" ), list( CORE_UP + "#1", ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) );
            assertEquals( "true", second.datastore.get( "core.plugins.status.alpha.upgradesSynced" ) );
            third.expect( list( ), list( ) );
        }
        else
        {
            // the database is no longer empty (the liquibase tables count) and the absent core version reads Integer.MAX_VALUE :
            // the core create script is never included
            assertFalse( second.included.contains( CORE_CREATE ) );
            assertFalse( third.included.contains( CORE_CREATE ) );
        }
    }

    private static final String ALPHA_UP_EMPTY = "sql/plugins/alpha/upgrade/update_db_alpha-1.0.6-1.1.0.sql";
    /** an upgrade script whose first changeset holds no statement (quicklinks 2.1.3-2.1.4, childpages, linkpages), then a real one */
    private static final String ALPHA_UP_EMPTY_SQL = "-- liquibase formatted sql\r\n-- changeset lqtest:empty\r\n-- preconditions onFail:MARK_RAN onError:WARN\r\n\r\n"
            + script( ALPHA_UP_EMPTY, "1|ALTER TABLE alpha_t ADD c5 INT" ).replace( "--liquibase formatted sql\n", "" );
    /** an upgrade script holding a single changeset without any statement */
    private static final String ALPHA_UP_ONLY_EMPTY = "sql/plugins/alpha/upgrade/update_db_alpha-1.0.5-1.1.0.sql";
    private static final String ALPHA_UP_ONLY_EMPTY_SQL = "-- liquibase formatted sql\n-- changeset lqtest:only-empty\n-- comment nothing to do\n";

    @Test
    public void s34ChangesetWithoutStatement( ) throws Exception
    {
        Site site = snapshotSite( "s34", "Upgrade scripts holding a changeset without any statement (LUT-30890) : fresh install (changelog sync), restart" );
        site.file( ALPHA_UP_EMPTY, ALPHA_UP_EMPTY_SQL );
        site.file( ALPHA_UP_ONLY_EMPTY, ALPHA_UP_ONLY_EMPTY_SQL );
        Start first = site.start( "1 fresh" );
        Start second = site.start( "2 restart" );

        Site update = releaseSite( "s34b", "Same scripts on the update path : 1.0.0 installed, then 1.1.0 with the scripts" );
        update.start( "1 release 1.0.0" );
        update.declare( "alpha", "1.1.0" );
        update.file( ALPHA_UP_WX, ALPHA_UP_WX_SQL );
        update.file( ALPHA_UP_EMPTY, ALPHA_UP_EMPTY_SQL );
        update.file( ALPHA_UP_ONLY_EMPTY, ALPHA_UP_ONLY_EMPTY_SQL );
        Start upgraded = update.start( "2 upgrade to 1.1.0" );
        Start restarted = update.start( "3 restart" );
        if ( AFTER )
        {
            first.expect( list( CORE_CREATE + "#1", ALPHA_CREATE + "#1" ),
                    list( CORE_UP + "#1", ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl", ALPHA_UP_EMPTY + "#1" ) );
            assertEquals( 0, first.count( "DATABASECHANGELOG", "ID IN ('empty', 'only-empty')" ), "the empty changesets are never recorded" );
            second.expect( list( ), list( ) );
            upgraded.expect( list( ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl", ALPHA_UP_EMPTY + "#1" ), list( ) );
            restarted.expect( list( ), list( ) );
        }
        else
        {
            assertTrue( first.error != null && first.error.contains( "'sql' is required" ), "the sync fails on the empty changeset : " + first.error );
        }
    }

    @Test
    public void s35FreshInstallAtABetaHoldingTheReleaseScripts( ) throws Exception
    {
        Site site = snapshotSite( "s35", "Fresh install at 1.1.0-beta-01 whose war ships the 1.0.0-1.1.0 script (its column is in the create script), "
                + "restart, then the 1.1.0 release (LUT-36018)" );
        site.declare( "alpha", "1.1.0-beta-01" );
        Start first = site.start( "1 fresh beta-01" );
        Start second = site.start( "2 restart" );
        site.declare( "alpha", "1.1.0" );
        Start third = site.start( "3 release 1.1.0" );
        if ( AFTER )
        {
            first.expect( list( CORE_CREATE + "#1", ALPHA_CREATE + "#1" ),
                    list( CORE_UP + "#1", ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) );
            second.expect( list( ), list( ) );
            third.expect( list( ), list( ) );
        }
    }

    // ------------------------------------------------------------------ takeover of a v7 database (real core scripts)

    private static final String[] CORE_V8_UPGRADES = { "sql/upgrade/update_db_lutece_core-7.9.9-8.0.0.sql", "sql/upgrade/update_db_lutece_core-8.0.0-8.0.1.sql",
        "sql/upgrade/update_db_lutece_core-8.0.1-8.0.2.sql", "sql/upgrade/update_db_lutece_core-8.0.2-8.1.0.sql" };

    /**
     * A v7 database : the real create script of core 7.1.10 and plugin alpha 1.0.0, created outside the v8 run (as Ant did in v7).
     *
     * @param changelog DATABASECHANGELOG present but empty (plugin-liquibase 1.x on the v7 site, which runs nothing), else absent
     * @param versions  versions recorded by plugin-liquibase 1.x (core 7.1.10, alpha 1.0.0), else none (a v7 core records none)
     */
    private void v7Database( Site site, boolean changelog, boolean versions, boolean alpha ) throws Exception
    {
        Path v7 = site._dir.resolve( "v7" );
        Files.createDirectories( v7.resolve( "db" ) );
        Files.createDirectories( v7.resolve( "sql/plugins/alpha/plugin" ) );
        Files.copy( site._siteDir.resolve( "db/changelog-pre.xml" ), v7.resolve( "db/changelog.xml" ) );
        Files.write( v7.resolve( "db/changelog.xml" ), new String( Files.readAllBytes( v7.resolve( "db/changelog.xml" ) ), StandardCharsets.UTF_8 )
                .replaceAll( "<includeAll[^>]*>", "<includeAll path=\"sql\">" ).getBytes( StandardCharsets.UTF_8 ) );
        try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "lqtest/create_db_lutece_core-7.1.10.sql" ) )
        {
            Files.copy( in, v7.resolve( "sql/create_db_lutece_core.sql" ) );
        }
        if ( alpha )
        {
            Files.write( v7.resolve( "sql/plugins/alpha/plugin/create_db_alpha.sql" ), ALPHA_CREATE_W.getBytes( StandardCharsets.UTF_8 ) );
        }
        String buildProperties;
        try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "lqtest/build.properties" ) )
        {
            buildProperties = new String( in.readAllBytes( ), StandardCharsets.UTF_8 );
        }
        site.sql( "CREATE TABLE lq_log (script VARCHAR(255))" );
        try ( Connection connection = site._db.connect( ) )
        {
            liquibase.database.Database database = liquibase.database.DatabaseFactory.getInstance( )
                    .findCorrectDatabaseImplementation( new liquibase.database.jvm.JdbcConnection( connection ) );
            fr.paris.lutece.utils.sql.SqlRegexpHelper helper = new fr.paris.lutece.utils.sql.SqlRegexpHelper(
                    ( ) -> new java.io.ByteArrayInputStream( buildProperties.getBytes( StandardCharsets.UTF_8 ) ),
                    fr.paris.lutece.utils.sql.SqlRegexpHelper.findDbName( site._db._url ) );
            try ( liquibase.Liquibase lb = new liquibase.Liquibase( "db/changelog.xml",
                    new RegexpFilteringResourceAccessor( new liquibase.resource.DirectoryResourceAccessor( v7 ), helper, false ), database ) )
            {
                lb.update( new liquibase.Contexts( ) );
            }
        }
        site.sql( changelog ? "DELETE FROM DATABASECHANGELOG" : "DROP TABLE DATABASECHANGELOG" );
        if ( !changelog )
        {
            site.sql( "DROP TABLE DATABASECHANGELOGLOCK" );
        }
        site.sql( "INSERT INTO core_datastore (entity_key, entity_value) VALUES ('core.plugins.status.alpha.installed', 'true')" );
        if ( versions )
        {
            site.sql( "INSERT INTO core_datastore (entity_key, entity_value) VALUES ('core.plugins.status.core.version', '7.1.10')",
                    "INSERT INTO core_datastore (entity_key, entity_value) VALUES ('core.plugins.status.alpha.version', '1.0.0')" );
        }
        site.note( "v7 database : real core 7.1.10 create" + ( alpha ? " + alpha 1.0.0" : "" ) + ( changelog ? ", DATABASECHANGELOG empty" : ", no DATABASECHANGELOG" )
                + ( versions ? ", versions core 7.1.10 / alpha 1.0.0" : ", no version" ) );
    }

    /** the v8 war : real core 8.1.0-SNAPSHOT create and 7.9.9 -> 8.1.0 upgrades, alpha 1.1.0-SNAPSHOT */
    private Site v8Site( String name, String title, boolean alpha ) throws Exception
    {
        Site site = new Site( name, title );
        Path core = REAL.resolve( "lutece-core/src/sql" );
        org.junit.jupiter.api.Assumptions.assumeTrue( Files.exists( core.resolve( "create_db_lutece_core.sql" ) ), "real clones not available" );
        site.declare( "core", "8.1.0-SNAPSHOT" );
        site.copy( core.resolve( "create_db_lutece_core.sql" ), CORE_CREATE );
        for ( String upgrade : CORE_V8_UPGRADES )
        {
            site.copy( core.resolve( upgrade.substring( 4 ) ), upgrade );
        }
        try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "lqtest/build.properties" ) )
        {
            site.file( "sql/build.properties", new String( in.readAllBytes( ), StandardCharsets.UTF_8 ) );
        }
        if ( alpha )
        {
            site.declare( "alpha", "1.1.0-SNAPSHOT" );
            site.file( ALPHA_CREATE, ALPHA_CREATE_X );
            site.file( ALPHA_UP_LOWER, ALPHA_UP_LOWER_SQL );
            site.file( ALPHA_UP_WX, ALPHA_UP_WX_SQL );
        }
        return site;
    }

    private static void setVersion( Site site, String component, String version ) throws SQLException
    {
        site.sql( "DELETE FROM core_datastore WHERE entity_key = 'core.plugins.status." + component + ".version'",
                "INSERT INTO core_datastore (entity_key, entity_value) VALUES ('core.plugins.status." + component + ".version', '" + version + "')" );
    }

    /** the rows of the core v7 -> v8 upgrade scripts added by a start */
    private static long coreUpgradeRows( Start start )
    {
        return start.dbclNew.stream( ).filter( r -> r.startsWith( "sql/upgrade/update_db_lutece_core-" ) ).count( );
    }

    private static boolean coreUpgradesRecordedBy( Start start )
    {
        return list( CORE_V8_UPGRADES ).stream( ).allMatch( f -> start.dbclNew.stream( ).anyMatch( r -> r.startsWith( f + "#" ) ) );
    }

    /** the skill procedure from the first v8 start on : takeover-1 (core back to 7.1.10, alpha newer than any script), takeover-2 */
    private void takeoverProcedure( Site site, String firstStartMode ) throws Exception
    {
        if ( firstStartMode != null )
        {
            site.prop( "liquibase.migration.mode", "true" );
        }
        Start first = site.start( "1 first v8 start" + ( firstStartMode != null ? " (" + firstStartMode + ")" : "" ) );
        site.prop( "liquibase.migration.mode", "false" );
        setVersion( site, "core", "7.1.10" );
        setVersion( site, "alpha", "999.0.0" );
        site.note( "takeover-1 : core back to 7.1.10, alpha 999.0.0 (newer than any script)" );
        Start step4 = site.start( "4 core upgrades" );
        setVersion( site, "alpha", "1.0.0" );
        site.note( "takeover-2 : alpha back to 1.0.0" );
        Start step5 = site.start( "5 component upgrades" );
        Start sixth = site.start( "6 restart" );
        first.expectExecuted( list( ) );
        if ( AFTER )
        {
            assertEquals( 0, coreUpgradeRows( first ), "the first v8 start records no core v7 -> v8 upgrade : " + first.dbclNew );
            assertTrue( first.syncCandidates.isEmpty( ), "nothing given to the sync on a v7 database : " + first.syncCandidates );
            if ( "mariadb".equals( DB ) )
            {
                // the real core scripts are written for MariaDB / MySQL
                assertTrue( step4.error == null, "core upgrades on the v7 schema : " + step4.error );
                assertTrue( coreUpgradesRecordedBy( step4 ), "step 4 runs the core v7 -> v8 upgrades : " + step4.dbclNew );
                step5.expectExecuted( list( ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) );
                sixth.expect( list( ), list( ) );
            }
            else
            {
                assertTrue( step4.error != null || coreUpgradesRecordedBy( step4 ), "step 4 runs (or attempts) the core upgrades : " + step4.dbclNew );
            }
        }
    }

    @Test
    public void t1TakeoverOfAV7DatabaseWithoutChangelog( ) throws Exception
    {
        Site site = v8Site( "t1", "Takeover of a v7 database without DATABASECHANGELOG nor versions : first v8 start, then the skill procedure "
                + "(takeover-1, start, takeover-2, start)", true );
        v7Database( site, false, false, true );
        takeoverProcedure( site, null );
    }

    @Test
    public void t2TakeoverOfAV7DatabaseInMigrationMode( ) throws Exception
    {
        Site site = v8Site( "t2", "Same with the first v8 start in migration mode (skill step 3)", true );
        v7Database( site, false, false, true );
        takeoverProcedure( site, "migration mode" );
    }

    @Test
    public void t6TwoStartsInMigrationMode( ) throws Exception
    {
        Site site = v8Site( "t6", "Takeover of a v7 database : TWO starts in migration mode (a pod restarted, a second replica), then the skill procedure "
                + "(LUT-35940, residual case of LUT-35969)", true );
        v7Database( site, false, false, true );
        site.prop( "liquibase.migration.mode", "true" );
        site.start( "0 first start in migration mode" );
        Start again = site.start( "0b second start in migration mode (versions now stored)" );
        if ( AFTER )
        {
            assertEquals( 0, coreUpgradeRows( again ), "the second start in migration mode records no core v7 -> v8 upgrade : " + again.dbclNew );
            assertTrue( again.syncCandidates.isEmpty( ), "nothing given to the sync : " + again.syncCandidates );
            assertEquals( null, again.datastore.get( "core.plugins.status.core.upgradesSynced" ) );
            assertTrue( again.log( ).contains( "was recorded by a previous start in migration mode" ), "the WARN explains why nothing is recorded" );
        }
        takeoverProcedure( site, "migration mode" );
    }

    @Test
    public void t7MigrationModeAgainAfterANormalStart( ) throws Exception
    {
        Site site = snapshotSite( "t7", "Migration mode on a V7 database at 1.1.0 (version recorded, migrationModeVersion key), a normal start, then "
                + "migration mode again (procedure for existing databases) : the sync takes place" );
        v7Tables( site );
        site.prop( "liquibase.migration.mode", "true" );
        Start first = site.start( "1 migration mode" );
        site.prop( "liquibase.migration.mode", "false" );
        Start second = site.start( "2 normal start" );
        site.prop( "liquibase.migration.mode", "true" );
        Start third = site.start( "3 migration mode again" );
        first.expectExecuted( list( ) );
        third.expectExecuted( list( ) );
        if ( AFTER )
        {
            assertEquals( "1.1.0-SNAPSHOT", first.datastore.get( "core.plugins.status.alpha.migrationModeVersion" ) );
            assertEquals( "", second.datastore.get( "core.plugins.status.alpha.migrationModeVersion" ), "emptied by the normal start" );
            assertTrue( third.synced.containsAll( list( ALPHA_UP_LOWER + "#1", ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) ), "synced : " + third.synced );
            assertEquals( "true", third.datastore.get( "core.plugins.status.alpha.upgradesSynced" ) );
        }
    }

    @Test
    public void t3V7DatabaseUnderPluginLiquibase1( ) throws Exception
    {
        Site site = v8Site( "t3", "v7 database brought under plugin-liquibase 1.x (DATABASECHANGELOG present, versions core 7.1.10 / alpha 1.0.0) : "
                + "v8 start, restart", true );
        v7Database( site, true, true, true );
        Start first = site.start( "1 v8 start" );
        Start second = site.start( "2 restart" );
        // the real core scripts do not log their execution : the files given to the sync are checked instead
        assertTrue( first.syncCandidates.isEmpty( ), "nothing given to the sync : " + first.syncCandidates );
        if ( "mariadb".equals( DB ) )
        {
            assertTrue( first.error == null, first.error );
            assertTrue( coreUpgradesRecordedBy( first ), "the core upgrades run : " + first.dbclNew );
            assertTrue( first.executed.containsAll( list( ALPHA_UP_WX + "#data", ALPHA_UP_WX + "#ddl" ) ), "the alpha upgrades run : " + first.executed );
            second.expect( list( ), list( ) );
        }
        else
        {
            assertTrue( first.error != null || coreUpgradesRecordedBy( first ), "the core upgrades run (or are attempted) : " + first.dbclNew );
        }
    }

    @Test
    public void t5V7DatabaseWithAnEmptyChangelogAndNoVersion( ) throws Exception
    {
        Site site = v8Site( "t5", "v7 database with an empty DATABASECHANGELOG and no version at all (a first v8 start that stopped once liquibase "
                + "created its tables), core only : start, then takeover-1 (core back to 7.1.10), start", false );
        v7Database( site, true, false, false );
        Start first = site.start( "1 v8 start" );
        setVersion( site, "core", "7.1.10" );
        site.note( "takeover-1 : core back to 7.1.10" );
        Start second = site.start( "2 core upgrades" );
        Start third = site.start( "3 restart" );
        first.expectExecuted( list( ) );
        assertFalse( first.included.contains( CORE_CREATE ), "the core create is never included on a non empty database" );
        if ( AFTER )
        {
            assertEquals( 0, coreUpgradeRows( first ), "the core is not synchronized : no create script of the core recorded : " + first.dbclNew );
            assertTrue( first.syncCandidates.stream( ).noneMatch( f -> f.startsWith( "sql/upgrade/" ) ), "core upgrades not given to the sync : " + first.syncCandidates );
            if ( "mariadb".equals( DB ) )
            {
                assertTrue( second.error == null, second.error );
                assertTrue( coreUpgradesRecordedBy( second ), "the core v7 -> v8 upgrades run : " + second.dbclNew );
                third.expect( list( ), list( ) );
            }
            else
            {
                assertTrue( second.error != null || coreUpgradesRecordedBy( second ), "the core upgrades run (or are attempted) : " + second.dbclNew );
            }
        }
    }

    // ------------------------------------------------------------------ MyISAM tables of a v7 database (LUT-36055, MariaDB / MySQL only)

    private static final String SQL_MYISAM_COUNT = "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() "
            + "AND table_type = 'BASE TABLE' AND engine = 'MyISAM'";

    /** converts every base table of the scenario database to an engine, as the Lutece 7 Ant initialization (MyISAM) or the DBA (InnoDB) */
    private static void allTablesTo( Site site, String engine ) throws SQLException
    {
        List<String> statements;
        try ( Connection connection = site._db.connect( ) )
        {
            statements = queryList( connection, "SELECT CONCAT('ALTER TABLE `', table_name, '` ENGINE=" + engine + ";') FROM information_schema.tables "
                    + "WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE' AND engine <> '" + engine + "'", r -> r.getString( 1 ) );
        }
        List<String> refused = new ArrayList<>( );
        for ( String statement : statements )
        {
            try
            {
                site.sql( statement.substring( 0, statement.length( ) - 1 ) );
            }
            catch( SQLException e )
            {
                // utf8mb4 keys over the 1000 bytes of MyISAM : the v7 tables were utf8 (3 bytes), they stay InnoDB here
                refused.add( statement.substring( statement.indexOf( '`' ) + 1, statement.lastIndexOf( '`' ) ) );
            }
        }
        site.note( ( statements.size( ) - refused.size( ) ) + " table(s) converted to " + engine
                + ( refused.isEmpty( ) ? "" : ", refused (key too long) : " + String.join( ", ", refused ) ) );
    }

    private static int myisamTables( Site site ) throws SQLException
    {
        try ( Connection connection = site._db.connect( ) )
        {
            return Integer.parseInt( queryList( connection, SQL_MYISAM_COUNT, r -> r.getString( 1 ) ).get( 0 ) );
        }
    }

    private static boolean liquibaseTables( Site site ) throws SQLException
    {
        try ( Connection connection = site._db.connect( ) )
        {
            return LiquibaseRunnerContext.hasTable( connection, "DATABASECHANGELOG" ) || LiquibaseRunnerContext.hasTable( connection, "DATABASECHANGELOGLOCK" );
        }
    }

    private static String datastoreDump( Site site ) throws SQLException
    {
        try ( Connection connection = site._db.connect( ) )
        {
            return String.join( "\n", queryList( connection, "SELECT entity_key, entity_value FROM core_datastore ORDER BY entity_key",
                    r -> r.getString( 1 ) + "=" + r.getString( 2 ) ) );
        }
    }

    @Test
    public void m1TakeoverOfAV7MyIsamDatabaseStopsBeforeAnyWrite( ) throws Exception
    {
        org.junit.jupiter.api.Assumptions.assumeTrue( "mariadb".equals( DB ), "MariaDB / MySQL only" );
        Site site = v8Site( "m1", "Takeover of a v7 database whose tables are MyISAM (Lutece 7 Ant initialization) : the first v8 start stops before "
                + "any write, a restart stops again (LUT-36055)", true );
        v7Database( site, false, false, true );
        allTablesTo( site, "MyISAM" );
        int myisam = myisamTables( site );
        assertTrue( myisam > 0, "the v7 database holds MyISAM tables" );
        String datastore = datastoreDump( site );
        Start first = site.start( "1 first v8 start" );
        Start second = site.start( "2 restart" );
        if ( AFTER )
        {
            for ( Start start : List.of( first, second ) )
            {
                assertTrue( start.error != null && start.error.contains( myisam + " MyISAM table(s)" ), start.label + " stops : " + start.error );
                assertTrue( start.error.contains( "ENGINE=InnoDB" ) && start.error.contains( "step 0" ) && start.error.contains( "backed up" ),
                        start.error );
                start.expectExecuted( list( ) );
                assertTrue( start.dbclNew.isEmpty( ), start.label + " : " + start.dbclNew );
            }
            assertFalse( liquibaseTables( site ), "neither DATABASECHANGELOG nor DATABASECHANGELOGLOCK created" );
            assertEquals( myisam, myisamTables( site ), "no table converted" );
            assertEquals( datastore, datastoreDump( site ), "datastore untouched" );
            assertEquals( list( "id", "label", "c0" ), second.columns( "alpha_t" ), "alpha_t untouched" );
        }
    }

    @Test
    public void m2TakeoverOfAV7MyIsamDatabaseAccepted( ) throws Exception
    {
        org.junit.jupiter.api.Assumptions.assumeTrue( "mariadb".equals( DB ), "MariaDB / MySQL only" );
        Site site = v8Site( "m2", "Same with liquibase.accept.myisam.tables=true : WARN and the start goes on ; the core upgrades then meet the MyISAM "
                + "tables (result recorded, not asserted)", true );
        v7Database( site, false, false, true );
        allTablesTo( site, "MyISAM" );
        site.prop( "liquibase.accept.myisam.tables", "true" );
        Start first = site.start( "1 first v8 start (accept.myisam.tables)" );
        setVersion( site, "core", "7.1.10" );
        setVersion( site, "alpha", "999.0.0" );
        site.note( "takeover-1 : core back to 7.1.10, alpha 999.0.0" );
        Start step4 = site.start( "4 core upgrades (accept.myisam.tables)" );
        site.note( "step 4 on MyISAM tables : " + ( step4.error == null ? "ok" : "failed : " + step4.error ) );
        if ( AFTER )
        {
            assertTrue( first.error == null, "the start goes on : " + first.error );
            assertTrue( first.log( ).contains( "WARN" ) && first.log( ).contains( "liquibase.accept.myisam.tables=true" )
                    && first.log( ).contains( "only moves the failure" ), "WARN" );
            // DATABASECHANGELOG exists now : no longer a takeover, the MyISAM tables get the WARN of a site already on v8
            assertTrue( step4.log( ).contains( "WARN" ) && step4.log( ).contains( "MyISAM table(s)" ), "WARN at the next start" );
        }
    }

    @Test
    public void m3TakeoverAfterTheConversionToInnoDb( ) throws Exception
    {
        org.junit.jupiter.api.Assumptions.assumeTrue( "mariadb".equals( DB ), "MariaDB / MySQL only" );
        Site site = v8Site( "m3", "v7 MyISAM database : the first start stops, the DBA converts the tables with the statements of the message, "
                + "then the skill procedure goes through", true );
        v7Database( site, false, false, true );
        allTablesTo( site, "MyISAM" );
        Start stopped = site.start( "0 first v8 start, stopped" );
        allTablesTo( site, "InnoDB" );
        if ( AFTER )
        {
            assertTrue( stopped.error != null && stopped.error.contains( "MyISAM" ), "stopped : " + stopped.error );
        }
        takeoverProcedure( site, null );
    }

    @Test
    public void m4MigratedV8SiteWithAMyIsamTable( ) throws Exception
    {
        org.junit.jupiter.api.Assumptions.assumeTrue( "mariadb".equals( DB ), "MariaDB / MySQL only" );
        Site site = snapshotSite( "m4", "Site already on v8 (liquibase ran) with one MyISAM table left : WARN, normal start" );
        Start install = site.start( "1 install" );
        site.sql( "ALTER TABLE alpha_t ENGINE=MyISAM" );
        site.note( "alpha_t converted to MyISAM" );
        Start restart = site.start( "2 restart" );
        if ( AFTER )
        {
            assertTrue( install.error == null, install.error );
            restart.expect( list( ), list( ) );
            assertTrue( restart.log( ).contains( "WARN" ) && restart.log( ).contains( "1 MyISAM table(s) (alpha_t)" ), "WARN" );
        }
    }

    @Test
    public void m5EmptyDatabaseOnAMyIsamServer( ) throws Exception
    {
        org.junit.jupiter.api.Assumptions.assumeTrue( "mariadb".equals( DB ), "MariaDB / MySQL only" );
        Site site = snapshotSite( "m5", "Fresh install on a server whose default storage engine is MyISAM : WARN (the install then fails on a long key)" );
        site.sql( "SET GLOBAL default_storage_engine = MyISAM" );
        Start install;
        try
        {
            install = site.start( "1 install (default_storage_engine=MyISAM)" );
        }
        finally
        {
            site.sql( "SET GLOBAL default_storage_engine = InnoDB" );
        }
        if ( AFTER )
        {
            // the WARN comes first ; the install then fails on the first utf8mb4 key over the 1000 bytes of MyISAM
            assertTrue( install.log( ).contains( "default storage engine of the server is MyISAM" ), "WARN" );
        }
    }

    private static final Path REAL = Paths.get( System.getProperty( "lqtest.real.root", System.getProperty( "user.home" ) + "/lutece/workspace-plugins/correction-c4" ) );

    /**
     * The bench workaround on a throwaway database, with the real scripts : the component installed at its snapshot by its real create
     * script (state of a database created before the fix), then lastRunScriptType set to update : the whole ...-X.sql runs.
     */
    private void realWorkaround( String name, String component, String repository, String declared, String createPath, String upgradePath ) throws Exception
    {
        Site site = new Site( name, "Bench workaround with the real scripts of " + component + " " + declared + " : " + upgradePath );
        Path core = REAL.resolve( "lutece-core/src/sql/create_db_lutece_core.sql" );
        org.junit.jupiter.api.Assumptions.assumeTrue( Files.exists( core ), "real clones not available" );
        site.declare( "core", "8.1.0-SNAPSHOT" );
        site.copy( core, CORE_CREATE );
        try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "lqtest/build.properties" ) )
        {
            site.file( "sql/build.properties", new String( in.readAllBytes( ), StandardCharsets.UTF_8 ) );
        }
        site.declare( component, declared );
        site.copy( REAL.resolve( repository ).resolve( "src" ).resolve( createPath ), createPath );
        site.copy( REAL.resolve( repository ).resolve( "src" ).resolve( upgradePath ), upgradePath );
        Start first = site.start( "1 fresh " + declared );
        site.sql( "UPDATE core_datastore SET entity_value = 'update' WHERE entity_key = 'core.plugins.status." + component + ".lastRunScriptType'",
                "DELETE FROM core_datastore WHERE entity_key LIKE '%.upgradesSynced'",
                "DELETE FROM DATABASECHANGELOG WHERE FILENAME = '" + upgradePath + "'" );
        site.note( "workaround on a database created before the fix : lastRunScriptType=update, no upgradesSynced, no row for the upgrade file" );
        Start second = site.start( "2 restart (workaround)" );
        Start third = site.start( "3 restart" );
        assertTrue( first.error == null, "install : " + first.error );
        if ( "mariadb".equals( DB ) )
        {
            // the scripts are written for MariaDB / MySQL ; on the other databases the result is recorded only
            assertTrue( second.error == null, "the whole " + upgradePath + " runs again : " + second.error );
            assertTrue( second.dbclNew.stream( ).allMatch( r -> r.startsWith( upgradePath ) ) && !second.dbclNew.isEmpty( ), "rows : " + second.dbclNew );
            assertTrue( third.error == null && third.dbclNew.isEmpty( ), "second restart : " + third.error + " " + third.dbclNew );
        }
    }

    @Test
    public void s31aWorkaroundMappingManager( ) throws Exception
    {
        realWorkaround( "s31a", "modulenotifygrumappingmanager", "gru-module-notifygru-mapping-manager", "3.1.0-SNAPSHOT",
                "sql/plugins/modulenotifygrumappingmanager/plugin/create_db_modulenotifygrumappingmanager.sql",
                "sql/plugins/modulenotifygrumappingmanager/upgrade/update_db_modulenotifygrumappingmanager-3.0.1-3.1.0.sql" );
    }

    @Test
    public void s31bWorkaroundGalleryImage( ) throws Exception
    {
        realWorkaround( "s31b", "galleryimage", "lutece-tech-plugin-image-gallery", "2.1.0-SNAPSHOT", "sql/plugins/galleryimage/plugin/create_db_galleryimage.sql",
                "sql/plugins/galleryimage/upgrade/update_db_galleryimage-2.0.0-2.1.0.sql" );
    }

    @Test
    public void s31cWorkaroundGenericAttributes( ) throws Exception
    {
        realWorkaround( "s31c", "genericattributes", "lutece-genattrs-plugin-genericattributes", "3.2.0-SNAPSHOT",
                "sql/plugins/genericattributes/plugin/create_db_genericattributes.sql",
                "sql/plugins/genericattributes/upgrade/update_db_genericattributes-3.1.0-3.2.0.sql" );
    }

    /**
     * The scripts of a component at a git revision of its real clone.
     */
    private static Map<String, String> gitScripts( Path repository, String revision, String sqlDir ) throws Exception
    {
        Map<String, String> scripts = new TreeMap<>( );
        for ( String path : git( repository, "ls-tree", "-r", "--name-only", revision, "src/" + sqlDir ).split( "\n" ) )
        {
            if ( !path.isBlank( ) )
            {
                scripts.put( path.substring( "src/".length( ) ), git( repository, "show", revision + ":" + path ) );
            }
        }
        return scripts;
    }

    private static String git( Path repository, String... args ) throws Exception
    {
        List<String> command = new ArrayList<>( list( "git", "-C", repository.toString( ) ) );
        command.addAll( list( args ) );
        Process process = new ProcessBuilder( command ).redirectErrorStream( true ).start( );
        String out = new String( process.getInputStream( ).readAllBytes( ), StandardCharsets.UTF_8 );
        assertTrue( process.waitFor( ) == 0, String.join( " ", command ) + " : " + out );
        return out;
    }

    /**
     * LUT-36018 with the real scripts of module-workflow-formstopdf: a database installed at 2.0.2-beta-04 by a plugin-liquibase
     * older than 2.0.3 (only update_db_workflow-formspdf-2.0.2-2.0.3.sql recorded, the columns created by the create script),
     * then the scripts of develop. Variant before: the scripts of 2.0.2-beta-04 again, at the 2.0.2 release (the second start of
     * the ticket, "Duplicate column name 'is_replace_empty_response'").
     */
    @Test
    public void s36RealFormstopdfColumnsOfTheCreateScript( ) throws Exception
    {
        Path repository = REAL.resolve( "bom-scopes/lutece-wf-module-workflow-formstopdf" );
        Path core = REAL.resolve( "lutece-core/src/sql/create_db_lutece_core.sql" );
        org.junit.jupiter.api.Assumptions.assumeTrue( Files.isDirectory( repository.resolve( ".git" ) ) && Files.exists( core ), "real clones not available" );
        String sqlDir = "sql/plugins/workflow/modules/formstopdf";
        Site site = new Site( "s36", "LUT-36018 real scripts of workflow-formstopdf : installed at 2.0.2-beta-04 before plugin-liquibase 2.0.3, then "
                + ( AFTER ? "develop" : "2.0.2 with the beta-04 scripts" ) );
        site.declare( "core", "8.1.0-SNAPSHOT" );
        site.copy( core, CORE_CREATE );
        try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "lqtest/build.properties" ) )
        {
            site.file( "sql/build.properties", new String( in.readAllBytes( ), StandardCharsets.UTF_8 ) );
        }
        Map<String, String> beta = gitScripts( repository, "module-workflow-formstopdf-2.0.2-beta-04", sqlDir );
        site.declare( "workflow-formstopdf", "2.0.2-beta-04" );
        for ( Map.Entry<String, String> script : beta.entrySet( ) )
        {
            site.file( script.getKey( ), script.getValue( ) );
        }
        Start first = site.start( "1 fresh 2.0.2-beta-04" );
        site.sql( "DELETE FROM DATABASECHANGELOG WHERE FILENAME LIKE '" + sqlDir + "/upgrade/%' AND FILENAME NOT LIKE '%-2.0.2-2.0.3.sql'",
                "DELETE FROM core_datastore WHERE entity_key LIKE '%.upgradesSynced'",
                "UPDATE core_datastore SET entity_value = 'update' WHERE entity_key = 'core.plugins.status.workflow-formstopdf.lastRunScriptType'" );
        site.note( "database of the ticket : only the 2.0.2-2.0.3 upgrade recorded, columns created by create rev1/rev2, lastRunScriptType=update" );
        Map<String, String> next = AFTER ? gitScripts( repository, "origin/develop", sqlDir ) : beta;
        for ( String path : beta.keySet( ) )
        {
            site.delete( path );
        }
        for ( Map.Entry<String, String> script : next.entrySet( ) )
        {
            site.file( script.getKey( ), script.getValue( ) );
        }
        site.declare( "workflow-formstopdf", AFTER ? "2.1.0-SNAPSHOT" : "2.0.2" );
        Start second = site.start( AFTER ? "2 develop" : "2 release 2.0.2, beta-04 scripts" );
        Start third = site.start( "3 restart" );
        assertTrue( first.error == null, "install : " + first.error );
        if ( "mariadb".equals( DB ) )
        {
            if ( AFTER )
            {
                assertTrue( second.error == null, "the upgrades skip the columns of the create script : " + second.error );
                assertTrue( third.error == null && third.dbclNew.isEmpty( ), "restart : " + third.error + " " + third.dbclNew );
            }
            else
            {
                assertTrue( second.error != null && second.error.contains( "is_replace_empty_response" ), "the ticket : " + second.error );
            }
        }
    }

    // ------------------------------------------------------------------ site builders

    private Site snapshotSite( String name, String title ) throws Exception
    {
        Site site = new Site( name, title );
        site.core( );
        site.declare( "alpha", "1.1.0-SNAPSHOT" );
        site.file( ALPHA_CREATE, ALPHA_CREATE_X );
        site.file( ALPHA_UP_LOWER, ALPHA_UP_LOWER_SQL );
        site.file( ALPHA_UP_WX, ALPHA_UP_WX_SQL );
        return site;
    }

    private Site releaseSite( String name, String title ) throws Exception
    {
        Site site = new Site( name, title );
        site.core( );
        site.declare( "alpha", "1.0.0" );
        site.file( ALPHA_CREATE, ALPHA_CREATE_W );
        site.file( ALPHA_UP_LOWER, ALPHA_UP_LOWER_SQL );
        return site;
    }

    private Site themeSite( String name, String title ) throws Exception
    {
        Site site = new Site( name, title );
        site.core( );
        return site;
    }

    private static void toSnapshot( Site site ) throws IOException
    {
        site.declare( "alpha", "1.1.0-SNAPSHOT" );
        site.file( ALPHA_CREATE, ALPHA_CREATE_X );
        site.file( ALPHA_UP_WX, ALPHA_UP_WX_SQL );
    }

    private static void v7Tables( Site site ) throws SQLException
    {
        site.sql( "CREATE TABLE core_datastore (entity_key VARCHAR(255) NOT NULL PRIMARY KEY, entity_value VARCHAR(4000))",
                "CREATE TABLE lq_log (script VARCHAR(255))", "CREATE TABLE alpha_t (id INT, label VARCHAR(50), c0 INT, c2 INT)",
                "INSERT INTO alpha_t (id, label) VALUES (1, 'upgrade-row')" );
        site.note( "V7 tables created by hand (core_datastore, lq_log, alpha_t at 1.1.0), no DATABASECHANGELOG" );
    }

    private static List<String> list( String... items )
    {
        return Arrays.asList( items );
    }

    // ------------------------------------------------------------------ database targets

    private static int freePort( ) throws IOException
    {
        try ( ServerSocket socket = new ServerSocket( 0 ) )
        {
            return socket.getLocalPort( );
        }
    }

    /** a fresh database for a scenario */
    private static final class Target
    {
        String _url;
        String _user;
        String _password;
        org.hsqldb.server.Server _server;

        Target( String name, Path dir ) throws Exception
        {
            switch( DB )
            {
                case "hsqldb":
                    int port = freePort( );
                    _server = new org.hsqldb.server.Server( );
                    _server.setDatabaseName( 0, "lq" );
                    _server.setDatabasePath( 0, "file:" + dir.resolve( "hsqldb/lq" ) );
                    _server.setAddress( "127.0.0.1" );
                    _server.setPort( port );
                    _server.setSilent( true );
                    _server.setLogWriter( null );
                    _server.setErrWriter( null );
                    _server.start( );
                    _url = "jdbc:hsqldb:hsql://127.0.0.1:" + port + "/lq";
                    _user = "SA";
                    _password = "";
                    break;
                case "mariadb":
                case "postgresql":
                    String adminUrl = System.getProperty( "lqtest.admin.url" );
                    _user = System.getProperty( "lqtest.admin.user" );
                    _password = System.getProperty( "lqtest.admin.password" );
                    String database = "lq_" + VARIANT + "_" + name;
                    try ( Connection admin = DriverManager.getConnection( adminUrl, _user, _password ); Statement statement = admin.createStatement( ) )
                    {
                        statement.execute( "DROP DATABASE IF EXISTS " + database );
                        statement.execute( "CREATE DATABASE " + database );
                    }
                    _url = "mariadb".equals( DB ) ? adminUrl + database : adminUrl.substring( 0, adminUrl.lastIndexOf( '/' ) + 1 ) + database;
                    break;
                default:
                    throw new IllegalArgumentException( DB );
            }
        }

        Connection connect( ) throws SQLException
        {
            return DriverManager.getConnection( _url, _user, _password );
        }
    }

    // ------------------------------------------------------------------ site and startups

    /** a site : SQL files, declared components, properties, database */
    private final class Site
    {
        final String _name;
        final Path _dir;
        final Path _siteDir;
        final Target _db;
        final Properties _props = new Properties( );
        final Properties _meta = new Properties( );
        final StringBuilder _report = new StringBuilder( );
        int _starts;

        Site( String name, String title ) throws Exception
        {
            _name = name;
            _dir = ROOT.resolve( name );
            _siteDir = _dir.resolve( "site" );
            Files.createDirectories( _siteDir.resolve( "db" ) );
            for ( String changelog : list( "changelog.xml", "changelog-pre.xml", "changelog-sync.xml" ) )
            {
                try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "db/" + changelog ) )
                {
                    if ( in != null )
                    {
                        Files.copy( in, _siteDir.resolve( "db" ).resolve( changelog ) );
                    }
                }
            }
            _db = new Target( name, _dir );
            _props.setProperty( "liquibase.accept.snapshot.versions", "true" );
            _props.setProperty( "liquibase.accept.unstable.versions", "true" );
            _report.append( "### " ).append( name ).append( " — " ).append( title ).append( "\n\n" );
            _report.append( "| start | included | executed | synced | skipped | DATABASECHANGELOG new rows | datastore | tables | result |\n" );
            _report.append( "|---|---|---|---|---|---|---|---|---|\n" );
            REPORT.put( name, _report );
        }

        void core( ) throws IOException
        {
            declare( "core", "8.0.0" );
            file( CORE_CREATE, CORE_CREATE_SQL );
            file( CORE_UP, CORE_UP_SQL );
        }

        void declare( String component, String version )
        {
            _meta.setProperty( component, version );
        }

        void prop( String key, String value )
        {
            _props.setProperty( key, value );
        }

        void file( String path, String content ) throws IOException
        {
            Path file = _siteDir.resolve( path );
            Files.createDirectories( file.getParent( ) );
            Files.write( file, content.getBytes( StandardCharsets.UTF_8 ) );
        }

        void delete( String path ) throws IOException
        {
            Files.deleteIfExists( _siteDir.resolve( path ) );
        }

        void copy( Path source, String path ) throws IOException
        {
            Path file = _siteDir.resolve( path );
            Files.createDirectories( file.getParent( ) );
            Files.copy( source, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING );
        }

        void undeclare( String component )
        {
            _meta.remove( component );
        }

        void sql( String... statements ) throws SQLException
        {
            try ( Connection connection = _db.connect( ); Statement statement = connection.createStatement( ) )
            {
                for ( String sql : statements )
                {
                    statement.execute( sql );
                }
            }
        }

        void note( String text )
        {
            _report.append( "| — | *" ).append( text ).append( "* | | | | | | | |\n" );
        }

        Start start( String label ) throws Exception
        {
            return run( label, null, "normal" ).get( 0 );
        }

        /**
         * The first startup of a database created by plugin-liquibase 2.0.2 (develop before LUT-35933). With -Dlqtest.before.classes (the
         * classes of develop before LUT-35933, e.g. 591aba7 compiled : the 2.0.2 release jar lacks the LiquibaseRunnerContext.useStore test
         * hook), that code runs. Without it, the current code runs and the state 2.0.2 leaves is restored : before LUT-36252 the current
         * code ran silently, so the database was one created by the fixed code (upgradesSynced=true, upgrade rows synced) and s24 and s32a
         * failed.
         */
        Start startWith202( String label ) throws Exception
        {
            String before = System.getProperty( "lqtest.before.classes" );
            Start start = run( label, before, "normal" ).get( 0 );
            if ( before == null || before.isEmpty( ) )
            {
                // 2.0.2 neither synchronizes the upgrade scripts of a fresh install nor writes upgradesSynced
                sql( "DELETE FROM core_datastore WHERE entity_key LIKE '%.upgradesSynced'", "DELETE FROM DATABASECHANGELOG WHERE FILENAME LIKE '%upgrade%'" );
                note( "state of 2.0.2 : upgradesSynced and the synced upgrade rows removed (no -Dlqtest.before.classes)" );
            }
            return start;
        }

        Start crashAfterUpdate( String label ) throws Exception
        {
            return run( label, null, "crashAfterUpdate" ).get( 0 );
        }

        Start liquibaseTablesOnly( String label ) throws Exception
        {
            return run( label, null, "liquibaseTablesOnly" ).get( 0 );
        }

        Start crashAfterSync( String label ) throws Exception
        {
            return run( label, null, "crashAfterSync" ).get( 0 );
        }

        List<Start> concurrentStarts( String label, String... modes ) throws Exception
        {
            return run( label, null, modes.length == 0 ? new String [ ] { "normal", "normal" } : modes );
        }

        private List<Start> run( String label, String classesPrefix, String... modes ) throws Exception
        {
            int replicas = modes.length;
            _starts++;
            Path propsFile = _dir.resolve( "props-" + _starts + ".properties" );
            Path metaFile = _dir.resolve( "meta-" + _starts + ".properties" );
            try ( java.io.Writer w = Files.newBufferedWriter( propsFile ) )
            {
                _props.store( w, null );
            }
            try ( java.io.Writer w = Files.newBufferedWriter( metaFile ) )
            {
                _meta.store( w, null );
            }
            Snapshot before = snapshot( );
            List<Process> processes = new ArrayList<>( );
            List<Start> starts = new ArrayList<>( );
            for ( int i = 1; i <= replicas; i++ )
            {
                String suffix = replicas == 1 ? "" : "-r" + i;
                Start start = new Start( replicas == 1 ? label : label + " " + i );
                start._out = _dir.resolve( "start-" + _starts + suffix + ".out" );
                start._dryRun = _dir.resolve( "start-" + _starts + suffix + "-dryrun.sql" );
                String classpath = System.getProperty( "java.class.path" );
                if ( classesPrefix != null )
                {
                    classpath = classesPrefix + File.pathSeparator + classpath;
                }
                String extra = System.getProperty( "lqtest.extra.cp" );
                if ( extra != null && !extra.isBlank( ) )
                {
                    classpath = classpath + File.pathSeparator + extra;
                }
                ProcessBuilder builder = new ProcessBuilder( Paths.get( System.getProperty( "java.home" ), "bin", "java" ).toString( ), "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xshare:auto", "-cp", classpath,
                        "-Dlqtest.url=" + _db._url, "-Dlqtest.user=" + _db._user, "-Dlqtest.password=" + _db._password, "-Dlqtest.site=" + _siteDir,
                        "-Dlqtest.meta=" + metaFile, "-Dlqtest.props=" + propsFile, "-Dlqtest.out=" + start._out, "-Dlqtest.mode=" + modes [i - 1],
                        "-Dlqtest.dryrunOut=" + start._dryRun, ScenarioRunner.class.getName( ) );
                builder.redirectErrorStream( true );
                start._log = _dir.resolve( "start-" + _starts + suffix + ".log" );
                builder.redirectOutput( start._log.toFile( ) );
                processes.add( builder.start( ) );
                starts.add( start );
            }
            for ( int i = 0; i < replicas; i++ )
            {
                Process process = processes.get( i );
                if ( !process.waitFor( 5, TimeUnit.MINUTES ) )
                {
                    process.destroyForcibly( );
                }
                starts.get( i ).readResult( );
            }
            Snapshot after = snapshot( );
            for ( Start start : starts )
            {
                start.observe( before, after );
                _report.append( start.row( ) );
            }
            return starts;
        }

        Snapshot snapshot( ) throws SQLException
        {
            Snapshot snapshot = new Snapshot( );
            try ( Connection connection = _db.connect( ) )
            {
                snapshot._dbcl = queryList( connection, "SELECT FILENAME, ID, EXECTYPE FROM DATABASECHANGELOG ORDER BY ORDEREXECUTED",
                        r -> r.getString( 1 ) + "#" + r.getString( 2 ) + " " + r.getString( 3 ) );
                snapshot._log = queryList( connection, "SELECT script FROM lq_log", r -> r.getString( 1 ) );
                for ( String row : queryList( connection, "SELECT entity_key, entity_value FROM core_datastore WHERE entity_key LIKE 'core.%status.%'",
                        r -> r.getString( 1 ) + "\u0000" + r.getString( 2 ) ) )
                {
                    String [ ] kv = row.split( "\u0000", 2 );
                    snapshot._datastore.put( kv [0], kv [1] );
                }
                for ( String table : list( "alpha_t", "beta_t", "gamma_t", "theme_t" ) )
                {
                    List<String> columns = columns( connection, table );
                    if ( !columns.isEmpty( ) )
                    {
                        int rows = queryList( connection, "SELECT COUNT(*) FROM " + table, r -> r.getString( 1 ) ).stream( ).mapToInt( Integer::parseInt ).sum( );
                        snapshot._tables.put( table, columns );
                        snapshot._rows.put( table, rows );
                    }
                }
                snapshot._connection = null;
            }
            return snapshot;
        }
    }

    private interface Extractor
    {
        String apply( ResultSet r ) throws SQLException;
    }

    private static List<String> queryList( Connection connection, String sql, Extractor extractor )
    {
        List<String> result = new ArrayList<>( );
        try ( Statement statement = connection.createStatement( ); ResultSet r = statement.executeQuery( sql ) )
        {
            while ( r.next( ) )
            {
                result.add( extractor.apply( r ) );
            }
        }
        catch( SQLException e )
        {
            // table not there yet
        }
        return result;
    }

    private static List<String> columns( Connection connection, String table ) throws SQLException
    {
        DatabaseMetaData metaData = connection.getMetaData( );
        String pattern = metaData.storesUpperCaseIdentifiers( ) ? table.toUpperCase( Locale.ROOT ) : table;
        List<String> columns = new ArrayList<>( );
        try ( ResultSet r = metaData.getColumns( connection.getCatalog( ), connection.getSchema( ), pattern, null ) )
        {
            while ( r.next( ) )
            {
                columns.add( r.getString( "COLUMN_NAME" ).toLowerCase( Locale.ROOT ) );
            }
        }
        return columns;
    }

    /** database state between startups */
    private static final class Snapshot
    {
        List<String> _dbcl = new ArrayList<>( );
        List<String> _log = new ArrayList<>( );
        Map<String, String> _datastore = new TreeMap<>( );
        Map<String, List<String>> _tables = new LinkedHashMap<>( );
        Map<String, Integer> _rows = new LinkedHashMap<>( );
        Connection _connection;
    }

    /** one application startup and what it did */
    private static final class Start
    {
        final String label;
        Path _out;
        Path _dryRun;
        final List<String> included = new ArrayList<>( );
        final List<String> syncCandidates = new ArrayList<>( );
        final List<String> refused = new ArrayList<>( );
        Path _log;
        String error;
        String crashed;
        boolean ok;
        List<String> executed = new ArrayList<>( );
        List<String> dbclNew = new ArrayList<>( );
        List<String> synced = new ArrayList<>( );
        List<String> skipped = new ArrayList<>( );
        Map<String, String> datastore = new TreeMap<>( );
        Map<String, String> datastoreChanges = new TreeMap<>( );
        Snapshot _after;

        Start( String label )
        {
            this.label = label;
        }

        void readResult( ) throws IOException
        {
            if ( !Files.exists( _out ) )
            {
                error = "no result (JVM failed, see the log)";
                return;
            }
            for ( String line : Files.readAllLines( _out ) )
            {
                if ( line.startsWith( "included=" ) )
                {
                    included.add( line.substring( 9 ) );
                }
                else if ( line.startsWith( "synced=" ) )
                {
                    syncCandidates.add( line.substring( 7 ) );
                }
                else if ( line.startsWith( "refused=" ) )
                {
                    refused.add( line.substring( 8 ) );
                }
                else if ( line.startsWith( "error=" ) )
                {
                    error = line.substring( 6 );
                }
                else if ( line.startsWith( "crashed=" ) )
                {
                    crashed = line.substring( 8 );
                }
                else if ( "ok".equals( line ) )
                {
                    ok = true;
                }
            }
        }

        void observe( Snapshot before, Snapshot after )
        {
            _after = after;
            List<String> log = new ArrayList<>( after._log );
            before._log.forEach( log::remove );
            executed = log;
            dbclNew = after._dbcl.stream( ).filter( r -> !before._dbcl.contains( r ) ).collect( Collectors.toList( ) );
            synced = dbclNew.stream( ).filter( r -> r.endsWith( " EXECUTED" ) ).map( r -> r.substring( 0, r.lastIndexOf( ' ' ) ) )
                    .filter( r -> !executed.contains( r ) ).collect( Collectors.toList( ) );
            for ( String file : included )
            {
                boolean touched = dbclNew.stream( ).anyMatch( r -> r.startsWith( file + "#" ) ) || executed.stream( ).anyMatch( r -> r.startsWith( file + "#" ) );
                if ( !touched )
                {
                    skipped.add( file );
                }
            }
            datastore = after._datastore;
            after._datastore.forEach( ( k, v ) -> {
                if ( !v.equals( before._datastore.get( k ) ) )
                {
                    datastoreChanges.put( k, v );
                }
            } );
        }

        String log( ) throws IOException
        {
            return Files.exists( _log ) ? new String( Files.readAllBytes( _log ), StandardCharsets.UTF_8 ) : "";
        }

        String dryRunOutput( ) throws IOException
        {
            return Files.exists( _dryRun ) ? new String( Files.readAllBytes( _dryRun ), StandardCharsets.UTF_8 ) : "";
        }

        List<String> columns( String table )
        {
            return _after._tables.getOrDefault( table, Collections.emptyList( ) );
        }

        int rows( String table )
        {
            return _after._rows.getOrDefault( table, 0 );
        }

        int count( String table, String where )
        {
            // counted from the snapshot taken after this start
            if ( "lq_log".equals( table ) )
            {
                String value = where.substring( where.indexOf( '\'' ) + 1, where.lastIndexOf( '\'' ) );
                return (int) _after._log.stream( ).filter( value::equals ).count( );
            }
            String file = where.substring( where.indexOf( '\'' ) + 1, where.lastIndexOf( '\'' ) );
            return (int) _after._dbcl.stream( ).filter( r -> r.startsWith( file + "#" ) ).count( );
        }

        void expectExecuted( List<String> expectedExecuted )
        {
            assertEquals( new TreeSet<>( expectedExecuted ), new TreeSet<>( executed ), label + " : executed" );
            assertEquals( expectedExecuted.size( ), executed.size( ), label + " : each changeset run once" );
        }

        void expect( List<String> expectedExecuted, List<String> expectedSynced )
        {
            assertTrue( error == null, label + " failed : " + error );
            expectExecuted( expectedExecuted );
            assertEquals( new TreeSet<>( expectedSynced ), new TreeSet<>( synced ), label + " : synced" );
        }

        String row( )
        {
            String result = error != null ? "**ERROR** " + error : crashed != null ? "killed (" + crashed + ")" : ok ? "ok" : "?";
            if ( !refused.isEmpty( ) )
            {
                result += " ; refused with an explanation : " + shortList( refused );
            }
            String tables = _after._tables.entrySet( ).stream( )
                    .map( e -> e.getKey( ) + "(" + String.join( ",", e.getValue( ) ) + ") rows=" + _after._rows.get( e.getKey( ) ) )
                    .collect( Collectors.joining( "<br>" ) );
            String ds = datastoreChanges.entrySet( ).stream( ).map( e -> shortKey( e.getKey( ) ) + "=" + e.getValue( ) ).collect( Collectors.joining( "<br>" ) );
            return "| " + label + " | " + shortList( included ) + " | " + shortList( executed ) + " | " + shortList( synced ) + " | " + shortList( skipped )
                    + " | " + shortList( dbclNew ) + " | " + ds + " | " + tables + " | " + result.replace( "|", "/" ) + " |\n";
        }

        private static String shortKey( String key )
        {
            return key.replace( "core.plugins.status.", "" ).replace( "core.themes.status.", "theme:" ).replace( "core.theme.status.", "theme:" );
        }

        private static String shortList( List<String> paths )
        {
            return paths.stream( ).map( p -> p.replace( "sql/plugins/", "" ).replace( "sql/themes/", "" ).replace( "sql/", "" ) )
                    .collect( Collectors.joining( "<br>" ) );
        }
    }
}
