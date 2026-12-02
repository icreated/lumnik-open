package io.lumnik.hub.metric;

import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: a metric with {@code over_time} applies; an entity re-applied without the period column makes it invalid,
 * naming the entry, as an entity that loses an {@code across} measure's column does.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricOverTimeApplyIT extends MetricOverTimeITSupport {

    @Test
    void aMetricWithOverTimeApplies() {
        applied(metric(WEEKLY));
        assertThat(store.find(TENANT, METRIC)).hasValueSatisfying(s -> assertThat(s.status()).isEqualTo("valid"));
    }

    @Test
    void anEntityWithoutThePeriodColumnInvalidatesTheMetric() {
        applied(metric(WEEKLY));
        entity(SALES.replace("ordered_on: ordered_on, ", ""));
        assertThat(store.find(TENANT, METRIC)).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).contains("spec.over_time.demande.period");
        });
    }
}
