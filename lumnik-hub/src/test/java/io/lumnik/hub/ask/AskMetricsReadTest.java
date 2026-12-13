package io.lumnik.hub.ask;

import io.lumnik.hub.metric.Availability;
import io.lumnik.hub.metric.Availability.State;
import io.lumnik.hub.metric.HeldBy;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2400: the metric results an answer read are handed to the one tie rule by metric name, whatever order the answer
 * read them in; a materialised one held by the source its generation stored (what its metric door names), a joined one
 * by the metric itself.
 */
class AskMetricsReadTest {

    private static final Instant AT = Instant.parse("2026-02-27T07:00:00Z");
    private static final HeldBy STORED = new HeldBy.Stream(UUID.fromString("24000000-0000-0000-0000-0000000000e1"), null);
    /** A joined metric's holder, as {@code MetricReader.joinedInSnapshot} reads it: the metric itself, by its id. */
    private static final HeldBy JOINED = new HeldBy.Metric(UUID.fromString("24000000-0000-0000-0000-0000000000e2"));

    private static Availability dated(Instant at, HeldBy heldBy) {
        return new Availability(State.CURRENT, at, AT, null, null, null, null, heldBy, null);
    }

    @Test
    void theMetricsReadAreTakenByNameWhateverOrderTheyWereReadIn() {
        Map<String, Availability> materialised = new LinkedHashMap<>();
        materialised.put(MetricCompiler.VIEW_PREFIX + "zeta", dated(AT, STORED));
        Map<String, Availability> joined = new LinkedHashMap<>();
        joined.put("omega", dated(AT, null));
        joined.put("alpha", dated(AT, null));

        assertThat(AskToSqlAgent.metricsRead(materialised, joined).keySet()).containsExactly("alpha", "omega", "zeta");
    }

    @Test
    void aMaterialisedMetricIsHeldByItsGenerationsSourceAJoinedOneByItself() {
        Map<String, Dated> read = AskToSqlAgent.metricsRead(Map.of(MetricCompiler.VIEW_PREFIX + "mat", dated(AT, STORED)),
            Map.of("joined", dated(AT, JOINED)));

        assertThat(read.get("mat")).isEqualTo(new Dated(AT, STORED));
        assertThat(read.get("joined")).isEqualTo(new Dated(AT, JOINED));
        assertThat(AskToSqlAgent.metricsRead(Map.of(MetricCompiler.VIEW_PREFIX + "old", dated(AT, null)), Map.of())
            .get("old")).as("a generation from before: its date, no holder").isEqualTo(new Dated(AT, null));
    }

    @Test
    void aMetricReadBothWaysKeepsItsOlderDateAndNoneLeavesNone() {
        Map<String, Availability> materialised = Map.of(MetricCompiler.VIEW_PREFIX + "m", dated(AT.plusSeconds(60), STORED));

        assertThat(AskToSqlAgent.metricsRead(materialised, Map.of("m", dated(AT, JOINED))))
            .containsEntry("m", new Dated(AT, JOINED));
        assertThat(AskToSqlAgent.metricsRead(materialised, Map.of("m", dated(null, null)))).containsEntry("m", null);
    }
}
