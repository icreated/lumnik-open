package io.lumnik.hub.metric;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;

import java.sql.Connection;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code metric.published} (#2210): a materialised metric's generation became current for a tenant. The envelope says
 * which generation, never what it computed: a reader asks the metric for its rows, and a newer generation may be current
 * by then.
 */
public final class MetricPublishedEvent {

    public static final String TYPE = "metric.published";

    private static final ObjectMapper JSON = Mappers.writing().build();

    private static final String INSERT_SQL =
        "INSERT INTO core.event_outbox "
        + "(tenant_id, event_type, source, entity, entity_key, payload, dedup_key, occurred_at, created_at) "
        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, NOW(), NOW()) "
        + "ON CONFLICT (tenant_id, dedup_key) WHERE dedup_key IS NOT NULL DO NOTHING";

    private MetricPublishedEvent() {}

    /** Writes the event of {@code generation} on {@code c}, in the transaction of the publish that made it current. */
    static void write(Connection c, long tenant, String metric, long generation, String payload) {
        Jdbc.update(c, "MetricPublishedEvent.write", INSERT_SQL, ps -> {
            ps.setLong(1, tenant);
            ps.setString(2, TYPE);
            ps.setString(3, "metric:" + metric);
            ps.setString(4, MetricCompiler.VIEW_PREFIX + metric);
            ps.setString(5, metric);
            ps.setString(6, payload);
            ps.setString(7, dedupKey(tenant, generation));
        });
    }

    /** One event per tenant and generation: a replay of the same publication writes nothing more. */
    static String dedupKey(long tenant, long generation) {
        return "metric-published:" + tenant + ":" + generation;
    }

    /** The envelope; {@code asOf} is {@code null} when a source of the metric attests nothing yet (#2343). Stored as
     *  jsonb, its keys come out in jsonb's order: no reader may rely on one. */
    static String payload(String metric, long generation, int definitionVersion, Instant asOf, Instant computedAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("metric", metric);
        m.put("generation", generation);
        m.put("definition_version", definitionVersion);
        m.put("as_of", asOf == null ? null : asOf.toString());
        m.put("computed_at", computedAt.toString());
        try {
            return JSON.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("metric.published: payload not written", e);
        }
    }
}
