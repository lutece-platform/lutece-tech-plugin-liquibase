package fr.paris.lutece.plugins.liquibase.filters;

import fr.paris.lutece.plugins.liquibase.LiquibaseLog;
import fr.paris.lutece.plugins.liquibase.LiquibaseRunnerContext;
import fr.paris.lutece.portal.service.util.AppLogService;
import fr.paris.lutece.utils.sql.SqlPathInfo;
import liquibase.changelog.IncludeAllFilter;

/**
 * Filter of the upgrade sync changelog (db/changelog-sync.xml) : selects the upgrade scripts the installed schema already
 * holds, which are then marked as executed in DATABASECHANGELOG without being run (liquibase changelog sync).
 *
 * A component is synchronized in a run that stores its version while none is stored (fresh install, new plugin, another
 * replica installing it at the same time, a run interrupted before storing the versions), and in the runs where the plugin
 * takes over an existing database (first liquibase run, migration mode) : its schema is then assumed to be at the declared
 * version, so every upgrade script whose target version is lower than or equal to the declared version is already applied. Once synchronized, an upgrade script added later for the
 * same snapshot or unstable version is unknown to DATABASECHANGELOG, and runs once (see {@link TestIncludeAllFilter}).
 *
 * Instantiated by liquibase itself (no-arg constructor), outside any DI.
 */
public class UpgradeSyncIncludeAllFilter implements IncludeAllFilter
{
    @Override
    public boolean include(String changeLogPath)
    {
        if (!changeLogPath.endsWith(".sql") || PrerunScripts.isPrerunName(changeLogPath))
        {
            return false;
        }
        SqlPathInfo info = SqlPathInfo.parse(changeLogPath);
        boolean include = info != null && LiquibaseRunnerContext.isUpgradeSyncTarget(info);
        if (include)
        {
            LiquibaseLog.DETAILS.debug("LiquibaseRunner : upgrade file {} covered by the installed schema, its changesets are marked as executed", changeLogPath);
            LiquibaseRunnerContext.recordSynced(changeLogPath);
        }
        return include;
    }
}
