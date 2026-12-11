package io.lumnik.hub.metric;

import io.lumnik.hub.metric.OverTimeColumns.Role;
import io.lumnik.hub.metric.SeriesPreset.Output;
import io.lumnik.hub.metric.SeriesPreset.SyntetosBoylan;
import io.lumnik.hub.metric.SeriesPreset.Xyz;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * #2249: the xyz preset as one type — the statistic it reads, the columns it adds, its bounds. #2332: the sb preset
 * (Syntetos–Boylan) the same way.
 */
class SeriesPresetTest {

    static final String PATH = "spec.over_time.xyz.bounds";

    /** Each statistic read by its own SQL name, the period count as {@code n}. */
    static final SeriesPreset.Stats STATS = new SeriesPreset.Stats() {
        public String of(SeriesStatistic s) {
            return switch (s) {
                case SeriesStatistic.Mean m -> "m";
                case SeriesStatistic.StddevPop d -> "s";
                case SeriesStatistic.NegativePeriods p -> "neg";
                case SeriesStatistic.ActivePeriods a -> "act";
                case SeriesStatistic.ActiveMean a -> "am";
                case SeriesStatistic.ActiveStddevPop a -> "asd";
            };
        }

        public String periods() {
            return "n";
        }
    };

    @Test
    void xyzReadsNegativePeriodsAndAddsAClassThenItsCv() {
        Xyz xyz = new Xyz(Xyz.BOUNDS);
        assertThat(xyz.statistics()).extracting(SeriesStatistic::suffix).containsExactly("negative_periods");
        assertThat(xyz.outputs()).extracting(Output::suffix, Output::role, Output::sqlType)
            .containsExactly(tuple("", Role.CLASS, "text"), tuple("cv", Role.STATISTIC, "numeric"));
        assertThat(xyz.labels()).containsExactly("X", "Y", "Z");
        assertThat(xyz.minimumPeriods()).isEqualTo(8);
        assertThat(xyz.explainsUnclassified()).as("the proofs that say why a group has no class")
            .containsExactly("negative_periods", "period_count");
        assertThat(new SeriesStatistic.NegativePeriods().role()).isEqualTo(Role.PROOF);
        assertThat(new SeriesStatistic.NegativePeriods().sqlType()).isEqualTo("integer");
    }

    @Test
    void theClassSqlNamesEveryRefusalAndTheBounds() {
        List<Output> outputs = new Xyz(Xyz.BOUNDS).outputs();
        assertThat(outputs.get(0).sql().apply(STATS)).isEqualTo("CASE WHEN n >= 8 AND m > 0 AND neg = 0 THEN "
            + "CASE WHEN round((s / m)::numeric, 4) IS NULL THEN NULL WHEN round((s / m)::numeric, 4) < 0.5 THEN 'X' "
            + "WHEN round((s / m)::numeric, 4) < 1 THEN 'Y' ELSE 'Z' END END");
        assertThat(outputs.get(1).sql().apply(STATS)).isEqualTo("CASE WHEN m > 0 THEN round((s / m)::numeric, 4) END");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.5", "0.5 1 2", "1 0.5", "0.5 0.5", "0 1", "-1 1", "0.5 100", "0.12345 1",
        "0.5 1E+100000000"})
    void boundsAreTwoIncreasingValuesBetweenZeroAndOneHundred(String bounds) {
        assertThatThrownBy(() -> Xyz.bounds(numbers(bounds), PATH)).isInstanceOf(IllegalArgumentException.class)
            .message().startsWith(PATH);
    }

    @Test
    void boundsAreKeptPlain() {
        assertThat(Xyz.bounds(numbers("0.25 1.5"), PATH)).containsExactly(new BigDecimal("0.25"), new BigDecimal("1.5"));
        assertThat(Xyz.bounds(numbers("0.50 1.0"), PATH)).containsExactly(new BigDecimal("0.5"), new BigDecimal("1"));
    }

    private static List<BigDecimal> numbers(String spaced) {
        return Arrays.stream(spaced.split(" ")).map(BigDecimal::new).toList();
    }

    // ── sb: Syntetos–Boylan (#2332) ─────────────────────────────────────────────────────────────

    static final String SB_PATH = "spec.over_time.sb.bounds";

    @Test
    void sbReadsTheActivePeriodsAndAddsAClassThenItsAdiAndCv2() {
        SyntetosBoylan sb = new SyntetosBoylan(SyntetosBoylan.BOUNDS);
        assertThat(sb.name()).isEqualTo("sb");
        assertThat(sb.statistics()).extracting(SeriesStatistic::suffix)
            .containsExactly("negative_periods", "active_periods", "active_mean", "active_stddev");
        assertThat(sb.outputs()).extracting(Output::suffix, Output::role, Output::sqlType)
            .containsExactly(tuple("", Role.CLASS, "text"), tuple("adi", Role.STATISTIC, "numeric"),
                tuple("cv2", Role.STATISTIC, "numeric"));
        assertThat(sb.labels()).containsExactly("smooth", "erratic", "intermittent", "lumpy");
        assertThat(sb.minimumPeriods()).isEqualTo(8);
        assertThat(sb.explainsUnclassified()).as("the proofs that say why a group has no class")
            .containsExactly("negative_periods", "active_periods", "period_count");
        assertThat(SyntetosBoylan.BOUNDS).containsExactly(new BigDecimal("1.32"), new BigDecimal("0.49"));
    }

    @Test
    void theActiveStatisticsReadOnlyThePeriodsWithASale() {
        assertThat(new SeriesStatistic.ActivePeriods().sql("v")).isEqualTo("count(*) FILTER (WHERE v > 0)");
        assertThat(new SeriesStatistic.ActivePeriods().role()).isEqualTo(Role.PROOF);
        assertThat(new SeriesStatistic.ActivePeriods().sqlType()).isEqualTo("integer");
        assertThat(new SeriesStatistic.ActivePeriods().inMeasureUnit()).isFalse();
        assertThat(new SeriesStatistic.ActiveMean().sql("v")).isEqualTo("avg(v) FILTER (WHERE v > 0)");
        assertThat(new SeriesStatistic.ActiveStddevPop().sql("v")).isEqualTo("stddev_pop(v) FILTER (WHERE v > 0)");
        assertThat(new SeriesStatistic.ActiveMean().inMeasureUnit()).isTrue();
        assertThat(new SeriesStatistic.ActiveStddevPop().role()).isEqualTo(Role.STATISTIC);
    }

    @Test
    void theSbClassSqlNamesEveryRefusalAndBothBounds() {
        List<Output> outputs = new SyntetosBoylan(SyntetosBoylan.BOUNDS).outputs();
        String adi = "round(n::numeric / act, 4)";
        String cv2 = "round(power(asd / am, 2)::numeric, 4)";
        assertThat(outputs.get(0).sql().apply(STATS)).isEqualTo("CASE WHEN n >= 8 AND act >= 2 AND neg = 0 THEN "
            + "CASE WHEN " + adi + " < 1.32 AND " + cv2 + " < 0.49 THEN 'smooth' WHEN " + adi + " < 1.32 THEN 'erratic' "
            + "WHEN " + cv2 + " < 0.49 THEN 'intermittent' ELSE 'lumpy' END END");
        assertThat(outputs.get(1).sql().apply(STATS)).isEqualTo("CASE WHEN act > 0 THEN " + adi + " END");
        assertThat(outputs.get(2).sql().apply(STATS)).isEqualTo("CASE WHEN am > 0 THEN " + cv2 + " END");
    }

    /** The rule in words is what {@code lm}, the citation and the chat read: each class by both of its conditions. */
    @Test
    void theSbRuleNamesBothConditionsOfEachClass() {
        assertThat(new SyntetosBoylan(numbers("1.5 0.5")).describe()).isEqualTo("class by its adi (periods / active "
            + "periods) and the cv2 of its active periods ((stddev / mean)²), each to 4 decimals: smooth with an adi "
            + "under 1.5 and a cv2 under 0.5, erratic with an adi under 1.5 and a cv2 from 0.5, intermittent with an "
            + "adi from 1.5 and a cv2 under 0.5, lumpy with an adi from 1.5 and a cv2 from 0.5; no class under 8 "
            + "periods, under 2 active periods, or with a negative period");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.32", "1.32 0.49 1", "1 0.49", "0.5 0.49", "1.32 0", "1.32 -1", "100 0.49", "1.32 100",
        "1.32 0.12345", "1.32 1E+100000000"})
    void sbBoundsAreAnAdiAboveOneThenAPositiveCv2(String bounds) {
        assertThatThrownBy(() -> SyntetosBoylan.bounds(numbers(bounds), SB_PATH))
            .isInstanceOf(IllegalArgumentException.class).message().startsWith(SB_PATH);
    }

    @Test
    void sbBoundsNeedNotIncreaseAndAreKeptPlain() {
        assertThat(SyntetosBoylan.bounds(numbers("1.50 0.3"), SB_PATH))
            .containsExactly(new BigDecimal("1.5"), new BigDecimal("0.3"));
    }
}
