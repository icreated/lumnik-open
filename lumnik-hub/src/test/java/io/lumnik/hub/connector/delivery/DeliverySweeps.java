package io.lumnik.hub.connector.delivery;

import java.time.Instant;

/** A test outside this package sweeps expected deliveries at an instant of its own, as {@code ExpectedDeliverySweepIT} does. */
public final class DeliverySweeps {

    private DeliverySweeps() {}

    /** One pass of {@code s} at {@code now}: the decisions it published. */
    public static int sweep(ExpectedDeliverySweep s, Instant now) {
        return s.sweep(now);
    }
}
