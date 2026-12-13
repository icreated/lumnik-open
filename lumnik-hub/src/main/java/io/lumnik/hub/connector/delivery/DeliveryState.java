package io.lumnik.hub.connector.delivery;

import java.util.Arrays;
import java.util.Optional;

/** Where an endpoint's expected delivery stands (#2274). */
enum DeliveryState {
    /** The last deadline judged was met, or a new delivery ended the streak. */
    HEALTHY,
    /** In a streak of missed deadlines: one decision was opened when it started. */
    MISSED,
    /** The connector or the endpoint is disabled: a deliberate stop makes no business absence. */
    SUSPENDED;

    /** The state {@code text} stores; empty when this hub knows none so named. */
    static Optional<DeliveryState> stored(String text) {
        return Arrays.stream(values()).filter(s -> s.name().equals(text)).findFirst();
    }
}
