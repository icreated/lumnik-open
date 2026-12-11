package io.lumnik.hub.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.entity.JoinedWindows.WindowRead;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** #2304: a watch's anchors ask each metric's generation once, whether it has one to read or not. */
class MetricJoinWatchAnchorsTest {

    @Test
    void aMetricWithNothingToReadIsAskedOnceForAllItsEntries() {
        List<String> asked = new ArrayList<>();
        List<WindowRead> reads = List.of(new WindowRead("m", "week", "a"), new WindowRead("m", "month", "b"));

        List<RowAnchor> anchors = MetricJoinWatch.anchors(reads, metric -> {
            asked.add(metric);
            return Optional.<JsonNode>empty();
        });

        assertThat(asked).containsExactly("m");
        assertThat(anchors).extracting(RowAnchor::start).containsExactly(null, null);
    }
}
