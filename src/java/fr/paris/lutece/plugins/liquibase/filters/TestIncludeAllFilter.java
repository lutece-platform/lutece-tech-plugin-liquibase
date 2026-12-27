package fr.paris.lutece.plugins.liquibase.filters;

import java.sql.SQLException;

import fr.paris.lutece.plugins.liquibase.LiquibaseLog;
import fr.paris.lutece.plugins.liquibase.LiquibaseRunnerContext;
import fr.paris.lutece.plugins.liquibase.PluginMeta;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import fr.paris.lutece.utils.sql.PluginVersion;
import fr.paris.lutece.utils.sql.SqlPathInfo;
import liquibase.changelog.IncludeAllFilter;

/**
 * Filter for use in the liquibase changelog config.
 * 
 * Authorizes execution of SQL files depending of the auto-detected use case (first init, update ...)
 */
public class TestIncludeAllFilter implements IncludeAllFilter
{
    private static final Logger LOGGER = LogManager.getLogger( );
    @Override
    public boolean include(String changeLogPath)
    {

        // no explicit check can be done here on the "file" represented by changeLogPath, since it might not be a file, but a classpath entry
        boolean include = false;
        SqlPathInfo info = SqlPathInfo.parse(changeLogPath);
        if (!changeLogPath.endsWith(".sql"))
        {
            include = false;
        }
        else if (PrerunScripts.isPrerunName(changeLogPath))
        {
            // reserved pre-execution scripts are handled by the preliminary changelog
            // (db/changelog-pre.xml), which runs before this filtering (LUT-33326)
            include = false;
        } 
        else if (info == null)
        {
            // A packaging fault, like an unresolved component or a misplaced prerun script : the file
            // claims a place under sql/ but matches no naming convention. Logged as an error for
            // consistency with reportUnresolvedComponent / reportInvalidPrerun, but without aborting
            // startup : the packaging already excludes such files, so reaching this point means the
            // war was assembled by other means and the file simply cannot be run.
            LOGGER.error("LiquibaseRunner. SQL file {} matches no Lutece SQL naming convention : file NOT included",
                    changeLogPath);
            include = false;
        } else
        {
            LiquibaseLog.DETAILS.debug("LiquibaseRunner testing file with info {}", info);
            final String pluginName = info.getFullPluginName();
            final String componentName = info.isTheme() ? info.getTheme() : pluginName;
            // LUT-33232 : resolve the declared version BEFORE deciding anything.
            // A path resolving to a component that no descriptor (or themes.<name>.version property) declares
            // is a packaging fault, NOT a new plugin : a genuinely new plugin always ships its descriptor.
            // Treating it as new used to run create_db_* scripts (and their DROP TABLE) on populated databases.
            final String declaredVersion = info.isTheme() ? LiquibaseRunnerContext.themeDeclaredVersion(info.getTheme())
                    : PluginMeta.getPluginVersion(pluginName);
            reportTargetAboveDeclared(changeLogPath, info, componentName, declaredVersion);
            if (LiquibaseRunnerContext.isEnableMigrationMode())
            {
                include = false;
                if (declaredVersion != null)
                {
                    // takeover of an existing database : synchronized only up to the version it already records
                    LiquibaseRunnerContext.registerTakeoverSync(info, declaredVersion);
                }
            }
            else if (declaredVersion == null)
            {
                LiquibaseRunnerContext.reportUnresolvedComponent(changeLogPath, componentName);
                include = false;
            }
            // empty DB : only "create/init" files
            else if (LiquibaseRunnerContext.isEmptyDb())
            {
                include = info.isCreate();
                if(include)
                {
                    setLastRunScriptType(info);
                 }
                // the declared version is stored at the end of the run : the upgrades up to it are held by the create scripts
                // (also for a component that ships no create script : its upgrades are never run on an empty database)
                LiquibaseRunnerContext.registerUpgradeSync(info, declaredVersion);
            }
            else
            {
                try
                {
                    PluginVersion alreadyInstalledVersion = LiquibaseRunnerContext.componentVersion(info);
                    if (LiquibaseRunnerContext.isLiquibaseNeverRan())
                    {
                        // takeover of an existing database (no DATABASECHANGELOG) : synchronized only up to the version it already
                        // records ; a v7 database records none, its v7 -> v8 upgrade scripts must stay runnable (site takeover)
                        LiquibaseRunnerContext.registerTakeoverSync(info, declaredVersion);
                    }
                    else if (!LiquibaseRunnerContext.hasStoredVersion(info) && LiquibaseRunnerContext.isSyncableWithoutVersion(info))
                    {
                        // the declared version will be stored at the end of this run while no upgrade script of the component runs :
                        // a new plugin (its create scripts are included below), or a run that stopped before storing the versions
                        // (another replica, a failure) : the core included, whose absent version reads as Integer.MAX_VALUE. Included
                        // create scripts may also have been run by another replica while this one waited for the liquibase lock :
                        // the changelog sync is idempotent and happens in every case.
                        LiquibaseRunnerContext.registerUpgradeSync(info, declaredVersion);
                    }
                    if (LiquibaseRunnerContext.isLiquibaseNeverRan())
                    {
                        // DB exists, never ran liquibase => consider it's a migration
                        include = false;
                    } else if (alreadyInstalledVersion == null || LiquibaseRunnerContext.isCoreInstallInterrupted(info))
                    {
                        // DB exists, liquibase already ran, but no version => that's a new plugin we're installing, or an installation
                        // stopped in the middle : liquibase runs the changesets it does not know
                        include = info.isCreate();
                        if(include)
                        {
                              setLastRunScriptType(info);
                        }

                    } else if (!info.isCreate())
                    {
                        // DB exists, liquibase already ran, a version exists => run the (chosen) updates
                        include = info.getDstVersion().compareTo(alreadyInstalledVersion) > 0;

                        // if we accept snapshot and unstable versions (rc,beta,..) include also the update scripts whose dst version
                        // equals the installed snapshot or unstable version, DATABASECHANGELOG then runs only the ones it does not know.
                        // This is only safe when DATABASECHANGELOG knows the scripts the schema already holds (LUT-32093) :
                        // - the last run script of the component was an update script, or
                        // - the upgrade scripts covered by its create scripts were marked as executed (upgradesSynced)
                        // A component created before upgradesSynced existed keeps the former behaviour.
                        if(!include && isEqualVersionAccepted(alreadyInstalledVersion)
                                && (LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_UPDATE.equals(LiquibaseRunnerContext.componentLastRunScriptType(info))
                                        || LiquibaseRunnerContext.isComponentUpgradesSynced(info)))
                        {
                            include = info.getDstVersion().compareTo(alreadyInstalledVersion) == 0;
                        }
                        else if (!include && isEqualVersionAccepted(alreadyInstalledVersion) && info.getDstVersion().compareTo(alreadyInstalledVersion) == 0)
                        {
                            // installed before the upgrade scripts were synchronized : DATABASECHANGELOG does not know which of the
                            // scripts of this version the schema already holds, running them could apply them twice (LUT-32093)
                            // reported once per component after the main update (LiquibaseRunnerContext.reportRefused)
                            LiquibaseRunnerContext.recordRefused(changeLogPath, componentName, LiquibaseRunnerContext.storedVersion(info));
                        }
                        //finaly if we included an update script, we set the last run script type to update
                        if(include)
                        {
                             setLastRunScriptType(info);
                        }
  
                    }
                    
                  

                } catch (SQLException e)
                {
                    LOGGER.error("version retrieve failed for plugin " + pluginName, e);
                }
            }
            // in all cases (except unresolved components, excluded above), store the current version in the datastore
            if (declaredVersion != null)
            {
                LiquibaseRunnerContext.setComponentVersion(componentName, declaredVersion, info.isTheme());
            }
        }
        LiquibaseRunnerContext.recordExamined();
        LiquibaseLog.DETAILS.debug("LiquibaseRunner : file {} {}included", changeLogPath, include ? "" : "NOT ");
        if (include)
        {
            LiquibaseRunnerContext.recordIncluded(changeLogPath);
        }
        return include;
    }



    /**
     * Records an upgrade script whose target version is above the version its component declares (LUT-33751), whatever the mode :
     * reported by a WARN at the end of the run, the inclusion decision does not change.
     *
     * @param changeLogPath   the SQL file path
     * @param info            its path info
     * @param componentName   the component name
     * @param declaredVersion the version the component declares, or null
     */
    private static void reportTargetAboveDeclared(String changeLogPath, SqlPathInfo info, String componentName, String declaredVersion)
    {
        if (declaredVersion == null || info.isCreate() || info.getDstVersion() == null)
        {
            return;
        }
        try
        {
            if (info.getDstVersion().compareTo(PluginVersion.of(declaredVersion)) > 0)
            {
                String target = info.getDstVersion().toString().replaceAll("[\\[\\] ]", "").replace(',', '.');
                LiquibaseRunnerContext.recordAboveDeclared(changeLogPath, componentName, target, declaredVersion);
            }
        }
        catch (RuntimeException e)
        {
            // an unparseable declared version is reported by the version checks of the run
            LiquibaseLog.DETAILS.debug("LiquibaseRunner : declared version " + declaredVersion + " of " + componentName + " not comparable", e);
        }
    }

    /**
     * Tells whether the update scripts whose target equals the installed version may be included, because that version is a
     * snapshot or an unstable (alpha, beta, rc) version accepted by the configuration
     *
     * @param installedVersion the installed version
     * @return true if accepted
     */
    private static boolean isEqualVersionAccepted(PluginVersion installedVersion)
    {
        return (installedVersion.isSnapshot() && LiquibaseRunnerContext.isAcceptSnapshotVersion())
                || (installedVersion.isUnstable() && LiquibaseRunnerContext.isAcceptUnstableVersion());
    }

    /**
     * Sets the last run script type for the given SQL path info.
     * @param info the SQL path info
     */
    private void setLastRunScriptType(SqlPathInfo info)
    {
        if(info.isTheme())
        {
            LiquibaseRunnerContext.setThemeLastRunScriptType(info.getTheme(), info.isCreate() ? LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE : LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_UPDATE);
        }
        else
        {
            LiquibaseRunnerContext.setPluginLastRunScriptType(info.getFullPluginName(), info.isCreate() ? LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_CREATE : LiquibaseRunnerContext.LAST_RUN_SCRIPT_TYPE_UPDATE);
        }
        
    }
}
