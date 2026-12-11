package io.lumnik.hub.metric;

import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2304: a metric with {@code periods} applies; an entity re-applied without the {@code on} column makes it invalid,
 * naming the entry, as it does for {@code over_time}.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricPeriodsApplyIT extends MetricOverTimeITSupport {

    /** A quarter to date over {@code quantite}, with a formula. */
    static final String QUARTERLY = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        periods:
          trimestre:
            on: ordered_on
            period: quarter
            compare: to_date
            measures: [quantite]
            formulas:
              croissance: { formula: "round((quantite_current - quantite_previous) / quantite_previous * 100, 1)", unit: "%" }""";

    @Test
    void aMetricWithPeriodsApplies() {
        applied(metric(QUARTERLY));
        assertThat(store.find(TENANT, METRIC)).hasValueSatisfying(s -> assertThat(s.status()).isEqualTo("valid"));
    }

    @Test
    void anEntityWithoutTheOnColumnInvalidatesTheMetric() {
        applied(metric(QUARTERLY));
        entity(SALES.replace("ordered_on: ordered_on, ", ""));
        assertThat(store.find(TENANT, METRIC)).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).contains("spec.periods.trimestre.on");
        });
    }
}
