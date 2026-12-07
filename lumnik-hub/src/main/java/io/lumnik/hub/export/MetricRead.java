package io.lumnik.hub.export;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.time.Instant;
import java.util.List;

/**
 * One result of a joined metric an Entity snapshot's rows were read from (#2288): the metric, the generation, its
 * definition version and the data's {@code as_of} (null when the build had none) — what a run records, so a file
 * written from a metric's values can say which result it wrote.
 */
public record MetricRead(String metric, long generation, int definitionVersion, Instant asOf) {

    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /** As {@code connector.export_run.metrics_read} holds them; null for none. */
    public static String toJson(List<MetricRead> reads) {
        try {
            return reads.isEmpty() ? null : JSON.writeValueAsString(reads);
        } catch (Exception e) {
            throw new IllegalStateException("an export run's results read could not be written", e);
        }
    }

    /** What {@link #toJson} wrote; none for null. */
    public static List<MetricRead> fromJson(String json) {
        try {
            return json == null ? List.of() : JSON.readValue(json, new TypeReference<List<MetricRead>>() {});
        } catch (Exception unreadable) {
            throw new IllegalStateException("an export run's metrics_read is not what a run writes", unreadable);
        }
    }
}
