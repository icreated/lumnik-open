package io.lumnik.hub.metric;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricMaterializerTest {

    private static MetricMaterializer configured(Duration timeout, int maxPoints) {
        MetricMaterializer m = new MetricMaterializer();
        m.timeout = timeout;
        m.maxPoints = maxPoints;
        return m;
    }

    @Test
    void a_timeout_under_one_millisecond_stops_the_hub_by_its_key() {
        // statement_timeout = 0 would switch the budget off, not make it tight
        for (Duration d : new Duration[] {Duration.ZERO, Duration.ofNanos(500_000), Duration.ofSeconds(-1)})
            assertThatThrownBy(() -> configured(d, 1).validate()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lumnik.metric.materialize.timeout");
    }

    @Test
    void a_cap_under_one_point_stops_the_hub_by_its_key() {
        for (int max : new int[] {0, -1})
            assertThatThrownBy(() -> configured(Duration.ofMinutes(2), max).validate())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("lumnik.metric.materialize.max-points");
    }

    @Test
    void the_defaults_and_the_smallest_values_pass() {
        assertThatCode(() -> configured(Duration.ofMinutes(2), 1_000_000).validate()).doesNotThrowAnyException();
        assertThatCode(() -> configured(Duration.ofMillis(1), 1).validate()).doesNotThrowAnyException();
    }
}
