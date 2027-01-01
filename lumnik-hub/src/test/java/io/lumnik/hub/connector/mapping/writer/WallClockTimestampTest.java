package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.jdbc.JdbcCursor;
import io.lumnik.hub.connector.mapping.Lookback;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A source time without a zone, as the jdbc reader marks it (#1093). The mark must change nothing a
 * hub table already holds, the row hash (a new hash is a new row version), and one thing only: a TIMESTAMPTZ column stores the wall-clock time as UTC, not as
 * the hub JVM's zone. Run in New York so a UTC machine cannot hide the difference.
 */
class WallClockTimestampTest {

    private TimeZone saved;

    @BeforeEach
    void inNewYork() {
        saved = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
    }

    @AfterEach
    void restore() {
        TimeZone.setDefault(saved);
    }

    private static Timestamp asTheDriverReadsIt() {
        return Timestamp.valueOf(LocalDateTime.parse("2026-08-02T23:30:00"));
    }

    /**
     * In UTC, however written, the row hash is the one a UTC hub stored: the wall-clock time read as UTC.
     * It used to be the plain Timestamp's own, which follows the JVM's zone, so a hub in New York stored
     * another (#2553).
     */
    @ParameterizedTest
    @ValueSource(strings = {"Z", "UTC", "Etc/UTC"})
    void in_utc_however_written_the_row_hash_is_the_one_a_utc_hub_stored(String utc) {
        RowHasher hasher = new RowHasher();
        Timestamp readOnAUtcHub = Timestamp.from(Instant.parse("2026-08-02T23:30:00Z"));
        assertThat(hasher.hash(Map.of("t", WallClockTimestamp.of(asTheDriverReadsIt(), ZoneId.of(utc)))))
            .isEqualTo(hasher.hash(Map.of("t", readOnAUtcHub)));
    }

    /** #2877: an hour New York skips, and a year before Christ: stored and hashed as the source wrote them, as on a UTC hub. */
    @ParameterizedTest
    @ValueSource(strings = {"2026-03-08T02:30:00", "-4711-01-01T00:00:00"})
    void a_clock_this_jvm_cannot_hold_is_stored_and_hashed_as_written(String written) {
        LocalDateTime clock = LocalDateTime.parse(written);
        WallClockTimestamp here = WallClockTimestamp.of(clock, ZoneOffset.UTC);
        String hash = new RowHasher().hash(Map.of("t", here));

        assertThat(here.moved()).isTrue();
        assertThat(DynamicTableWriter.bindable(here, "TIMESTAMPTZ")).isEqualTo(clock.atOffset(ZoneOffset.UTC));
        assertThat(hash).isNotEqualTo(new RowHasher().hash(Map.of("t", WallClockTimestamp.of(Timestamp.valueOf(here.toString()), ZoneOffset.UTC))));
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        assertThat(new RowHasher().hash(Map.of("t", WallClockTimestamp.of(clock, ZoneOffset.UTC)))).isEqualTo(hash);
        assertThat(WallClockTimestamp.of(LocalDateTime.parse("2026-08-02T23:30:00"), ZoneOffset.UTC).moved()).isFalse();
    }

    /** #2877: the two are one Timestamp in New York that night: two rows whose keys they are were taken for one. */
    @Test
    void two_clocks_this_jvm_reads_as_one_time_are_two_keys() {
        WallClockTimestamp skipped = WallClockTimestamp.digits(LocalDateTime.parse("2026-03-08T02:30:00"));
        WallClockTimestamp real = WallClockTimestamp.digits(LocalDateTime.parse("2026-03-08T03:30:00"));

        assertThat(skipped.getTime()).isEqualTo(real.getTime());
        assertThat(skipped.compareTo(real)).isNegative();
        assertThat(skipped).isNotEqualTo(real).isEqualTo(WallClockTimestamp.digits(LocalDateTime.parse("2026-03-08T02:30:00")));
        assertThat(real).as("a plain Timestamp is still compared as one").isEqualTo(Timestamp.valueOf("2026-03-08 03:30:00"));
    }

    /** #2877: a position is the source's digits, whatever the zone of the hub that stores it and of the one that goes on. */
    @ParameterizedTest
    @CsvSource({"UTC, America/New_York, 2026-03-08T02:30:00", "America/New_York, UTC, 2026-03-08T02:30:00",
        "Europe/Paris, America/New_York, 2026-08-02T23:30:00.123456"})
    void a_position_stored_in_one_zone_is_the_same_in_another(String stored, String goesOn, String written) {
        LocalDateTime clock = LocalDateTime.parse(written);
        TimeZone.setDefault(TimeZone.getTimeZone(stored));
        WallClockTimestamp read = WallClockTimestamp.of(clock, PARIS);
        ConnectorCursor kept = new JdbcCursor("t", read, Map.of("t", read)).toConnectorCursor();

        TimeZone.setDefault(TimeZone.getTimeZone(goesOn));
        JdbcCursor back = JdbcCursor.fromConnectorCursor(kept);

        assertThat(back.value()).isEqualTo(WallClockTimestamp.digits(clock));
        assertThat(back.pk()).containsEntry("t", WallClockTimestamp.digits(clock));
        assertThat(((WallClockTimestamp) Lookback.before(back.value(), Duration.ZERO)).toLocalDateTime()).isBeforeOrEqualTo(clock);
    }

    @Test
    void a_timestamptz_column_stores_the_wall_clock_as_utc() {
        assertThat(DynamicTableWriter.bindable(WallClockTimestamp.of(asTheDriverReadsIt(), ZoneOffset.UTC), "TIMESTAMPTZ"))
            .isEqualTo(OffsetDateTime.parse("2026-08-02T23:30:00Z"));
    }

    @Test
    void an_unmarked_timestamp_is_an_instant_and_binds_as_before() {
        Timestamp instant = asTheDriverReadsIt();
        assertThat(DynamicTableWriter.bindable(instant, "TIMESTAMPTZ")).isSameAs(instant);
    }

    @Test
    void any_other_column_gets_the_value_as_before() {
        WallClockTimestamp marked = WallClockTimestamp.of(asTheDriverReadsIt(), ZoneOffset.UTC);
        assertThat(DynamicTableWriter.bindable(marked, "TEXT")).isSameAs(marked);
    }

    // ── #1328: the connection's declared zone ───────────────────────────────

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    @Test
    void a_declared_zone_reads_the_wall_clock_there_in_summer_and_in_winter() {
        WallClockTimestamp summer = WallClockTimestamp.of(asTheDriverReadsIt(), PARIS);
        WallClockTimestamp winter = WallClockTimestamp.of(Timestamp.valueOf(LocalDateTime.parse("2026-01-15T23:30:00")), PARIS);
        assertThat(DynamicTableWriter.bindable(summer, "TIMESTAMPTZ")).isEqualTo(OffsetDateTime.parse("2026-08-02T21:30:00Z"));
        assertThat(DynamicTableWriter.bindable(winter, "TIMESTAMPTZ")).isEqualTo(OffsetDateTime.parse("2026-01-15T22:30:00Z"));
    }

    @Test
    void another_zone_is_another_row_hash_so_a_reread_rewrites_the_row() {
        RowHasher hasher = new RowHasher();
        Timestamp plain = asTheDriverReadsIt();
        String utc = hasher.hash(Map.of("t", WallClockTimestamp.of(plain, ZoneOffset.UTC)));
        String paris = hasher.hash(Map.of("t", WallClockTimestamp.of(plain, PARIS)));
        assertThat(paris).isNotEqualTo(utc)
            .isEqualTo(hasher.hash(Map.of("t", WallClockTimestamp.of(plain, PARIS))));
    }

    @Test
    void outside_the_row_hash_a_mark_is_written_as_a_plain_timestamp() {
        // A dead-lettered row's payload goes through the hub's mapper, dates as text: the zone
        // changes the hash, never how the row is written there.
        ObjectMapper hubMapper = new ObjectMapper().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        Timestamp plain = asTheDriverReadsIt();
        JsonNode asPlain = hubMapper.valueToTree(Map.of("t", plain));
        JsonNode inParis = hubMapper.valueToTree(Map.of("t", WallClockTimestamp.of(plain, PARIS)));
        JsonNode inUtc = hubMapper.valueToTree(Map.of("t", WallClockTimestamp.of(plain, ZoneOffset.UTC)));
        assertThat(inParis).isEqualTo(asPlain);
        assertThat(inUtc).isEqualTo(asPlain);
    }
}
