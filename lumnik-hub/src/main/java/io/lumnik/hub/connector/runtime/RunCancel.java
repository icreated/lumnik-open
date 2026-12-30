package io.lumnik.hub.connector.runtime;

import io.lumnik.hub.connector.exceptions.RunCancelledException;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * One run's cancel (#2741). Asked while the run waits on its source, it interrupts that wait: a source that sends
 * nothing more would hold the run, its lock and its place for ever. Asked at any other time (a chunk being written),
 * it only records the ask, which the engine reads between two chunks: a chunk's write is never cut. The wait covers what
 * a type does at the run's start and in a read, its few queries to the hub included: both must bear being done again.
 *
 * <p>The engine's one handle on a live run, so it also holds since when the run waits its turn (#2740).
 */
final class RunCancel {

    /** Guarded by this, as {@link #stop} is: a stop never lands after the wait it was meant for. */
    private boolean requested;
    /** Ends what the run is doing now; null while nothing may be cut. */
    private Runnable stop;
    private volatile Instant turnSince;

    synchronized void request() {
        requested = true;
        if (stop != null) stop.run();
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
        return stoppable(Thread.currentThread()::interrupt, call);
    }

    /** {@link #interruptibly}, ended by {@code stop} rather than by an interrupt: a query of the hub's own (#2830). */
    <T> T stoppable(Runnable stop, Supplier<T> call) {
        T read;
        try {
            read = stoppableWrite(stop, call);
        } catch (RuntimeException e) {
            if (requested()) throw new RunCancelledException();
            throw e;
        }
        if (requested()) throw new RunCancelledException();
        return read;
    }

    /**
     * {@link #stoppable}, for a write whose own answer is the last word: cancelled as it was going through, a commit is done
     * or it is not, and only the database says which.
     *
     * @throws RunCancelledException when the cancel was asked before the call
     */
    <T> T stoppableWrite(Runnable stop, Supplier<T> call) {
        synchronized (this) {
            if (requested) throw new RunCancelledException();
            this.stop = stop;
        }
        try {
            return call.get();
        } finally {
            synchronized (this) {
                this.stop = null;
                // The interrupt was the cancel's: left on the thread, it would break the write that ends the run.
                if (requested) Thread.interrupted();
            }
        }
    }
}
