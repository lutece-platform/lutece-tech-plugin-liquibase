package fr.paris.lutece.plugins.liquibase;

import liquibase.change.Change;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.ChangeSet.ExecType;
import liquibase.changelog.ChangeSet.RunStatus;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.changelog.visitor.AbstractChangeExecListener;
import liquibase.database.Database;

/**
 * Called by liquibase before each changeset of a run. Ends the run there when the server is stopping, the changeset before being recorded
 * and committed, or when the run has lost its lock ; notes the changeset that starts, then the end of its changes, in the lock row, for
 * the run that would take the lock over.
 */
class RunGuard extends AbstractChangeExecListener
{
    @Override
    public void willRun( ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database, RunStatus runStatus )
    {
        ShutdownSignal.check( );
        ChangelogLockService.changesetStarts( database, changeSet );
    }

    @Override
    public void ran( Change change, ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database )
    {
        if ( change == changeSet.getChanges( ).get( changeSet.getChanges( ).size( ) - 1 ) )
        {
            ChangelogLockService.changesCompleted( database, changeSet );
        }
    }

    @Override
    public void ran( ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database, ExecType execType )
    {
        if ( execType != ExecType.FAILED )
        {
            ChangelogLockService.changesetRecorded( database, changeSet );
        }
    }

    @Override
    public void runFailed( ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database, Exception exception )
    {
        ChangelogLockService.changesetFailed( database, changeSet );
    }
}
