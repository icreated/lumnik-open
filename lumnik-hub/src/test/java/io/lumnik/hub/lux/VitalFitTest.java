package io.lumnik.hub.lux;

import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;

class VitalFitTest {

    private static MetricManifest metric(boolean materialize, String extra) {
        return MetricManifestParser.INSTANCE.parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: overdue_share
            spec:
              scope: finance
              title: Overdue share
              source: {entity: open_item}
              measures:
                share: {avg: ratio, unit: "%"}
                total: {sum: amount, unit: EUR}
            """ + (materialize ? "  materialize: true\n" : "") + extra);
    }

    @Test
    void aOneRowMaterialisedMetricFits() {
        assertThat(VitalFit.unfit(metric(true, ""), "share")).isEmpty();
    }

    static Stream<Arguments> unfit() {
        return Stream.of(
            Arguments.of(false, "", "share", "spec.metric: the metric is not materialised"),
            Arguments.of(true, "  by: [code]\n", "share",
                "spec.metric: the metric has groups (by); a vital reads one row"),
            Arguments.of(true, "  by: {month: due}\n", "share",
                "spec.metric: the metric has groups (by); a vital reads one row"),
            Arguments.of(true, "  periods: {p: {on: due, period: month, compare: complete, measures: [total]}}\n",
                "share", "spec.metric: the metric has periods; a vital reads one measure"),
            Arguments.of(true, "  over_time: {o: {of: total, period: {month: due}, horizon: 6}}\n", "share",
                "spec.metric: the metric has over_time; a vital reads one measure"),
            Arguments.of(true, "  across: {a: {share: total}}\n", "share",
                "spec.metric: the metric has across; a vital reads one measure"),
            Arguments.of(true, "  durations: {d: {from: opened, to: closed, open: empty}}\n", "share",
                "spec.metric: the metric has durations; a vital reads one measure"),
            Arguments.of(true, "", "missing", "spec.measure: not a measure of the metric"),
            Arguments.of(true, "", "", "spec.measure: not a measure of the metric"),
            Arguments.of(true, "", " share ", "spec.measure: not a measure of the metric"));
    }

    @ParameterizedTest
    @MethodSource("unfit")
    void refusesWhatIsNotOneNumber(boolean materialize, String extra, String measure, String message) {
        assertThat(VitalFit.unfit(metric(materialize, extra), measure)).contains(message);
    }

    @Test
    void aNullMeasureIsNotAMeasure() {
        assertThat(VitalFit.unfit(metric(true, ""), null)).contains("spec.measure: not a measure of the metric");
    }
}
