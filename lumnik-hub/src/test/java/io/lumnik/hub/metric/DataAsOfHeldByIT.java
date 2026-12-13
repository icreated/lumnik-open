package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.HeldBy.Seen;
import io.lumnik.hub.metric.HeldBy.Stream;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2400: the source that holds a « data as of » is decided where the date is, in the same probe
 * ({@link MetricWatermark#dateOf}): the stream whose instant is the oldest. A tie goes to the first by connector name,
 * then by endpoint name. The date itself is the rule of #2343, unchanged.
 */
@QuarkusTest
class DataAsOfHeldByIT {

    private static final long TENANT = 1L;
    /** A reference list sent once, at the start of the season. */
    private static final UUID REFERENCE = UUID.fromString("24000000-0000-0000-0000-0000000000a1");
    /** Purchase lines sent every week. */
    private static final UUID LINES = UUID.fromString("24000000-0000-0000-0000-0000000000a2");
    /** One connector, two endpoints writing one table. */
    private static final UUID SPLIT = UUID.fromString("24000000-0000-0000-0000-0000000000a3");
    private static final String REF_TABLE = "t_hb2400_ref";
    private static final String LINES_TABLE = "t_hb2400_lines";
    private static final String SPLIT_TABLE = "t_hb2400_split";
    private static final List<String> BOTH = List.of("connector." + REF_TABLE, "connector." + LINES_TABLE);

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void aReferenceListAndPurchaseLines() {
        clean();
        // the names order a tie the other way round from the ids: the rule is the name's
        connector(REFERENCE, "hb2400-b-reference");
        connector(LINES, "hb2400-a-lines");
        connector(SPLIT, "hb2400-c-split");
        writes(REFERENCE, "list", REF_TABLE);
        writes(LINES, "weekly", LINES_TABLE);
        writes(SPLIT, "zeta", SPLIT_TABLE);
        writes(SPLIT, "alpha", SPLIT_TABLE);
    }

    @AfterEach
    void clean() {
        for (UUID id : List.of(REFERENCE, LINES, SPLIT)) {
            sql("DELETE FROM connector.connector_run WHERE connector_id = '" + id + "'");
            sql("DELETE FROM connector.dynamic_table WHERE connector_id = '" + id + "'");
            sql("DELETE FROM connector.connector WHERE id = '" + id + "'");   // its endpoints and their tables with it
        }
    }

    @Test
    void theOldestSourceHoldsTheDate() throws Exception {
        attests(REFERENCE, "list", "2026-02-27T07:00:00Z");
        attests(LINES, "weekly", "2026-04-20T07:00:00Z");

        Dated dated = dated(BOTH);
        assertThat(dated.at()).isEqualTo(Instant.parse("2026-02-27T07:00:00Z"));
        assertThat(dated.heldBy()).isEqualTo(new Stream(REFERENCE, endpoint(REFERENCE, "list"),
            new Seen("hb2400-b-reference", "list", List.of("desk"))));
    }

    @Test
    void aTieGoesToTheFirstConnectorByName() throws Exception {
        attests(REFERENCE, "list", "2026-02-27T07:00:00Z");
        attests(LINES, "weekly", "2026-02-27T07:00:00Z");

        assertThat(dated(BOTH).heldBy()).isEqualTo(new Stream(LINES, endpoint(LINES, "weekly"),
            new Seen("hb2400-a-lines", "weekly", List.of("desk"))));
    }

    @Test
    void aTieWithinOneConnectorGoesToTheFirstEndpointByName() throws Exception {
        attests(SPLIT, "zeta", "2026-03-01T07:00:00Z");
        attests(SPLIT, "alpha", "2026-03-01T07:00:00Z");

        assertThat(((Stream) dated(List.of("connector." + SPLIT_TABLE)).heldBy()).endpoint())
            .isEqualTo(endpoint(SPLIT, "alpha"));
    }

    @Test
    void aStreamThatAttestsNothingLeavesNeitherDateNorSource() throws Exception {
        attests(LINES, "weekly", "2026-04-20T07:00:00Z");

        assertThat(dated(BOTH)).isNull();
    }

    private Dated dated(List<String> tables) throws Exception {
        try (Connection c = adminDs.getConnection()) {
            return MetricWatermark.dateOf(c, TENANT, tables, List.of()).orElse(null);
        }
    }

    private UUID endpoint(UUID connector, String name) {
        return Jdbc.queryOne(adminDs, "DataAsOfHeldByIT.endpoint", "SELECT id FROM connector.connector_endpoint WHERE "
            + "connector_id = ? AND name = ?", ps -> {
                ps.setObject(1, connector);
                ps.setString(2, name);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private void connector(UUID id, String name) {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + id + "', " + TENANT + ", '" + name + "', 'csv-file', '{}'::jsonb, true, "
            + "ARRAY['desk'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
    }

    /** {@code connector} registered as the table's writer, through an endpoint named {@code endpoint} that wrote it. */
    private void writes(UUID connector, String endpoint, String table) {
        sql("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (" + TENANT + ", '" + table + "', 'connector', '" + table + "', '{}'::jsonb, '"
            + connector + "') ON CONFLICT DO NOTHING");
        sql("INSERT INTO connector.connector_endpoint (connector_id, tenant_id, name, path, config) VALUES ('"
            + connector + "', " + TENANT + ", '" + endpoint + "', '/" + endpoint + "', '{}'::jsonb)");
        sql("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) SELECT "
            + TENANT + ", id, 'connector', '" + table + "' FROM connector.connector_endpoint WHERE connector_id = '"
            + connector + "' AND name = '" + endpoint + "'");
    }

    /** A Completed run of the endpoint that read a file written at {@code at}. */
    private void attests(UUID connector, String endpoint, String at) {
        sql("INSERT INTO connector.connector_run (tenant_id, connector_id, endpoint_id, status, sync_mode, "
            + "triggered_by, started_at, ended_at, source_coverage_at) SELECT " + TENANT + ", '" + connector
            + "', id, 'Completed', 'Incremental', 'test', '" + at + "', '" + at + "'::timestamptz + interval '1 minute', '"
            + at + "' FROM connector.connector_endpoint WHERE connector_id = '" + connector + "' AND name = '"
            + endpoint + "'");
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
