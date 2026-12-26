package io.lumnik.hub.metric;

import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2332: the sb class (Syntetos–Boylan) in the compute view, each case worked out by hand, on the calendar of
 * {@link MetricOverTimeITSupport}: coverage Wednesday 2026-11-25, {@code horizon: 12} from the week of 2026-08-31, a row dated the Wednesday
 * of its week. adi = periods / active periods; cv2 = (stddev_pop / mean)² of the active periods. Smooth: adi under
 * 1.32 and cv2 under 0.49; erratic: adi under 1.32, cv2 from 0.49; intermittent: adi from 1.32, cv2 under 0.49; lumpy:
 * both from their bound.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricOverTimeSbIT extends MetricOverTimeITSupport {

    static final String SB = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        over_time:
          sb: { preset: sb, of: quantite, period: { week: ordered_on }, horizon: 12 }""";

    /** {@code article}'s class, adi, cv2, negative periods, active periods and period count, as the view reads them. */
    List<String> sb(String article) {
        return readAt("coalesce(sb, '-'), coalesce(sb_adi::text, '-'), coalesce(sb_cv2::text, '-'), "
            + "coalesce(sb_negative_periods::text, '-'), coalesce(sb_active_periods::text, '-'), sb_period_count::text",
            article);
    }

    @Test
    void aWeeklySteadyDemandIsSmooth() {
        // every week, 9 then 11: adi 12 / 12 = 1, active mean 10, stddev 1, cv2 0.01
        weekly("STEADY", 9, 11, 9, 11, 9, 11, 9, 11, 9, 11, 9, 11);
        applied(metric(SB));
        assertThat(sb("STEADY")).containsExactly("smooth", "1.0000", "0.0100", "0", "12", "12");
    }

    @Test
    void aWeeklyDemandThatSwingsIsErratic() {
        // every week, 2 then 18: adi 1, active mean 10, stddev 8, cv2 0.64
        weekly("SWINGS", 2, 18, 2, 18, 2, 18, 2, 18, 2, 18, 2, 18);
        applied(metric(SB));
        assertThat(sb("SWINGS")).containsExactly("erratic", "1.0000", "0.6400", "0", "12", "12");
    }

    @Test
    void aRareDemandOfOneUnitIsIntermittent() {
        // one unit every third week: 4 active weeks of 12, adi 3, every size 1, cv2 0
        weekly("RARE", 1, null, null, 1, null, null, 1, null, null, 1, null, null);
        applied(metric(SB));
        assertThat(sb("RARE")).containsExactly("intermittent", "3.0000", "0.0000", "0", "4", "12");
    }

    @Test
    void aRareDemandOfUnevenSizesIsLumpy() {
        // 1, 10, 1, 10 every third week: adi 3, active mean 5.5, stddev 4.5, cv2 (4.5 / 5.5)² = 0.66942…
        weekly("LUMPY", 1, null, null, 10, null, null, 1, null, null, 10, null, null);
        applied(metric(SB));
        assertThat(sb("LUMPY")).containsExactly("lumpy", "3.0000", "0.6694", "0", "4", "12");
    }

    @Test
    void oneActiveWeekHasNoClassAndSaysWhy() {
        // one sale in 12 weeks: adi 12 and cv2 0 are said, one size has no spread to class
        weekly("ONCE", 50, null, null, null, null, null, null, null, null, null, null, null);
        applied(metric(SB));
        assertThat(sb("ONCE")).containsExactly("-", "12.0000", "0.0000", "0", "1", "12");
    }

    @Test
    void anArticleSeenThreeWeeksAgoHasNoClass() {
        // first row the week of 11-02: 3 periods, under the 8 the preset needs
        weekly("RECENT", null, null, null, null, null, null, null, null, null, 10, 10, 10);
        applied(metric(SB));
        assertThat(sb("RECENT")).containsExactly("-", "1.0000", "0.0000", "0", "3", "3");
    }

    @Test
    void aNegativeWeekHasNoClass() {
        weekly("RETURNED", 10, 10, 10, 10, 10, -5, 10, 10, 10, 10, 10, 10);
        applied(metric(SB));
        assertThat(sb("RETURNED").getFirst()).isEqualTo("-");
        assertThat(sb("RETURNED").subList(3, 6)).containsExactly("1", "11", "12");
    }

    @Test
    void aGroupWithNoSaleInTheWindowHasNoAdi() {
        // first sold in August, nothing in the window: 12 zero weeks, no active period, no adi, no cv2
        rows("'Q1', 'QUIET', '2026-08-05', 40");
        applied(metric(SB));
        assertThat(sb("QUIET")).containsExactly("-", "-", "-", "0", "0", "12");
    }

    @Test
    void theIntegratorsBoundsAreAppliedAndABoundIsNotUnderItself() {
        // the rare article's adi 3: under 4, so smooth; on a bound of 3, not under it, so intermittent
        weekly("RARE", 1, null, null, 1, null, null, 1, null, null, 1, null, null);
        applied(metric(SB.replace("horizon: 12 }", "horizon: 12, bounds: [4, 0.49] }")));
        assertThat(sb("RARE").getFirst()).isEqualTo("smooth");
        applied(metric(SB.replace("horizon: 12 }", "horizon: 12, bounds: [3, 0.49] }")));
        assertThat(sb("RARE").getFirst()).isEqualTo("intermittent");
    }

    @Test
    void aCv2OnABoundIsClassedAsItIsShown() {
        // 1, 1, 4 in turn every week: active mean 2, variance 2, so cv2 = 2 / 4 = 0.5 exactly — reached through the
        // stddev √2, which numeric holds to a few digits only. Rounded to the bounds' 4 decimals it reads 0.5000, not
        // under a bound of 0.5: erratic, whatever the last digit of √2.
        weekly("ONBOUND", 1, 1, 4, 1, 1, 4, 1, 1, 4, 1, 1, 4);
        applied(metric(SB.replace("horizon: 12 }", "horizon: 12, bounds: [1.32, 0.5] }")));
        assertThat(sb("ONBOUND")).containsExactly("erratic", "1.0000", "0.5000", "0", "12", "12");
    }

    @Test
    void anSbAndAnXyzEntryLiveTogether() {
        weekly("RARE", 1, null, null, 1, null, null, 1, null, null, 1, null, null);
        applied(metric(SB + "\n  xyz: { preset: xyz, of: quantite, period: { week: ordered_on }, horizon: 12 }"));
        // one unit every third week: mean 1/3, stddev 0.4714, cv 1.4142, Z — the Z that sb parts
        assertThat(readAt("sb, xyz", "RARE")).containsExactly("intermittent", "Z");
    }

    /** #2710: the week is unknown, not a week without demand: no active count, no adi, no class. */
    @Test
    void aWeekWhoseAmountsAreAllEmptyLeavesNoClass() {
        weekly("RARE", 1, null, null, 1, null, null, 1, null, null, 1, null, null);
        rows("'RX', 'RARE', '" + FIRST_WEDNESDAY.plusWeeks(1) + "', NULL");
        applied(metric(SB));
        assertThat(sb("RARE")).containsExactly("-", "-", "-", "-", "-", "12");
    }
}
