package io.lumnik.hub.sql;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.PGStatement;
import org.postgresql.util.PGobject;

import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shared rule for reading a timestamp written as text, tested where it lives.
 *
 * <p>It was written for the view filter and moved here when ingestion needed the identical one:
 * a value promoted into a timestamp column and a filter typed against that column must resolve to
 * the same instant. {@code ViewFilterTest} keeps what is genuinely the view's — its
 * {@code TEMPORAL_SHAPE} regex, and the guard that the regex and this parser never disagree.
 */
class TemporalTextTest {

    @Test
    void coversTheThreeIsoShapes() {
        assertThat(TemporalText.parse("2026-08-01"))
            .isEqualTo(Instant.parse("2026-08-01T00:00:00Z"));      // date-only = midnight UTC
        assertThat(TemporalText.parse("2026-08-01T12:30:00Z"))
            .isEqualTo(Instant.parse("2026-08-01T12:30:00Z"));
        assertThat(TemporalText.parse("2026-08-01 10:04:56.019386"))    // PG timestamp text (space)
            .isEqualTo(Instant.parse("2026-08-01T10:04:56.019386Z"));
        assertThat(TemporalText.parse("not-a-date")).isNull();
        assertThat(TemporalText.parse("2026-02-30")).isNull();          // Feb 30 refused by parse
    }

    /**
     * A naive local date-time reads as UTC — the finding that moved this rule here. Kept next to
     * the shapes above rather than only in the writer's tests: it is a property of the rule, not
     * of the caller that first needed it.
     */
    @Test
    void aNaiveDateTimeIsReadAsUtc() {
        assertThat(TemporalText.parse("2008-04-18T00:00:00"))
            .isEqualTo(Instant.parse("2008-04-18T00:00:00Z"));
        assertThat(TemporalText.parse("2008-04-18 00:00:00"))
            .isEqualTo(Instant.parse("2008-04-18T00:00:00Z"));
    }

    /**
     * Each shape must reach its own parser, and the classification that routes them is a char scan
     * past the {@code T} — so the cases that matter are the ones where a character means two
     * things. A date's hyphens are not a zone; a short {@code -05} after the time is.
     */
    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({
        "2008-04-18T00:00:00,             2008-04-18T00:00:00Z",   // naive: no zone past the T
        "2008-04-18,                      2008-04-18T00:00:00Z",   // date only: its hyphens are not an offset
        "2026-08-01 10:04:56.019386,      2026-08-01T10:04:56.019386Z",  // naive, fractional, space-separated
        "2026-08-01T12:30:00Z,            2026-08-01T12:30:00Z",
        "2026-08-01T14:30:00+02:00,       2026-08-01T12:30:00Z",
        "2026-08-01T12:30:00+00,          2026-08-01T12:30:00Z",   // short offset, padded
        "2026-08-01T10:04:56-05,          2026-08-01T15:04:56Z",   // short NEGATIVE offset — the trap
        "2026-08-01T12:30:00.019386+00,   2026-08-01T12:30:00.019386Z",  // short offset after a fraction
        "2026-08-01T12:30:00-04:56:02,     2026-08-01T17:26:02Z",   // an offset with seconds (historical zones)
        "2026-07-05 10:04:56.019386+05:30, 2026-07-05T04:34:56.019386Z",
    })
    void eachShapeReachesItsOwnParser(String raw, String expected) {
        assertThat(TemporalText.parse(raw)).isEqualTo(Instant.parse(expected));
    }

    /** #1314: what goes into JSON — a timestamp as the same text, every other value untouched. */
    @Test
    void wiresATimestampAsItsInstant_andLeavesEveryOtherValueAsItIs() {
        TimeZone hubZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"));
        try {
            assertThat(TemporalText.wire(Timestamp.from(Instant.parse("2026-07-01T00:00:00.000500Z"))))
                .isEqualTo("2026-07-01T00:00:00.000500Z");
            assertThat(TemporalText.wire(42L)).isEqualTo(42L);
            assertThat(TemporalText.wire(true)).isEqualTo(true);
            assertThat(TemporalText.wire(null)).isNull();
        } finally {
            TimeZone.setDefault(hubZone);
        }
    }

    /** #2499: see {@link TemporalText#wire}. */
    @Test
    void wiresADateAsItsCalendarDate_whateverTheHubsZone() {
        TimeZone hubZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"));
        try {
            assertThat(TemporalText.wire(Date.valueOf("2024-01-15"))).isEqualTo("2024-01-15");
        } finally {
            TimeZone.setDefault(hubZone);
        }
    }

    /** #2878: the driver hands {@code infinity} as an instant of the year 292278994. */
    @Test
    void writesInfinityAsItself() {
        for (var write : List.<Function<Object, Object>>of(TemporalText::render, TemporalText::wire, TemporalText::entityWire)) {
            assertThat(write.apply(new Timestamp(PGStatement.DATE_POSITIVE_INFINITY))).isEqualTo("infinity");
            assertThat(write.apply(new Timestamp(PGStatement.DATE_NEGATIVE_INFINITY))).isEqualTo("-infinity");
            assertThat(write.apply(new Date(PGStatement.DATE_POSITIVE_INFINITY))).isEqualTo("infinity");
            assertThat(write.apply(new Date(PGStatement.DATE_NEGATIVE_INFINITY))).isEqualTo("-infinity");
        }
    }

    /** #2555: see {@link TemporalText#wire}. */
    @Test
    void wiresADriverObjectAsItsText() throws SQLException {
        String text = "{\"a\": 1.50, \"b\": [1, 2]}";
        PGobject jsonb = new PGobject();
        jsonb.setType("jsonb");
        jsonb.setValue(text);

        assertThat(TemporalText.wire(jsonb)).isEqualTo(text);
    }

    /** #2556: the served rows are a copy, so a reader that needs the cells' own types reads the rows untouched. */
    @Test
    void wiredRowsAreACopyEachCellWiredInItsColumnOrder() {
        Date day = Date.valueOf("2024-01-15");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("on_day", day);
        row.put("amount", 42L);
        row.put("note", null);

        List<Map<String, Object>> served = TemporalText.wired(List.of(row));

        assertThat(served.get(0)).containsExactly(Map.entry("on_day", "2024-01-15"), Map.entry("amount", 42L),
            new AbstractMap.SimpleEntry<>("note", null));
        assertThat(row.get("on_day")).as("the rows themselves keep their cells").isSameAs(day);
    }

    /** #1303, #1310: see {@link TemporalText#render}. */
    @Test
    void rendersATimestampAsItsInstant_whateverTheHubsZone() {
        TimeZone hubZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"));
        try {
            assertThat(TemporalText.render(Timestamp.from(Instant.parse("2026-07-01T00:00:00Z"))))
                .isEqualTo("2026-07-01T00:00:00Z");
            assertThat(TemporalText.render(Timestamp.from(Instant.parse("2026-07-01T00:00:00.000500Z"))))
                .isEqualTo("2026-07-01T00:00:00.000500Z");
            assertThat(TemporalText.render(Date.valueOf("2026-01-01"))).isEqualTo("2026-01-01");
        } finally {
            TimeZone.setDefault(hubZone);
        }
        assertThat(TemporalText.render(42)).isEqualTo("42");
        assertThat(TemporalText.render(null)).isNull();
    }

    @Test
    void nullAndBlankAreNotTimestamps() {
        assertThat(TemporalText.parse(null)).isNull();
        assertThat(TemporalText.parse("")).isNull();
        assertThat(TemporalText.parse("   ")).isNull();
    }
}
