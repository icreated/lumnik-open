package io.lumnik.hub.connector.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.mapping.writer.TimeOfDay;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cursor is persisted as JSON (a jsonb column) and read back by the next chunk. A primary-key value
 * must come out as the SAME Java type it went in: Jackson writes a {@code Timestamp} as a number, and a
 * number cannot be compared to a timestamp column (found on Oracle DATE, which fails with ORA-00932 from
 * the second chunk; PostgreSQL does the same).
 */
class JdbcCursorTemporalKeyTest {

  private static final ObjectMapper M = new ObjectMapper();

  /** Through the text the engine would store, not just through the in-memory tree. */
  private static JdbcCursor persisted(JdbcCursor c) throws Exception {
    JsonNode tree = M.readTree(M.writeValueAsString(c.toConnectorCursor().value()));
    return JdbcCursor.fromConnectorCursor(new ConnectorCursor(tree, Instant.now()));
  }

  @Test
  void a_timestamp_key_comes_back_a_timestamp_to_the_nanosecond() throws Exception {
    Timestamp ts = Timestamp.valueOf("2026-03-01 10:00:00.123456789");
    Map<String, Object> pk = new LinkedHashMap<>();
    pk.put("ITEM_ID", 7L);
    pk.put("VALID_FROM", ts);
    JdbcCursor back = persisted(new JdbcCursor("", null, pk));
    assertInstanceOf(Timestamp.class, back.pk().get("VALID_FROM"));
    assertEquals(ts, back.pk().get("VALID_FROM"));
    assertEquals(7L, ((Number) back.pk().get("ITEM_ID")).longValue(), "other keys are untouched");
  }

  @Test
  void a_date_key_comes_back_a_date() throws Exception {
    Date d = Date.valueOf("2026-03-01");
    JdbcCursor back = persisted(new JdbcCursor("", null, Map.of("DAY", d)));
    assertInstanceOf(Date.class, back.pk().get("DAY"));
    assertEquals(d, back.pk().get("DAY"));
  }

  /** A plain java.sql.Time, from a provider that returns one: its wall clock, to the millisecond its text drops (#2607). */
  @Test
  void a_plain_time_key_comes_back_to_the_millisecond() throws Exception {
    Time t = new Time(Time.valueOf("10:15:30").getTime() + 123);
    JdbcCursor back = persisted(new JdbcCursor("", null, Map.of("AT", t)));
    assertEquals(LocalTime.parse("10:15:30.123"), back.pk().get("AT"));
  }

  /**
   * #2607: a time of day as the reader hands it over keeps every digit through the cursor, and comes back as the
   * value its column compares with: a {@code LocalTime} for a {@code time} (MAX is 24:00), an {@code OffsetTime} for a
   * {@code timetz}. A key that came back to the second resumed before its own row, or past the rest of its second.
   */
  @Test
  void a_time_of_day_key_comes_back_with_every_digit() throws Exception {
    Map<String, Object> pk = new LinkedHashMap<>();
    pk.put("T", TimeOfDay.of(LocalTime.parse("12:34:56.123456")));
    pk.put("END", TimeOfDay.of(LocalTime.MAX));
    pk.put("TZ", TimeOfDay.of(OffsetTime.parse("12:34:56.123456+02:00")));
    JdbcCursor back = persisted(new JdbcCursor("", null, pk));
    assertEquals(LocalTime.parse("12:34:56.123456"), back.pk().get("T"));
    assertEquals(LocalTime.MAX, back.pk().get("END"));
    assertEquals(OffsetTime.parse("12:34:56.123456+02:00"), back.pk().get("TZ"));
  }

  /** A decimal key keeps its last digit: JSON's number reads back as a double. */
  @Test
  void a_decimal_key_comes_back_to_its_last_digit() throws Exception {
    BigDecimal amount = new BigDecimal("123456789012.123456");
    JdbcCursor back = persisted(new JdbcCursor("", null, Map.of("AMOUNT", amount)));
    assertEquals(amount, back.pk().get("AMOUNT"));
  }

  /** #2607: the watermark's value comes back in its type, as a key's does. */
  @Test
  void a_watermark_value_comes_back_in_its_type() throws Exception {
    assertEquals(1500, ((Number) watermarkBack(1500L)).intValue());
    assertEquals(new BigDecimal("123456789012.123456"), watermarkBack(new BigDecimal("123456789012.123456")));
    assertEquals(Timestamp.valueOf("2026-03-01 10:00:00.123456789"),
        watermarkBack(Timestamp.valueOf("2026-03-01 10:00:00.123456789")));
    assertEquals(LocalTime.parse("12:34:56.123456"), watermarkBack(TimeOfDay.of(LocalTime.parse("12:34:56.123456"))));
    assertEquals(0.1f, watermarkBack(0.1f), "a real, not the double nearest to its text");
    assertEquals("A-12", watermarkBack("A-12"), "a varchar watermark stays text");
  }

  private static Object watermarkBack(Object value) throws Exception {
    return persisted(new JdbcCursor("W", value, Map.of("ID", 1L))).value();
  }

  @Test
  void a_uuid_key_comes_back_a_uuid() throws Exception {
    // A string cannot be compared to a uuid column: "operator does not exist: uuid > character varying".
    UUID id = UUID.fromString("3f2b8a52-6c1e-4d9a-9b0e-1a2b3c4d5e6f");
    JdbcCursor back = persisted(new JdbcCursor("", null, Map.of("ID", id)));
    assertInstanceOf(UUID.class, back.pk().get("ID"));
    assertEquals(id, back.pk().get("ID"));
  }

  /**
   * Old shapes, with no type information: plain numbers and strings, a watermark always as text. A key reads as
   * JSON gave it. The watermark: a primary-key column serving as it takes the key's value; a timestamp's text is
   * parsed back; any other stays text (#2607).
   */
  @Test
  void a_cursor_written_before_this_change_still_reads() throws Exception {
    JdbcCursor back = writtenBefore("{\"col\":\"\",\"keys\":[\"id\"],\"pk\":{\"id\":42}}");
    assertEquals(42, ((Number) back.pk().get("id")).intValue());
    assertEquals(Time.valueOf("10:15:30"),
        writtenBefore("{\"col\":\"\",\"pk\":{\"AT\":\"10:15:30\"},\"pkTypes\":{\"AT\":\"time\"}}").pk().get("AT"));
    assertEquals(500, ((Number) writtenBefore("{\"col\":\"id\",\"value\":\"500\",\"pk\":{\"id\":500}}").value()).intValue());
    assertEquals(Timestamp.valueOf("2026-03-01 10:00:00.123456"),
        writtenBefore("{\"col\":\"W\",\"value\":\"2026-03-01 10:00:00.123456\",\"pk\":{\"id\":1}}").value());
    assertEquals("500", writtenBefore("{\"col\":\"W\",\"value\":\"500\",\"pk\":{\"id\":1}}").value());
  }

  private static JdbcCursor writtenBefore(String json) throws Exception {
    return JdbcCursor.fromConnectorCursor(new ConnectorCursor(M.readTree(json), Instant.now()));
  }

  /** #2722: a date an earlier hub stored says what day it was, but on the days infinity fell on; one stored now always does. */
  @ParameterizedTest
  @ValueSource(strings = {"8994-08-16", "8994-08-17", "9055-12-02", "9055-12-03", "9999-12-31", "+10000-01-01", "+18994-08-17"})
  void a_stored_date_is_the_day_it_was(String day) throws Exception {
    Date read = Date.valueOf(LocalDate.parse(day));
    JdbcCursor back = persisted(new JdbcCursor("D", read, Map.of("D", read)));
    assertEquals(read, back.value());
    assertEquals(read, back.pk().get("D"));
    assertTrue(back.resumableBy("D", List.of("D")));
  }

  @ParameterizedTest
  @CsvSource({"date, 8994-08-16, false", "date, 8994-08-17, false", "date, 9055-12-02, false", "date, 9055-12-03, false",
      "date, 8994-08-18, true", "date, 9999-12-31, true", "timestamp, 292278994-08-17 00:00:00.0, false",
      "timestamp, 292269055-12-03 00:00:00.0, true"})
  void a_position_stored_before_is_gone_on_from_when_it_is_known(String type, String text, boolean known) throws Exception {
    String typed = "{\"col\":\"D\",\"value\":\"%s\",\"valueType\":\"%s\",\"pk\":{\"id\":1}}".formatted(text, type);
    assertEquals(known, writtenBefore(typed).resumableBy("D", List.of("id")));
  }

  @Test
  void ordinary_keys_are_written_exactly_as_before() throws Exception {
    JsonNode tree = new JdbcCursor("", null, Map.of("id", 42L)).toConnectorCursor().value();
    JsonNode stored = M.readTree(M.writeValueAsString(tree));
    assertEquals(42, stored.get("pk").get("id").asInt());
    assertEquals(false, stored.has("pkTypes"), "no type map is added when no key needs one");
  }
}
