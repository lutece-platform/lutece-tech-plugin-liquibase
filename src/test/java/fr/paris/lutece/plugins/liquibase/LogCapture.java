package fr.paris.lutece.plugins.liquibase;

import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;

import fr.paris.lutece.portal.service.util.AppLogService;

/**
 * Captures the WARN and ERROR messages of the application logger (AppLogService), or of a named logger, while it is open.
 */
public final class LogCapture extends AbstractAppender implements AutoCloseable
{
    private final List<String> _messages = new ArrayList<>( );
    private final Logger _logger;
    private final Level _level;

    /**
     * Starts capturing
     */
    public LogCapture( )
    {
        this( (Logger) AppLogService.getLogger( ) );
    }

    /**
     * Starts capturing the WARN and ERROR messages of a named logger
     *
     * @param strLoggerName
     *            the logger name, lutece.init for instance
     */
    public LogCapture( String strLoggerName )
    {
        this( (Logger) org.apache.logging.log4j.LogManager.getLogger( strLoggerName ) );
    }

    private LogCapture( Logger logger )
    {
        super( "LogCapture", null, null, true, Property.EMPTY_ARRAY );
        _logger = logger;
        _level = _logger.getLevel( );
        start( );
        _logger.addAppender( this );
        if ( !_logger.isEnabled( Level.WARN ) )
        {
            Configurator.setLevel( _logger.getName( ), Level.WARN );
        }
    }

    @Override
    public void append( LogEvent event )
    {
        if ( event.getLevel( ).isMoreSpecificThan( Level.WARN ) )
        {
            _messages.add( event.getMessage( ).getFormattedMessage( ) );
        }
    }

    /**
     * @return the messages captured, one per line
     */
    public String text( )
    {
        return String.join( "\n", _messages );
    }

    @Override
    public void close( )
    {
        _logger.removeAppender( this );
        Configurator.setLevel( _logger.getName( ), _level );
        stop( );
    }
}
