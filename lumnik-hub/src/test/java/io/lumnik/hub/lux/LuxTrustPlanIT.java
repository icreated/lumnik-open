package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.metric.MetricCoverage;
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
 * #2441: every read of the dead letters in a Lux answer is one stream's probe, stopped at the first row, at the head of
 * V144's index — over an endpoint with a pending backlog, a sibling with a resolved one, and a writer whose runs carry
 * no endpoint with its own. Planned as lumnik_admin, the role Lux reads as, with the real SQL and its real parameters,
 * the history analysed, in a transaction rolled back; {@code enable_seqscan = off} takes away the scan a test-sized
 * table rightly gets.
 */
@QuarkusTest
class LuxTrustPlanIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TABLE = "t_plan2441";

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Test
    void eachStreamAsksTheHeadOfItsPendingRows() throws Exception {
        List<JsonNode> plan = plan();
        List<JsonNode> letters = plan.stream().filter(LuxTrustPlanIT::readsLetters).toList();
        List<JsonNode> heads = plan.stream().filter(n -> "Limit".equals(n.path("Node Type").asText()))
            .map(n -> n.path("Plans").path(0)).filter(LuxTrustPlanIT::readsLetters).toList();
        assertThat(heads).as("every read of the dead letters stops at the head of one stream's pending rows: %s",
                plan.get(0))
            .isNotEmpty().hasSameSizeAs(letters)
            .allMatch(n -> "idx_dlq_stream_pending".equals(n.path("Index Name").asText())
                && n.path("Index Cond").asText().contains("endpoint_id"));
    }

    /**
     * #2442: whether rows read under a guessed encoding remain is the stream's newest run that says what it left its
     * content as, one probe at the head of V146's index — by endpoint, or by connector over the runs that carry none.
     */
    @Test
    void eachStreamAsksTheHeadOfItsMarkedRuns() throws Exception {
        List<JsonNode> plan = plan();
        List<String> heads = plan.stream().filter(n -> "Limit".equals(n.path("Node Type").asText()))
            .map(n -> n.path("Plans").path(0).path("Index Name").asText()).toList();
        assertThat(heads).as("%s", plan.get(0)).contains("idx_run_endpoint_encoding", "idx_run_writer_encoding");
    }

    private static boolean readsLetters(JsonNode node) {
        return "connector_dead_letter".equals(node.path("Relation Name").asText());
    }

    /** Every node of {@code EXPLAIN (FORMAT JSON)} over {@link LuxTrustReader#SQL}, over a dead-letter history. */
    private List<JsonNode> plan() throws Exception {
        UUID connector = UUID.randomUUID();
        UUID bare = UUID.randomUUID();
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement();
                 PreparedStatement ps = c.prepareStatement("EXPLAIN (FORMAT JSON) " + LuxTrustReader.SQL)) {
                writer(st, connector);
                UUID quiet = endpoint(st, connector, "quiet");
                UUID broken = endpoint(st, connector, "broken");
                letters(st, connector, quiet, true);    // its history: every row discarded long ago
                letters(st, connector, broken, false);  // a broken mapping: every row of its runs waits
                writer(st, bare);                       // its runs carry no endpoint
                letters(st, bare, null, false);
                marked(st, bare, null);
                marked(st, connector, quiet);
                st.execute("ANALYZE connector.connector_dead_letter, connector.connector_run");
                st.execute("SET LOCAL enable_seqscan = off");
                // bound as LuxTrustReader binds it: the streams (V147), then the tenant of the connectors
                ps.setLong(MetricCoverage.bindStreams(ps, 1, List.of("connector." + TABLE), 1L), 1L);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    List<JsonNode> nodes = new ArrayList<>();
                    collect(MAPPER.readTree(rs.getString(1)).get(0).path("Plan"), nodes);
                    return nodes;
                }
            } finally {
                c.rollback();
                // ANALYZE wrote the tables' sizes in place, which no rollback undoes: read them again from what they hold
                c.setAutoCommit(true);
                try (Statement st = c.createStatement()) {
                    st.execute("ANALYZE connector.connector_dead_letter, connector.connector_run");
                }
            }
        }
    }

    /** A connector of tenant 1 registered as a writer of the table. */
    private static void writer(Statement st, UUID connector) throws SQLException {
        st.execute("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + connector + "', 1, 'plan2441-" + connector + "', 'jdbc-generic', '{}'::jsonb, "
            + "true, ARRAY['desk'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        st.execute("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (1, 'plan2441', 'connector', '" + TABLE + "', '{}'::jsonb, '"
            + connector + "')");
    }

    /** An endpoint of {@code connector} that wrote the table (#2350): its id. */
    private static UUID endpoint(Statement st, UUID connector, String name) throws SQLException {
        UUID id = UUID.randomUUID();
        st.execute("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
            + "VALUES ('" + id + "', '" + connector + "', 1, '" + name + "', '/" + name + "', '{}'::jsonb)");
        st.execute("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) "
            + "VALUES (1, '" + id + "', 'connector', '" + TABLE + "')");
        return id;
    }

    /** Twenty thousand rows of the stream dead-lettered, as the capture writes them: waiting, or {@code discarded}. */
    private static void letters(Statement st, UUID connector, UUID endpoint, boolean discarded) throws SQLException {
        st.execute("INSERT INTO connector.connector_dead_letter (tenant_id, connector_id, endpoint_id, payload, "
            + "skip_reason, resolution, resolved_at, captured_at) SELECT 1, '" + connector + "', "
            + (endpoint == null ? "NULL" : "'" + endpoint + "'") + "::uuid, '{}'::jsonb, 'MappingFailed', "
            + (discarded ? "'DISCARDED', now()" : "NULL, NULL") + ", now() - g * interval '1 second' "
            + "FROM generate_series(1, 20000) g");
    }

    /**
     * Five thousand runs, one in ten marked, of {@code endpoint} or, null, carrying none: with no such history, the
     * indexes cost the same and the plan followed the statistics the other tests left.
     */
    private static void marked(Statement st, UUID connector, UUID endpoint) throws SQLException {
        st.execute("INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, sync_mode, "
            + "triggered_by, started_at, ended_at, content_encoding) SELECT gen_random_uuid(), 1, '" + connector + "', "
            + (endpoint == null ? "NULL" : "'" + endpoint + "'") + "::uuid, 'Completed', 'Incremental', 'test', "
            + "now() - g * interval '1 minute', now() - g * interval '1 minute', CASE WHEN g % 10 = 0 THEN 'declared' END "
            + "FROM generate_series(1, 5000) g");
    }

    private static void collect(JsonNode node, List<JsonNode> out) {
        out.add(node);
        for (JsonNode child : node.path("Plans")) collect(child, out);
    }
}
