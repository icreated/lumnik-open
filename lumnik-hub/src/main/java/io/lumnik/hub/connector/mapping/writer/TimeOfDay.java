package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.annotation.JsonValue;

import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.Temporal;
import java.util.Date;

/**
 * A source {@code time} or {@code timetz} as the jdbc reader read it, every digit (#2601). The driver's own
 * {@code java.sql.Time} keeps milliseconds, reads 24:00 as the next day's midnight, and moves a timetz into the hub
 * JVM's zone.
 *
 * <p>It IS that java.sql.Time, built as the driver builds it, on purpose: a dead-lettered row, and whatever else writes
 * it, do not move. What the driver lost is read where it matters:
 * <ul>
 *   <li>the row hash and the stored text, from the time of day in UTC: a time's wall clock, a timetz's instant.
 *       {@link DynamicTableWriter#bindable} stores the text pgJDBC stored on a UTC hub, {@code 12:34:56.123+00}, with
 *       every digit; the hash's forms are {@link RowHasher}'s;</li>
 *   <li>a key, from its {@link #exact} value: it equals, is persisted in the cursor and is bound with every digit
 *       (#2607).</li>
 * </ul>
 */
public final class TimeOfDay extends Time {

    private final Temporal exact;
    private final String text;

    private TimeOfDay(Temporal exact, LocalDateTime driverBuilt, ZoneId zone, LocalTime utc) {
        super(driverBuilt.atZone(zone).toInstant().toEpochMilli());
        this.exact = exact;
        // pgJDBC reads 24:00 as LocalTime.MAX: a time holds microseconds, so no other value reaches it.
        this.text = utc.equals(LocalTime.MAX) ? "24:00:00" : DateTimeFormatter.ISO_LOCAL_TIME.format(utc);
    }

    /** A {@code time}: its wall clock, which the driver builds on 1970-01-01 in this JVM's zone. */
    public static TimeOfDay of(LocalTime wallClock) {
        return new TimeOfDay(wallClock, driverBuilt(wallClock), ZoneId.systemDefault(), wallClock);
    }

    /** A {@code timetz}: its instant, which the driver builds on 1970-01-01 at its offset; MAX is 24:00 there. */
    public static TimeOfDay of(OffsetTime time) {
        LocalTime utc = time.toLocalTime().equals(LocalTime.MAX)
            ? LocalTime.MIDNIGHT.minusSeconds(time.getOffset().getTotalSeconds())
            : time.withOffsetSameInstant(ZoneOffset.UTC).toLocalTime();
        return new TimeOfDay(time, driverBuilt(time.toLocalTime()), time.getOffset(), utc);
    }

    /** 1970-01-01 at {@code time}, as the driver builds a java.sql.Time; 24:00 is the next day's midnight. */
    private static LocalDateTime driverBuilt(LocalTime time) {
        return time.equals(LocalTime.MAX) ? LocalDate.EPOCH.plusDays(1).atStartOfDay() : LocalDate.EPOCH.atTime(time);
    }

    /**
     * The value as the dialect read it, every digit: a {@code LocalTime} for a time ({@code MAX} is 24:00), an
     * {@code OffsetTime} for a timetz. What a key compares, persists and binds with (#2607).
     */
    public Temporal exact() {
        return exact;
    }

    /** Its time of day in UTC, every digit: {@code 12:34:56.123456}, {@code 24:00:00}. */
    String text() {
        return text;
    }

    /**
     * Every digit (#2607): two times of day a microsecond apart are two keys, where a java.sql.Time compares
     * milliseconds. Like {@code java.sql.Timestamp}'s, it equals only its own kind.
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof TimeOfDay time && exact.equals(time.exact);
    }

    @Override
    public int hashCode() {
        return exact.hashCode();
    }

    /** Ordered as {@link #equals} judges, by the exact value, against its own kind; against any other date, as a date. */
    @Override
    public int compareTo(Date other) {
        return switch (exact) {
            case LocalTime time when other instanceof TimeOfDay that && that.exact instanceof LocalTime theirs ->
                time.compareTo(theirs);
            case OffsetTime time when other instanceof TimeOfDay that && that.exact instanceof OffsetTime theirs ->
                time.compareTo(theirs);
            default -> super.compareTo(other);
        };
    }

    /** Jackson writes a java.sql.Time's text for that exact class only: a subclass would be written as a date. */
    @JsonValue
    @Override
    public String toString() {
        return super.toString();
    }
}
