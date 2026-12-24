package io.lumnik.hub.export;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.lumnik.common.json.Mappers;

import java.time.Instant;
import java.util.List;

/**
 * One result of a joined metric an Entity snapshot's rows were read from (#2288): the metric, the generation, its
 * definition version and the data's {@code as_of} (null when the build had none) — what a run records, so a file
 * written from a metric's values can say which result it wrote.
 */
public record MetricRead(
    String metric, long generation, int definitionVersion,
    // ISO text when stored: said on the field, so no switch of the mapper decides it (#2613)
    @JsonFormat(shape = JsonFormat.Shape.STRING) Instant asOf) {

    /** A run's reads are stored, and a later hub may add a field to them (#2498). */
    private static final ObjectMapper JSON = Mappers.tolerant().addModule(new JavaTimeModule()).build();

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
