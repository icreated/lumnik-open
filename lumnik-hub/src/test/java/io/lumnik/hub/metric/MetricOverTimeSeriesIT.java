package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.TenantReads;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: what the compute view of an {@code over_time} metric computes, read with the coverage a build would pass
 * ({@link OverTimeSql#SETTING}, transaction-local). A weekly entry, {@code horizon: 4}, the entity in Europe/Paris.
 * With the coverage on Wednesday 2026-11-25, the last complete week starts Monday 2026-11-16 and the window is the
 * weeks of 2026-10-26, 11-02, 11-09 and 11-16. Every expected number is worked out in its test.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricOverTimeSeriesIT extends MetricOverTimeITSupport {

    static final String COVERAGE = "2026-11-25T10:00:00Z";
    static final String COMPUTE = MetricCompiler.computeViewName(METRIC);
    static final String COLUMNS = "coalesce(article, '(null)'), round(demande_mean, 2)::text, "
        + "round(demande_stddev, 2)::text, demande_period_start::text, demande_period_end::text, "
        + "demande_period_count::text";

    @BeforeEach
    void sales() {
        rows("'S1', 'STEADY', '2026-10-27', 10", "'S2', 'STEADY', '2026-11-03', 10", "'S3', 'STEADY', '2026-11-10', 10",
            "'S4', 'STEADY', '2026-11-17', 10",
            // the weeks 10, (none), 30, 20: mean 15, stddev_pop sqrt((25 + 225 + 225 + 25) / 4) = 11.18
            "'G1', 'GAPPY', '2026-10-28', 10", "'G2', 'GAPPY', '2026-11-11', 30", "'G3', 'GAPPY', '2026-11-18', 20",
            // first sold in August: established, nothing in the window — four zero weeks
            "'Q1', 'QUIET', '2026-08-05', 40",
            // first sold the week of 11-09: weeks 11-09 and 11-16, [5, 0]
            "'N1', 'NEW', '2026-11-11', 5",
            // first sold the week of 11-23, after the last complete week: no series
            "'L1', 'LATE', '2026-11-24', 8",
            // a NULL article, 7 every week
            "'U1', NULL, '2026-10-27', 7", "'U2', NULL, '2026-11-03', 7", "'U3', NULL, '2026-11-10', 7",
            "'U4', NULL, '2026-11-17', 7");
    }

    /** The compute view's over_time columns, with the coverage set as a build sets it (null: not set). */
    List<List<String>> computed(String coverage, String where) {
        return Jdbc.transaction(adminDs, "MetricOverTimeSeriesIT.computed", (Jdbc.TxFunction<List<List<String>>>) c -> {
            TenantReads.name(c, TENANT);
            if (coverage != null)
                Jdbc.queryOne(c, "set", "SELECT set_config(?, ?, true)", ps -> {
                    ps.setString(1, OverTimeSql.SETTING);
                    ps.setString(2, coverage);
                }, rs -> rs.getString(1));
            return Jdbc.query(c, "read", "SELECT " + COLUMNS + " FROM " + COMPUTE
                + (where == null ? "" : " WHERE " + where) + " ORDER BY article NULLS FIRST", ps -> {},
                MetricOverTimeITSupport::row);
        });
    }

    List<String> one(String article) {
        return computed(COVERAGE, "article = '" + article + "'").getFirst();
    }

    @Test
    void aSteadyArticleHasItsMeanAndStddev() {
        applied(metric(WEEKLY));
        assertThat(one("STEADY")).containsExactly("STEADY", "10.00", "0.00", "2026-10-26", "2026-11-16", "4");
    }

    @Test
    void aWeekWithNoRowIsZeroWhenCovered() {
        applied(metric(WEEKLY));
        assertThat(one("GAPPY")).containsExactly("GAPPY", "15.00", "11.18", "2026-10-26", "2026-11-16", "4");
    }

    @Test
    void anEstablishedArticleQuietInTheWindowIsAllZeros() {
        applied(metric(WEEKLY));
        assertThat(one("QUIET")).containsExactly("QUIET", "0.00", "0.00", "2026-10-26", "2026-11-16", "4");
    }

    @Test
    void aNewArticleStartsAtItsFirstRow() {
        applied(metric(WEEKLY));
        assertThat(one("NEW")).containsExactly("NEW", "2.50", "2.50", "2026-11-09", "2026-11-16", "2");
    }

    @Test
    void anArticleFirstSeenAfterTheLastUsablePeriodHasNoSeries() {
        applied(metric(WEEKLY));
        assertThat(one("LATE")).containsExactly("LATE", null, null, null, "2026-11-16", "0");
    }

    @Test
    void withoutTheSettingEveryOutputIsNull() {
        applied(metric(WEEKLY));
        assertThat(computed(null, null)).allSatisfy(row ->
            assertThat(row.subList(1, row.size())).containsOnlyNulls());
    }

    @Test
    void aFutureRowStaysOutOfTheSeries() {
        rows("'S9', 'STEADY', '2027-01-05', 1000");
        applied(metric(WEEKLY));
        assertThat(one("STEADY")).containsExactly("STEADY", "10.00", "0.00", "2026-10-26", "2026-11-16", "4");
    }

    @Test
    void aNullGroupKeyKeepsItsSeries() {
        applied(metric(WEEKLY));
        assertThat(computed(COVERAGE, "article IS NULL"))
            .containsExactly(List.of("(null)", "7.00", "0.00", "2026-10-26", "2026-11-16", "4"));
    }

    @Test
    void theWhereFiltersTheSeriesToo() {
        rows("'S5', 'STEADY', '2026-11-18', -50");   // the last week would read -40 if the series ignored the where
        applied(metric(WEEKLY.replace("by: [article]", "where: [quantite>0]\nby: [article]")));
        assertThat(one("STEADY")).containsExactly("STEADY", "10.00", "0.00", "2026-10-26", "2026-11-16", "4");
    }

    @Test
    void weeksAcrossTheClockChangeStayWhole() {
        // Paris leaves summer time on 2026-10-25; coverage on 2026-11-04: the last complete week starts 10-26
        rows("'D1', 'DST', '2026-10-13', 6", "'D2', 'DST', '2026-10-20', 6", "'D3', 'DST', '2026-10-27', 6");
        applied(metric(WEEKLY));
        assertThat(computed("2026-11-04T10:00:00Z", "article = 'DST'").getFirst())
            .containsExactly("DST", "6.00", "0.00", "2026-10-12", "2026-10-26", "3");
    }

    @Test
    void theCoverageIsReadInTheEntityZone() {
        // Sunday 22 November 23:30 UTC is Monday 00:30 in Paris: the week of 11-23 holds it, 11-16 is the last complete
        applied(metric(WEEKLY));
        assertThat(computed("2026-11-22T23:30:00Z", "article = 'STEADY'").getFirst().get(4)).isEqualTo("2026-11-16");
    }

    /** A row with no date is in no period: a group with no dated row has no series, whatever its total (#2248 review). */
    @Test
    void anArticleWithNoDatedRowHasNoSeries() {
        rows("'B1', 'UNDATED', NULL, 50");
        applied(metric(WEEKLY));
        assertThat(one("UNDATED")).containsExactly("UNDATED", null, null, null, "2026-11-16", "0");
    }

    /** An ungrouped metric whose rows the where leaves out has one row, and no series. */
    @Test
    void anEmptyUngroupedMetricHasNoSeries() {
        applied(metric(WEEKLY.replace("by: [article]", "where: [quantite>100000]")));
        List<String> row = Jdbc.transaction(adminDs, "MetricOverTimeSeriesIT.ungrouped",
            (Jdbc.TxFunction<List<String>>) c -> {
                TenantReads.name(c, TENANT);
                Jdbc.queryOne(c, "set", "SELECT set_config(?, ?, true)", ps -> {
                    ps.setString(1, OverTimeSql.SETTING);
                    ps.setString(2, COVERAGE);
                }, rs -> true);
                return Jdbc.query(c, "read", "SELECT demande_mean::text, demande_stddev::text, "
                    + "demande_period_start::text, demande_period_end::text, demande_period_count::text FROM " + COMPUTE,
                    ps -> {}, MetricOverTimeITSupport::row).getFirst();
            });
        assertThat(row).containsExactly(null, null, null, "2026-11-16", "0");
    }

    /**
     * A timestamptz period column is cut in the entity's zone, across the clock change: Monday 00:30 in Paris is
     * Sunday 22:30 UTC in summer (10-19) and Sunday 23:30 UTC in winter (10-26); both open their Paris week.
     */
    @Test
    void aTimestampPeriodIsCutInTheEntityZoneAcrossTheClockChange() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, article, ordered_at, quantite) VALUES "
            + "(1, 'Z1', 'DSTZ', '2026-10-18T22:30:00Z', 6), (1, 'Z2', 'DSTZ', '2026-10-25T23:30:00Z', 6)");
        applied(metric(WEEKLY.replace("{ week: ordered_on }, horizon: 4", "{ week: ordered_at }, horizon: 3")));
        assertThat(computed("2026-11-04T10:00:00Z", "article = 'DSTZ'").getFirst())
            .containsExactly("DSTZ", "6.00", "0.00", "2026-10-19", "2026-10-26", "2");
    }

    /** An across entry over a metric with over_time: both sets of columns on the same rows. */
    @Test
    void acrossAndOverTimeReadTheSameRows() {
        applied(metric(WEEKLY + "\nacross:\n  weight: { share: quantite }"));
        // quantite per article: STEADY 40, GAPPY 60, QUIET 40, NEW 5, LATE 8, (null) 28 — 181; 40 / 181 = 22.10 %
        List<String> steady = Jdbc.transaction(adminDs, "MetricOverTimeSeriesIT.across",
            (Jdbc.TxFunction<List<String>>) c -> {
                TenantReads.name(c, TENANT);
                Jdbc.queryOne(c, "set", "SELECT set_config(?, ?, true)", ps -> {
                    ps.setString(1, OverTimeSql.SETTING);
                    ps.setString(2, COVERAGE);
                }, rs -> true);
                return Jdbc.query(c, "read", "SELECT round(weight, 2)::text, round(demande_mean, 2)::text FROM "
                    + COMPUTE + " WHERE article = 'STEADY'", ps -> {}, MetricOverTimeITSupport::row).getFirst();
            });
        assertThat(steady).containsExactly("22.10", "10.00");
    }
}
