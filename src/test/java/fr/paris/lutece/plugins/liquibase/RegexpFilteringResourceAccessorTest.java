package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import liquibase.resource.DirectoryResourceAccessor;
import liquibase.resource.Resource;

/**
 * Changesets without any statement are left out of the SQL files (LUT-30890)
 */
public class RegexpFilteringResourceAccessorTest
{
    @TempDir
    Path _dir;

    private String read( String path, String content ) throws Exception
    {
        Path file = _dir.resolve( path );
        Files.createDirectories( file.getParent( ) );
        Files.write( file, content.getBytes( StandardCharsets.UTF_8 ) );
        try ( RegexpFilteringResourceAccessor accessor = new RegexpFilteringResourceAccessor( new DirectoryResourceAccessor( _dir ), null, false ) )
        {
            Resource resource = accessor.getAll( path ).get( 0 );
            try ( InputStream in = resource.openInputStream( ) )
            {
                return new String( in.readAllBytes( ), StandardCharsets.UTF_8 );
            }
        }
    }

    @Test
    public void changesetsWithoutStatementAreLeftOut( ) throws Exception
    {
        String sql = read( "sql/plugins/p/upgrade/update_db_p-1.0.0-1.0.1.sql",
                "-- liquibase formatted sql\r\n-- changeset p:empty\r\n-- preconditions onFail:MARK_RAN onError:WARN\r\n\r\n"
                        + "-- changeset p:comments\n/* a block\n comment */\n# a MySQL comment\n-- comment nothing\n"
                        + "-- changeset p:real\nALTER TABLE t ADD c INT;\n"
                        + "--changeset p:inline-comment\n/*E*/'x' ;\n"
                        + "-- changeset p:slash-star-in-comment\n-- runs before (sql/plugins/* sorts first)\nALTER TABLE t ADD d INT;\n" );
        assertEquals( "-- liquibase formatted sql\n-- changeset p:real\nALTER TABLE t ADD c INT;\n--changeset p:inline-comment\n/*E*/'x' ;\n"
                + "-- changeset p:slash-star-in-comment\n-- runs before (sql/plugins/* sorts first)\nALTER TABLE t ADD d INT;\n", sql );
    }

    @Test
    public void fileWithOnlyAnEmptyChangesetKeepsItsHeader( ) throws Exception
    {
        assertEquals( "-- liquibase formatted sql\n", read( "sql/plugins/p/upgrade/update_db_p-1.0.1-1.0.2.sql",
                "-- liquibase formatted sql\n-- changeset p:empty\n-- preconditions onFail:MARK_RAN onError:WARN\n" ) );
    }

    @Test
    public void otherFilesAreUnchanged( ) throws Exception
    {
        String xml = "<databaseChangeLog>\n<!-- changeset x -->\n</databaseChangeLog>\n";
        assertEquals( xml, read( "db/changelog.xml", xml ) );
    }

    @Test
    public void failOnErrorOnlyOnTheDeclarations( )
    {
        assertEquals( "-- changeset p:1 failOnError:false", RegexpFilteringResourceAccessor.injectFailOnErrorFalse( "-- changeset p:1" ) );
        assertEquals( "--changeset p:1 failOnError:false", RegexpFilteringResourceAccessor.injectFailOnErrorFalse( "--changeset p:1" ) );
        assertEquals( "-- changeset p:1 failOnError:true", RegexpFilteringResourceAccessor.injectFailOnErrorFalse( "-- changeset p:1 failOnError:true" ) );
        // a comment in the body of a changeset is part of its checksum (document 6.0.1-7.0.0, workflow-unittree 3.0.2-3.1.0)
        assertEquals( "-- a changeset whose precondition fails is attempted again", RegexpFilteringResourceAccessor
                .injectFailOnErrorFalse( "-- a changeset whose precondition fails is attempted again" ) );
        assertEquals( "-- This changeset rewrites the data of the site.", RegexpFilteringResourceAccessor
                .injectFailOnErrorFalse( "-- This changeset rewrites the data of the site." ) );
    }

    @Test
    public void statementDetection( )
    {
        boolean [ ] block = { false };
        assertFalse( RegexpFilteringResourceAccessor.isStatement( "  -- precondition-sql-check expectedResult:0 SELECT 1", block ) );
        assertFalse( RegexpFilteringResourceAccessor.isStatement( "/* start", block ) );
        assertTrue( block [0] );
        assertFalse( RegexpFilteringResourceAccessor.isStatement( "still comment */", block ) );
        assertFalse( block [0] );
        assertTrue( RegexpFilteringResourceAccessor.isStatement( "/* c */ DELETE FROM t", block ) );
        assertFalse( RegexpFilteringResourceAccessor.isStatement( "# mysql", block ) );
        assertFalse( RegexpFilteringResourceAccessor.isStatement( "   ", block ) );
        // a /* inside a -- comment opens no block comment (the core upgrade scripts of appointment, document, mydashboard...)
        assertFalse( RegexpFilteringResourceAccessor.isStatement( "-- the upgrade scripts run BEFORE (sql/plugins/* sorts before sql/upgrade/*) :", block ) );
        assertFalse( block [0] );
        assertTrue( RegexpFilteringResourceAccessor.isStatement( "ALTER TABLE core_portlet ADD COLUMN id_template int default 0 NOT NULL;", block ) );
        assertTrue( RegexpFilteringResourceAccessor.isStatement( "DELETE FROM t; -- trailing comment /* not a block", block ) );
        assertFalse( block [0] );
    }
}
