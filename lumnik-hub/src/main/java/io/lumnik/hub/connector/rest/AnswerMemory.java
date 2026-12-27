package io.lumnik.hub.connector.rest;

import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.exceptions.ConnectorException;

import java.util.concurrent.Callable;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The hub's heap shared between the answers its runs read (#2740). An answer is held whole, as its text, then as a tree
 * of 6 to 9 times its size (measured), then as rows until they are written: three large ones at once emptied the heap,
 * and every other request paid. So the runs holding more than {@link #FREE} take turns: what they hold together stays
 * within half of the heap, and one alone within what the heap can carry.
 *
 * <p>A run takes one turn for a chunk, never a second while it holds one: its chunk ends with the page that needed it
 * ({@link #chunkFull}), so no two runs wait for each other. It waits holding no answer, as long as it takes, since the
 * turn before it lasts until its rows are written; {@code lm run cancel} ends the wait.
 */
public final class AnswerMemory {

    /** The heap one byte of an answer may take, its rows included. */
    private static final int EXPANSION = 16;
    private static final long MIB = 1024 * 1024;
    /** What a run may hold and take no turn. */
    static final long FREE = MIB;
    /** How long a person's request waits for a turn. */
    private static final int PATIENCE_SECONDS = 10;

    /** This JVM's. */
    public static final AnswerMemory HUB = new AnswerMemory(Runtime.getRuntime().maxMemory());
    /** What the run on this thread holds; unbound outside a run's read. */
    static final ScopedValue<Held> HELD = ScopedValue.newInstance();

    private final long most;
    /** One permit for each MiB of answer, first come first served. */
    private final int share;
    private final Semaphore turns;

    AnswerMemory(long heap) {
        most = Math.max(MIB, heap / EXPANSION);
        share = (int) Math.max(1, heap / 2 / EXPANSION / MIB);
        turns = new Semaphore(share, true);
    }

    /** The largest answer this heap can carry, in bytes. */
    long most() {
        return most;
    }

    /** Whether nobody holds a turn. */
    boolean idle() {
        return turns.availablePermits() == share;
    }

    /**
     * {@code chunk}, a run's read of its next rows: the memory of the last ones is given back, theirs is held until the
     * next read, or the run's end.
     */
    public <T> T reading(RunScope run, Supplier<T> chunk) {
        if (run == null) return chunk.get();
        Held held = run.resource(HELD, () -> new Held(run));
        held.next();
        return ScopedValue.where(HELD, held).call(chunk::get);
    }

    /**
     * {@code work}, what a person asked outside a run (a pre-flight, an import): the answer it reads and what it makes of
     * it, under the same turns; one that does not come soon is {@link HubBusyException}.
     */
    public <T> T once(Callable<T> work) throws Exception {
        try (Held held = new Held(null)) {
            return ScopedValue.where(HELD, held).call(work::call);
        }
    }

    /** Whether the run on this thread holds enough: its chunk ends here, written before the next page is asked for. */
    public static boolean chunkFull() {
        return HELD.isBound() && HELD.get().large();
    }

    /** This read cannot be cut into chunks: once large, it takes every turn, and goes on alone. */
    public static void readWhole() {
        if (HELD.isBound()) HELD.get().alone();
    }

    /** Refuses a read that cannot be cut, once its pages weigh together more than the heap can carry. */
    public static void requireWithinHeap() {
        if (HELD.isBound() && HELD.get().bytes() > HELD.get().most())
            throw new ConnectorException("the pages of this read weigh together more than " + HELD.get().most() / MIB
                + " MiB, the most the hub holds at once — ask the source for less, or give the hub more memory");
    }

    /** What a person is told when the hub's memory is taken by other answers: nothing is wrong with the source. */
    public static final class HubBusyException extends ConnectorException {
        HubBusyException() {
            super("the hub is reading other large answers: try again in a moment");
        }
    }

    /** What one run holds: the answers of the chunk it is reading, until it reads the next one or ends. */
    final class Held implements AutoCloseable {
        /** The run that holds, told when it waits; null for what a person asked, who does not wait long. */
        private final RunScope run;
        private boolean alone;
        private boolean closed;
        private long bytes;
        private int taken;

        private Held(RunScope run) {
            this.run = run;
        }

        private int permits(long size) {
            return size <= FREE ? 0 : alone ? share : (int) Math.min(share, (size + MIB - 1) / MIB);
        }

        /** Whether {@code size} more bytes need more than the turn held: small pages add up too. */
        synchronized boolean needsATurnFor(long size) {
            return permits(bytes + size) > taken;
        }

        /** Counts an answer of {@code size} bytes if its turn is free: false, and nothing changed, when it must wait. */
        synchronized boolean tryTake(long size) {
            if (closed) return false;
            int needed = Math.max(0, permits(bytes + size) - taken);
            try {
                // timed, for the untimed one passes before whoever waits
                if (needed > 0 && !turns.tryAcquire(needed, 0, TimeUnit.SECONDS)) return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            taken += needed;
            bytes += size;
            return true;
        }

        /** {@link #tryTake}, waiting. A turn too small for it is given back first: nobody waits while holding one. */
        synchronized void take(long size) throws InterruptedException {
            int needed = permits(bytes + size);
            if (needed > taken) {
                turns.release(taken);
                taken = 0;
                if (run != null) acquireSayingSo(needed);
                else if (!turns.tryAcquire(needed, PATIENCE_SECONDS, TimeUnit.SECONDS)) throw new HubBusyException();
                taken = needed;
            }
            bytes += size;
        }

        private void acquireSayingSo(int needed) throws InterruptedException {
            if (turns.tryAcquire(needed, 0, TimeUnit.SECONDS)) return;
            run.waitsItsTurn(true);
            try {
                turns.acquire(needed);
            } finally {
                run.waitsItsTurn(false);
            }
        }

        /** An answer counted for {@code size} weighed {@code actual}: what it did not need is given back, unless {@code keep}. */
        synchronized void settle(long size, long actual, boolean keep) {
            bytes += actual - size;
            if (keep) return;
            int needed = permits(bytes);
            if (needed < taken) {
                turns.release(taken - needed);
                taken = needed;
            }
        }

        private synchronized boolean large() {
            return taken > 0 || bytes > FREE;
        }

        private synchronized void alone() {
            alone = true;
        }

        private synchronized long bytes() {
            return bytes;
        }

        private long most() {
            return most;
        }

        /** The rows of the answers held are written. */
        private synchronized void next() {
            turns.release(taken);
            taken = 0;
            bytes = 0;
            alone = false;
        }

        @Override
        public synchronized void close() {
            next();
            closed = true;   // an exchange given up may still hand a buffer over: it takes nothing any more
        }
    }
}
