package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import fr.paris.lutece.plugins.liquibase.PluginMeta;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.core.HsqlDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.DirectoryResourceAccessor;

/**
 * A first installation killed while it creates the tables of the core, on a database that commits each CREATE TABLE : the next start
 * creates them again. A v7 database, which has rows, is never taken for one : the create script would drop its tables.
 */
public class InterruptedCoreCreationTest
{
    private static final String CREATE_FILE = "sql/create_db_lutece_core.sql";
    private static final String CREATE = "--liquibase formatted sql\n--changeset core:create_db_lutece_core.sql\n"
            + "DROP TABLE IF EXISTS core_a;\nCREATE TABLE core_a (id INT);\nDROP TABLE IF EXISTS core_b;\nCREATE TABLE core_b (id INT);\n";

    @TempDir
    Path _site;

    @AfterEach
    public void restore( )
    {
        LiquibaseContextFixture.restore( );
    }

    @Test
    public void theInstallationStartsAgainAndEnds( ) throws Exception
    {
        try ( Connection check = halfInstalled( "cut" ) )
        {
            Connection connection = connect( "cut" );
            try ( LogCapture log = new LogCapture( "lutece.init", Level.WARN ) )
            {
                LiquibaseRunnerContext.init( connection );
                assertTrue( log.text( ).contains( "a former run stopped while it created the tables of the core" ), log.text( ) );
            }
            assertTrue( LiquibaseRunnerContext.isEmptyDb( ) );
            site( CREATE );
            HsqlDatabase database = new HsqlDatabase( );
            database.setConnection( new JdbcConnection( connection ) );
            LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (Writer) null );
            assertEquals( 0, count( check, "SELECT COUNT(*) FROM core_b" ), "the table the former run had not created" );
            assertEquals( 1, count( check, "SELECT COUNT(*) FROM DATABASECHANGELOG WHERE EXECTYPE = 'EXECUTED'" ) );
        }
        assertEquals( "8.0.0", LiquibaseContextFixture.DATASTORE.get( "core.plugins.status.core.version" ) );
    }

    @Test
    public void aSingleRowIsEnoughToKeepTheTables( ) throws Exception
    {
        try ( Connection connection = halfInstalled( "v7" ); Statement statement = connection.createStatement( ) )
        {
            statement.execute( "CREATE TABLE \"Mixed Case\" (id INT)" );
            LiquibaseRunnerContext.init( connection );
            assertTrue( LiquibaseRunnerContext.isEmptyDb( ), "no row yet" );
            statement.execute( "INSERT INTO \"Mixed Case\" (id) VALUES (1)" );
            LiquibaseRunnerContext.init( connection );
            assertFalse( LiquibaseRunnerContext.isEmptyDb( ) );
        }
    }

    @Test
    public void onlyWhenTheCreateScriptIsNotRecordedAndLiquibaseRan( ) throws Exception
    {
        try ( Connection connection = halfInstalled( "recorded" ); Statement statement = connection.createStatement( ) )
        {
            statement.execute( "UPDATE DATABASECHANGELOG SET FILENAME = '" + CREATE_FILE + "'" );
            LiquibaseRunnerContext.init( connection );
            assertFalse( LiquibaseRunnerContext.isEmptyDb( ), "the core is created" );
            statement.execute( "DROP TABLE DATABASECHANGELOG" );
            LiquibaseRunnerContext.init( connection );
            assertFalse( LiquibaseRunnerContext.isEmptyDb( ), "liquibase never ran : a database to take over" );
        }
    }

    /** The same on a real MariaDB, MySQL or PostgreSQL, the script stopped by an error after its first table (see SessionLockDatabaseTest) */
    @Test
    @EnabledIfSystemProperty( named = "lqlock.url", matches = ".+" )
    public void onARealDatabase( ) throws Exception
    {
        LiquibaseContextFixture.reset( true, true, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "core", "8.0.0" );
        boolean bPostgresql = System.getProperty( "lqlock.url" ).startsWith( "jdbc:postgresql:" );
        try ( Connection check = real( ); Statement statement = check.createStatement( ) )
        {
            for ( String strTable : new String [ ] {
                    "core_a", "core_b", "DATABASECHANGELOG", "DATABASECHANGELOGLOCK", StartedChangesets.TABLE
            } )
            {
                statement.execute( "DROP TABLE IF EXISTS " + strTable );
            }
            site( CREATE.replace( "CREATE TABLE core_b (id INT)", "CREATE TABLE core_b (id NOSUCHTYPE)" ) );
            assertThrows( Exception.class, ( ) -> run( real( ) ) );
            assertEquals( bPostgresql ? 0 : 1, count( check, "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = 'core_a' AND table_schema = "
                    + ( bPostgresql ? "current_schema()" : "DATABASE()" ) ), "committed alone by MySQL and MariaDB" );
            site( CREATE );
            run( real( ) );
            assertEquals( 0, count( check, "SELECT COUNT(*) FROM core_a" ) );
            assertEquals( 0, count( check, "SELECT COUNT(*) FROM core_b" ), "created by the second start" );
            assertEquals( 1, count( check, "SELECT COUNT(*) FROM DATABASECHANGELOG WHERE EXECTYPE = 'EXECUTED'" ) );
            statement.execute( "INSERT INTO core_a (id) VALUES (1)" );
            run( real( ) );
            assertEquals( 1, count( check, "SELECT COUNT(*) FROM core_a" ), "a later start keeps the rows" );
            statement.execute( "DROP TABLE core_a" );
            statement.execute( "DROP TABLE core_b" );
        }
    }

    private static Connection real( ) throws SQLException
    {
        return DriverManager.getConnection( System.getProperty( "lqlock.url" ), System.getProperty( "lqlock.user" ), System.getProperty( "lqlock.password" ) );
    }

    private void run( Connection connection ) throws Exception
    {
        LiquibaseRunnerContext.init( connection );
        Database database = DatabaseFactory.getInstance( ).findCorrectDatabaseImplementation( new JdbcConnection( connection ) );
        LiquibaseRunner.execute( connection, database, new DirectoryResourceAccessor( _site ), (Writer) null );
    }

    private void site( String strCreate ) throws IOException
    {
        Files.createDirectories( _site.resolve( "db" ) );
        for ( String strChangelog : new String [ ] {
                "changelog.xml", "changelog-pre.xml", "changelog-sync.xml"
        } )
        {
            try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "db/" + strChangelog ) )
            {
                if ( in != null )
                {
                    Files.copy( in, _site.resolve( "db" ).resolve( strChangelog ), StandardCopyOption.REPLACE_EXISTING );
                }
            }
        }
        Files.createDirectories( _site.resolve( "sql" ) );
        Files.write( _site.resolve( CREATE_FILE ), strCreate.getBytes( StandardCharsets.UTF_8 ) );
    }

    /** a database after the preliminary scripts and the first table of the core, the create script not recorded */
    private static Connection halfInstalled( String strName ) throws SQLException
    {
        LiquibaseContextFixture.reset( false, false, true, true, false, false );
        PluginMeta.getPluginsMeta( ).put( "core", "8.0.0" );
        Connection connection = connect( strName );
        try ( Statement statement = connection.createStatement( ) )
        {
            statement.execute( "CREATE TABLE DATABASECHANGELOG (ID VARCHAR(255) NOT NULL, AUTHOR VARCHAR(255) NOT NULL, FILENAME VARCHAR(255) NOT NULL, "
                    + "DATEEXECUTED TIMESTAMP NOT NULL, ORDEREXECUTED INT NOT NULL, EXECTYPE VARCHAR(10) NOT NULL, MD5SUM VARCHAR(35), "
                    + "DESCRIPTION VARCHAR(255), COMMENTS VARCHAR(255), TAG VARCHAR(255), LIQUIBASE VARCHAR(20), CONTEXTS VARCHAR(255), "
                    + "LABELS VARCHAR(255), DEPLOYMENT_ID VARCHAR(10))" );
            statement.execute( "INSERT INTO DATABASECHANGELOG (ID, AUTHOR, FILENAME, DATEEXECUTED, ORDEREXECUTED, EXECTYPE) "
                    + "VALUES ('prerun', 'core', 'sql/prerun_db_core.sql', CURRENT_TIMESTAMP, 1, 'MARK_RAN')" );
            statement.execute( "CREATE TABLE core_a (id INT)" );
        }
        return connection;
    }

    private static Connection connect( String strName ) throws SQLException
    {
        return DriverManager.getConnection( "jdbc:hsqldb:mem:core-cut-" + strName, "SA", "" );
    }

    private static int count( Connection connection, String strSql ) throws SQLException
    {
        try ( Statement statement = connection.createStatement( ); ResultSet result = statement.executeQuery( strSql ) )
        {
            result.next( );
            return result.getInt( 1 );
        }
    }
}
