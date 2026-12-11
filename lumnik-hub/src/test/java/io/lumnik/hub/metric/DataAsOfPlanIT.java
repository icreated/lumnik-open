package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #907, #2343: every « data as of » — a chat answer, a view render, a metric — reads the data's date
 * ({@link MetricCoverage#AS_OF}), and each stream answers with ONE probe per kind of run instead of reading every run
 * it ever had: the newest coverage of its Completed runs from V120's index, of its Partial runs from V137's, and the
 * newest start of its Partial runs that attest nothing from V137's (#2351); for a writer with no endpoint, whose runs
 * carry none, the same by connector (V136, V137). The coverage of an over_time series reads its Completed runs the
 * same way (#2353).
 *
 * <p>Planned as lumnik_admin, the role {@code ScopeFreshness} runs as (BYPASSRLS: no policy stands between its
 * predicates and the index), with the real SQL and its real parameters, over a run history: an endpoint with thousands
 * of Completed runs and a few Partial ones, few endpoints in all, analysed, in a transaction rolled back. On a
 * near-empty table, or one of many endpoints of a few runs each, reading an endpoint's runs whole costs no more than a
 * probe, and the planner rightly does. {@code enable_seqscan = off} takes away the scan a test-sized table rightly
 * gets.
 */
@QuarkusTest
class DataAsOfPlanIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Test
    void each_stream_answers_from_the_head_of_its_slice_of_an_index() throws Exception {
        assertThat(probed(MetricCoverage.AS_OF, 3)).as("each probe stops at the first entry of its own index")
            .contains("idx_run_endpoint_last_file", "idx_run_endpoint_partial_file", "idx_run_endpoint_partial_short",
                "idx_run_writer_last_file", "idx_run_writer_partial_file", "idx_run_writer_partial_short");
    }

    /**
     * #2353: the coverage of an over_time series ({@link MetricCoverage#walk}, every sweep tick) reads each stream the
     * same way: the newest coverage of its Completed runs, never every Completed run it ever had.
     */
    @Test
    void the_coverage_answers_each_stream_from_the_head_of_its_index() throws Exception {
        assertThat(probed(MetricCoverage.SQL, 3)).as("each probe stops at the first entry of its own index, and only")
            .containsOnly("idx_run_endpoint_last_file", "idx_run_writer_last_file");
    }

    /** The index each {@code Limit} of {@code sql}'s plan reads, over a run history. */
    private List<String> probed(String sql, int tenants) throws Exception {
        return plan(sql, tenants).stream().filter(n -> "Limit".equals(n.path("Node Type").asText()))
            .map(n -> n.path("Plans").path(0).path("Index Name").asText()).toList();
    }

    /**
     * Every node of {@code EXPLAIN (FORMAT JSON)} over {@code sql}, over a run history: the tables bound first, then
     * the tenant {@code tenants} times.
     */
    private List<JsonNode> plan(String sql, int tenants) throws Exception {
        UUID connector = UUID.randomUUID();
        UUID endpoint = UUID.randomUUID();
        UUID bare = UUID.randomUUID();
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement();
                 PreparedStatement ps = c.prepareStatement("EXPLAIN (FORMAT JSON) " + sql)) {
                history(st, connector, endpoint);
                history(st, bare, null);   // a writer with no endpoint: its runs carry none, probed by connector
                // a run history counts few endpoints of many runs each; a test database holds many of a few runs, where
                // reading an endpoint's runs whole is rightly cheaper: the plan is read as the history would plan it
                st.execute("ALTER TABLE connector.connector_run ALTER COLUMN endpoint_id SET (n_distinct = 10)");
                st.execute("ANALYZE connector.connector_run");
                st.execute("SET LOCAL enable_seqscan = off");
                ps.setArray(1, c.createArrayOf("text", new String[] {"connector.t_plan2343"}));
                for (int i = 2; i <= tenants + 1; i++) ps.setLong(i, 1L);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    List<JsonNode> nodes = new ArrayList<>();
                    collect(MAPPER.readTree(rs.getString(1)).get(0).path("Plan"), nodes);
                    return nodes;
                }
            } finally {
                c.rollback();
                // ANALYZE wrote the table's size in place, which no rollback undoes: read it again from what it holds,
                // so no later test plans against the history this one made up
                c.setAutoCommit(true);
                try (Statement st = c.createStatement()) {
                    st.execute("ANALYZE connector.connector_run");
                }
            }
        }
    }

    /**
     * A writer of tenant 1 with a run every five minutes for a fortnight and more, one in 250 ending Partial, half of
     * them attesting what they read: through {@code endpoint}, or, when null, carrying none.
     */
    private static void history(Statement st, UUID connector, UUID endpoint) throws SQLException {
        st.execute("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, "
            + "sync_mode, skip_policy) VALUES ('" + connector + "', 1, 'plan2343-" + connector + "', "
            + "'jdbc-generic', '{}'::jsonb, true, ARRAY['desk'], 'Incremental', "
            + "'{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        if (endpoint != null) {
            st.execute("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
                + "VALUES ('" + endpoint + "', '" + connector + "', 1, 'plan', '/plan', '{}'::jsonb)");
            st.execute("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) "
                + "VALUES (1, '" + endpoint + "', 'connector', 't_plan2343')");   // it wrote the table (#2350)
        }
        st.execute("INSERT INTO connector.connector_run (tenant_id, connector_id, endpoint_id, status, sync_mode, "
            + "triggered_by, started_at, ended_at, source_coverage_at) SELECT 1, '" + connector + "', "
            + (endpoint == null ? "NULL" : "'" + endpoint + "'") + "::uuid, "
            + "CASE WHEN g % 250 = 0 THEN 'Partial' ELSE 'Completed' END, 'Incremental', 'test', "
            + "now() - g * interval '5 minutes', now() - g * interval '5 minutes' + interval '1 minute', "
            + "CASE WHEN g % 500 = 0 THEN NULL ELSE now() - g * interval '5 minutes' END "
            + "FROM generate_series(1, 5000) g");
    }

    private static void collect(JsonNode node, List<JsonNode> out) {
        out.add(node);
        for (JsonNode child : node.path("Plans")) collect(child, out);
    }
}
