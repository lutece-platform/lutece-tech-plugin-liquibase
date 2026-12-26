package fr.paris.lutece.plugins.liquibase;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Tells a run that the server is stopping (SIGTERM of a pod), so that it ends between two changesets and gives its lock back.
 *
 * The server waits a while for the applications (about 30 seconds on Open Liberty), then closes the connections under the run : the end
 * of the application is notified too late, after the connections are closed. A shutdown hook of the JVM, there only while a run is
 * in progress, is called at once ; it also keeps the JVM alive until the run has ended, at most {@link #MAX_WAIT_SECONDS} seconds.
 */
final class ShutdownSignal implements AutoCloseable
{
    /** below the time Open Liberty leaves before it closes the connections */
    static final long MAX_WAIT_SECONDS = 25;
    private static final Logger LOG_INIT = LogManager.getLogger( "lutece.init" );
    private static volatile boolean _bRequested;

    private final CountDownLatch _runEnded = new CountDownLatch( 1 );
    private final Thread _hook = new Thread( ( ) -> onShutdown( _runEnded ), "liquibase-run-stop" );

    private ShutdownSignal( )
    {
    }

    /**
     * Listens to the stop of the server until the signal is closed
     *
     * @return the signal, to close at the end of the run
     */
    static ShutdownSignal open( )
    {
        ShutdownSignal signal = new ShutdownSignal( );
        try
        {
            Runtime.getRuntime( ).addShutdownHook( signal._hook );
        }
        catch( IllegalStateException e )
        {
            // the JVM is already stopping
            _bRequested = true;
        }
        return signal;
    }

    /** @return whether the server is stopping */
    static boolean isRequested( )
    {
        return _bRequested;
    }

    /**
     * Ends the run when the server is stopping
     *
     * @throws RunStoppedException
     *             if the server is stopping
     */
    static void check( )
    {
        if ( _bRequested )
        {
            throw new RunStoppedException( );
        }
    }

    /**
     * What the hook does ; a test calls it without stopping the JVM
     *
     * @param runEnded
     *            opened at the end of the run
     */
    static void onShutdown( CountDownLatch runEnded )
    {
        _bRequested = true;
        LOG_INIT.info( "LiquibaseRunner : the server is stopping, the run ends after the current changeset" );
        try
        {
            if ( !runEnded.await( MAX_WAIT_SECONDS, TimeUnit.SECONDS ) )
            {
                LOG_INIT.warn( "LiquibaseRunner : the current changeset did not end within {} s, the server stops during it", MAX_WAIT_SECONDS );
            }
        }
        catch( InterruptedException e )
        {
            Thread.currentThread( ).interrupt( );
        }
    }

    /** For the tests : forgets the stop */
    static void reset( )
    {
        _bRequested = false;
    }

    /** The run has ended : stops listening */
    @Override
    public void close( )
    {
        _runEnded.countDown( );
        try
        {
            Runtime.getRuntime( ).removeShutdownHook( _hook );
        }
        catch( IllegalStateException e )
        {
            // the JVM is stopping, the hook is running
        }
    }

    /**
     * @param failure
     *            the failure of a run
     * @return whether the run ended because the server is stopping
     */
    static boolean isStop( Throwable failure )
    {
        for ( Throwable cause = failure; cause != null; cause = cause.getCause( ) == cause ? null : cause.getCause( ) )
        {
            if ( cause instanceof RunStoppedException )
            {
                return true;
            }
        }
        return false;
    }

    /** Ends a run because the server is stopping */
    static final class RunStoppedException extends RuntimeException
    {
        private static final long serialVersionUID = 1L;

        RunStoppedException( )
        {
            super( "the server is stopping" );
        }
    }
}
