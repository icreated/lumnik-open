package io.lumnik.hub.connector.delivery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2336: a stored delivery state as a trust fact. Each state this hub stores is its own fact; any other text is none
 * ({@link DeliveryObservations#facts} then says {@code UNREADABLE}), never read as delivered.
 */
class DeliveryFactTest {

    @Test
    void eachStoredStateIsItsOwnFact() {
        for (DeliveryState s : DeliveryState.values()) {
            assertThat(DeliveryState.stored(s.name())).contains(s);
            assertThat(DeliveryFact.State.of(s).name()).isEqualTo(s.name());
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", " HEALTHY ", "healthy", "PAUSED", "UNCHECKED"})
    void aStateThisHubDoesNotStoreIsNone(String text) {
        assertThat(DeliveryState.stored(text)).isEmpty();
    }
}
