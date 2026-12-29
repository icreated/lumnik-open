package io.lumnik.hub.connector.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** #2762: the operator is told which tenant waits for its own runs, once it has waited long enough to need a hand. */
@Timeout(30)
class ConnectorSchedulerHeldBackTest {

    private final RunPlaces places = new RunPlaces(4);
    private final ConnectorScheduler scheduler = new ConnectorScheduler();

    @Test
    void a_tenant_that_waits_for_its_own_runs_is_named_once_per_wait() throws Exception {
        scheduler.engine = mock(ConnectorEngine.class);
        when(scheduler.engine.scheduledRunPlaces()).thenReturn(places);
        places.shared(true);
        for (int i = 0; i < 3; i++) places.tryTake(7);
        Thread fourth = waits();

        for (int i = 1; i < ConnectorScheduler.HELD_BACK_TICKS; i++) assertThat(scheduler.heldBackTooLong()).isEmpty();
        List<String> said = scheduler.heldBackTooLong();
        assertThat(said).hasSize(1);
        assertThat(said.get(0)).startsWith("tenant 7 has waited 5 minutes for its own runs")
            .contains("3 of this hub's 4 places, and 1 of its scheduled endpoints wait");
        assertThat(scheduler.heldBackTooLong()).as("once per wait").isEmpty();

        places.giveBack(7);
        fourth.join();
        assertThat(scheduler.heldBackTooLong()).isEmpty();
        Thread fifth = waits();
        for (int i = 1; i < ConnectorScheduler.HELD_BACK_TICKS; i++) assertThat(scheduler.heldBackTooLong()).isEmpty();
        assertThat(scheduler.heldBackTooLong()).as("another wait").hasSize(1);
        fifth.interrupt();
    }

    private Thread waits() {
        Thread t = Thread.ofVirtual().start(() -> {
            try {
                places.take(7);
            } catch (InterruptedException givenUp) {
                // the test ends it
            }
        });
        await().until(() -> !places.heldBack().isEmpty());
        return t;
    }
}
