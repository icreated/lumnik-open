package io.lumnik.hub.connector.delivery;

import java.time.Instant;

/**
 * Where one endpoint's expected delivery stands as a decision cites it (#2284), read from the snapshot that judged it:
 * the state ({@code HEALTHY}, {@code MISSED}, {@code SUSPENDED}, or {@code UNCHECKED}); for a missed one the streak's
 * first missed deadline and the expectation's zone, for an unchecked one the first deadline no completed run has judged
 * yet; for a
 * suspended one why. Not {@link EndpointDelivery}, which {@code lm connector get} reads
 * after the fact with the last file and the next deadline: this one is the judgment's locked snapshot.
 */
public record SourceDelivery(String endpoint, String state, String reason, Instant streakSince, String zone) {

    /** A deadline no completed run has judged yet: not a {@link DeliveryState}, what a decision says of it. */
    public static final String UNCHECKED = "UNCHECKED";

    /** Delivered as expected: the word stays the delivery package's ({@link DeliveryState}). */
    public boolean healthy() {
        return DeliveryState.HEALTHY.name().equals(state);
    }
}
