package io.lumnik.hub.connector.delivery;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The replay's order is the SQL cursor's: PostgreSQL compares a uuid as unsigned bytes (#2274 code review). */
class RunRefTest {

    @Test
    void two_runs_at_the_same_instant_are_ordered_as_postgresql_orders_their_ids() {
        Instant t = Instant.parse("2026-12-01T07:10:00Z");
        RunRef low = new RunRef(t, UUID.fromString("00000000-0000-4000-8000-000000000001"));
        RunRef high = new RunRef(t, UUID.fromString("f0000000-0000-4000-8000-000000000001"));

        assertThat(low.compareTo(high)).isNegative();   // Java's UUID.compareTo says the opposite: f... is negative
        assertThat(high.compareTo(low)).isPositive();
        RunRef lowTail = new RunRef(t, UUID.fromString("00000000-0000-4000-0000-000000000001"));
        RunRef highTail = new RunRef(t, UUID.fromString("00000000-0000-4000-f000-000000000001"));
        assertThat(lowTail.compareTo(highTail)).isNegative();
    }
}
