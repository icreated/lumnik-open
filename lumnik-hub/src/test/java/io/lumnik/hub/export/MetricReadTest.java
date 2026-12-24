package io.lumnik.hub.export;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MetricReadTest {

    /** #2498: a run's reads are stored; a later hub may add a field to them, and this hub still reads them. */
    @Test
    void aStoredReadWithAFieldThisHubDoesNotKnowStillReads() {
        assertThat(MetricRead.fromJson("[{\"metric\":\"m\",\"generation\":3,\"definitionVersion\":2,"
            + "\"asOf\":\"2026-08-01T10:00:00Z\",\"later\":true}]"))
            .containsExactly(new MetricRead("m", 3, 2, Instant.parse("2026-08-01T10:00:00Z")));
    }

    /**
     * #2613: a run's reads are stored with {@code asOf} as ISO text. The Jackson 3 rewrite deletes the switch that
     * wrote it so when a base set the opposite: measured, a number was stored.
     */
    @Test
    void aReadIsStoredWithItsAsOfAsIsoText() {
        assertThat(MetricRead.toJson(List.of(new MetricRead("m", 3, 2, Instant.parse("2026-08-01T10:00:00.123456Z")),
                new MetricRead("n", 1, 1, null))))
            .isEqualTo("[{\"metric\":\"m\",\"generation\":3,\"definitionVersion\":2,"
                + "\"asOf\":\"2026-08-01T10:00:00.123456Z\"},"
                + "{\"metric\":\"n\",\"generation\":1,\"definitionVersion\":1,\"asOf\":null}]");
    }
}
