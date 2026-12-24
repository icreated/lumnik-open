package io.lumnik.hub.lux;

import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;

import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static io.lumnik.hub.testsupport.TestUnits.DEPOT;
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

    /** The shape's refusal, every unit in the catalogue. */
    private static Optional<String> refusal(MetricManifest metric, String measure, String unit, String appliedOver) {
        return VitalFit.unfit(metric, measure, unit, appliedOver, Vocabulary.CATALOGUE, Vocabulary.CATALOGUE);
    }

    @Test
    void aOneRowMaterialisedMetricFits() {
        assertThat(refusal(metric(true, ""), "share", null, null)).isEmpty();
    }

    /**
     * #2578: a duration that leaves an open line empty is a number of each row, which only the rows' content moves; one
     * that counts an open line to the sources' coverage moves the result each day the content stays the same.
     */
    @Test
    void aDurationFitsWhenItLeavesAnOpenLineEmpty() {
        assertThat(refusal(metric(true, "  durations: {late: {from: promised, to: delivered, open: empty}}\n"), "share",
            null, null)).isEmpty();
        assertThat(refusal(metric(true, "  durations:\n    late: {from: promised, to: delivered, open: empty}\n"
            + "    waiting: {from: ordered, to: delivered, open: coverage}\n"), "share", null, null))
            .contains("spec.metric: the metric's spec.durations.waiting.open is coverage: its result is cut at the "
                + "sources' coverage, which a vital does not read yet");
    }

    /** #2483: thresholds in a known unit the measure does not hold do not fit; the same unit, or none, does. */
    /**
     * #2483: the unit the measure held when the vital was applied — a vital without spec.unit wrote its thresholds in
     * it — against the one it holds now: moved, the vital no longer fits; the same meaning, or not recorded, it does.
     */
    @Test
    void aMeasureThatMovedSinceTheVitalWasAppliedNoLongerFitsIt() {
        assertThat(refusal(metric(true, ""), "total", null, "USD"))
            .contains("spec.measure: the measure held USD when the vital was applied, and holds EUR now; apply the vital "
                + "again");
        assertThat(refusal(metric(true, ""), "total", null, ""))
            .contains("spec.measure: the measure held no unit when the vital was applied, and holds EUR now; apply the "
                + "vital again");
        assertThat(refusal(metric(true, ""), "total", null, "EUR")).isEmpty();
        assertThat(refusal(metric(true, ""), "total", null, "€")).as("one meaning").isEmpty();
        assertThat(refusal(metric(true, ""), "total", null, null)).as("not recorded").isEmpty();
    }

    /**
     * #2541: a vital's unit is read in its owner's units, its measure's in its metric's owner's. Sacks of 25 kg against
     * a measure in kg: two known units apart, refused as any; applied over sacs, its measure holding sac now: one
     * meaning. A shared metric's sac is a word — read in the catalogue — whatever the vital's owner calls a sac.
     */
    @Test
    void aVitalIsJudgedInItsOwnersUnitsAndItsMeasureInItsMetrics() {
        MetricManifest weights = MetricManifestParser.INSTANCE.parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: stock
            spec:
              scope: depot
              title: Stock
              source: {entity: item}
              measures:
                kilos: {sum: weight, unit: kg}
                sacks: {sum: weight, unit: sac}
              materialize: true
            """);
        assertThat(VitalFit.unfit(weights, "kilos", "sac", null, DEPOT, DEPOT))
            .contains("spec.unit: the vital reads sac, and the measure holds kg; the hub converts no threshold");
        assertThat(refusal(weights, "kilos", "sac", null)).as("a word").isEmpty();
        assertThat(VitalFit.unfit(weights, "sacks", null, "sacs", DEPOT, DEPOT)).isEmpty();
        assertThat(refusal(weights, "sacks", null, "sacs")).as("two words").isPresent();
        assertThat(VitalFit.unfit(weights, "sacks", "kg", null, DEPOT, DEPOT))
            .contains("spec.unit: the vital reads kg, and the measure holds sac; the hub converts no threshold");
        assertThat(VitalFit.unfit(weights, "sacks", "kg", null, DEPOT, Vocabulary.CATALOGUE))
            .as("a shared metric's word").isEmpty();
    }

    /** #2489: a vital has no rows: a unit read from each one does not fit — refused at apply, said of a stored one. */
    @Test
    void aUnitReadPerRowDoesNotFit() {
        assertThat(refusal(metric(true, ""), "total", "{currency}", null))
            .contains("spec.unit: a vital reads one figure, in one unit — never one read from each row");
    }

    @Test
    void aVitalInAKnownUnitItsMeasureDoesNotHoldDoesNotFit() {
        assertThat(refusal(metric(true, ""), "total", "USD", null))
            .contains("spec.unit: the vital reads USD, and the measure holds EUR; the hub converts no threshold");
        assertThat(refusal(metric(true, ""), "share", "‰", null))
            .contains("spec.unit: the vital reads ‰, and the measure holds %; the hub converts no threshold");
        assertThat(refusal(metric(true, ""), "total", "EUR", null)).isEmpty();
        assertThat(refusal(metric(true, ""), "total", "€", null)).isEmpty();
        assertThat(refusal(metric(true, ""), "total", "lots", null)).as("opaque: a warning, not this").isEmpty();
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
            Arguments.of(true, "", "missing", "spec.measure: not a measure of the metric"),
            Arguments.of(true, "", "", "spec.measure: not a measure of the metric"),
            Arguments.of(true, "", " share ", "spec.measure: not a measure of the metric"));
    }

    @ParameterizedTest
    @MethodSource("unfit")
    void refusesWhatIsNotOneNumber(boolean materialize, String extra, String measure, String message) {
        assertThat(refusal(metric(materialize, extra), measure, null, null)).contains(message);
    }

    @Test
    void aNullMeasureIsNotAMeasure() {
        assertThat(refusal(metric(true, ""), null, null, null)).contains("spec.measure: not a measure of the metric");
    }
}
