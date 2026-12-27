package io.lumnik.hub.connector.runtime;

import io.lumnik.hub.connector.exceptions.RunCancelledException;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * One run's cancel (#2741). Asked while the run waits on its source, it interrupts that wait: a source that sends
 * nothing more would hold the run, its lock and its permit for ever. Asked at any other time (a chunk being written),
 * it only records the ask, which the engine reads between two chunks: a chunk's write is never cut. The wait covers what
 * a type does at the run's start and in a read, its few queries to the hub included: both must bear being done again.
 *
 * <p>The engine's one handle on a live run, so it also holds since when the run waits its turn (#2740).
 */
final class RunCancel {

    /** Guarded by this, as {@link #waiting} is: an interrupt never lands after the wait it was meant for. */
    private boolean requested;
    private Thread waiting;
    private volatile Instant turnSince;

    synchronized void request() {
        requested = true;
        if (waiting != null) waiting.interrupt();
    }

    void waitsItsTurn(boolean waits) {
        turnSince = waits ? Instant.now() : null;
    }

    /** Since when the run waits its turn to read a large answer, null when it does not. */
    Instant waitsTurnSince() {
        return turnSince;
    }

    synchronized boolean requested() {
        return requested;
    }

    /**
     * {@code call}, a wait on the source that {@link #request} may interrupt. Cancelled meanwhile, whatever it gave is
     * thrown away: nothing of it is written, no position moves, and a reader that took the interrupt for the end of its
     * source is not believed.
     *
     * @throws RunCancelledException when the cancel was asked before the call or during it
     */
    <T> T interruptibly(Supplier<T> call) {
        synchronized (this) {
            if (requested) throw new RunCancelledException();
            waiting = Thread.currentThread();
        }
        T read = null;
        RuntimeException failure = null;
        try {
            read = call.get();
        } catch (RuntimeException e) {
            failure = e;
        } finally {
            synchronized (this) {
                waiting = null;
                // The interrupt was the cancel's: left on the thread, it would break the write that ends the run.
                if (requested) Thread.interrupted();
            }
        }
        if (requested()) throw new RunCancelledException();
        if (failure != null) throw failure;
        return read;
    }
}
