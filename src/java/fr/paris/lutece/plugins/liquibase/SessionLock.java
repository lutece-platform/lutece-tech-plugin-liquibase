package fr.paris.lutece.plugins.liquibase;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import liquibase.database.Database;
import liquibase.database.core.MySQLDatabase;
import liquibase.database.core.PostgresDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.DatabaseException;

/**
 * A lock of the database session of a run : GET_LOCK on MySQL and MariaDB, a session advisory lock on PostgreSQL. The database gives it
 * back by itself when the connection dies (instance killed, server stopped during a changeset). It is taken on the very connection that
 * executes the changesets : whoever gets it knows that the run which held it is over, however long it took, without clock nor delay.
 *
 * It completes the row of DATABASECHANGELOGLOCK, it does not replace it : the instances with another version of the plugin, and the
 * other tools, only know the row.
 */
final class SessionLock
{
    private static final Logger LOG_INIT = LogManager.getLogger( "lutece.init" );
    private static final int MAX_SERVER_LENGTH = 64;
    private static final int HASH_LENGTH = 16;

    private final Database _database;
    private final Dialect _dialect;
    private final String _strServer;
    private final long _lSession;
    private final String _strName;
    private final long _lKey;
    private boolean _bHeld;

    /** The statements of a database engine */
    private enum Dialect
    {
        // GET_LOCK is global to the server : the name holds the schema
        MYSQL( "SELECT CONNECTION_ID()", "SELECT CONCAT(@@hostname, ':', @@port)", "SELECT GET_LOCK(?, 0)", "SELECT RELEASE_LOCK(?)",
                "SELECT IS_USED_LOCK(?) = CONNECTION_ID()", "SELECT IS_USED_LOCK(?)", "KILL %d" ),
        POSTGRESQL( "SELECT pg_backend_pid()", "SELECT COALESCE(host(inet_server_addr()), 'local') || ':' || COALESCE(inet_server_port(), 0)",
                "SELECT CASE WHEN pg_try_advisory_lock(?) THEN 1 ELSE 0 END", "SELECT CASE WHEN pg_advisory_unlock(?) THEN 1 ELSE 0 END",
                "SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory' AND objsubid = 1 AND granted AND pid = pg_backend_pid()"
                        + " AND ((classid::bigint << 32) | objid::bigint) = ?",
                "SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND objsubid = 1 AND granted"
                        + " AND ((classid::bigint << 32) | objid::bigint) = ?",
                "SELECT pg_terminate_backend(%d)" );

        private final String _strSession;
        private final String _strServer;
        private final String _strAcquire;
        private final String _strRelease;
        private final String _strHeld;
        private final String _strHolder;
        private final String _strKill;

        Dialect( String strSession, String strServer, String strAcquire, String strRelease, String strHeld, String strHolder, String strKill )
        {
            _strSession = strSession;
            _strServer = strServer;
            _strAcquire = strAcquire;
            _strRelease = strRelease;
            _strHeld = strHeld;
            _strHolder = strHolder;
            _strKill = strKill;
        }
    }

    private SessionLock( Database database, Dialect dialect, String strServer, long lSession )
    {
        _database = database;
        _dialect = dialect;
        _strServer = strServer.length( ) > MAX_SERVER_LENGTH ? hash( strServer ) : strServer;
        _lSession = lSession;
        String strTable = database.getLiquibaseCatalogName( ) + "." + database.getLiquibaseSchemaName( ) + "." + database.getDatabaseChangeLogLockTableName( );
        _strName = "lutece-liquibase-" + hash( strTable );
        _lKey = ByteBuffer.wrap( digest( _strName ) ).getLong( );
    }

    /**
     * @param database
     *            the database of the run
     * @return the session lock of its connection, not taken ; null when the database has none, or when the connection does not keep the
     *         same database session from one transaction to the next (a pooler in transaction mode between the site and the database)
     */
    static SessionLock of( Database database )
    {
        Dialect dialect = database instanceof PostgresDatabase ? Dialect.POSTGRESQL : database instanceof MySQLDatabase ? Dialect.MYSQL : null;
        if ( dialect == null || !( database.getConnection( ) instanceof JdbcConnection ) )
        {
            return null;
        }
        try
        {
            Connection connection = connection( database );
            long lSession = Long.parseLong( read( connection, dialect._strSession ) );
            String strServer = read( connection, dialect._strServer );
            for ( int i = 0; i < 2; i++ )
            {
                database.commit( );
                if ( lSession != Long.parseLong( read( connection, dialect._strSession ) ) )
                {
                    LOG_INIT.warn( "LiquibaseRunner : the database session changes from one transaction to the next (connection pooler in transaction mode) : "
                            + "a lock left by a killed run will have to be released by hand" );
                    return null;
                }
            }
            return strServer == null ? null : new SessionLock( database, dialect, strServer, lSession );
        }
        catch( SQLException | DatabaseException | RuntimeException e )
        {
            LOG_INIT.warn( "LiquibaseRunner : no session lock on this database, a lock left by a killed run will have to be released by hand : {}",
                    e.getMessage( ) );
            rollback( database );
            return null;
        }
    }

    /** @return the identity the database server gives of itself : a session lock is worth on that server only */
    String getServer( )
    {
        return _strServer;
    }

    /** @return the number of the database session of the connection */
    long getSession( )
    {
        return _lSession;
    }

    /**
     * @param lSession
     *            the number of a session
     * @return the statement that ends it
     */
    String killStatement( long lSession )
    {
        return String.format( _dialect._strKill, lSession );
    }

    /** @return whether this object took the lock and did not give it back */
    boolean isHeld( )
    {
        return _bHeld;
    }

    /**
     * Takes the lock if no other session holds it, without waiting
     *
     * @return whether the lock is taken
     */
    boolean tryAcquire( )
    {
        // both engines let a session take its lock several times : it would have to be given back as many times
        if ( !_bHeld )
        {
            _bHeld = execute( _dialect._strAcquire );
        }
        return _bHeld;
    }

    /** @return whether the database still knows the lock as held by this session : false once the connection died or was replaced */
    boolean isStillHeld( )
    {
        return _bHeld && execute( _dialect._strHeld );
    }

    /**
     * @return whether the session of this connection holds the lock, even if this object did not take it : the row of a run that names the
     *         number of this session is then not the one of a dead run
     */
    boolean isHeldBySession( )
    {
        return query( _dialect._strHeld ) == 1;
    }

    /** @return the number of the session that holds the lock, 0 when no session holds it or when it cannot be read */
    long getHolderSession( )
    {
        return query( _dialect._strHolder );
    }

    /** Gives the lock back ; the connection returns to the pool of the application, where it would keep it */
    void release( )
    {
        if ( _bHeld )
        {
            _bHeld = false;
            execute( _dialect._strRelease );
        }
    }

    private boolean execute( String strSql )
    {
        return query( strSql ) == 1;
    }

    /** @return the number the statement gives, 0 when it gives none or fails */
    private long query( String strSql )
    {
        try ( PreparedStatement statement = connection( _database ).prepareStatement( strSql ) )
        {
            if ( _dialect == Dialect.MYSQL )
            {
                statement.setString( 1, _strName );
            }
            else
            {
                statement.setLong( 1, _lKey );
            }
            try ( ResultSet result = statement.executeQuery( ) )
            {
                return result.next( ) ? result.getLong( 1 ) : 0;
            }
        }
        catch( SQLException e )
        {
            LOG_INIT.debug( "LiquibaseRunner : session lock statement failed : {}", e.getMessage( ) );
            rollback( _database );
            return 0;
        }
    }

    private static Connection connection( Database database )
    {
        return ( (JdbcConnection) database.getConnection( ) ).getUnderlyingConnection( );
    }

    private static String read( Connection connection, String strSql ) throws SQLException
    {
        try ( PreparedStatement statement = connection.prepareStatement( strSql ); ResultSet result = statement.executeQuery( ) )
        {
            return result.next( ) ? result.getString( 1 ) : null;
        }
    }

    private static void rollback( Database database )
    {
        try
        {
            database.rollback( );
        }
        catch( DatabaseException e )
        {
            LOG_INIT.debug( "LiquibaseRunner : rollback failed : {}", e.getMessage( ) );
        }
    }

    /**
     * @param strText
     *            a text
     * @return a short digest of it
     */
    static String hash( String strText )
    {
        return HexFormat.of( ).formatHex( digest( strText ) ).substring( 0, HASH_LENGTH );
    }

    private static byte [ ] digest( String strText )
    {
        try
        {
            return MessageDigest.getInstance( "SHA-256" ).digest( strText.getBytes( StandardCharsets.UTF_8 ) );
        }
        catch( NoSuchAlgorithmException e )
        {
            throw new IllegalStateException( e );
        }
    }
}
