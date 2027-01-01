package io.lumnik.hub.connector.mapping.writer;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * A source date and time written with no time zone, as the jdbc reader read it (#1093): the
 * driver builds it in the hub JVM's zone, so as a plain {@link Timestamp} it is taken for an
 * instant that depends on where the hub runs — 23:30 landed 23:30Z on a UTC hub, 21:30Z on a
 * Paris one.
 *
 * <p>It IS a Timestamp, with the same time and nanos, on purpose: whoever does not know the mark reads one. A position
 * keeps and binds its digits. {@link DynamicTableWriter#bindable} reads the mark: into a TIMESTAMPTZ column the wall-clock time
 * is stored in the zone the connection declares (#1328), UTC when it declares none, as a parse-date
 * time without a zone is (#1092). The row hash reads it too: its forms, and when they moved
 * (#2552, #2553), are {@link RowHasher}'s.
 *
 * <p>The clock the source wrote is kept beside it (#2877): a Timestamp of this JVM cannot hold every one. An hour its zone
 * skips in spring reads as the next, and a year before Christ loses its era. There ({@link #moved}), the digits are the
 * clock's, never the Timestamp's.
 */
public final class WallClockTimestamp extends Timestamp {

    private final LocalDateTime clock;
    private final ZoneId zone;

    private WallClockTimestamp(Timestamp read, LocalDateTime clock, ZoneId zone) {
        super(read.getTime());
        setNanos(read.getNanos());
        this.clock = clock;
        this.zone = zone.normalized();
    }

    /** Of what a driver hands as a Timestamp only. */
    public static WallClockTimestamp of(Timestamp read, ZoneId zone) {
        return new WallClockTimestamp(read, read.toLocalDateTime(), zone);
    }

    public static WallClockTimestamp of(LocalDateTime clock, ZoneId zone) {
        return new WallClockTimestamp(Timestamp.valueOf(clock), clock, zone);
    }

    /** A key's or a position's digits, compared and bound as written: no zone is ever read of it. */
    public static WallClockTimestamp digits(LocalDateTime clock) {
        return of(clock, ZoneOffset.UTC);
    }

    /** The source's own digits, whatever this JVM's zone and calendar make of them. */
    @Override
    public LocalDateTime toLocalDateTime() {
        return clock;
    }

    /** Whether this JVM's Timestamp says another time than the source's clock. */
    boolean moved() {
        return clock.getYear() <= 0 || !super.toLocalDateTime().equals(clock);
    }

    /** Two clocks this JVM reads as one time, 02:30 and 03:30 the night its zone skips an hour, are two keys. */
    @Override
    public boolean equals(Object other) {
        return other instanceof WallClockTimestamp that ? clock.equals(that.clock) : super.equals(other);
    }

    /** A Timestamp's: two clocks that are equal make one. */
    @Override
    public int hashCode() {
        return super.hashCode();
    }

    @Override
    public int compareTo(Timestamp other) {
        return other instanceof WallClockTimestamp that ? clock.compareTo(that.clock) : super.compareTo(other);
    }

    /** The instant the source meant: the wall-clock time, in the declared zone. */
    OffsetDateTime instant() {
        return clock.atZone(zone).toInstant().atOffset(ZoneOffset.UTC);
    }

    /** Read in UTC, no zone declared: the row hash then reads the wall-clock time (see {@code RowHasher}'s forms). */
    boolean inUtc() {
        return zone.equals(ZoneOffset.UTC);
    }
}
