package io.lumnik.hub.connector.mapping;

import io.lumnik.hub.connector.exceptions.ConnectorException;

import io.lumnik.hub.connector.mapping.writer.WallClockTimestamp;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How far before its last watermark an incremental run asks from: REST (#1397), JDBC (#2717). A change may be stamped
 * at or before the mark and still reach the source's readers after the run that set it.
 */
public final class Lookback {

    private static final Pattern FORM = Pattern.compile("(\\d{1,6})([smh])");

    private Lookback() {}

    /** {@code 90s}, {@code 10m}, {@code 2h}, {@code 0s}; null when {@code declared} is. {@code key} names it in the refusal. */
    public static Duration parse(String key, Object declared) {
        if (declared == null) return null;
        Matcher m = FORM.matcher(String.valueOf(declared).strip());
        if (!m.matches()) {
            throw new ConnectorException(key + " must be a number of s, m or h (e.g. 10m, 0s)");
        }
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2)) {
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            default -> Duration.ofHours(n);
        };
    }

    /** The longest a day lasts, in a zone whose clock goes back in autumn. */
    private static final Duration DAY = Duration.ofHours(25);

    /**
     * {@code watermark} moved back by {@code back}: a timestamp by that much, a date to the day that far before its
     * midnight, a {@link #rounded} timestamp by a day more. A number, a text or a time of day says nothing of elapsed
     * time, and stays as it is.
     *
     * <p>A timestamp is digits read in this JVM's zone. Where that zone changes its offset, going back over the instants
     * or over the digits differ, and one of the two may land after the mark: the earlier digits are taken.
     */
    public static Object before(Object watermark, Duration back) {
        if (Infinity.is(watermark)) return watermark;   // nothing is before it (#2722)
        return switch (watermark) {
            case Timestamp t -> {
                Duration by = rounded(t) ? back.plus(DAY) : back;
                Timestamp instant = Timestamp.from(t.toInstant().minus(by));
                if (t instanceof WallClockTimestamp clock) {   // the digits are the source's: bound as written, never read in a zone
                    LocalDateTime digits = clock.toLocalDateTime().minus(by);
                    yield WallClockTimestamp.digits(digits.isBefore(instant.toLocalDateTime()) ? digits : instant.toLocalDateTime());
                }
                Timestamp digits = Timestamp.valueOf(t.toLocalDateTime().minus(by));
                yield digits.toLocalDateTime().isBefore(instant.toLocalDateTime()) ? digits : instant;
            }
            case Date d -> Date.valueOf(d.toLocalDate().atStartOfDay().minus(back).toLocalDate());
            case null, default -> watermark;
        };
    }

    /**
     * How long after a watermark was first seen a change may still arrive stamped at or before it: {@code back}, and a
     * day more for a date or a {@link #rounded} timestamp, which is stamped until its day ends. Null for a value that
     * says nothing of elapsed time: it never settles.
     */
    public static Duration settlesAfter(Object watermark, Duration back) {
        return switch (watermark) {
            case Timestamp t -> rounded(t) ? back.plus(DAY) : back;
            case Date _ -> back.plus(DAY);
            case null, default -> null;
        };
    }

    /**
     * A timestamp on a quarter of an hour may be a day or an hour the source rounded to, midnight in a zone this hub does
     * not know: every zone is a whole number of quarters from UTC. A real one is only read a day longer.
     */
    private static boolean rounded(Timestamp t) {
        LocalTime at = t.toLocalDateTime().toLocalTime();
        return at.getMinute() % 15 == 0 && at.getSecond() == 0 && at.getNano() == 0;
    }
}
