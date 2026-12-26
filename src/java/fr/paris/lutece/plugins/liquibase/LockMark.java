package fr.paris.lutece.plugins.liquibase;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a run writes in the LOCKEDBY column of its lock row, after the host liquibase writes : the database server and session that hold the
 * session lock of the run (see {@link SessionLock}), a digest of the changeset in progress, and a digest of the last changeset whose changes
 * are committed with this mark, which liquibase records in a second transaction. For instance
 * <code>lutece-0 (10.1.2.3) [db=mariadb-0:3306;session=42;changeset=0f3a...]</code>.
 *
 * @param host
 *            the host and address of the run
 * @param server
 *            the database server
 * @param session
 *            the database session
 * @param changeset
 *            the digest of the changeset in progress, null before the first one
 * @param done
 *            the digest of the changeset committed, perhaps not recorded in DATABASECHANGELOG, null if none
 */
record LockMark( String host, String server, long session, String changeset, String done )
{
    /** LOCKEDBY has 255 characters, the mark needs at most 162 */
    private static final int MAX_HOST_LENGTH = 90;
    private static final Pattern MARK = Pattern.compile( "(.*) \\[db=([^;]+);session=(\\d{1,18})(?:;changeset=([0-9a-f]+))?(?:;done=([0-9a-f]+))?\\]" );

    LockMark
    {
        host = host == null ? "" : host.substring( 0, Math.min( host.length( ), MAX_HOST_LENGTH ) );
    }

    /**
     * @param strLockedBy
     *            the LOCKEDBY column
     * @return the mark, null when there is none : a run without session lock, another version of the plugin, another tool
     */
    static LockMark parse( String strLockedBy )
    {
        Matcher matcher = MARK.matcher( strLockedBy == null ? "" : strLockedBy );
        return matcher.matches( ) ? new LockMark( matcher.group( 1 ), matcher.group( 2 ), Long.parseLong( matcher.group( 3 ) ), matcher.group( 4 ),
                matcher.group( 5 ) ) : null;
    }

    /**
     * @param strChangeset
     *            the changeset that starts
     * @param strDone
     *            the digest of a changeset a dead run committed and that is still to record, null if none
     * @return the mark of the run during this changeset
     */
    LockMark during( String strChangeset, String strDone )
    {
        return new LockMark( host, server, session, SessionLock.hash( strChangeset ), strDone );
    }

    /**
     * @param strDone
     *            the digest of the changeset in progress
     * @return the mark of the run once the changes of this changeset are applied
     */
    LockMark completed( String strDone )
    {
        return new LockMark( host, server, session, changeset, strDone );
    }

    @Override
    public String toString( )
    {
        return host + " [db=" + server + ";session=" + session + ( changeset == null ? "" : ";changeset=" + changeset ) + ( done == null ? "" : ";done=" + done ) + "]";
    }
}
