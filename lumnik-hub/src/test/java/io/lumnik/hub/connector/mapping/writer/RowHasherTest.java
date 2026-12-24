package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PGInterval;
import org.postgresql.util.PGobject;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.lumnik.hub.testsupport.JvmZone.inZone;
import static org.assertj.core.api.Assertions.assertThat;

@QuarkusTest
class RowHasherTest {

  @Inject RowHasher hasher;

  @Test
  void same_row_produces_same_hash() {
    var r1 = Map.<String,Object>of("a", "1", "b", "2");
    var r2 = Map.<String,Object>of("b", "2", "a", "1"); // different order
    assertThat(hasher.hash(r1)).isEqualTo(hasher.hash(r2));
  }

  @Test
  void different_row_produces_different_hash() {
    assertThat(hasher.hash(Map.of("a","1"))).isNotEqualTo(hasher.hash(Map.of("a","2")));
  }

  @Test
  void hash_format_is_hex_sha256() {
    assertThat(hasher.hash(Map.of("a","1"))).matches("[0-9a-f]{64}");
  }

  /**
   * A successful {@code parse-date} leaves a {@link LocalDate}/{@link LocalDateTime} in the row
   * (ParseDateHook#apply), and {@code MultiTargetWriter.java:104} hashes that row on every
   * write. Without JSR-310 registered, Jackson refuses the type and the chunk fails — reproduced
   * here directly against the row shape a successful parse actually produces.
   */
  @Test
  void a_row_carrying_a_local_date_hashes_without_throwing() {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("dob", LocalDate.of(2024, 1, 15));
    assertThat(hasher.hash(row)).matches("[0-9a-f]{64}");
  }

  @Test
  void a_row_carrying_a_local_date_time_hashes_without_throwing() {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("created", LocalDateTime.of(2024, 1, 15, 10, 30, 0));
    assertThat(hasher.hash(row)).matches("[0-9a-f]{64}");
  }

  /**
   * Pin against a stored hash silently moving under existing rows. Registering JavaTimeModule
   * only ADDS ser/deser support for java.time types — it must not change how a type Jackson
   * already handled (String/Number/Boolean/null) serializes. This recomputes the row's hash with
   * a bare, module-less {@code ObjectMapper} — exactly {@link RowHasher}'s algorithm before this
   * fix, since a plain-scalar row never touched the missing module either way — and compares it
   * to the (now JSR-310-registered) production {@link RowHasher#hash}. No existing stored hash
   * moves: no row ever reached the database carrying a temporal value in the first place, because
   * that path always threw before this fix (see the two tests above, red without it).
   */
  @Test
  void plain_scalar_row_hash_is_unchanged_by_the_jsr310_fix() throws Exception {
    Map<String, Object> row = Map.of("a", "1", "b", 2, "c", true);

    ObjectMapper bare = new ObjectMapper();
    TreeMap<String, Object> sorted = new TreeMap<>(row);
    String canonical = bare.writeValueAsString(sorted);
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
    StringBuilder sb = new StringBuilder(64);
    for (byte b : digest) sb.append(String.format("%02x", b));
    String beforeFix = sb.toString();

    assertThat(hasher.hash(row)).isEqualTo(beforeFix);
  }

  /**
   * {@code _row_hash} is a persisted dedup key: a hash that moves under an unchanged row re-inserts
   * it as new. These literals were produced by the implementation as it stood before #910 changed
   * how the digest is computed and hex-encoded — every value shape a row reaches the hasher with:
   * plain scalars, nulls, non-ASCII text (accents, emoji, CJK), the java.time / BigDecimal values
   * parse-date and parse-number leave behind, a nested list/map, and the empty row.
   *
   * <p>The jdbc and zoned shapes (#2493) are the values a reader hands over, most of which Jackson 3
   * writes differently by default: a date or an instant as ISO text, a driver object's properties
   * sorted. Each is pinned on the canonical text its comment gives
   * ({@code printf '<text>' | shasum -a 256}), built from fixed epochs or wall-clock fields so the
   * test JVM's zone does not matter. A driver object is written as a bean, so its text also follows
   * pgJDBC's getters. Red here after a JSON library or driver upgrade means every such row would be
   * written again: keep the old rendering in {@link RowHasher}, never the literal.
   *
   * <p>One literal moved on purpose, and new cases joined it (#2552, #2553). A {@code date} is built
   * as pgJDBC builds it, at midnight in the JVM's zone, and hashes as its calendar day at midnight UTC:
   * what a UTC hub always stored, now in every zone. A time's sub-millisecond digits are part of its
   * hash, as a fraction of the millisecond; a time without them keeps its hash.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("persistedHashes")
  void hash_is_byte_identical_to_the_persisted_form(String shape, Map<String, Object> row, String expected) {
    assertThat(hasher.hash(row)).isEqualTo(expected);
  }

  static Stream<Arguments> persistedHashes() throws SQLException {
    Map<String, Object> nulls = new HashMap<>();
    nulls.put("name", null);
    nulls.put("x", "y");
    Map<String, Object> nested = new LinkedHashMap<>();
    nested.put("tags", List.of("x", "y"));
    Map<String, Object> meta = new LinkedHashMap<>();
    meta.put("k", "v");
    meta.put("a", 1);
    nested.put("meta", meta);
    PGobject jsonb = new PGobject();   // what pgJDBC's getObject hands over for a json/jsonb column
    jsonb.setType("jsonb");
    jsonb.setValue("{\"a\": 1}");
    Map<String, Object> scalars = new LinkedHashMap<>();   // the jdbc scalars Jackson 3 leaves alone
    scalars.put("b", new byte[] {1, 2});                    // bytea
    scalars.put("f", 1.5f);                                 // float4
    scalars.put("t", Time.valueOf("10:30:00"));             // time
    scalars.put("u", UUID.fromString("0b6c9f0e-6a1d-4c3b-9e2f-5d8a7c4b3e21"));
    return Stream.of(
        Arguments.of("scalars", Map.of("a", "1", "b", 2, "c", true),
            "b4fcd94826c3c3f098c0aff42ad8c2a1b5e4d951e56208aa43c6161ac90109d6"),
        Arguments.of("nulls", nulls,
            "cbc9b0571a1031834d5baa7da0795d4f4bd80e795cf3478c67146aa3fd2192f6"),
        Arguments.of("unicode", Map.of("nom", "Élodie Gaëlle", "ville", "Zürich", "emoji", "🧊→💧", "cjk", "東京"),
            "f1597cd1bd1236cfba0c8eb2e484c1585103720b39a171d3c90d9311a5f01434"),
        Arguments.of("typed", Map.of("dob", LocalDate.of(2024, 1, 15),
                "created", LocalDateTime.of(2024, 1, 15, 10, 30),
                "amount", new BigDecimal("1234.50"), "n", 42L, "f", 1.5d),
            "79b1eaa2d7da238a66f4d23ac97a7768af42c332bf13f71d7869925366a9709a"),
        Arguments.of("nested", nested,
            "19e52e6dc3f773fd9b5faae7459436a5a92280639cd0010c9e5a18603e159de7"),
        // sha256("{}") — the one value checkable by hand: `printf '{}' | shasum -a 256`
        Arguments.of("empty", Map.of(),
            "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a"),
        // {"t":1734170000123} — a PostgreSQL timestamptz, and an Oracle time WITH [LOCAL] TIME ZONE
        // (its DATE and TIMESTAMP are wall clocks, below)
        Arguments.of("timestamptz", Map.of("t", new Timestamp(1734170000123L)),
            "d54df2033049e84e90138aef8a704ef5ea52001e48bfce5162335ff89dd81b02"),
        // {"t":1734170000123.456} — the same with microseconds: their digits are the hash's too (#2552)
        Arguments.of("timestamptz with microseconds", Map.of("t", timestamp(1_734_170_000L, 123_456_000)),
            "7eea4fba1d613125b69414c840e2b6806d4b3120bd3dedf516ccb02cdc611dab"),
        // {"d":1705276800000} — a PostgreSQL date, built as pgJDBC builds it (midnight in the JVM's zone):
        // its calendar day at midnight UTC, whatever that zone (#2553). It was {"d":1705273200000}, the
        // test JVM's Paris midnight, the hash of a hub running in Paris.
        Arguments.of("date", Map.of("d", Date.valueOf("2024-01-15")),
            "3ffb0d2d67fc9b56367f2f7d5889ffee52da018df45ac1b967497ceaf8d441b9"),
        // {"j":{"type":"jsonb","value":"{\"a\": 1}","null":false}} — a PostgreSQL json/jsonb, as a bean
        Arguments.of("jsonb", Map.of("j", jsonb),
            "f80ab8538a6454d241e73b309dc850fd412cfac058885971ce6c77a084351b6a"),
        // {"i":{"type":"interval","value":"1 days 2 hours 3 mins 4.5 secs","years":0,"months":0,"days":1,"hours":2,
        //  "minutes":3,"wholeSeconds":4,"microSeconds":500000,"seconds":4.5,"null":false}} (one line) — a
        // PostgreSQL interval: a PGobject subclass, so a fix made for PGobject alone would move it
        Arguments.of("interval", Map.of("i", new PGInterval("1 day 02:03:04.5")),
            "7fc90684ab2ab19ee991d7e4d1cd0d9b0c10a8ecf7037ff82006d4f325fd4847"),
        // {"b":"AQI=","f":1.5,"t":"10:30:00","u":"0b6c9f0e-6a1d-4c3b-9e2f-5d8a7c4b3e21"}
        Arguments.of("bytea, float4, time, uuid", scalars,
            "5e4553a41a6a164528db8265399919f54870dfeb8b14813746913d08eaddb2f6"),
        // {"t":"10:30:00"} — a PostgreSQL time as the jdbc reader hands it over (#2601): to the second, the hash
        // of the java.sql.Time it was
        Arguments.of("time of day", Map.of("t", TimeOfDay.of(LocalTime.of(10, 30))),
            "728a018dc6f2b4e20528c2b311c2729a74fea3d55a757b647b6ca64484ca6adf"),
        // {"t":"10:30:00.123456"} — the same with a fraction of a second: its digits are the hash's too
        Arguments.of("time of day with microseconds", Map.of("t", TimeOfDay.of(LocalTime.parse("10:30:00.123456"))),
            "f68b40587664e81947c6423d6583738a5d318e66f720cfd21f5421f88da11cec"),
        // {"t":"24:00:00"} — the end of a day, which pgJDBC reads as LocalTime.MAX
        Arguments.of("time of day at 24:00", Map.of("t", TimeOfDay.of(LocalTime.MAX)),
            "6f98aa9b42972846f31d8e7abdf7e4b2c36549c608a99bd7d92972fa944980d7"),
        // {"t":"10:30:00.5"} — a PostgreSQL timetz, 12:30:00.5+02: its time of day in UTC
        Arguments.of("timetz", Map.of("t", TimeOfDay.of(OffsetTime.parse("12:30:00.5+02:00"))),
            "6de6ec9f5028791633dfaece0e637a257bfee7387d12c734d8fce1d68b4823fc"),
        // {"t":1705311000.000000000} — parse-date with a zone (ParseDateHook#apply)
        Arguments.of("parse-date with a zone",
            Map.of("t", LocalDateTime.of(2024, 1, 15, 10, 30).atZone(ZoneId.of("Europe/Paris")).toOffsetDateTime()),
            "9f7fa01961a9f3238202e67ad53bf702a600cfa05568ac2046db08f4ef893650"),
        // {"t":1785713400000} — a timestamp without a zone, read in UTC: RowHasher's FORMS. Built
        // as pgJDBC builds it, in the JVM's zone; its wall-clock time read as UTC, whatever that zone (#2553)
        Arguments.of("wall clock in UTC",
            Map.of("t", WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.of(2026, 8, 2, 23, 30)), ZoneOffset.UTC)),
            "380f924c5a2c026dc7685d3754885a2a10ea2c50030b395560a9ec29eab849a4"),
        // {"t":1785713400123.456789} — the same with sub-millisecond digits (#2552)
        Arguments.of("wall clock in UTC with nanoseconds",
            Map.of("t", WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.of(2026, 8, 2, 23, 30, 0, 123_456_789)),
                ZoneOffset.UTC)),
            "529fd5769827fb86d6983846bce1409d4f0ba507e08ff973f4da403730795891"),
        // {"t":"2026-08-02T21:30Z"} — the same, read in another zone
        Arguments.of("wall clock in a zone",
            Map.of("t", WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.of(2026, 8, 2, 23, 30)), ZoneId.of("Europe/Paris"))),
            "610f90f22d7de0842f5ed5a93458b25706da5993286815b59aeb2b20556b40ff"));
  }

  /** A timestamp at {@code epochSecond}, with {@code nanos} below the second. */
  private static Timestamp timestamp(long epochSecond, int nanos) {
    return Timestamp.from(Instant.ofEpochSecond(epochSecond, nanos));
  }

  /**
   * #2553: a date and a time without a zone, built as pgJDBC builds them in the hub JVM's zone, hash the
   * same whatever that zone: a hub moved to another zone reads its rows as the rows it stored. So does a
   * timetz, which the driver moved into that zone (#2601).
   */
  @ParameterizedTest
  @ValueSource(strings = {"UTC", "Europe/Paris", "America/New_York", "Asia/Tokyo", "Pacific/Kiritimati"})
  void a_date_a_wall_clock_and_a_timetz_hash_the_same_in_every_jvm_zone(String zone) throws Exception {
    inZone(zone, () -> {
      assertThat(hasher.hash(Map.of("d", Date.valueOf("2024-01-15"))))
          .isEqualTo("3ffb0d2d67fc9b56367f2f7d5889ffee52da018df45ac1b967497ceaf8d441b9");
      assertThat(hasher.hash(Map.of("t",
              WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.of(2026, 8, 2, 23, 30)), ZoneOffset.UTC))))
          .isEqualTo("380f924c5a2c026dc7685d3754885a2a10ea2c50030b395560a9ec29eab849a4");
      assertThat(hasher.hash(Map.of("t", TimeOfDay.of(OffsetTime.parse("12:30:00.5+02:00")))))
          .isEqualTo("6de6ec9f5028791633dfaece0e637a257bfee7387d12c734d8fce1d68b4823fc");
    });
  }

  /** A timetz's form 1 is the text of the driver's java.sql.Time: its time of day in this JVM's zone, to the second. */
  @Test
  void a_timetz_form_one_is_its_time_of_day_in_this_jvms_zone() throws Exception {
    Supplier<Map<String, Object>> row = () -> Map.of("t", TimeOfDay.of(OffsetTime.parse("12:30:00.5+02:00")));
    // {"t":"10:30:00"}
    inZone("UTC", () -> assertThat(RowHasher.hashFormOne(row.get()))
        .isEqualTo("728a018dc6f2b4e20528c2b311c2729a74fea3d55a757b647b6ca64484ca6adf"));
    // {"t":"11:30:00"}: on 1970-01-01, the day the driver builds a time on, Paris was at +01
    inZone("Europe/Paris", () -> assertThat(RowHasher.hashFormOne(row.get()))
        .isEqualTo("e74199b80dc0582ca0e059cc0f15915a8174a7a41c47efa58e5e75b27b865638"));
  }

  /**
   * Form 1, the hash a hub stored before #2552 and #2553, kept for the keyless probe alone: a time in whole
   * milliseconds, a date's and a wall clock's {@code getTime()}. Built from fixed epochs, the literals of the cases
   * those fixes moved.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("formOneHashes")
  void form_one_is_the_hash_a_hub_stored_before(String shape, Map<String, Object> row, String expected) {
    assertThat(RowHasher.hashFormOne(row)).isEqualTo(expected);
  }

  static Stream<Arguments> formOneHashes() {
    return Stream.of(
        // {"t":1734170000123}
        Arguments.of("timestamptz with microseconds", Map.of("t", timestamp(1_734_170_000L, 123_456_000)),
            "d54df2033049e84e90138aef8a704ef5ea52001e48bfce5162335ff89dd81b02"),
        // {"d":1705273200000}
        Arguments.of("date", Map.of("d", new Date(1705273200000L)),
            "8bb762c674f38c6472f1754fc4d53b8b4ac488556d907b910299451e0a8bfa24"),
        // {"t":1785713400000}
        Arguments.of("wall clock in UTC",
            Map.of("t", WallClockTimestamp.of(new Timestamp(1785713400000L), ZoneOffset.UTC)),
            "380f924c5a2c026dc7685d3754885a2a10ea2c50030b395560a9ec29eab849a4"),
        // {"t":"10:30:00"} — a time of day as the driver's java.sql.Time was written, to the second (#2601)
        Arguments.of("time of day with microseconds", Map.of("t", TimeOfDay.of(LocalTime.parse("10:30:00.123456"))),
            "728a018dc6f2b4e20528c2b311c2729a74fea3d55a757b647b6ca64484ca6adf"),
        // {"t":"00:00:00"} — 24:00, which the driver read as the next day's midnight
        Arguments.of("time of day at 24:00", Map.of("t", TimeOfDay.of(LocalTime.MAX)),
            "bef637007dd509d168c56ece0b0c578d17a27a1c55ea3c160170933a84300e3a"));
  }

  /**
   * An ERP's placeholder dates come before 1582-10-15, where java.util's calendar, as pgJDBC's, is Julian. A UTC hub
   * hashed them through it: in every zone they still hash as it did, and nothing moved on a UTC hub.
   */
  @ParameterizedTest
  @ValueSource(strings = {"UTC", "Europe/Paris", "Asia/Tokyo", "America/New_York"})
  void a_date_or_a_wall_clock_before_the_gregorian_cutover_hashes_as_a_utc_hub_did(String zone) throws Exception {
    List<String> storedOnAUtcHub = new ArrayList<>();
    inZone("UTC", () -> storedOnAUtcHub.add(RowHasher.hashFormOne(placeholders())));

    inZone(zone, () -> {
      assertThat(hasher.hash(placeholders())).isEqualTo(storedOnAUtcHub.getFirst());
      if (zone.equals("UTC")) assertThat(RowHasher.moved(placeholders())).as("nothing moved on a UTC hub").isFalse();
    });
  }

  /** Built in the JVM's zone, as pgJDBC builds them: a placeholder day, a day before Christ, a wall clock in 1500. */
  private static Map<String, Object> placeholders() {
    GregorianCalendar idesOfMarch = new GregorianCalendar();
    idesOfMarch.clear();
    idesOfMarch.set(Calendar.ERA, GregorianCalendar.BC);
    idesOfMarch.set(44, Calendar.MARCH, 15);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("d", Date.valueOf("0001-01-01"));
    row.put("bc", new Date(idesOfMarch.getTimeInMillis()));
    row.put("t", WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.of(1500, 3, 1, 12, 0, 0, 250_000_000)),
        ZoneOffset.UTC));
    return row;
  }

  /** #2552: two times one microsecond apart are two rows. */
  @Test
  void a_microsecond_apart_is_another_hash() {
    assertThat(hasher.hash(Map.of("t", timestamp(1_734_170_000L, 123_456_000))))
        .isNotEqualTo(hasher.hash(Map.of("t", timestamp(1_734_170_000L, 123_457_000))));
  }

  /**
   * What a writer is told (#2552): a row holds a value whose hash form these fixes changed, so a row stored
   * before them may carry another hash. A time with sub-millisecond digits, anywhere in the row; a date or
   * a time without a zone outside a UTC JVM; a time of day with a fraction of a second or at 24:00, and a timetz
   * outside a UTC JVM (#2601). Nothing else.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("movedValues")
  void a_row_says_whether_its_hash_form_moved(String shape, String zone, Object value, boolean moved) throws Exception {
    inZone(zone, () -> {
      Object built = value instanceof Supplier<?> s ? s.get() : value;
      assertThat(RowHasher.moved(Map.of("v", built))).isEqualTo(moved);
    });
  }

  static Stream<Arguments> movedValues() {
    Supplier<Object> date = () -> Date.valueOf("2024-01-15");
    Supplier<Object> wallClock =
        () -> WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.of(2026, 8, 2, 23, 30)), ZoneOffset.UTC);
    Supplier<Object> wallClockNanos =
        () -> WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.of(2026, 8, 2, 23, 30, 0, 1_000)), ZoneOffset.UTC);
    Supplier<Object> wallClockParis =
        () -> WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.of(2026, 8, 2, 23, 30)), ZoneId.of("Europe/Paris"));
    Supplier<Object> wholeSecond = () -> TimeOfDay.of(LocalTime.of(10, 30));
    Supplier<Object> millisecond = () -> TimeOfDay.of(LocalTime.parse("10:30:00.123"));
    Supplier<Object> endOfDay = () -> TimeOfDay.of(LocalTime.MAX);
    Supplier<Object> timetz = () -> TimeOfDay.of(OffsetTime.parse("12:30:00+02:00"));
    return Stream.of(
        Arguments.of("a time of day's whole second", "Europe/Paris", wholeSecond, false),
        Arguments.of("a time of day's millisecond", "UTC", millisecond, true),
        Arguments.of("a time of day at 24:00", "UTC", endOfDay, true),
        Arguments.of("a timetz in UTC", "UTC", timetz, false),
        Arguments.of("a timetz in Paris", "Europe/Paris", timetz, true),
        Arguments.of("a java.sql.Time from elsewhere", "UTC", Time.valueOf("10:30:00"), false),
        Arguments.of("a whole millisecond", "Europe/Paris", new Timestamp(1734170000123L), false),
        Arguments.of("a microsecond", "UTC", timestamp(1_734_170_000L, 123_456_000), true),
        Arguments.of("a microsecond in a list", "UTC", List.of("x", timestamp(1_734_170_000L, 123_456_000)), true),
        Arguments.of("a microsecond in a map", "UTC", Map.of("at", timestamp(1_734_170_000L, 1_000)), true),
        Arguments.of("a date in UTC", "UTC", date, false),
        Arguments.of("a date in Paris", "Europe/Paris", date, true),
        Arguments.of("a wall clock in UTC", "UTC", wallClock, false),
        Arguments.of("a wall clock in New York", "America/New_York", wallClock, true),
        Arguments.of("a wall clock's microsecond", "UTC", wallClockNanos, true),
        Arguments.of("a wall clock in a declared zone", "America/New_York", wallClockParis, false),
        Arguments.of("java.time", "Europe/Paris", LocalDateTime.of(2024, 1, 15, 10, 30, 0, 123_456_789), false),
        Arguments.of("text", "Europe/Paris", "2024-01-15T10:30:00.123456", false));
  }
}
