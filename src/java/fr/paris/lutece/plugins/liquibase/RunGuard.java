package fr.paris.lutece.plugins.liquibase;

import liquibase.changelog.ChangeSet;
import liquibase.changelog.ChangeSet.RunStatus;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.changelog.visitor.AbstractChangeExecListener;
import liquibase.database.Database;

/**
 * Called by liquibase before each changeset of a run : ends the run there when the server is stopping. The changeset before is
 * recorded and committed, the next start goes on with the following ones.
 */
class RunGuard extends AbstractChangeExecListener
{
    @Override
    public void willRun( ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database, RunStatus runStatus )
    {
        ShutdownSignal.check( );
    }
}
