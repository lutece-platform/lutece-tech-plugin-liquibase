package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LUT-36055 : a takeover start (first liquibase run, migration mode) of a MySQL / MariaDB database holding MyISAM tables stops in
 * {@link LiquibaseRunnerContext#init(Connection)}, before liquibase writes anything ; liquibase.accept.myisam.tables=true turns the stop
 * into a WARN ; outside a takeover it is a WARN ; an empty database whose default engine is MyISAM gets a WARN ; other databases are not
 * checked.
 */
public class MyIsamCheckTest
{
    private final List<String> _listSql = new ArrayList<>( );

    @AfterEach
    public void restore( )
    {
        LiquibaseContextFixture.PROPERTIES.clear( );
        LiquibaseContextFixture.restore( );
    }

    @Test
    public void testTakeoverStopsBeforeAnyWriteAndStopsAgainAtTheRestart( ) throws Exception
    {
        List<String> tables = new ArrayList<>( );
        for ( int i = 1; i <= 12; i++ )
        {
            tables.add( String.format( "core_t%02d", i ) );
        }
        LiquibaseContextFixture.reset( false, false, false, false, false, false );
        for ( int start = 1; start <= 2; start++ )
        {
            Connection connection = mysql( false, tables, "InnoDB" );
            IllegalStateException e = assertThrows( IllegalStateException.class, ( ) -> LiquibaseRunnerContext.init( connection ),
                    "start " + start + " stops" );
            String message = e.getMessage( );
            assertTrue( message.contains( "12 MyISAM table(s)" ), message );
            assertTrue( message.contains( "core_t01" ) && message.contains( "core_t10" ) && !message.contains( "core_t11" ), message );
            assertTrue( message.contains( LiquibaseRunnerContext.SQL_MYISAM_CONVERSION ), message );
            assertTrue( message.contains( "backed up" ) && message.contains( "application stopped" ) && message.contains( "step 0" ), message );
            assertTrue( message.contains( "liquibase.accept.myisam.tables" ), message );
            // nothing but reads
            assertTrue( _listSql.stream( ).allMatch( s -> s.startsWith( "SELECT" ) ), _listSql.toString( ) );
            assertTrue( LiquibaseContextFixture.WRITES.isEmpty( ), LiquibaseContextFixture.WRITES.toString( ) );
            _listSql.clear( );
        }
    }

    @Test
    public void testMigrationModeIsATakeover( ) throws Exception
    {
        LiquibaseContextFixture.reset( false, false, false, false, false, false );
        LiquibaseContextFixture.PROPERTIES.put( "liquibase.migration.mode", "true" );
        Connection connection = mysql( true, List.of( "core_admin_user" ), "InnoDB" );
        assertThrows( IllegalStateException.class, ( ) -> LiquibaseRunnerContext.init( connection ) );
    }

    @Test
    public void testAcceptedWithAWarn( ) throws Exception
    {
        LiquibaseContextFixture.reset( false, false, false, false, false, false );
        LiquibaseContextFixture.PROPERTIES.put( "liquibase.accept.myisam.tables", "true" );
        try ( LogCapture log = new LogCapture( ) )
        {
            LiquibaseRunnerContext.init( mysql( false, List.of( "core_admin_user", "forms_form" ), "InnoDB" ) );
            assertTrue( log.text( ).contains( "liquibase.accept.myisam.tables=true" ), log.text( ) );
            assertTrue( log.text( ).contains( "2 MyISAM table(s) (core_admin_user, forms_form)" ), log.text( ) );
            assertTrue( log.text( ).contains( "only moves the failure" ), log.text( ) );
        }
    }

    @Test
    public void testOutsideATakeoverOnlyAWarn( ) throws Exception
    {
        LiquibaseContextFixture.reset( false, false, false, false, false, false );
        try ( LogCapture log = new LogCapture( ) )
        {
            // DATABASECHANGELOG present, no migration mode : a site already on v8
            LiquibaseRunnerContext.init( mysql( true, List.of( "old_table" ), "InnoDB" ) );
            assertFalse( LiquibaseRunnerContext.isLiquibaseNeverRan( ) );
            assertTrue( log.text( ).contains( "1 MyISAM table(s) (old_table)" ), log.text( ) );
        }
    }

    @Test
    public void testNoMyIsamTableNothing( ) throws Exception
    {
        LiquibaseContextFixture.reset( false, false, false, false, false, false );
        try ( LogCapture log = new LogCapture( ) )
        {
            LiquibaseRunnerContext.init( mysql( false, List.of( ), "InnoDB" ) );
            assertFalse( log.text( ).contains( "MyISAM" ), log.text( ) );
        }
    }

    @Test
    public void testEmptyDatabaseWithMyIsamAsDefaultEngine( ) throws Exception
    {
        LiquibaseContextFixture.reset( false, false, false, false, false, false );
        try ( LogCapture log = new LogCapture( ) )
        {
            _bEmpty = true;
            LiquibaseRunnerContext.init( mysql( false, List.of( ), "MyISAM" ) );
            assertTrue( LiquibaseRunnerContext.isEmptyDb( ) );
            assertTrue( log.text( ).contains( "default storage engine of the server is MyISAM" ), log.text( ) );
        }
    }

    @Test
    public void testOtherDatabasesNotChecked( ) throws Exception
    {
        LiquibaseContextFixture.reset( false, false, false, false, false, false );
        try ( Connection connection = DriverManager.getConnection( "jdbc:hsqldb:mem:myisam-check", "SA", "" );
                Statement statement = connection.createStatement( ) )
        {
            statement.execute( "CREATE TABLE core_datastore (entity_key VARCHAR(255))" );
            // a takeover of a non empty database without DATABASECHANGELOG : no information_schema.tables.engine on HSQLDB, no stop
            LiquibaseRunnerContext.init( connection );
            assertTrue( LiquibaseRunnerContext.isLiquibaseNeverRan( ) );
            assertFalse( LiquibaseRunnerContext.isEmptyDb( ) );
        }
        assertFalse( LiquibaseRunnerContext.isMysqlOrMariadb( mysqlUrl( "jdbc:postgresql://db:5432/lutece" ) ) );
        assertTrue( LiquibaseRunnerContext.isMysqlOrMariadb( mysqlUrl( "jdbc:mysql://db:3306/lutece" ) ) );
        assertTrue( LiquibaseRunnerContext.isMysqlOrMariadb( mysqlUrl( "jdbc:mariadb://db:3306/lutece" ) ) );
    }

    // ------------------------------------------------------------------ fake MariaDB connection

    private boolean _bEmpty;

    private static Connection mysqlUrl( String strUrl )
    {
        DatabaseMetaData metaData = proxy( DatabaseMetaData.class, ( p, m, a ) -> "getURL".equals( m.getName( ) ) ? strUrl : null );
        return proxy( Connection.class, ( p, m, a ) -> "getMetaData".equals( m.getName( ) ) ? metaData : null );
    }

    /**
     * A MariaDB connection : a table core_datastore (unless empty), DATABASECHANGELOG if asked, the given MyISAM tables, the default engine
     */
    private Connection mysql( boolean bChangelog, List<String> myisamTables, String strDefaultEngine )
    {
        DatabaseMetaData metaData = proxy( DatabaseMetaData.class, ( p, m, a ) -> {
            switch( m.getName( ) )
            {
                case "getURL":
                    return "jdbc:mariadb://db:3306/lutece";
                case "storesLowerCaseIdentifiers":
                case "storesUpperCaseIdentifiers":
                    return false;
                case "getTables":
                    String pattern = (String) a [2];
                    List<String> names = new ArrayList<>( );
                    if ( "%".equals( pattern ) )
                    {
                        if ( !_bEmpty )
                        {
                            names.add( "core_datastore" );
                        }
                        if ( bChangelog )
                        {
                            names.add( "DATABASECHANGELOG" );
                        }
                    }
                    else if ( bChangelog && "DATABASECHANGELOG".equalsIgnoreCase( pattern ) )
                    {
                        names.add( "DATABASECHANGELOG" );
                    }
                    return rows( names );
                default:
                    return null;
            }
        } );
        Statement statement = proxy( Statement.class, ( p, m, a ) -> {
            if ( "executeQuery".equals( m.getName( ) ) )
            {
                String sql = (String) a [0];
                _listSql.add( sql );
                if ( sql.contains( "engine = 'MyISAM'" ) )
                {
                    return rows( myisamTables );
                }
                if ( sql.contains( "@@default_storage_engine" ) )
                {
                    return rows( List.of( strDefaultEngine ) );
                }
                // the count of the core create script in DATABASECHANGELOG
                return rows( List.of( "0" ) );
            }
            return null;
        } );
        return proxy( Connection.class, ( p, m, a ) -> {
            switch( m.getName( ) )
            {
                case "getMetaData":
                    return metaData;
                case "createStatement":
                    return statement;
                default:
                    return null;
            }
        } );
    }

    /** a result set of one column */
    private static ResultSet rows( List<String> values )
    {
        Iterator<String> iterator = values.iterator( );
        String [ ] current = new String [ 1];
        return proxy( ResultSet.class, ( p, m, a ) -> {
            switch( m.getName( ) )
            {
                case "next":
                    boolean bNext = iterator.hasNext( );
                    current [0] = bNext ? iterator.next( ) : null;
                    return bNext;
                case "getString":
                    return current [0];
                case "getInt":
                    return Integer.parseInt( current [0] );
                default:
                    return null;
            }
        } );
    }

    @SuppressWarnings( "unchecked" )
    private static <T> T proxy( Class<T> clazz, InvocationHandler handler )
    {
        return (T) Proxy.newProxyInstance( MyIsamCheckTest.class.getClassLoader( ), new Class<?> [ ] {
                clazz
        }, handler );
    }
}
