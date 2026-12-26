package io.lumnik.hub.metric;

import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2249: the xyz class in the compute view, each case worked out by hand. The coverage is Wednesday 2026-11-25, so the
 * last complete week starts on Monday 2026-11-16; {@code horizon: 12} opens the window on 2026-08-31. A row is dated
 * the Wednesday of its week. cv = stddev_pop / mean over the group's series; X under 0.5, Y under 1, Z from 1.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricOverTimeXyzIT extends MetricOverTimeITSupport {

    static final String XYZ = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        over_time:
          xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 12 }""";

    /** {@code article}'s class, cv (4 decimals), negative periods and period count, as the compute view reads them. */
    List<String> xyz(String article) {
        return readAt("coalesce(xyz, '-'), coalesce(round(xyz_cv, 4)::text, '-'), "
            + "coalesce(xyz_negative_periods::text, '-'), xyz_period_count::text", article);
    }

    @Test
    void aSteadyDemandIsX() {
        // 9, 11, … over 12 weeks: mean 10, stddev_pop 1, cv 0.1
        weekly("STEADY", 9, 11, 9, 11, 9, 11, 9, 11, 9, 11, 9, 11);
        applied(metric(XYZ));
        assertThat(xyz("STEADY")).containsExactly("X", "0.1000", "0", "12");
    }

    @Test
    void aDemandInBurstsIsZ() {
        // 60 in 2 weeks of 12: mean 10, stddev_pop sqrt((2 * 50² + 10 * 10²) / 12) = sqrt(500) = 22.36, cv 2.2361
        weekly("BURSTS", 60, null, null, null, null, null, null, 60, null, null, null, null);
        applied(metric(XYZ));
        assertThat(xyz("BURSTS")).containsExactly("Z", "2.2361", "0", "12");
    }

    @Test
    void aMiddlingDemandIsY() {
        // 5, 15, …: mean 10, stddev_pop 5, cv 0.5 — X is strictly under 0.5, so Y
        weekly("MIDDLING", 5, 15, 5, 15, 5, 15, 5, 15, 5, 15, 5, 15);
        applied(metric(XYZ));
        assertThat(xyz("MIDDLING")).containsExactly("Y", "0.5000", "0", "12");
    }

    @Test
    void anArticleSeenThreeWeeksAgoHasNoClass() {
        // first row the week of 11-02: 3 periods of 10, under the 8 the preset needs; its cv is said, 0
        weekly("RECENT", null, null, null, null, null, null, null, null, null, 10, 10, 10);
        applied(metric(XYZ));
        assertThat(xyz("RECENT")).containsExactly("-", "0.0000", "0", "3");
    }

    @Test
    void aMeanOfZeroHasNoClass() {
        // first sold in August, nothing in the window: 12 zero weeks, mean 0, no cv
        rows("'Q1', 'QUIET', '2026-08-05', 40");
        applied(metric(XYZ));
        assertThat(xyz("QUIET")).containsExactly("-", "-", "0", "12");
    }

    @Test
    void aNegativeWeekHasNoClass() {
        // eleven weeks of 10 and a return of 5: mean 105 / 12 = 8.75, one negative period
        weekly("RETURNED", 10, 10, 10, 10, 10, -5, 10, 10, 10, 10, 10, 10);
        applied(metric(XYZ));
        assertThat(xyz("RETURNED")).first().isEqualTo("-");
        assertThat(xyz("RETURNED").subList(2, 4)).containsExactly("1", "12");
    }

    @Test
    void theIntegratorsBoundsAreApplied() {
        // the steady article's cv 0.1 is not under 0.1: Y
        weekly("STEADY", 9, 11, 9, 11, 9, 11, 9, 11, 9, 11, 9, 11);
        applied(metric(XYZ.replace("horizon: 12 }", "horizon: 12, bounds: [0.1, 0.2] }")));
        assertThat(xyz("STEADY")).first().isEqualTo("Y");
    }

    @Test
    void aCountMeasureIsClassedAsASum() {
        // one row a week: 12 periods of 1, mean 1, stddev 0, cv 0
        weekly("STEADY", 9, 11, 9, 11, 9, 11, 9, 11, 9, 11, 9, 11);
        applied(metric(XYZ.replace("quantite: { sum: quantite, unit: u }", "lignes: { count: rows }")
            .replace("of: quantite", "of: lignes")));
        assertThat(xyz("STEADY")).containsExactly("X", "0.0000", "0", "12");
    }

    @Test
    void aGroupWithNoDatedRowHasNoClass() {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, article, ordered_on, quantite) VALUES (" + TENANT
            + ", 'D1', 'UNDATED', NULL, 50)");
        applied(metric(XYZ));
        assertThat(xyz("UNDATED")).containsExactly("-", "-", "-", "0");
    }

    @Test
    void aCutAndAnXyzEntryLiveTogether() {
        weekly("STEADY", 9, 11, 9, 11, 9, 11, 9, 11, 9, 11, 9, 11);
        weekly("BURSTS", 60, null, null, null, null, null, null, 60, null, null, null, null);
        applied(metric(XYZ + "\nacross:\n  abc: { preset: abc, of: quantite }"));
        assertThat(xyz("STEADY").getFirst()).isEqualTo("X");
        assertThat(xyz("BURSTS").getFirst()).isEqualTo("Z");
        assertThat(admin("SELECT article, abc FROM " + MetricCompiler.computeViewName(METRIC) + " ORDER BY article"))
            .extracting(r -> r.get(1)).doesNotContainNull();
    }

    @Test
    void aCvOnABoundIsClassedAsItIsShown() {
        // one order in 17 weeks: cv sqrt(16) = 4, which PostgreSQL's numeric computes as 3.9999999999999968 for 2200
        // and 4.00000000000000003173 for 15.75 (the demo's P-1002 and P-1005). Rounded to the bounds' 4 decimals,
        // both read 4.0000, and both are Z when Y ends at 4: one demand shape, one class.
        rows("'A1', 'P2200', '2026-07-29', 2200", "'A2', 'P1575', '2026-07-29', 15.75");
        applied(metric(XYZ.replace("horizon: 12 }", "horizon: 17, bounds: [1, 4] }")));
        assertThat(xyz("P2200")).containsExactly("Z", "4.0000", "0", "17");
        assertThat(xyz("P1575")).containsExactly("Z", "4.0000", "0", "17");
    }

    @Test
    void aSumOfFloatsIsClassedAsASumOfNumbers() {
        // weights in double precision, 9.5 and 10.5 in turn: mean 10, stddev_pop 0.5, cv 0.05
        List<String> rows = new ArrayList<>();
        for (int w = 0; w < 12; w++)
            rows.add("(" + TENANT + ", 'F" + w + "', 'FLOAT', '" + FIRST_WEDNESDAY.plusWeeks(w) + "', "
                + (w % 2 == 0 ? "9.5" : "10.5") + ")");
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, article, ordered_on, poids) VALUES "
            + String.join(", ", rows));
        applied(metric(XYZ.replace("quantite: { sum: quantite, unit: u }", "poids: { sum: poids, unit: kg }")
            .replace("of: quantite", "of: poids")));
        assertThat(xyz("FLOAT")).containsExactly("X", "0.0500", "0", "12");
    }

    private String line(String article, int week, String quantite) {
        return "'U" + article + week + quantite + "', '" + article + "', '" + FIRST_WEDNESDAY.plusWeeks(week) + "', " + quantite;
    }

    private static final String UNKNOWN = "xyz_mean IS NULL, xyz_stddev IS NULL, xyz_period_count";

    /** #2710: a week with rows and no amount was a 0, which made a steady article irregular without a word. */
    @Test
    void aWeekWhoseAmountsAreAllEmptyIsUnknownNeverZero() {
        weekly("GAP", 10, 10, 10, 10, null, 10, 10, 10, 10, 10, 10, 10);
        weekly("FULL", 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10);
        weekly("QUIETWEEK", 10, 10, 10, 10, null, 10, 10, 10, 10, 10, 10, 10);
        rows(line("GAP", 4, "NULL"));
        applied(metric(XYZ));

        assertThat(xyz("GAP")).as("no class, no cv, the periods still counted").containsExactly("-", "-", "-", "12");
        assertThat(readAt(UNKNOWN, "GAP")).containsExactly("t", "t", "12");
        assertThat(xyz("FULL")).containsExactly("X", "0.0000", "0", "12");
        assertThat(xyz("QUIETWEEK")).as("a week with no row is a 0").containsExactly("X", "0.3015", "0", "12");
    }

    @Test
    void anEmptyAmountBesideAFilledOneIsAPartialSumAsEverywhere() {
        weekly("PARTIAL", 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10);
        rows(line("PARTIAL", 4, "NULL"));
        applied(metric(XYZ));
        assertThat(xyz("PARTIAL")).containsExactly("X", "0.0000", "0", "12");
    }

    @Test
    void anArticleWhoseAmountsAreAllEmptyHasNoMean() {
        rows(line("BLANK", 0, "NULL"), line("BLANK", 5, "NULL"));
        applied(metric(XYZ));
        assertThat(readAt(UNKNOWN, "BLANK")).containsExactly("t", "t", "12");
    }

    /** Before the window, it is in no period of the series. */
    @Test
    void anUnknownWeekOutsideTheWindowChangesNothing() {
        weekly("OLD", 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10);
        rows(line("OLD", -3, "NULL"));
        applied(metric(XYZ));
        assertThat(xyz("OLD")).containsExactly("X", "0.0000", "0", "12");
    }

    @Test
    void anUnknownWeekInSeasonIsUnknownAndOutOfSeasonIsNot() {
        weekly("AUTUMN", 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10);
        weekly("SUMMER", 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10);
        rows(line("AUTUMN", 6, "NULL"), line("SUMMER", -10, "NULL"));
        sql("DELETE FROM connector." + TABLE + " WHERE article = 'AUTUMN' AND quantite IS NOT NULL AND ordered_on = '"
            + FIRST_WEDNESDAY.plusWeeks(6) + "'");
        applied(metric(XYZ.replace("horizon: 12 }", "horizon: 8, season: { from: 9, to: 11 } }")));
        assertThat(readAt(UNKNOWN, "AUTUMN")).containsExactly("t", "t", "8");
        assertThat(xyz("SUMMER")).containsExactly("X", "0.0000", "0", "8");
    }

    @Test
    void aCountIsNeverUnknown() {
        weekly("STEADY", 10, 10, 10, 10, null, 10, 10, 10, 10, 10, 10, 10);
        rows(line("STEADY", 4, "NULL"));
        applied(metric(XYZ.replace("quantite: { sum: quantite, unit: u }", "lignes: { count: rows }")
            .replace("of: quantite", "of: lignes")));
        assertThat(xyz("STEADY")).containsExactly("X", "0.0000", "0", "12");
    }

    /**
     * #2767 review: a measure's own filter. A week with rows of which none passes it is a 0, as a week with no row; one
     * whose passing rows hold no amount is unknown. The rows it leaves out say nothing, whatever they hold.
     */
    @Test
    void aFilteredSumIsUnknownOnlyWhenARowThatPassesHoldsNoAmount() {
        for (String article : List.of("CANCELLED", "BLANK", "BESIDE"))
            weekly(article, 10, 10, 10, 10, null, 10, 10, 10, 10, 10, 10, 10);
        sql("UPDATE connector." + TABLE + " SET poids = 1");   // the rows that pass
        rows(line("CANCELLED", 4, "99"), line("BLANK", 4, "NULL"), line("BESIDE", 4, "NULL"));
        sql("UPDATE connector." + TABLE + " SET poids = 1 WHERE line_no LIKE 'UBLANK%'");
        sql("UPDATE connector." + TABLE + " SET poids = 0 WHERE poids IS NULL");
        applied(metric(XYZ.replace("{ sum: quantite, unit: u }", "{ sum: quantite, unit: u, where: [\"poids=1\"] }")));

        assertThat(xyz("CANCELLED")).as("only rows the filter leaves out: 0").containsExactly("X", "0.3015", "0", "12");
        assertThat(xyz("BESIDE")).as("left out, and without an amount: 0 too").containsExactly("X", "0.3015", "0", "12");
        assertThat(xyz("BLANK")).as("a row that passes, its amount missing").containsExactly("-", "-", "-", "12");
    }
}
