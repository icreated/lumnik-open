package io.lumnik.hub.lux;

import io.lumnik.hub.lux.VitalManifest.Direction;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class VitalEvaluatorTest {

    private static VitalManifest vital(Direction direction, String watch, String critical) {
        return new VitalManifest("v", "m", "x", direction, new BigDecimal(watch), new BigDecimal(critical), null);
    }

    @ParameterizedTest
    @CsvSource({
        "0.04, HEALTHY, rule.healthy",
        "0.05, HEALTHY, rule.healthy",
        "0.0500001, WATCH, rule.watch",
        "0.10, WATCH, rule.watch",
        "0.11, CRITICAL, rule.critical"})
    void aboveReadsEachState(String value, BusinessState state, String reason) {
        BusinessVerdict verdict = VitalEvaluator.business(vital(Direction.ABOVE, "0.05", "0.10"), new BigDecimal(value));
        assertThat(verdict).isEqualTo(new BusinessVerdict(state, reason));
    }

    @ParameterizedTest
    @CsvSource({
        "11, HEALTHY, rule.healthy",
        "10, HEALTHY, rule.healthy",
        "9, WATCH, rule.watch",
        "5, WATCH, rule.watch",
        "4, CRITICAL, rule.critical"})
    void belowMirrorsAbove(String value, BusinessState state, String reason) {
        BusinessVerdict verdict = VitalEvaluator.business(vital(Direction.BELOW, "10", "5"), new BigDecimal(value));
        assertThat(verdict).isEqualTo(new BusinessVerdict(state, reason));
    }

    @Test
    void comparesEveryNumericType() {
        VitalManifest vital = vital(Direction.ABOVE, "5", "10");
        for (Object value : new Object[] {7L, 7, 7.0d, new BigDecimal("7.00")}) {
            assertThat(VitalEvaluator.business(vital, value).state()).as(value.getClass().getSimpleName())
                .isEqualTo(BusinessState.WATCH);
        }
    }

    /** The threshold judged is the one the integrator wrote, as the manifest reads it: exact past the 16th digit. */
    @ParameterizedTest
    @CsvSource({
        "12345678901234567.24, HEALTHY",
        "12345678901234567.25, HEALTHY",
        "12345678901234567.26, WATCH"})
    void comparesExactlyAtTheDeclaredThreshold(String value, BusinessState state) {
        VitalManifest vital = VitalManifestParser.INSTANCE.parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata:
              name: big
            spec:
              metric: m
              measure: x
              above: { watch: 12345678901234567.25, critical: 12345678901234570 }
            """);
        assertThat(VitalEvaluator.business(vital, new BigDecimal(value)).state()).isEqualTo(state);
    }

    @Test
    void aNullValueIsUnknown() {
        assertThat(VitalEvaluator.business(vital(Direction.ABOVE, "5", "10"), null))
            .isEqualTo(new BusinessVerdict(BusinessState.UNKNOWN, "value.unknown"));
    }

    @Test
    void aNonNumberIsAnEvaluationError() {
        assertThat(VitalEvaluator.business(vital(Direction.ABOVE, "5", "10"), "7"))
            .isEqualTo(new BusinessVerdict(BusinessState.UNKNOWN, "evaluation.error"));
    }

    @Test
    void wireIsTheLowercaseWord() {
        assertThat(BusinessState.CRITICAL.wire()).isEqualTo("critical");
    }
}
