package io.lumnik.extraction.spi.ask;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** #2150: the metrics an answer read, always a list, and a disputed one opens the conflicts door once. */
class AskResultTest {

    static final MetricCitation CLEAN = new MetricCitation("open_orders", "Open orders", 3, false,
        List.of(new MetricCitation.CitedMeasure("open_amount", "EUR", "sum(amount)")));
    static final MetricCitation DISPUTED = new MetricCitation("open_orders", "Open orders", 3, true, List.of());

    @Test
    void metricsNeverNull() {
        assertThat(new AskResult("a", "", List.of(), 0).metrics()).isNotNull().isEmpty();
        assertThat(new AskResult("a", "", List.of(), 0, null, null, null, false, false, null, null, null).metrics()).isEmpty();
        assertThat(new AskResult("a", "", List.of(), 0).withMetrics(null).metrics()).isEmpty();
        assertThat(new MetricCitation("m", "M", 1, false, null).measures()).isNotNull().isEmpty();
    }

    @Test
    void everyWitherKeepsTheMetrics() {
        AskResult r = new AskResult("a", "", List.of(), 0).withMetrics(List.of(CLEAN));
        assertThat(r.withAbstained().metrics()).containsExactly(CLEAN);
        assertThat(r.withUnderstoodAs("q").metrics()).containsExactly(CLEAN);
        assertThat(r.withDisputed(List.of(), false).metrics()).containsExactly(CLEAN);
    }

    /** #2400: the source holding the date goes with it through every wither, and never without a date. */
    @Test
    void everyWitherKeepsTheSourceHoldingTheDate() {
        DataAsOfHeldBy held = DataAsOfHeldBy.stream("erp", "lines");
        AskResult r = new AskResult("a", "", List.of(), 0).withDataAsOf("2026-02-27T07:00:00Z", held);
        assertThat(r.dataAsOf()).isEqualTo("2026-02-27T07:00:00Z");
        assertThat(r.withAbstained().dataAsOfHeldBy()).isEqualTo(held);
        assertThat(r.withUnderstoodAs("q").dataAsOfHeldBy()).isEqualTo(held);
        assertThat(r.withDisputed(List.of(), false).dataAsOfHeldBy()).isEqualTo(held);
        assertThat(r.withMetrics(List.of(CLEAN)).dataAsOfHeldBy()).isEqualTo(held);
        assertThat(new AskResult("a", "", List.of(), 0).dataAsOfHeldBy()).isNull();
        assertThat(r.withDataAsOf(null, held).dataAsOfHeldBy()).as("no date, no source").isNull();
    }

    @Test
    void aCleanMetricOpensNoDoor() {
        assertThat(new AskResult("a", "", List.of(), 0).withMetrics(List.of(CLEAN)).otherDoors()).isEmpty();
    }

    @Test
    void aDisputedMetricOpensTheConflictsDoorOnce() {
        AskResult r = new AskResult("a", "", List.of(), 0, null, List.of(AskResult.DOOR_LIFECYCLE))
            .withMetrics(List.of(DISPUTED, DISPUTED));
        assertThat(r.otherDoors()).containsExactly(AskResult.DOOR_LIFECYCLE, AskResult.DOOR_CONFLICTS);
        assertThat(r.withMetrics(List.of(DISPUTED)).otherDoors()).containsOnlyOnce(AskResult.DOOR_CONFLICTS);
    }
}
