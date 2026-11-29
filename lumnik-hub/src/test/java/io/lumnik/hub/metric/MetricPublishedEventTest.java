package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** #2210: the envelope of a publication says which generation became current, and nothing it computed. */
class MetricPublishedEventTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void the_payload_carries_the_envelope_and_nothing_else() throws Exception {
        JsonNode n = JSON.readTree(MetricPublishedEvent.payload("products_abc", 417L, 6,
            Instant.parse("2026-11-28T09:00:00Z"), Instant.parse("2026-11-28T09:01:12.5Z")));
        assertThat(n.fieldNames()).toIterable()
            .containsExactly("metric", "generation", "definition_version", "as_of", "computed_at");
        assertThat(n.get("metric").asText()).isEqualTo("products_abc");
        assertThat(n.get("generation").asLong()).isEqualTo(417L);
        assertThat(n.get("definition_version").asInt()).isEqualTo(6);
        assertThat(n.get("as_of").asText()).isEqualTo("2026-11-28T09:00:00Z");
        assertThat(n.get("computed_at").asText()).isEqualTo("2026-11-28T09:01:12.500Z");
    }

    @Test
    void a_generation_without_a_landed_source_says_as_of_null() throws Exception {
        JsonNode n = JSON.readTree(MetricPublishedEvent.payload("m", 1L, 1, null, Instant.EPOCH));
        assertThat(n.has("as_of")).isTrue();
        assertThat(n.get("as_of").isNull()).isTrue();
    }

    @Test
    void the_dedup_key_names_the_tenant_and_the_generation() {
        assertThat(MetricPublishedEvent.dedupKey(11L, 417L)).isEqualTo("metric-published:11:417");
    }
}
