package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import fr.paris.lutece.utils.sql.SqlRegexpHelper;

/**
 * The rewriting rules of build.properties (copy of build-config in lqtest/build.properties) give the outputs recorded in
 * lqtest/rewrite-witness.txt. A rule that rewrote a changeset already run on a database is frozen : a new output would change the
 * checksum of that changeset and stop the startup of that database (ValidationFailedException).
 */
public class RewriteRulesWitnessTest
{
    @Test
    public void rulesGiveTheRecordedOutputs( ) throws Exception
    {
        List<String> failures = new ArrayList<>( );
        int count = 0;
        try ( InputStream in = getClass( ).getClassLoader( ).getResourceAsStream( "lqtest/rewrite-witness.txt" );
                BufferedReader reader = new BufferedReader( new InputStreamReader( in, StandardCharsets.UTF_8 ) ) )
        {
            String line;
            while ( ( line = reader.readLine( ) ) != null )
            {
                if ( line.isBlank( ) || line.startsWith( "#" ) )
                {
                    continue;
                }
                String [ ] parts = line.split( "\\|", 3 );
                SqlRegexpHelper helper = new SqlRegexpHelper( ( ) -> getClass( ).getClassLoader( ).getResourceAsStream( "lqtest/build.properties" ),
                        parts [0] );
                String expected = parts [2].replace( "\\n", "\n" );
                String actual = helper.filter( parts [1] );
                count++;
                if ( !expected.equals( actual ) )
                {
                    failures.add( parts [0] + " : " + parts [1] + "\n  expected : " + expected + "\n  actual   : " + actual );
                }
            }
        }
        assertTrue( count > 20, "witness lines read : " + count );
        assertEquals( "", String.join( "\n", failures ) );
    }
}
