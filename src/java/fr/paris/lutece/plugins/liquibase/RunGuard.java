package fr.paris.lutece.plugins.liquibase;

import liquibase.changelog.ChangeSet;
import liquibase.changelog.ChangeSet.RunStatus;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.changelog.visitor.AbstractChangeExecListener;
import liquibase.database.Database;

/**
 * Called by liquibase before each changeset of a run. Ends the run there when the server is stopping, the changeset before being recorded
 * and committed, or when the run has lost its lock ; notes the changeset that starts in the lock row, for the run that would take the
 * lock over.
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
    public void runFailed( ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database, Exception exception )
    {
        ChangelogLockService.changesetFailed( database, changeSet );
    }
}
