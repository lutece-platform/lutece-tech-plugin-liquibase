package fr.paris.lutece.plugins.liquibase;

import java.util.Set;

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
 * the run that would take the lock over ; keeps the rows of {@link StartedChangesets}.
 */
class RunGuard extends AbstractChangeExecListener
{
    /** whether the changeset in progress has a row in {@link StartedChangesets} */
    private boolean _bStarted;
    /** the changesets declared resolved by an operator, read before the first changeset */
    private Set<String> _setResolved;

    @Override
    public void willRun( ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database, RunStatus runStatus )
    {
        ShutdownSignal.check( );
        _bStarted = false;
        ChangelogLockService.changesetStarts( database, changeSet );
        if ( _setResolved == null )
        {
            _setResolved = StartedChangesets.resolved( database );
        }
    }

    @Override
    public void willRun( Change change, ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database )
    {
        // liquibase calls it once the preconditions have passed
        if ( !_bStarted )
        {
            _bStarted = StartedChangesets.starts( database, changeSet );
        }
    }

    @Override
    public void ran( Change change, ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database )
    {
        if ( change == changeSet.getChanges( ).get( changeSet.getChanges( ).size( ) - 1 ) )
        {
            if ( _bStarted )
            {
                StartedChangesets.finished( database, changeSet );
            }
            ChangelogLockService.changesCompleted( database, changeSet );
        }
    }

    @Override
    public void ran( ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database, ExecType execType )
    {
        if ( _bStarted )
        {
            // failOnError:false, or a last change that liquibase skips : the run goes on
            StartedChangesets.finished( database, changeSet );
        }
        LiquibaseRunnerContext.recordChangeset( execType );
        if ( execType != ExecType.FAILED )
        {
            ChangelogLockService.changesetRecorded( database, changeSet );
        }
        if ( _setResolved != null && _setResolved.contains( StartedChangesets.name( changeSet ) ) )
        {
            StartedChangesets.resolvedRecorded( changeSet, execType );
        }
    }

    @Override
    public void runFailed( ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database database, Exception exception )
    {
        ChangelogLockService.changesetFailed( database, changeSet );
        if ( _bStarted )
        {
            StartedChangesets.failed( changeSet );
        }
    }
}
