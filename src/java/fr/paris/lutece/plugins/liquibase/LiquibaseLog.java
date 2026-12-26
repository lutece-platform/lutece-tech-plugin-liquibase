package fr.paris.lutece.plugins.liquibase;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The loggers of the runner. The warnings and the errors on the scripts stay on the application logger (AppLogService).
 */
public final class LiquibaseLog
{
    /** What an operator reads at each start : beginning, end with its counts, stop */
    public static final Logger MILESTONES = LogManager.getLogger( "lutece.init" );
    /** The decision taken on each file, at the DEBUG level : several hundred lines per start on a site */
    public static final Logger DETAILS = LogManager.getLogger( "lutece.init.liquibase" );

    private LiquibaseLog( )
    {
    }
}
