package io.lumnik.hub.metric;

import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2333: an over_time series read over its season, each case worked out by hand. A week is in season by the month of
 * its Thursday; {@code horizon} counts the complete periods in season, newest first. A row is dated the Wednesday of
 * its week.
 *
 * <p>Season March–August, by Thursday: in 2026 the weeks of Monday 03-02 (Thursday 03-05) to Monday 08-24 (Thursday
 * 08-27), 26 weeks; in 2025 the weeks of Monday 03-03 to Monday 08-25, 26 weeks.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricOverTimeSeasonIT extends MetricOverTimeITSupport {

    static final String END_OF_SEASON = "2026-09-02T10:00:00Z";   // last complete week: Monday 08-24
    static final String DECEMBER = "2026-12-02T10:00:00Z";        // last complete week: Monday 11-23, off-season
    static final String XYZ = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        over_time:
          xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 26, season: { from: 3, to: 8 } }""";
    static final String PROOFS = "coalesce(xyz, '-'), coalesce(xyz_cv::text, '-'), coalesce(xyz_mean::text, '-'), "
        + "coalesce(xyz_stddev::text, '-'), xyz_period_start::text, xyz_period_end::text, xyz_period_count::text";

    private int line;

    /** {@code article} sold {@code value} every week from the week of Monday {@code from} to that of {@code to}. */
    void sold(String article, String from, String to, int value) {
        List<String> rows = new ArrayList<>();
        for (LocalDate monday = LocalDate.parse(from); !monday.isAfter(LocalDate.parse(to)); monday = monday.plusWeeks(1))
            rows.add(row(article, monday.plusDays(2), value));
        rows(rows.toArray(String[]::new));
    }

    /** One row of {@code article} on {@code day}. */
    String row(String article, LocalDate day, int value) {
        return "'S" + (++line) + "', '" + article + "', '" + day + "', " + value;
    }

    @Test
    void theClassHoldsFromTheSeasonsEndToDecember() {
        // 9 and 11 in turn over the 26 weeks of the season: mean 10, stddev 1, cv 0.1, X — at the season's end and
        // in December alike; only the coverage the series was cut at moves
        List<String> rows = new ArrayList<>();
        LocalDate monday = LocalDate.parse("2026-03-02");
        for (int w = 0; w < 26; w++) rows.add(row("STEADY", monday.plusWeeks(w).plusDays(2), w % 2 == 0 ? 9 : 11));
        rows(rows.toArray(String[]::new));
        applied(metric(XYZ));
        List<String> august = readAt(END_OF_SEASON, PROOFS, "STEADY");
        assertThat(august).containsExactly("X", "0.1000", "10.0000000000000000", "1.00000000000000000000", "2026-03-02",
            "2026-08-24", "26");
        assertThat(readAt(DECEMBER, PROOFS, "STEADY")).isEqualTo(august);
        assertThat(readAt(DECEMBER, "(xyz_coverage_as_of > " + quoted(END_OF_SEASON) + "::timestamptz)::text", "STEADY"))
            .containsExactly("true");
    }

    @Test
    void inSeasonTheSeriesHoldsTheSeasonBefore() {
        // at 2026-05-06 the last complete week is Monday 04-27 (Thursday 04-30): 9 weeks of 2026 (03-02 to 04-27),
        // then the newest 17 of 2025's season, back to Monday 05-05 (Thursday 05-08). 10 every week in season; the
        // 500 of October 2025 is off-season and counts in nothing
        sold("SPRING", "2025-03-03", "2025-08-25", 10);
        rows(row("SPRING", LocalDate.parse("2025-10-15"), 500));
        sold("SPRING", "2026-03-02", "2026-04-27", 10);
        applied(metric(XYZ));
        assertThat(readAt("2026-05-06T10:00:00Z", PROOFS, "SPRING")).containsExactly("X", "0.0000", "10.0000000000000000",
            "0", "2025-05-05", "2026-04-27", "26");
    }

    @Test
    void aWrappedSeasonCrossesTheNewYear() {
        // November–February, 12 weeks, at 2027-01-13: the last complete week is Monday 2027-01-04, then 2026-12-28
        // (Thursday 2027-01-01: January), 12-21, 12-14, 12-07, 11-30 (Thursday 12-03), 11-23, 11-16, 11-09, 11-02;
        // Monday 10-26 (Thursday 10-29) is October, off-season with its 99; then the winter before: Monday 2026-02-23
        // (Thursday 02-26) and 02-16. 10 in each, so a stddev of 0
        sold("WINTER", "2026-02-16", "2026-02-23", 10);
        rows(row("WINTER", LocalDate.parse("2026-10-28"), 99));
        sold("WINTER", "2026-11-02", "2027-01-04", 10);
        applied(metric(XYZ.replace("horizon: 26, season: { from: 3, to: 8 }", "horizon: 12, season: { from: 11, to: 2 }")));
        assertThat(readAt("2027-01-13T10:00:00Z", PROOFS, "WINTER")).containsExactly("X", "0.0000", "10.0000000000000000",
            "0", "2026-02-16", "2027-01-04", "12");
    }

    @Test
    void aWeekBelongsToTheMonthOfItsThursday() {
        // at 2026-09-09 the last complete week is Monday 08-31, whose Thursday 09-03 is September: out. Monday 02-23's
        // Thursday 02-26 is February: out. Both carry 500 and count in nothing; the season ends at Monday 08-24.
        // summer (July–August, 9 weeks): Monday 06-29 is June but its Thursday 07-02 is July: in, its 10 counts.
        rows(row("EDGES", LocalDate.parse("2026-02-25"), 500), row("EDGES", LocalDate.parse("2026-09-02"), 500));
        sold("EDGES", "2026-03-02", "2026-08-24", 10);
        applied(metric(XYZ + "\n  summer: { of: quantite, period: { week: ordered_on }, horizon: 9, "
            + "season: { from: 7, to: 8 } }"));
        assertThat(readAt("2026-09-09T10:00:00Z", PROOFS, "EDGES")).containsExactly("X", "0.0000", "10.0000000000000000", "0",
            "2026-03-02", "2026-08-24", "26");
        assertThat(readAt("2026-09-09T10:00:00Z", "summer_mean::text, summer_period_start::text, summer_period_end::text, "
            + "summer_period_count::text", "EDGES")).containsExactly("10.0000000000000000", "2026-06-29", "2026-08-24",
            "9");
    }

    @Test
    void aGroupSoldOnlyOffSeasonReadsZerosInSeason() {
        // first sold in October 2025, then January 2026; read in December: 2026's 26 weeks of the season at 0, a mean
        // of 0, no class — the season's bounds, never the off-season's last weeks
        rows(row("OFF", LocalDate.parse("2025-10-15"), 40), row("OFF", LocalDate.parse("2026-01-14"), 40));
        applied(metric(XYZ));
        assertThat(readAt(DECEMBER, PROOFS, "OFF")).containsExactly("-", "-", "0.00000000000000000000", "0", "2026-03-02",
            "2026-08-24", "26");
    }

    @Test
    void aHorizonPastOneSeasonReadsTheSeasonBefore() {
        // 52 weeks in season at the end of 2026's: 2026's 26 and 2025's 26, back to Monday 2025-03-03; the 25 weeks
        // between the two seasons are skipped, so 10 every week in season reads a stddev of 0
        sold("TWO", "2025-01-06", "2025-08-25", 10);
        sold("TWO", "2026-03-02", "2026-08-24", 10);
        applied(metric(XYZ.replace("horizon: 26", "horizon: 52")));
        assertThat(readAt(END_OF_SEASON, PROOFS, "TWO")).containsExactly("X", "0.0000", "10.0000000000000000", "0",
            "2025-03-03", "2026-08-24", "52");
    }

    @Test
    void aDayAndAMonthEntryReadTheirOwnMonth() {
        // days of August, 10 of them at 2026-09-02: the last complete day is 09-01 (September, out), so 08-22 to
        // 08-31. Months March–August, 8 of them in December: August 2026 back to July 2025
        rows(row("DAYS", LocalDate.parse("2025-06-10"), 1), row("DAYS", LocalDate.parse("2026-08-25"), 10));
        applied(metric("""
            materialize: true
            by: [article]
            measures:
              quantite: { sum: quantite, unit: u }
            over_time:
              august: { of: quantite, period: { day: ordered_on }, horizon: 10, season: { from: 8, to: 8 } }
              months: { of: quantite, period: { month: ordered_on }, horizon: 8, season: { from: 3, to: 8 } }"""));
        assertThat(readAt(END_OF_SEASON, "august_period_start::text, august_period_end::text, august_period_count::text, "
            + "august_mean::text", "DAYS")).containsExactly("2026-08-22", "2026-08-31", "10", "1.00000000000000000000");
        assertThat(readAt(DECEMBER, "months_period_start::text, months_period_end::text, months_period_count::text",
            "DAYS")).containsExactly("2025-07-01", "2026-08-01", "8");
    }

    private static String quoted(String s) {
        return "'" + s + "'";
    }
}
