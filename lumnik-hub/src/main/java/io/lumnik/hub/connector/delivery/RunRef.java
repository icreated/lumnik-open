package io.lumnik.hub.connector.delivery;

import java.time.Instant;
import java.util.Comparator;
import java.util.UUID;

/**
 * A run's place in the replay order {@code (started_at, id)}: two runs may share an instant, the id breaks the tie — as
 * PostgreSQL orders a uuid, its bytes unsigned, so the replay and the SQL cursor agree. Java's {@code UUID.compareTo}
 * compares signed halves and would not.
 */
record RunRef(Instant startedAt, UUID id) implements Comparable<RunRef> {

    private static final Comparator<UUID> UNSIGNED = Comparator
        .<UUID>comparingLong(u -> u.getMostSignificantBits() ^ Long.MIN_VALUE)
        .thenComparingLong(u -> u.getLeastSignificantBits() ^ Long.MIN_VALUE);
    private static final Comparator<RunRef> ORDER =
        Comparator.comparing(RunRef::startedAt).thenComparing(RunRef::id, UNSIGNED);

    @Override
    public int compareTo(RunRef other) {
        return ORDER.compare(this, other);
    }
}
