package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricViewCompiler.ChangedMeanwhile;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #2150: an apply or delete that gave up on a moving row is the caller's 409 to retry, never a 500. */
class ChangedMeanwhileMapperTest {

    @Test
    @SuppressWarnings("unchecked")
    void aGiveUpIsA409CarryingItsMessage() {
        Response r = new ChangedMeanwhileMapper().toResponse(new ChangedMeanwhile("metric m changed while applying; retry"));

        assertThat(r.getStatus()).isEqualTo(409);
        assertThat((Map<String, Object>) r.getEntity()).containsEntry("error", "metric m changed while applying; retry");
    }
}
