package io.lumnik.hub.metric;

import static io.lumnik.hub.connector.domain.ConnectorRunStatus.RUNNING;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MetricWatermark.Joined;

import java.sql.Connection;
import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * What mutated a generation's tables (#2168): per table, how many ended runs of this tenant changed it, from the
 * run-table mutation ledger ({@code connector.run_table_mutation}). Ended is any terminal status, a Failed or Cancelled
 * run's committed chunks included, and a deleted connector's runs count: their mutations did happen. A count, not the
 * newest mutating run: the ledger only grows, so the count moves whenever a mutating run ends, whatever its
 * {@code ended_at} says. Read on the build's connection, in its snapshot, beside {@link MetricWatermark}.
 */
public final class MetricMutations {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Per table: its ledger rows on the index {@code (tenant_id, table_schema, table_name)}, minus those of the Running
     * runs, which are few. A Running run's rows are left out until it ends, so a long run moves the digest once. A run
     * not Running counts as ended: a Queued run has written nothing, so it has no ledger rows. The tenant is filtered
     * by hand in both counts, so the read works on the admin pool and on an RLS-bound connection.
     */
    static final String SQL = "SELECT q.t, total.n - running.n FROM unnest(?::text[]) q(t) "
        + "CROSS JOIN LATERAL (SELECT count(*) n FROM connector.run_table_mutation m WHERE m.tenant_id = ? "
        + "AND m.table_schema = split_part(q.t, '.', 1) AND m.table_name = split_part(q.t, '.', 2)) total "
        + "CROSS JOIN LATERAL (SELECT count(*) n FROM connector.connector_run r "
        + "JOIN connector.run_table_mutation m ON m.run_id = r.id AND m.tenant_id = r.tenant_id "
        + "AND m.table_schema = split_part(q.t, '.', 1) AND m.table_name = split_part(q.t, '.', 2) "
        + "WHERE r.tenant_id = ? AND r.status = '" + RUNNING.sqlValue() + "') running";

    private MetricMutations() {}

    /**
     * Each table, in name order, to its count of ended mutating runs; a table none mutated counts 0. Each metric an
     * Entity read joins (#2349), in name order, to its result read, {@code null} for none: a new result changes what
     * the metric reads, as a mutating run does, and owes a build.
     */
    public record Digest(SortedMap<String, Long> counts, SortedMap<String, Joined> joined) {

        /**
         * {@code {"connector.t_a":12,"connector.t_b":0}}, tables sorted, and {@code "joined": {"<metric>": <its result's
         * generation>}} beside them when an Entity read joins a metric, never otherwise: a generation of a metric
         * without one keeps its digest. Compared as {@code jsonb} in SQL.
         */
        public String json() {
            ObjectNode root = JSON.createObjectNode();
            counts.forEach(root::put);
            if (!joined.isEmpty()) {
                ObjectNode generations = root.putObject(MetricWatermark.JOINED);
                joined.forEach((metric, j) -> generations.put(metric, j == null ? null : j.generation()));
            }
            return root.toString();
        }
    }

    /**
     * The digest of {@code tables} ({@code schema.name}) for {@code tenant}, in {@code c}'s snapshot, with
     * {@code joined}, each joined metric's result read beside them ({@code MetricWatermark.Watermark#joined}).
     */
    public static Digest read(Connection c, long tenant, List<String> tables, SortedMap<String, Joined> joined) {
        record Count(String table, long n) {}
        TreeMap<String, Long> counts = new TreeMap<>();
        Jdbc.query(c, "MetricMutations.read", SQL, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("text", tables.toArray()));
            ps.setLong(2, tenant);   // the table's rows
            ps.setLong(3, tenant);   // the Running runs
        }, rs -> new Count(rs.getString(1), rs.getLong(2))).forEach(n -> counts.put(n.table(), n.n()));
        return new Digest(Collections.unmodifiableSortedMap(counts), Collections.unmodifiableSortedMap(joined));
    }
}
