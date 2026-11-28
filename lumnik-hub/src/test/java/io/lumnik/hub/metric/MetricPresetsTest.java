package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MetricPresetsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * A shipped preset's expansion never changes (#2161): a representational recompile rebuilds the views from the
     * stored YAML under the same definition version. A different convention is a new preset name.
     */
    @Test
    void abcExpansionIsPinned() throws Exception {
        assertThat(MetricPresets.expand(JSON.readTree("{\"preset\":\"abc\",\"of\":\"m\"}"), "spec.across.c").toString())
            .isEqualTo("{\"pareto\":\"m\",\"bounds\":[80,95],\"labels\":[\"A\",\"B\",\"C\"]}");
    }

    /** What the entry gives wins over the default, and is never overwritten. */
    @Test
    void givenBoundsAndLabelsOverrideTheDefaults() throws Exception {
        assertThat(MetricPresets.expand(JSON.readTree(
            "{\"preset\":\"abc\",\"of\":\"m\",\"bounds\":[70,90],\"labels\":[\"X\",\"Y\",\"Z\"]}"), "p").toString())
            .isEqualTo("{\"pareto\":\"m\",\"bounds\":[70,90],\"labels\":[\"X\",\"Y\",\"Z\"]}");
    }
}
