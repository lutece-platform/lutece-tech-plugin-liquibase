package fr.paris.lutece.plugins.liquibase;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;

import fr.paris.lutece.utils.sql.SqlRegexpHelper;
import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.DirectoryResourceAccessor;

/**
 * One application startup of the scenario tests ({@link SnapshotUpgradeScenariosTest}), run in its own JVM so that every
 * static state (context, liquibase services) starts fresh, as in a real restart.
 *
 * Runs {@link LiquibaseRunner#runChangelogs} with the real liquibase on a real database, the SQL files and changelogs of a
 * site directory, the components declared in a meta file and the properties of a properties file. The datastore is the
 * core_datastore table of the database itself, read and written through its own connection like the core datastore.
 *
 * System properties : lqtest.url, lqtest.user, lqtest.password, lqtest.site, lqtest.meta, lqtest.props, lqtest.out,
 * lqtest.mode (normal, or crashAfterUpdate : stops the JVM right after the main update, before the changelog sync and the
 * datastore update), lqtest.dryrunOut (dry run output, when liquibase.dryrun=true).
 *
 * The result file lists included=, synced= (files given to the changelog sync), then ok or error=.
 */
public final class ScenarioRunner
{
    private ScenarioRunner( )
    {
    }

    /**
     * @param args unused
     * @throws Exception on an unexpected harness failure
     */
    public static void main( String [ ] args ) throws Exception
    {
        System.setProperty( "liquibase.analytics.enabled", "false" );
        String url = System.getProperty( "lqtest.url" );
        String user = System.getProperty( "lqtest.user" );
        String password = System.getProperty( "lqtest.password" );
        Path site = Paths.get( System.getProperty( "lqtest.site" ) );
        Properties props = load( System.getProperty( "lqtest.props" ) );
        Properties meta = load( System.getProperty( "lqtest.meta" ) );
        for ( Map.Entry<Object, Object> entry : meta.entrySet( ) )
        {
            PluginMeta.getPluginsMeta( ).put( (String) entry.getKey( ), (String) entry.getValue( ) );
        }
        String mode = System.getProperty( "lqtest.mode" );
        boolean crashAfterUpdate = "crashAfterUpdate".equals( mode );
        boolean crashAfterSync = "crashAfterSync".equals( mode );
        boolean liquibaseTablesOnly = "liquibaseTablesOnly".equals( mode );

        try ( PrintWriter out = new PrintWriter( Files.newBufferedWriter( Paths.get( System.getProperty( "lqtest.out" ) ), StandardCharsets.UTF_8 ) ) )
        {
            try ( Connection datastoreConnection = DriverManager.getConnection( url, user, password ) )
            {
                LiquibaseRunnerContext.useStore( new JdbcStore( datastoreConnection, props ) );
                Connection connection = DriverManager.getConnection( url, user, password );
                Database database = DatabaseFactory.getInstance( ).findCorrectDatabaseImplementation( new JdbcConnection( connection ) );
                // like LiquibaseRunner.process : SQL rewrite per database when sql/build.properties ships, failOnError forced to false on demand
                Path buildProperties = site.resolve( "sql/build.properties" );
                SqlRegexpHelper helper = Files.exists( buildProperties )
                        ? new SqlRegexpHelper( ( ) -> Files.newInputStream( buildProperties ), SqlRegexpHelper.findDbName( url ) )
                        : null;
                boolean forceFailOnErrorFalse = !Boolean.parseBoolean( props.getProperty( "liquibase.failOnError", "true" ) );
                RegexpFilteringResourceAccessor accessor = new RegexpFilteringResourceAccessor( new DirectoryResourceAccessor( site ), helper,
                        forceFailOnErrorFalse );
                try
                {
                    if ( crashAfterUpdate )
                    {
                        LiquibaseRunnerContext.init( connection );
                        new Liquibase( "db/changelog.xml", accessor, database ).update( new Contexts( ) );
                        report( out );
                        out.println( "crashed=after update, before the changelog sync and the datastore update" );
                        out.flush( );
                        Runtime.getRuntime( ).halt( 3 );
                    }
                    else if ( liquibaseTablesOnly )
                    {
                        // a first startup that dies once liquibase created its tables (before its lock), before any changeset ran
                        Files.write( site.resolve( "db/changelog-empty.xml" ),
                                new String( Files.readAllBytes( site.resolve( "db/changelog-pre.xml" ) ), StandardCharsets.UTF_8 )
                                        .replaceAll( "<includeAll[^>]*>\\s*</includeAll>", "" ).getBytes( StandardCharsets.UTF_8 ) );
                        new Liquibase( "db/changelog-empty.xml", accessor, database ).update( new Contexts( ) );
                        out.println( "crashed=after liquibase created its tables, before any changeset" );
                        out.flush( );
                        Runtime.getRuntime( ).halt( 3 );
                    }
                    else if ( crashAfterSync )
                    {
                        LiquibaseRunnerContext.init( connection );
                        new Liquibase( "db/changelog.xml", accessor, database ).update( new Contexts( ) );
                        LiquibaseRunner.syncUpgradeScripts( database, accessor, null );
                        report( out );
                        out.println( "crashed=after the changelog sync, before the datastore update" );
                        out.flush( );
                        Runtime.getRuntime( ).halt( 3 );
                    }
                    else if ( Boolean.parseBoolean( props.getProperty( "liquibase.dryrun" ) ) )
                    {
                        try ( Writer writer = new OutputStreamWriter( new FileOutputStream( System.getProperty( "lqtest.dryrunOut" ) ), StandardCharsets.UTF_8 ) )
                        {
                            LiquibaseRunner.execute( connection, database, accessor, (Writer) writer );
                        }
                    }
                    else
                    {
                        LiquibaseRunner.execute( connection, database, accessor, (Writer) null );
                    }
                    report( out );
                    out.println( "ok" );
                }
                catch( Throwable e )
                {
                    report( out );
                    Throwable root = e;
                    while ( root.getCause( ) != null )
                    {
                        root = root.getCause( );
                    }
                    out.println( "error=" + ( e.getClass( ).getSimpleName( ) + ": " + root.getMessage( ) ).replaceAll( "\\s+", " " ) );
                    e.printStackTrace( );
                }
            }
        }
        System.exit( 0 );
    }

    private static void report( PrintWriter out )
    {
        try
        {
            LiquibaseRunnerContext.includedFiles( ).forEach( f -> out.println( "included=" + f ) );
            LiquibaseRunnerContext.syncedFiles( ).forEach( f -> out.println( "synced=" + f ) );
            LiquibaseRunnerContext.refusedFiles( ).forEach( f -> out.println( "refused=" + f ) );
        }
        catch( LinkageError e )
        {
            // classes older than LUT-35933 (-Dlqtest.before.classes) : no file lists
        }
    }

    private static Properties load( String path ) throws Exception
    {
        Properties properties = new Properties( );
        try ( InputStream in = new FileInputStream( path ) )
        {
            properties.load( in );
        }
        return properties;
    }

    /** core_datastore through its own connection, properties from a file */
    private static final class JdbcStore implements LiquibaseRunnerContext.Store
    {
        private final Connection _connection;
        private final Properties _props;

        JdbcStore( Connection connection, Properties props )
        {
            _connection = connection;
            _props = props;
        }

        @Override
        public String getProperty( String key )
        {
            return _props.getProperty( key );
        }

        @Override
        public String get( String key )
        {
            try ( PreparedStatement statement = _connection.prepareStatement( "SELECT entity_value FROM core_datastore WHERE entity_key = ?" ) )
            {
                statement.setString( 1, key );
                try ( ResultSet result = statement.executeQuery( ) )
                {
                    return result.next( ) ? result.getString( 1 ) : null;
                }
            }
            catch( SQLException e )
            {
                // no core_datastore table yet
                return null;
            }
        }

        @Override
        public void set( String key, String value )
        {
            try
            {
                try ( PreparedStatement update = _connection.prepareStatement( "UPDATE core_datastore SET entity_value = ? WHERE entity_key = ?" ) )
                {
                    update.setString( 1, value );
                    update.setString( 2, key );
                    if ( update.executeUpdate( ) > 0 )
                    {
                        return;
                    }
                }
                // like DatastoreService.setDataValue : create if absent, update when another instance created it meanwhile
                try ( PreparedStatement insert = _connection.prepareStatement( "INSERT INTO core_datastore ( entity_key, entity_value ) VALUES ( ?, ? )" ) )
                {
                    insert.setString( 1, key );
                    insert.setString( 2, value );
                    insert.executeUpdate( );
                }
                catch( SQLException duplicate )
                {
                    try ( PreparedStatement update = _connection.prepareStatement( "UPDATE core_datastore SET entity_value = ? WHERE entity_key = ?" ) )
                    {
                        update.setString( 1, value );
                        update.setString( 2, key );
                        update.executeUpdate( );
                    }
                }
            }
            catch( SQLException e )
            {
                throw new IllegalStateException( "datastore write failed for " + key, e );
            }
        }
    }
}
