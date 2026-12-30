package io.lumnik.hub.connector.runtime;

import io.lumnik.hub.connector.exceptions.RunCancelledException;
import io.lumnik.hub.testsupport.TestThreads;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2741: a cancel ends the wait on the source, and never a write. */
@Timeout(20)
class RunCancelTest {

    private final RunCancel cancel = new RunCancel();

    @Test
    void a_wait_on_the_source_is_interrupted_and_the_thread_is_left_clean() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CompletableFuture<Boolean> run = CompletableFuture.supplyAsync(() -> {
            assertThatThrownBy(() -> cancel.interruptibly(() -> {
                waiting.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();   // as the readers do
                    throw new IllegalStateException(e);
                }
                return null;
            })).isInstanceOf(RunCancelledException.class);
            return Thread.currentThread().isInterrupted();
        }, TestThreads.OWN);
        waiting.await();

        cancel.request();

        assertThat(run.get(10, TimeUnit.SECONDS)).as("the write that ends the run is next on this thread").isFalse();
    }

    /** A reader that takes the interrupt for the end of its source hands back rows: none of them is written. */
    @Test
    void what_a_cancelled_read_gave_is_thrown_away() {
        assertThatThrownBy(() -> cancel.interruptibly(() -> {
            cancel.request();
            return "rows";
        })).isInstanceOf(RunCancelledException.class);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void asked_outside_a_wait_it_interrupts_nothing_and_the_next_wait_does_not_start() {
        assertThat(cancel.interruptibly(() -> "rows")).isEqualTo("rows");

        cancel.request();

        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        assertThatThrownBy(() -> cancel.interruptibly(() -> { throw new AssertionError("called"); }))
            .isInstanceOf(RunCancelledException.class);
    }

    /** A write that went through in spite of the cancel is there: what it answered stands, and so does what refused it. */
    @Test
    void what_a_cancelled_write_answered_stands() {
        AtomicInteger stopped = new AtomicInteger();
        assertThat(cancel.stoppableWrite(stopped::incrementAndGet, () -> {
            cancel.request();
            return "committed";
        })).isEqualTo("committed");
        assertThat(stopped).as("the write was asked to stop").hasValue(1);

        assertThatThrownBy(() -> cancel.stoppableWrite(stopped::incrementAndGet, () -> { throw new AssertionError("called"); }))
            .as("asked before it starts").isInstanceOf(RunCancelledException.class);
        assertThatThrownBy(() -> new RunCancel().stoppableWrite(() -> { }, () -> { throw new IllegalStateException("refused"); }))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void a_failure_with_no_cancel_is_the_sources_own() {
        assertThatThrownBy(() -> cancel.interruptibly(() -> { throw new IllegalStateException("source"); }))
            .isInstanceOf(IllegalStateException.class).hasMessage("source");
    }
}
