package io.lumnik.hub.period;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;
import io.lumnik.hub.metric.MetricCoverage;
import io.lumnik.hub.metric.MetricWatermark;
import io.lumnik.hub.metric.MetricWatermark.Landed;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What a close can attest of its Entity's sources at the cut (#2302): per source table, the run that last landed in
 * it and when it ended, and whether a run of its writer was in progress; the Entity's coverage
 * ({@code source_coverage_at}, its oldest stream). A cut of one MVCC instant may hold the committed part of a run still
 * going: this says so, and never says « complete ». Read on the close's connection, in its snapshot.
 */
final class PeriodFreshness {

    private static final String RUNNING = "SELECT DISTINCT dt.table_schema || '.' || dt.table_name "
        + "FROM connector.dynamic_table dt "
        + "JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = ? AND c.deleted_at IS NULL "
        + "JOIN connector.connector_run r ON r.tenant_id = ? AND r.connector_id = c.id AND r.status = '"
        + ConnectorRunStatus.RUNNING.sqlValue() + "' "
        + "WHERE dt.tenant_id = ? AND (dt.table_schema || '.' || dt.table_name) = ANY (?::text[])";

    private PeriodFreshness() {}

    /** One entry per source table of {@code entity}, in name order; empty when its sources cannot be followed. */
    static List<Map<String, Object>> of(Connection c, long tenant, String entity) {
        List<String> tables = MetricWatermark.reads(c, tenant, entity).map(MetricWatermark.Reads::tables)
            .orElse(List.of());
        if (tables.isEmpty()) return List.of();
        MetricWatermark.Watermark landed = MetricWatermark.read(c, tenant, tables, List.of());
        Set<String> running = new TreeSet<>(Jdbc.query(c, "PeriodFreshness.running", RUNNING, ps -> {
            ps.setLong(1, tenant);
            ps.setLong(2, tenant);
            ps.setLong(3, tenant);
            ps.setArray(4, ps.getConnection().createArrayOf("text", tables.toArray()));
        }, rs -> rs.getString(1)));
        MetricCoverage.Coverage coverage = MetricCoverage.walk(c, tenant, entity);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Landed> e : landed.sources().entrySet()) {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("table", e.getKey());
            source.put("last_run", e.getValue() == null ? null : e.getValue().run().toString());
            source.put("last_run_ended_at", e.getValue() == null ? null : e.getValue().endedAt().toString());
            source.put("run_in_progress", running.contains(e.getKey()));
            source.put("coverage_at", coverage.asOf() == null ? null : coverage.asOf().toString());
            out.add(source);
        }
        return out;
    }
}
