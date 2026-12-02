package io.lumnik.hub.metric;

import io.lumnik.hub.metric.OverTimeColumns.Role;
import io.lumnik.hub.metric.SeriesPreset.Output;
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

/** #2249: the xyz preset as one type — the statistic it reads, the columns it adds, its bounds. */
class SeriesPresetTest {

    static final String PATH = "spec.over_time.xyz.bounds";

    /** Each statistic read by its own SQL name, the period count as {@code n}. */
    static final SeriesPreset.Stats STATS = new SeriesPreset.Stats() {
        public String of(SeriesStatistic s) {
            return switch (s) {
                case SeriesStatistic.Mean m -> "m";
                case SeriesStatistic.StddevPop d -> "s";
                case SeriesStatistic.NegativePeriods p -> "neg";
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
}
