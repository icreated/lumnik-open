package io.lumnik.hub.connector.mapping;

import org.postgresql.PGStatement;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Set;

/**
 * PostgreSQL's {@code infinity} and {@code -infinity} as its driver reads and binds them (#2722): a {@link Timestamp} or a
 * {@link Date} at one of two instants. Their fields mean nothing: no zone, no arithmetic, and their text does not parse.
 */
public final class Infinity {

  private Infinity() {}

  private static final String AFTER = "infinity";
  private static final String BEFORE = "-infinity";

  /** Whether {@code value} is one of the two. */
  public static boolean is(Object value) {
    return value instanceof java.util.Date d
        && (d.getTime() == PGStatement.DATE_POSITIVE_INFINITY || d.getTime() == PGStatement.DATE_NEGATIVE_INFINITY);
  }

  /** Whether {@code value} is after every other. */
  public static boolean after(Object value) {
    return is(value) && ((java.util.Date) value).getTime() == PGStatement.DATE_POSITIVE_INFINITY;
  }

  /** The text a position is stored as; {@link #timestamp} and {@link #date} read it back. A date keeps every digit of its year. */
  public static String text(Object value) {
    return after(value) ? AFTER : is(value) ? BEFORE : value instanceof Date day ? day.toLocalDate().toString() : value.toString();
  }

  /**
   * A stored timestamp. An earlier hub stored the driver's instants as their digits, {@code 292278994-08-…} and, its sign
   * lost, {@code 292269055-12-…}: PostgreSQL holds no such year, so nothing else reads so.
   */
  public static Timestamp timestamp(String text) {
    if (text.equals(BEFORE) || text.startsWith("292269055-12-")) return new Timestamp(PGStatement.DATE_NEGATIVE_INFINITY);
    return text.equals(AFTER) || text.startsWith("292278994-08-") ? new Timestamp(PGStatement.DATE_POSITIVE_INFINITY)
        : Timestamp.valueOf(text);
  }

  /** A stored date: {@code infinity} is what is written so, and nothing else. */
  public static Date date(String text) {
    if (text.equals(BEFORE)) return new Date(PGStatement.DATE_NEGATIVE_INFINITY);
    return text.equals(AFTER) ? new Date(PGStatement.DATE_POSITIVE_INFINITY) : Date.valueOf(LocalDate.parse(text));
  }

  /**
   * What an earlier hub stored for a date of {@code infinity} or {@code -infinity}, by its zone: the last four digits of the
   * year, and the text of a real day too. Which of the two it was, the text does not say.
   */
  private static final Set<String> EITHER = Set.of("8994-08-16", "8994-08-17", "9055-12-02", "9055-12-03");

  /** A date an earlier hub stored; null when it may be infinity or a real day. */
  public static Date dateStoredBefore(String text) {
    return EITHER.contains(text) ? null : Date.valueOf(text);
  }
}
