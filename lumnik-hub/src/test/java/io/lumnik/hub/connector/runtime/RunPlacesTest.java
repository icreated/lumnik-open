package io.lumnik.hub.connector.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.connector.runtime.RunPlaces.Answer.AT_ITS_SHARE;
import static io.lumnik.hub.connector.runtime.RunPlaces.Answer.NOT_NOW;
import static io.lumnik.hub.connector.runtime.RunPlaces.Answer.TAKEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** #2762: a tenant's share of the scheduled runs' places. */
@Timeout(30)
class RunPlacesTest {

    private static final long A = 1;
    private static final long B = 2;

    private final RunPlaces places = new RunPlaces(4);
    private final List<Thread> waiting = new ArrayList<>();
    /** The names of the waits that ended with a place, in the order they got it. */
    private final List<String> served = new ArrayList<>();

    @AfterEach
    void stop() {
        waiting.forEach(Thread::interrupt);
    }

    @Test
    void a_tenant_alone_takes_every_place() {
        for (int i = 0; i < 4; i++) assertThat(places.tryTake(A)).isEqualTo(TAKEN);
        assertThat(places.tryTake(A)).isEqualTo(NOT_NOW);
    }

    @Test
    void with_others_a_tenant_leaves_one_place() {
        places.shared(true);
        for (int i = 0; i < 3; i++) assertThat(places.tryTake(A)).isEqualTo(TAKEN);

        assertThat(places.tryTake(A)).isEqualTo(AT_ITS_SHARE);
        assertThat(places.atTheirShare()).containsExactly(A);
        assertThat(places.tryTake(B)).as("the place kept").isEqualTo(TAKEN);
        assertThat(places.tryTake(B)).as("none is left").isEqualTo(NOT_NOW);
    }

    @Test
    void one_held_back_is_passed_over_and_keeps_its_turn() {
        places.shared(true);
        for (int i = 0; i < 3; i++) places.tryTake(A);
        waits("a4", A);
        waits("a5", A);
        waits("b1", B);

        await().until(() -> served().equals(List.of("b1")));
        assertThat(places.heldBack()).isEqualTo(Map.of(A, 2));

        places.giveBack(A);
        await().until(() -> served().equals(List.of("b1", "a4")));
        assertThat(places.heldBack()).isEqualTo(Map.of(A, 1));
    }

    @Test
    void none_goes_ahead_of_one_that_waits_and_may_have_the_place() {
        for (int i = 0; i < 4; i++) places.tryTake(A);
        waits("b1", B);
        waits("a5", A);
        places.giveBack(A);

        await().until(() -> served().equals(List.of("b1")));
        assertThat(places.tryTake(A)).isEqualTo(NOT_NOW);
    }

    @Test
    void a_wait_given_up_takes_no_place_and_leaves_its_turn() throws Exception {
        HeldPlaces held = new HeldPlaces(places);
        Thread first = waits("a1", A);
        waits("a2", A);
        first.interrupt();
        first.join();
        held.giveBack(1);

        await().until(() -> served().equals(List.of("a2")));
        places.giveBack(A);
        held.giveBack();
        assertThat(places.freePlaces()).isEqualTo(4);
    }

    /** The queue's oldest row is refused for one that waits: its turn is not the next row's (review of #2762). */
    @Test
    void a_place_given_back_is_the_waiter_s_until_it_wakes() {
        HeldPlaces held = new HeldPlaces(places);
        waits("b1", B);
        synchronized (places) {   // the waiter is told, and cannot wake yet
            held.giveBack(2);
            assertThat(places.freePlaces()).isEqualTo(2);
            assertThat(places.tryTake(A)).isEqualTo(NOT_NOW);
        }
        await().until(() -> served().equals(List.of("b1")));
        assertThat(places.tryTake(A)).isEqualTo(TAKEN);
    }

    /** What {@code submitAsync} counts on to stop a fan-out: a thread interrupted while it started one endpoint asks for no other. */
    @Test
    void an_interrupted_thread_takes_no_place_even_a_free_one() {
        Thread.currentThread().interrupt();
        assertThatThrownBy(() -> places.take(A)).isInstanceOf(InterruptedException.class);
        assertThat(Thread.interrupted()).as("the flag is the exception's").isFalse();
        assertThat(places.freePlaces()).isEqualTo(4);
    }

    @Test
    void the_other_tenant_gone_the_places_are_all_the_tenant_s_again() {
        places.shared(true);
        for (int i = 0; i < 3; i++) places.tryTake(A);
        waits("a4", A);

        places.shared(false);

        await().until(() -> served().equals(List.of("a4")));
    }

    /** One that held them all before another tenant came keeps them, and takes no other until it is below its share. */
    @Test
    void a_tenant_above_its_share_loses_no_place_and_takes_no_other() {
        for (int i = 0; i < 4; i++) places.tryTake(A);
        places.shared(true);
        places.giveBack(A);

        assertThat(places.tryTake(A)).isEqualTo(AT_ITS_SHARE);
        assertThat(places.tryTake(B)).isEqualTo(TAKEN);
    }

    @Test
    void with_one_place_there_is_none_to_keep() {
        RunPlaces one = new RunPlaces(1);
        one.shared(true);
        assertThat(one.tryTake(A)).isEqualTo(TAKEN);
        assertThat(one.tryTake(B)).isEqualTo(NOT_NOW);
        one.giveBack(A);
        assertThat(one.tryTake(B)).isEqualTo(TAKEN);
    }

    /** Starts a wait, and returns once it is one. */
    private Thread waits(String name, long tenant) {
        Thread t = Thread.ofVirtual().start(() -> {
            try {
                places.take(tenant);
                synchronized (served) {
                    served.add(name);
                }
            } catch (InterruptedException givenUp) {
                // the test ends it
            }
        });
        waiting.add(t);
        await().until(() -> t.getState() == Thread.State.WAITING || !t.isAlive());
        return t;
    }

    private List<String> served() {
        synchronized (served) {
            return List.copyOf(served);
        }
    }
}
