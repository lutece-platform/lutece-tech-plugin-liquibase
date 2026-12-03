package fr.paris.lutece.plugins.liquibase;

import java.io.IOException;
import java.io.Writer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Output of a dry run, shared by the successive liquibase runs of a startup (pre-execution scripts, main changelog,
 * changelog sync).
 *
 * On a database where the liquibase tables do not exist yet, each run outputs their creation and the initialization of the
 * lock table : the file would create DATABASECHANGELOGLOCK and DATABASECHANGELOG several times, and fail when a DBA runs it.
 * The second and following occurrences of these statements are dropped, with the comment line liquibase writes before
 * each of them. Everything else is written unchanged (the lock and unlock statements of each run can be run again).
 *
 * The underlying writer is flushed but never closed : its owner closes it.
 */
final class DryRunOutput extends Writer
{
    /** creation of the liquibase tables, and initialization of the lock table, whatever the schema prefix and case */
    private static final Pattern SETUP_STATEMENT = Pattern.compile(
            "^\\s*(CREATE TABLE \\S*DATABASECHANGELOG(LOCK)? \\(|DELETE FROM \\S*DATABASECHANGELOGLOCK\\s*;|INSERT INTO \\S*DATABASECHANGELOGLOCK \\(ID, LOCKED\\)).*",
            Pattern.CASE_INSENSITIVE );
    private static final Pattern SETUP_COMMENT = Pattern.compile( "^-- (Create Database Lock Table|Initialize Database Lock Table|Create Database Change Log Table)\\s*$" );

    private final Writer _out;
    private final StringBuilder _line = new StringBuilder( );
    private final Set<String> _setupStatements = new HashSet<>( );
    private String _pendingComment;

    /**
     * @param out the dry run file
     */
    DryRunOutput( Writer out )
    {
        _out = out;
    }

    @Override
    public void write( char [ ] cbuf, int off, int len ) throws IOException
    {
        for ( int i = off; i < off + len; i++ )
        {
            char c = cbuf [i];
            _line.append( c );
            if ( c == '\n' )
            {
                line( _line.toString( ) );
                _line.setLength( 0 );
            }
        }
    }

    private void line( String line ) throws IOException
    {
        String content = line.trim( );
        if ( SETUP_COMMENT.matcher( content ).matches( ) )
        {
            emitPendingComment( );
            _pendingComment = line;
            return;
        }
        if ( SETUP_STATEMENT.matcher( content ).matches( ) )
        {
            String key = content.toUpperCase( Locale.ROOT ).replaceAll( "\\s+", " " );
            if ( !_setupStatements.add( key ) )
            {
                // already output by a previous run : dropped with its comment
                _pendingComment = null;
                return;
            }
        }
        if ( !content.isEmpty( ) )
        {
            emitPendingComment( );
        }
        else if ( _pendingComment != null )
        {
            // blank line between the comment and its statement : decide when the statement comes
            return;
        }
        _out.write( line );
    }

    private void emitPendingComment( ) throws IOException
    {
        if ( _pendingComment != null )
        {
            _out.write( _pendingComment );
            _pendingComment = null;
        }
    }

    @Override
    public void flush( ) throws IOException
    {
        _out.flush( );
    }

    @Override
    public void close( ) throws IOException
    {
        emitPendingComment( );
        if ( _line.length( ) > 0 )
        {
            _out.write( _line.toString( ) );
            _line.setLength( 0 );
        }
        _out.flush( );
    }
}
