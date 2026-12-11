package io.lumnik.hub.connector.delivery;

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
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2374: a decision's last file reads the runs that attest, Completed and Partial
 * ({@link DeliveryObservationStore#lastFile}), one probe per status: a status list matches neither partial index's
 * predicate, and the newest file would read every run of the endpoint, which connector_run never purges. Each probe
 * stops at its own index — V120's, V137's.
 *
 * <p>Planned as {@code DataAsOfPlanIT} plans {@code AS_OF}: as lumnik_admin, the real SQL and parameters, over a run
 * history analysed in a transaction rolled back, with {@code enable_seqscan = off}.
 */
@QuarkusTest
class DeliveryLastFilePlanIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Test
    void a_decisions_last_file_reads_the_head_of_each_status_index() throws Exception {
        UUID connector = UUID.randomUUID();
        UUID endpoint = UUID.randomUUID();
        List<String> indexes = new ArrayList<>();
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement();
                 PreparedStatement ps = c.prepareStatement("EXPLAIN (FORMAT JSON) "
                     + lastFileSql(connector, endpoint, st))) {
                for (int i = 0; i < 2; i++) {
                    ps.setObject(4 * i + 1, endpoint);
                    ps.setTimestamp(4 * i + 2, Timestamp.from(Instant.now()));
                    ps.setObject(4 * i + 3, UUID.randomUUID());
                    ps.setTimestamp(4 * i + 4, Timestamp.from(Instant.now()));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    collect(MAPPER.readTree(rs.getString(1)).get(0).path("Plan"), indexes);
                }
            } finally {
                c.rollback();
                c.setAutoCommit(true);
                try (Statement st = c.createStatement()) {
                    st.execute("ANALYZE connector.connector_run");
                }
            }
        }
        assertThat(indexes).contains("idx_run_endpoint_last_file", "idx_run_endpoint_partial_file");
    }

    /**
     * An endpoint of tenant 1 with a run every five minutes for a fortnight and more, one in 250 Partial, half of those
     * attesting; then the SQL as the store runs it.
     */
    private static String lastFileSql(UUID connector, UUID endpoint, Statement st) throws Exception {
        st.execute("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + connector + "', 1, 'plan2374-" + connector + "', 'csv-file', '{}'::jsonb, "
            + "true, ARRAY['desk'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        st.execute("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
            + "VALUES ('" + endpoint + "', '" + connector + "', 1, 'plan', '/plan', '{}'::jsonb)");
        st.execute("INSERT INTO connector.connector_run (tenant_id, connector_id, endpoint_id, status, sync_mode, "
            + "triggered_by, started_at, ended_at, source_coverage_at) SELECT 1, '" + connector + "', '" + endpoint
            + "', CASE WHEN g % 250 = 0 THEN 'Partial' ELSE 'Completed' END, 'Incremental', 'test', "
            + "now() - g * interval '5 minutes', now() - g * interval '5 minutes' + interval '1 minute', "
            + "CASE WHEN g % 500 = 0 THEN NULL ELSE now() - g * interval '5 minutes' END "
            + "FROM generate_series(1, 5000) g");
        st.execute("ALTER TABLE connector.connector_run ALTER COLUMN endpoint_id SET (n_distinct = 10)");
        st.execute("ANALYZE connector.connector_run");
        st.execute("SET LOCAL enable_seqscan = off");
        return DeliveryObservationStore.LAST_FILE_SQL;
    }

    private static void collect(JsonNode node, List<String> out) {
        if (node.has("Index Name")) out.add(node.path("Index Name").asText());
        for (JsonNode child : node.path("Plans")) collect(child, out);
    }
}
