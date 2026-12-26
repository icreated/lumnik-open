package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.lumnik.common.json.Mappers;
import jakarta.enterprise.context.ApplicationScoped;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.GregorianCalendar;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.function.Function;

@ApplicationScoped
public class RowHasher {

  /**
   * A jdbc time whose hash form #2552, #2553 and #2601 corrected: its current form and its form 1. The one table the hash,
   * form 1 and {@link #moved} read, so they cannot disagree. A subclass comes before its class.
   */
  private record Form<T>(Class<T> type, Function<T, Object> current, Function<T, Object> formOne) {
    boolean moved(Object value) {
      T t = type.cast(value);
      return !Objects.equals(current.apply(t), formOne.apply(t));
    }
  }

  // Before 1582-10-15, java.util's calendar, the one pgJDBC builds a java.sql time with, is Julian, and java.time's is
  // Gregorian: an ERP's placeholder date, 0001-01-01, is two days apart in the two. There a time's fields are read back
  // through java.util's calendar, so a UTC hub keeps its getTime(). A day of margin covers every zone.
  private static final long JULIAN_UNTIL = new GregorianCalendar().getGregorianChange().getTime() + 86_400_000L;
  private static final int[] DAY = {Calendar.ERA, Calendar.YEAR, Calendar.MONTH, Calendar.DAY_OF_MONTH};
  private static final int[] TO_THE_MILLISECOND = {Calendar.ERA, Calendar.YEAR, Calendar.MONTH, Calendar.DAY_OF_MONTH,
      Calendar.HOUR_OF_DAY, Calendar.MINUTE, Calendar.SECOND, Calendar.MILLISECOND};
  private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);

  private static final List<Form<?>> FORMS = List.of(
      // read in UTC, the wall-clock time read as UTC; read in a declared zone, the instant, in both forms (#1328)
      new Form<>(WallClockTimestamp.class,
          t -> t.inUtc() ? millis(wallClockInUtc(t)) : t.instant().toString(),
          t -> t.inUtc() ? t.getTime() : t.instant().toString()),
      new Form<>(Timestamp.class, t -> millis(t.toInstant()), Timestamp::getTime),
      // its calendar day, as pgJDBC built it in this JVM's zone, at midnight UTC
      new Form<>(Date.class, d -> d.getTime() < JULIAN_UNTIL ? readInUtc(d.getTime(), DAY)
          : d.toLocalDate().toEpochDay() * 86_400_000L, Date::getTime),
      // its time of day in UTC, every digit; form 1 is the driver's java.sql.Time's text, to the second (#2601)
      new Form<>(TimeOfDay.class, TimeOfDay::text, TimeOfDay::toString));

  // parse-date is the one hook that puts a java.time value in the row — LocalDate or LocalDateTime
  // depending on the declared format (ParseDateHook#apply); its siblings produce types Jackson
  // already handles (parse-number → BigDecimal, the rest → String). Every row is hashed here on
  // write (MultiTargetWriter.java:104), and without JSR-310 registered Jackson refuses the type and
  // the chunk fails — so a date that parses SUCCESSFULLY used to kill the run. addModule is
  // explicit rather than findAndRegisterModules() so the behaviour is pinned, not classpath-order
  // dependent.
  //
  // A jdbc time with no zone hashes as its WallClockTimestamp says (#1328) — here only, so the
  // dead-letter payload and every other writer still get a plain Timestamp.
  //
  // A date keeps the shape Jackson 2 gives it, a number or an array, never ISO text; so does a
  // Duration, and a bean's properties are never sorted (Mappers.canonical, #2498): every stored
  // _row_hash was computed from that text (#2493).
  //
  // The jdbc times are written here, not by Jackson, from FORMS (#2552, #2553): an instant in epoch milliseconds, its
  // sub-millisecond digits as their fraction (Jackson's dropped them); a date as its calendar day at midnight UTC
  // (Jackson's followed the JVM's zone); a time of day as its text in UTC, with its fraction of a second (#2601: the
  // driver's java.sql.Time had lost it, so the reader reads a TimeOfDay). A time without those digits, and every date
  // and time of day on a UTC hub, keep the hash they had.
  //
  // Declared after FORMS, which the two mappers read when the class initialises.
  private static final ObjectMapper M = mapper(false);

  /**
   * Form 1 of the row hash, the one before #2552, #2553 and #2601: a jdbc time in epoch milliseconds from its getTime(),
   * a time of day as the driver's java.sql.Time's text, written out in {@link #FORMS} rather than left to Jackson's
   * defaults, so a Jackson upgrade cannot move it. Bounded migration compatibility, for two readers only: the keyless
   * probe of {@link DynamicTableWriter} looks a row up under it, and a full refresh's stage carries it
   * ({@link RefreshStage#FORM_ONE}, #2603). Never a second identity, never a comparison of contents.
   */
  private static final ObjectMapper FORM_ONE = mapper(true);

  private static ObjectMapper mapper(boolean formOne) {
    SimpleModule times = new SimpleModule();
    FORMS.forEach(form -> register(times, form, formOne));
    return Mappers.canonical().addModule(new JavaTimeModule()).addModule(times).build();
  }

  private static <T> void register(SimpleModule times, Form<T> form, boolean formOne) {
    Function<T, Object> written = formOne ? form.formOne() : form.current();
    times.addSerializer(form.type(), new StdSerializer<>(form.type()) {
      @Override
      public void serialize(T value, JsonGenerator gen, SerializerProvider provider) throws IOException {
        provider.defaultSerializeValue(written.apply(value), gen);
      }
    });
  }

  /**
   * Compute a stable SHA-256 hex hash of the row. A one-shot load's rows are known by it alone (#2704): a form that
   * changes for a row of texts would write every one of them again beside itself.
   * Keys are sorted to ensure order-independence.
   */
  public String hash(Map<String, Object> row) {
    return digest(M, row);
  }

  /** {@code row}'s hash in form 1, as a hub stored it before #2552 and #2553: see {@link #FORM_ONE}. */
  static String hashFormOne(Map<String, Object> row) {
    return digest(FORM_ONE, row);
  }

  private static String digest(ObjectMapper mapper, Map<String, Object> row) {
    try {
      TreeMap<String, Object> sorted = new TreeMap<>(row);
      String canonical = mapper.writeValueAsString(sorted);
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      // Lower-case, no delimiter: the exact text the per-byte String.format("%02x") loop built,
      // without its 32 format-string parses per row — most of the hash's cost (#910).
      return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new RuntimeException("RowHasher: " + e.getMessage(), e);
    }
  }

  /**
   * Whether {@code row} holds a value whose hash form #2552, #2553 and #2601 corrected, at any depth: a time with
   * sub-millisecond digits, a time of day with a fraction of a second or at 24:00, or a date, a time without a zone
   * or a timetz that this JVM's zone used to move. Such a row stored before them may carry another hash. Says nothing
   * of whether one is stored.
   */
  public static boolean moved(Map<String, Object> row) {
    return row.values().stream().anyMatch(RowHasher::moved);
  }

  private static boolean moved(Object value) {
    // Read in a declared zone, a time hashes alike in both forms: not computed twice to say so.
    if (value instanceof WallClockTimestamp t && !t.inUtc()) return false;
    for (Form<?> form : FORMS) {
      if (form.type().isInstance(value)) return form.moved(value);
    }
    return switch (value) {
      case Map<?, ?> m -> m.values().stream().anyMatch(RowHasher::moved);
      case Collection<?> c -> c.stream().anyMatch(RowHasher::moved);
      case Object[] a -> Arrays.stream(a).anyMatch(RowHasher::moved);
      case null, default -> false;
    };
  }

  /** A wall-clock time read as UTC, as a UTC hub's pgJDBC built it, its sub-millisecond digits kept. */
  private static Instant wallClockInUtc(WallClockTimestamp t) {
    return t.getTime() < JULIAN_UNTIL
        ? Instant.ofEpochMilli(readInUtc(t.getTime(), TO_THE_MILLISECOND)).plusNanos(t.getNanos() % 1_000_000)
        : t.toLocalDateTime().toInstant(ZoneOffset.UTC);
  }

  /** The epoch milliseconds of {@code millis}' {@code fields} in this JVM's zone, set in UTC through java.util's calendar. */
  private static long readInUtc(long millis, int[] fields) {
    GregorianCalendar local = new GregorianCalendar();
    local.setTimeInMillis(millis);
    GregorianCalendar utc = new GregorianCalendar(UTC);
    utc.clear();
    for (int field : fields) utc.set(field, local.get(field));
    return utc.getTimeInMillis();
  }

  /** An instant in epoch milliseconds, with its sub-millisecond digits as their fraction when it has some (#2552). */
  private static Object millis(Instant instant) {
    long millis = instant.toEpochMilli();
    int below = instant.getNano() % 1_000_000;
    return below == 0 ? millis : BigDecimal.valueOf(millis).add(BigDecimal.valueOf(below, 6)).stripTrailingZeros();
  }
}
