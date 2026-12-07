package io.lumnik.hub.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.metric.Measure;
import io.lumnik.hub.metric.MetricExprParser;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.view.ViewFilter;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A key without a point reads a count or a sum as 0, filtered or not (#2299); anything else stays unknown. */
class MetricJoinersZeroWhenAbsentTest {

    @Test
    void aFilteredCountOrSumIsZeroOverNoRow() {
        List<ViewFilter> late = List.of(ViewFilter.parse("delay>10"));
        Measure.Aggregate sum = new Measure.Aggregate("sum", MetricExprParser.parse("amount", false), "EUR");
        Measure.Aggregate avg = new Measure.Aggregate("avg", MetricExprParser.parse("amount", false), "EUR");
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("n", new Measure.CountRows());
        measures.put("late", new Measure.Filtered(new Measure.CountRows(), late));
        measures.put("late_amount", new Measure.Filtered(sum, late));
        measures.put("late_mean", new Measure.Filtered(avg, late));
        MetricManifest metric = new MetricManifest("m", "desk", "T", null, "E", List.of(), List.of("client"), null,
            measures);
        assertThat(MetricJoiners.zeroWhenAbsent(metric)).containsExactlyInAnyOrder("n", "late", "late_amount");
    }
}
