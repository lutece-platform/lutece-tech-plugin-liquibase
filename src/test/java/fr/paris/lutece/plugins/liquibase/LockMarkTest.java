package fr.paris.lutece.plugins.liquibase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** {@link LockMark} : what a run adds to LOCKEDBY */
public class LockMarkTest
{
    @Test
    public void markIsReadAsItWasWritten( )
    {
        LockMark mark = new LockMark( "lutece-0 (10.1.2.3)", "mariadb-0:3306", 42, null, null );
        assertEquals( "lutece-0 (10.1.2.3) [db=mariadb-0:3306;session=42]", mark.toString( ) );
        assertEquals( mark, LockMark.parse( mark.toString( ) ) );
        LockMark during = mark.during( "a.sql::1::a", null );
        assertEquals( during, LockMark.parse( during.toString( ) ) );
        LockMark completed = during.completed( SessionLock.hash( "x" ) );
        assertEquals( completed, LockMark.parse( completed.toString( ) ) );
        assertEquals( during.changeset( ), completed.changeset( ) );
        assertEquals( SessionLock.hash( "x" ), LockMark.parse( completed.toString( ) ).done( ) );
    }

    @Test
    public void rowOfAnotherToolHasNoMark( )
    {
        assertNull( LockMark.parse( null ) );
        assertNull( LockMark.parse( "" ) );
        assertNull( LockMark.parse( "lutece-0 (10.1.2.3)" ) );
        assertNull( LockMark.parse( "lutece-0 [db=x;session=abc]" ) );
    }

    @Test
    public void longestMarkFitsTheColumn( )
    {
        LockMark mark = new LockMark( "h".repeat( 300 ), "s".repeat( 64 ), 999_999_999_999_999_999L, null, null ).during( "x", SessionLock.hash( "y" ) );
        assertTrue( mark.toString( ).length( ) <= 255, "" + mark.toString( ).length( ) );
        assertEquals( mark, LockMark.parse( mark.toString( ) ) );
    }
}
