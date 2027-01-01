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
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.function.Function;

@ApplicationScoped
public class RowHasher {

  /** How a jdbc time is written in the text a row hashes from. A subclass comes before its class. */
  private record Form<T>(Class<T> type, Function<T, Object> written) {}

  // Before 1582-10-15, java.util's calendar, the one pgJDBC builds a java.sql time with, is Julian, and java.time's is
  // Gregorian: an ERP's placeholder date, 0001-01-01, is two days apart in the two. There a time's fields are read back
  // through java.util's calendar, so a UTC hub keeps its getTime(). A day of margin covers every zone.
  private static final long JULIAN_UNTIL = new GregorianCalendar().getGregorianChange().getTime() + 86_400_000L;
  private static final int[] DAY = {Calendar.ERA, Calendar.YEAR, Calendar.MONTH, Calendar.DAY_OF_MONTH};
  private static final int[] TO_THE_MILLISECOND = {Calendar.ERA, Calendar.YEAR, Calendar.MONTH, Calendar.DAY_OF_MONTH,
      Calendar.HOUR_OF_DAY, Calendar.MINUTE, Calendar.SECOND, Calendar.MILLISECOND};
  private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);

  private static final List<Form<?>> FORMS = List.of(
      // read in UTC, the wall-clock time read as UTC; read in a declared zone, the instant (#1328)
      new Form<>(WallClockTimestamp.class, t -> t.inUtc() ? millis(wallClockInUtc(t)) : t.instant().toString()),
      new Form<>(Timestamp.class, t -> millis(t.toInstant())),
      // its calendar day, as pgJDBC built it in this JVM's zone, at midnight UTC
      new Form<>(Date.class, d -> d.getTime() < JULIAN_UNTIL ? readInUtc(d.getTime(), DAY)
          : d.toLocalDate().toEpochDay() * 86_400_000L),
      // its time of day in UTC, every digit (#2601)
      new Form<>(TimeOfDay.class, TimeOfDay::text));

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
  // Declared after FORMS, which it reads when the class initialises.
  private static final ObjectMapper M = mapper();

  private static ObjectMapper mapper() {
    SimpleModule times = new SimpleModule();
    FORMS.forEach(form -> register(times, form));
    return Mappers.canonical().addModule(new JavaTimeModule()).addModule(times).build();
  }

  private static <T> void register(SimpleModule times, Form<T> form) {
    times.addSerializer(form.type(), new StdSerializer<>(form.type()) {
      @Override
      public void serialize(T value, JsonGenerator gen, SerializerProvider provider) throws IOException {
        provider.defaultSerializeValue(form.written().apply(value), gen);
      }
    });
  }

  /**
   * Compute a stable SHA-256 hex hash of the row. A one-shot load's rows are known by it alone (#2704): a form that
   * changes for a row of texts would write every one of them again beside itself.
   * Keys are sorted to ensure order-independence.
   */
  public String hash(Map<String, Object> row) {
    try {
      TreeMap<String, Object> sorted = new TreeMap<>(row);
      String canonical = M.writeValueAsString(sorted);
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      // Lower-case, no delimiter: the exact text the per-byte String.format("%02x") loop built,
      // without its 32 format-string parses per row — most of the hash's cost (#910).
      return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new RuntimeException("RowHasher: " + e.getMessage(), e);
    }
  }

  /**
   * {@link #hash} of a row its key finds again. A {@code real} or {@code double precision} used to land rounded to 6 or
   * 15 digits (#2831): a value that has more, or that has not as many, a subnormal, hashes as its text, so that the row, read again, is written right. Every
   * other row keeps the hash it was stored with. A row without a key is known by its hash alone: a second one would land
   * beside the first.
   */
  public String hashOfKeyedRow(Map<String, Object> row) {
    if (row.values().stream().noneMatch(RowHasher::wasRounded)) return hash(row);
    Map<String, Object> exact = new HashMap<>(row);
    exact.replaceAll((_, v) -> wasRounded(v) ? v.toString() : v);
    return hash(exact);
  }

  private static boolean wasRounded(Object v) {
    return switch (v) {
      case Float f -> Float.isFinite(f) && (digits(f) > 6 || f != 0 && Math.abs(f) < Float.MIN_NORMAL);
      case Double d -> Double.isFinite(d) && (digits(d) > 15 || d != 0 && Math.abs(d) < Double.MIN_NORMAL);
      case null, default -> false;
    };
  }

  private static int digits(Number n) {
    return new BigDecimal(n.toString()).stripTrailingZeros().precision();
  }

  /** A wall-clock time read as UTC, as a UTC hub's pgJDBC built it, its sub-millisecond digits kept. */
  private static Instant wallClockInUtc(WallClockTimestamp t) {
    return t.getTime() < JULIAN_UNTIL && !t.moved()   // moved, the JVM's fields are not the source's (#2877)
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
