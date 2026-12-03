package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.StringWriter;

import org.junit.jupiter.api.Test;

/**
 * The dry run output keeps one creation of the liquibase tables when the successive runs of a startup (pre-execution
 * scripts, main changelog, sync) each output it on a database where they do not exist.
 */
public class DryRunOutputTest
{
    private static final String RUN = "-- Create Database Lock Table\n"
            + "CREATE TABLE lq.DATABASECHANGELOGLOCK (ID INT NOT NULL, LOCKED BIT NOT NULL, CONSTRAINT PK_DATABASECHANGELOGLOCK PRIMARY KEY (ID));\n\n"
            + "-- Initialize Database Lock Table\nDELETE FROM lq.DATABASECHANGELOGLOCK;\n\nINSERT INTO lq.DATABASECHANGELOGLOCK (ID, LOCKED) VALUES (1, 0);\n\n"
            + "-- Lock Database\nUPDATE lq.DATABASECHANGELOGLOCK SET LOCKED = 1 WHERE ID = 1 AND LOCKED = 0;\n\n"
            + "-- Create Database Change Log Table\nCREATE TABLE lq.DATABASECHANGELOG (ID VARCHAR(255) NOT NULL, FILENAME VARCHAR(255) NOT NULL);\n\n"
            + "-- Changeset %s\nINSERT INTO lq.DATABASECHANGELOG (ID, FILENAME) VALUES ('%s', 'x');\n\n"
            + "-- Release Database Lock\nUPDATE lq.DATABASECHANGELOGLOCK SET LOCKED = 0 WHERE ID = 1;\n\n";

    private static int count( String text, String part )
    {
        return text.split( java.util.regex.Pattern.quote( part ), -1 ).length - 1;
    }

    @Test
    public void tablesAreCreatedOnce( ) throws IOException
    {
        StringWriter file = new StringWriter( );
        DryRunOutput output = new DryRunOutput( file );
        for ( String run : new String [ ] { "prerun", "main", "sync" } )
        {
            // written in pieces, flushed after each run as liquibase does
            String text = String.format( RUN, run, run );
            output.write( text.substring( 0, 50 ) );
            output.write( text.substring( 50 ) );
            output.flush( );
        }
        output.close( );
        String out = file.toString( );
        assertEquals( 1, count( out, "CREATE TABLE lq.DATABASECHANGELOGLOCK" ) );
        assertEquals( 1, count( out, "CREATE TABLE lq.DATABASECHANGELOG " ) );
        assertEquals( 1, count( out, "DELETE FROM lq.DATABASECHANGELOGLOCK" ) );
        assertEquals( 1, count( out, "INSERT INTO lq.DATABASECHANGELOGLOCK" ) );
        assertEquals( 1, count( out, "-- Create Database Lock Table" ) );
        assertEquals( 1, count( out, "-- Create Database Change Log Table" ) );
        assertEquals( 1, count( out, "-- Initialize Database Lock Table" ) );
        assertEquals( 3, count( out, "SET LOCKED = 1" ), "each run locks" );
        assertEquals( 3, count( out, "SET LOCKED = 0" ), "and unlocks" );
        for ( String run : new String [ ] { "prerun", "main", "sync" } )
        {
            assertTrue( out.contains( "VALUES ('" + run + "', 'x')" ) );
        }
    }

    @Test
    public void lowerCaseSchemaOfPostgresqlIsRecognized( ) throws IOException
    {
        StringWriter file = new StringWriter( );
        DryRunOutput output = new DryRunOutput( file );
        String create = "CREATE TABLE public.databasechangelog (id VARCHAR(255) NOT NULL);\n";
        output.write( create + create + "SELECT 1;" );
        output.close( );
        assertEquals( 1, count( file.toString( ), "CREATE TABLE public.databasechangelog" ) );
        assertTrue( file.toString( ).endsWith( "SELECT 1;" ), "an unterminated last line is written on close" );
    }
}
