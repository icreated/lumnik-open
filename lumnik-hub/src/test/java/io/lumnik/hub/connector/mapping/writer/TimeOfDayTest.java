package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Time;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.stream.Stream;

import static io.lumnik.hub.testsupport.JvmZone.inZone;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A PostgreSQL {@code time} or {@code timetz} as the jdbc reader hands it over (#2601): every digit, for the row hash
 * and the stored text, and the driver's {@code java.sql.Time} for everything else. The stored text keeps the shape
 * pgJDBC gave a {@code java.sql.Time} on a UTC hub, so a value without digits below the millisecond stores what it
 * stored. The expected values were measured with pgJDBC 42.7.14 and PostgreSQL 18; {@code TimeOfDayIT} reads them
 * from the driver itself.
 */
class TimeOfDayTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("storedTexts")
  void the_stored_text_is_the_drivers_on_a_utc_hub_with_every_digit(String source, TimeOfDay time, String stored) {
    assertThat(DynamicTableWriter.bindable(time, "TEXT")).isEqualTo(stored);
  }

  static Stream<Arguments> storedTexts() {
    return Stream.of(
        // what pgJDBC stored for its java.sql.Time
        Arguments.of("time 12:34:56", TimeOfDay.of(LocalTime.parse("12:34:56")), "12:34:56+00"),
        Arguments.of("time 12:34:56.5", TimeOfDay.of(LocalTime.parse("12:34:56.5")), "12:34:56.5+00"),
        Arguments.of("time 12:34:56.12", TimeOfDay.of(LocalTime.parse("12:34:56.12")), "12:34:56.12+00"),
        Arguments.of("time 12:34:56.001", TimeOfDay.of(LocalTime.parse("12:34:56.001")), "12:34:56.001+00"),
        Arguments.of("timetz 12:34:56.123+02", TimeOfDay.of(OffsetTime.parse("12:34:56.123+02:00")), "10:34:56.123+00"),
        Arguments.of("timetz 01:00+02", TimeOfDay.of(OffsetTime.parse("01:00+02:00")), "23:00:00+00"),
        Arguments.of("timetz 12:00-09:30", TimeOfDay.of(OffsetTime.parse("12:00-09:30")), "21:30:00+00"),
        // the digits the driver lost, and the end of a day it read as midnight
        Arguments.of("time 12:34:56.123456", TimeOfDay.of(LocalTime.parse("12:34:56.123456")), "12:34:56.123456+00"),
        Arguments.of("time 00:00:00.0001", TimeOfDay.of(LocalTime.parse("00:00:00.0001")), "00:00:00.0001+00"),
        Arguments.of("time 24:00", TimeOfDay.of(LocalTime.MAX), "24:00:00+00"),
        // a timetz at 24:00, LocalTime.MAX at its offset (#2607): its instant in UTC, as PostgreSQL's AT TIME ZONE
        Arguments.of("timetz 24:00+02", TimeOfDay.of(OffsetTime.of(LocalTime.MAX, ZoneOffset.ofHours(2))), "22:00:00+00"),
        Arguments.of("timetz 24:00+00", TimeOfDay.of(OffsetTime.of(LocalTime.MAX, ZoneOffset.UTC)), "00:00:00+00"),
        Arguments.of("timetz 12:34:56.123456+02", TimeOfDay.of(OffsetTime.parse("12:34:56.123456+02:00")),
            "10:34:56.123456+00"));
  }

  /**
   * The milliseconds of the java.sql.Time pgJDBC built for {@code read} in the JVM's zone: its text, so form 1's and a
   * dead letter's. {@code read} is what the dialect reads, a {@code LocalTime} (MAX for 24:00) or an {@code OffsetTime}.
   */
  @ParameterizedTest(name = "{0} in {1}")
  @MethodSource("driverMillis")
  void it_is_the_java_sql_time_the_driver_built(Object read, String zone, long millis) throws Exception {
    inZone(zone, () -> {
      TimeOfDay built = switch (read) {
        case LocalTime time -> TimeOfDay.of(time);
        case OffsetTime time -> TimeOfDay.of(time);
        default -> throw new IllegalArgumentException(read.toString());
      };
      assertThat(built.getTime()).isEqualTo(millis);
    });
  }

  static Stream<Arguments> driverMillis() {
    return Stream.of(
        Arguments.of(LocalTime.parse("12:34:56.123456"), "UTC", 45_296_123L),
        Arguments.of(LocalTime.parse("12:34:56.123456"), "Europe/Paris", 41_696_123L),
        Arguments.of(LocalTime.MAX, "UTC", 86_400_000L),
        Arguments.of(LocalTime.MAX, "Europe/Paris", 82_800_000L),
        Arguments.of(LocalTime.parse("12:34:56.12"), "Asia/Tokyo", 12_896_120L),
        Arguments.of(LocalTime.parse("00:00:00.0001"), "Asia/Tokyo", -32_400_000L),
        Arguments.of(LocalTime.parse("23:59:59.999999"), "Asia/Tokyo", 53_999_999L),
        Arguments.of(OffsetTime.parse("12:34:56.123456+02:00"), "Europe/Paris", 38_096_123L),
        Arguments.of(OffsetTime.parse("01:00+02:00"), "Asia/Tokyo", -3_600_000L),
        Arguments.of(OffsetTime.parse("12:00-09:30"), "UTC", 77_400_000L),
        Arguments.of(OffsetTime.of(LocalTime.MAX, ZoneOffset.ofHours(2)), "Europe/Paris", 79_200_000L),
        Arguments.of(OffsetTime.of(LocalTime.MAX, ZoneOffset.UTC), "UTC", 86_400_000L));
  }

  /** #2607: as a key, every digit; a java.sql.Time compares milliseconds. */
  @Test
  void two_times_of_day_a_microsecond_apart_are_two_keys() {
    assertThat(TimeOfDay.of(LocalTime.parse("12:34:56.123456")))
        .isNotEqualTo(TimeOfDay.of(LocalTime.parse("12:34:56.123457")))
        .isEqualTo(TimeOfDay.of(LocalTime.parse("12:34:56.123456")));
    assertThat(TimeOfDay.of(OffsetTime.parse("12:00+02:00"))).isNotEqualTo(TimeOfDay.of(OffsetTime.parse("10:00Z")));
  }

  /** Ordered as it equals: by every digit, so a sorted set or map keeps two keys a microsecond apart. */
  @Test
  void it_is_ordered_by_every_digit() {
    TimeOfDay earlier = TimeOfDay.of(LocalTime.parse("12:34:56.123456"));
    TimeOfDay later = TimeOfDay.of(LocalTime.parse("12:34:56.123457"));
    assertThat(earlier.compareTo(later)).isNegative();
    assertThat(later.compareTo(earlier)).isPositive();
    assertThat(earlier.compareTo(TimeOfDay.of(LocalTime.parse("12:34:56.123456")))).isZero();
  }

  @Test
  void outside_the_row_hash_and_the_stored_text_it_is_written_as_the_drivers_time() {
    // A dead-lettered row's payload goes through the hub's mapper, dates as text.
    ObjectMapper hubMapper = new ObjectMapper().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    TimeOfDay read = TimeOfDay.of(OffsetTime.parse("12:34:56.123456+02:00"));
    JsonNode written = hubMapper.valueToTree(Map.of("t", read));
    JsonNode asTheDriversTime = hubMapper.valueToTree(Map.of("t", new Time(read.getTime())));
    assertThat(written).isEqualTo(asTheDriversTime);
  }
}
