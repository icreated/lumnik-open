package io.lumnik.hub.connector.delivery;

import java.time.Instant;
import java.util.UUID;

/**
 * One endpoint's delivery as a trust fact (#2336), read on the caller's connection: its connector, the state
 * ({@code UNCHECKED} when a passed deadline is not judged yet, its first deadline then the {@code streakSince}), the
 * last judged deadline and the expectation's zone — {@code UTC} when it declares none: every expectation has one.
 */
public record DeliveryFact(UUID connectorId, UUID endpointId, String endpoint, State state, String reason,
                           Instant streakSince, Instant lastJudged, String zone) {

    /**
     * Where the delivery stands: a stored {@link DeliveryState}, {@code UNCHECKED} when a deadline passed that no
     * completed run has judged yet, {@code UNREADABLE} when the stored state is none this hub knows — never read as
     * delivered. Best first, by the trust each gives a stream: the worst of several is the greatest.
     */
    public enum State {
        HEALTHY, SUSPENDED, UNCHECKED, UNREADABLE, MISSED;

        /** The fact of a stored state: every one has its own, so a state added there is mapped here or fails to build. */
        static State of(DeliveryState stored) {
            return switch (stored) {
                case HEALTHY -> HEALTHY;
                case MISSED -> MISSED;
                case SUSPENDED -> SUSPENDED;
            };
        }
    }
}
