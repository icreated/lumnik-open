package io.lumnik.hub.connector.mapping;

import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.testsupport.JvmZone;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LookbackTest {

    @ParameterizedTest
    @CsvSource({"90s, PT1M30S", "10m, PT10M", "2h, PT2H", "0s, PT0S", "' 5m ', PT5M"})
    void reads_a_number_of_seconds_minutes_or_hours(String declared, Duration read) {
        assertThat(Lookback.parse("lookback", declared)).isEqualTo(read);
    }

    @Test
    void absent_is_null() {
        assertThat(Lookback.parse("lookback", null)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "10", "-5m", "1d", "10 m", "ten"})
    void refuses_anything_else_naming_the_key(String declared) {
        assertThatThrownBy(() -> Lookback.parse("incremental.lookback", declared))
            .isInstanceOf(ConnectorException.class).hasMessageStartingWith("incremental.lookback must be");
    }

    @Test
    void a_date_goes_back_to_the_day_before() {
        assertThat(Lookback.before(Date.valueOf("2026-03-01"), Duration.ofMinutes(10))).isEqualTo(Date.valueOf("2026-02-28"));
        assertThat(Lookback.before(Date.valueOf("2026-03-01"), Duration.ZERO)).isEqualTo(Date.valueOf("2026-03-01"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Europe/Paris"})
    void a_timestamp_keeps_its_digits_below_the_second(String jvm) throws Exception {
        JvmZone.inZone(jvm, () -> assertThat(
            Lookback.before(Timestamp.valueOf("2026-01-10 08:00:05.123456"), Duration.ofMinutes(10)))
            .isEqualTo(Timestamp.valueOf("2026-01-10 07:50:05.123456")));
    }

    /** Where the JVM's zone changes its offset, the start never lands after the mark: 3:05 in March, 2:05 in October. */
    @ParameterizedTest
    @ValueSource(strings = {"2026-03-29 03:05:00", "2026-10-25 02:05:00", "2026-10-25 03:05:00"})
    void a_timestamp_never_moves_forward_around_a_clock_change(String mark) throws Exception {
        JvmZone.inZone("Europe/Paris", () -> {
            Timestamp at = Timestamp.valueOf(mark);

            Timestamp from = (Timestamp) Lookback.before(at, Duration.ofMinutes(10));

            assertThat(from.toLocalDateTime()).isBeforeOrEqualTo(at.toLocalDateTime().minusMinutes(10));
        });
    }

    /** Oracle's TRUNC(SYSDATE), midnight in Paris or in India seen from UTC, an hour: as wide as the day they may stand for. */
    @ParameterizedTest
    @ValueSource(strings = {"2026-01-10 00:00:00", "2026-01-09 23:00:00", "2026-01-09 18:30:00"})
    void a_timestamp_on_a_quarter_of_an_hour_may_be_a_day(String rounded) {
        Timestamp day = Timestamp.valueOf(rounded);

        assertThat(Lookback.before(day, Duration.ofMinutes(10)))
            .isEqualTo(Timestamp.valueOf(day.toLocalDateTime().minusHours(25).minusMinutes(10)));
        assertThat(Lookback.settlesAfter(day, Duration.ofMinutes(10))).isEqualTo(Duration.ofHours(25).plusMinutes(10));
    }

    @Test
    void only_a_date_or_a_timestamp_settles() {
        assertThat(Lookback.settlesAfter(Timestamp.valueOf("2026-01-10 08:00:07"), Duration.ofMinutes(10)))
            .isEqualTo(Duration.ofMinutes(10));
        assertThat(Lookback.settlesAfter(Date.valueOf("2026-01-10"), Duration.ofHours(2))).isEqualTo(Duration.ofHours(27));
        assertThat(Lookback.settlesAfter(42L, Duration.ofMinutes(10))).isNull();
    }

    @Test
    void a_number_or_a_text_stays_as_it_is() {
        assertThat(Lookback.before(new BigDecimal("42.125"), Duration.ofMinutes(10))).isEqualTo(new BigDecimal("42.125"));
        assertThat(Lookback.before(42L, Duration.ofMinutes(10))).isEqualTo(42L);
        assertThat(Lookback.before("2026-W02", Duration.ofMinutes(10))).isEqualTo("2026-W02");
    }
}
