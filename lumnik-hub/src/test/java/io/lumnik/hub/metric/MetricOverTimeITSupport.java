package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.TenantReads;
import io.quarkus.agroal.DataSource;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static io.lumnik.hub.metric.MaterializeOutcome.PUBLISHED;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2248: one sales table and its entity ({@code line_no, article, ordered_on date, quantite}), in {@code Europe/Paris},
 * for the {@code over_time} ITs. Each test adds its rows and applies its metric.
 */
abstract class MetricOverTimeITSupport {

    static final long TENANT = 1L;
    static final String TABLE = "t_metric2248";
    static final String ENTITY = "AcmeSales2248";
    static final String METRIC = "metric2248_series";

    static final String SALES = """
        kind: Entity
        name: AcmeSales2248
        scopes: [desk]
        match: [line_no]
        zone: Europe/Paris
        sources:
          - table: t_metric2248
            map: { line_no: line_no, article: article, ordered_on: ordered_on, quantite: quantite, ordered_at: ordered_at,
                   poids: poids }
        """;

    /** A weekly entry over {@code quantite}, four complete weeks. */
    static final String WEEKLY = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        over_time:
          demande: { of: quantite, period: { week: ordered_on }, horizon: 4 }""";

    /** The coverage the preset ITs read at: Wednesday 2026-11-25, so the last complete week starts on 2026-11-16. */
    static final String COVERAGE = "2026-11-25T10:00:00Z";
    /** The Wednesday of the first week of a {@code horizon: 12} window at {@link #COVERAGE}. */
    static final LocalDate FIRST_WEDNESDAY = LocalDate.parse("2026-09-02");

    private int weeklyLine;

    @Inject MetricViewCompiler compiler;
    @Inject MetricStore store;
    @Inject MetricMaterializer materializer;
    @Inject MetricRefreshStore refreshes;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    final MetricManifestParser parser = new MetricManifestParser();

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_acmesales2248", "line_no", "article", "ordered_on date",
            "quantite numeric", "ordered_at timestamptz", "poids double precision");
        entity(SALES);
    }

    @AfterEach
    void clean() {
        sql("DELETE FROM connector.connector WHERE name LIKE 'c2248_%'");   // cascades to its runs and registrations
        sql("DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:" + METRIC + "'");
        sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
        sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(METRIC));
        sql("DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        sql("DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_acmesales2248"));
        sql("DELETE FROM connector.entity_manifest WHERE name = 'acmesales2248'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
    }

    static String metric(String spec) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Weekly demand
              source:
                entity: %s
            """.formatted(METRIC, ENTITY) + spec.indent(2);
    }

    MetricApplyResult apply(String yaml) {
        return compiler.apply(parser.parse(yaml), yaml, null, TENANT);
    }

    void applied(String yaml) {
        assertThat(apply(yaml)).isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** Applied from the hub's own tenant, so shared, as {@code MetricAcrossIT} does. */
    void entity(String yaml) {
        entity(entities, yaml);
    }

    /** {@link #entity(String)}, for an IT of its own table and entity ({@code MetricDurationsIT}). */
    static void entity(EntityViewCompiler entities, String yaml) {
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    /** Sales of the tenant, each {@code line_no, article, ordered_on, quantite} as SQL literals. */
    void rows(String... values) {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, article, ordered_on, quantite) VALUES "
            + Stream.of(values).map(v -> "(" + TENANT + ", " + v + ")").collect(joining(", ")));
    }

    /**
     * {@code article}'s rows, one per week from {@link #FIRST_WEDNESDAY}, each its {@code quantite}; null: no row that
     * week.
     */
    void weekly(String article, Integer... values) {
        List<String> rows = new ArrayList<>();
        for (int w = 0; w < values.length; w++)
            if (values[w] != null)
                rows.add("'W" + (++weeklyLine) + "', '" + article + "', '" + FIRST_WEDNESDAY.plusWeeks(w) + "', "
                    + values[w]);
        rows(rows.toArray(String[]::new));
    }

    /** {@code columns} of {@code article}'s row of the compute view, read at {@link #COVERAGE} as a build reads it. */
    List<String> readAt(String columns, String article) {
        return readAt(COVERAGE, columns, article);
    }

    /** {@link #readAt(String, String)} at {@code coverage}. */
    List<String> readAt(String coverage, String columns, String article) {
        return Jdbc.transaction(adminDs, "MetricOverTimeITSupport.readAt", (Jdbc.TxFunction<List<String>>) c -> {
            TenantReads.name(c, TENANT);
            Jdbc.queryOne(c, "set", "SELECT set_config(?, ?, true)", ps -> {
                ps.setString(1, OverTimeSql.SETTING);
                ps.setString(2, coverage);
            }, rs -> rs.getString(1));
            return Jdbc.queryOne(c, "read", "SELECT " + columns + " FROM " + MetricCompiler.computeViewName(METRIC)
                + " WHERE article IS NOT DISTINCT FROM ?", ps -> ps.setString(1, article), MetricOverTimeITSupport::row)
                .orElseThrow();
        });
    }

    /** A live connector registered as a writer of {@code table}, one that queries its source; its id. */
    UUID writer(String name, String table) {
        return writer(name, table, "jdbc-generic");
    }

    /** A live connector of {@code type} registered as a writer of {@code table}; its id. */
    UUID writer(String name, String table, String type) {
        return writer(adminDs, name, table, type);
    }

    /** {@link #writer(String, String, String)}, for an IT of its own table. */
    static UUID writer(AgroalDataSource adminDs, String name, String table, String type) {
        UUID id = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, "
            + "sync_mode, skip_policy) VALUES ('" + id + "', 1, '" + name + "', '" + type + "', '{}'::jsonb, true, "
            + "ARRAY['desk'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        registers(adminDs, id, table);
        return id;
    }

    /** {@code writer} registered as a writer of {@code table} ({@code connector.<name>}) too. */
    void registers(UUID writer, String table) {
        registers(adminDs, writer, table);
    }

    static void registers(AgroalDataSource adminDs, UUID writer, String table) {
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (1, 'w2248:" + writer + ":" + table + "', 'connector', '" + table
            + "', '{}', '" + writer + "')");
    }

    /**
     * An endpoint of {@code connector} that wrote each of {@code wrote} ({@code connector.<name>}), as a run's write
     * records it (#2350); none: it wrote nothing yet, and counts for no table.
     */
    UUID endpoint(UUID connector, String name, String... wrote) {
        UUID id = UUID.randomUUID();
        sql("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('" + id
            + "', '" + connector + "', 1, '" + name + "', '/" + name + "', '{}'::jsonb)");
        for (String table : wrote) {
            sql("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) VALUES (1, '"
                + id + "', 'connector', '" + table + "')");
        }
        return id;
    }

    /** An endpoint from before #2350, whose tables V138 did not know: it counts for every table of its writer. */
    UUID endpointFromBefore(UUID connector, String name) {
        UUID id = endpoint(connector, name);
        sql("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id) VALUES (1, '" + id + "')");
        return id;
    }

    /**
     * A run of {@code connector} ({@code endpoint} null: of the connector itself) that attests its source at
     * {@code at}, the way a queried source's run attests its start.
     */
    void run(UUID connector, UUID endpoint, String status, Instant at) {
        run(connector, endpoint, status, at, at);
    }

    /** {@link #run}, started at {@code start}, ended a minute later, attesting {@code attested} (null: nothing). */
    void run(UUID connector, UUID endpoint, String status, Instant start, Instant attested) {
        run(adminDs, connector, endpoint, status, start, attested);
    }

    /** {@link #run(UUID, UUID, String, Instant, Instant)}, for an IT of its own table. */
    static void run(AgroalDataSource adminDs, UUID connector, UUID endpoint, String status, Instant start,
                    Instant attested) {
        Jdbc.update(adminDs, "MetricOverTimeITSupport.run", "INSERT INTO connector.connector_run (tenant_id, "
            + "connector_id, endpoint_id, status, sync_mode, triggered_by, started_at, ended_at, source_coverage_at) "
            + "VALUES (1, ?, ?, ?, 'Incremental', 'test', ?, ?, ?)", ps -> {
                ps.setObject(1, connector);
                ps.setObject(2, endpoint);
                ps.setString(3, status);
                ps.setTimestamp(4, Timestamp.from(start));
                ps.setTimestamp(5, Timestamp.from(start.plusSeconds(60)));
                ps.setTimestamp(6, attested == null ? null : Timestamp.from(attested));
            });
    }

    /** The metric's definition version, as its manifest holds it. */
    int version() {
        return version(adminDs, METRIC);
    }

    /** {@code metric}'s definition version, as its manifest holds it. */
    static int version(AgroalDataSource adminDs, String metric) {
        return Integer.parseInt(admin(adminDs, "SELECT definition_version FROM core.metric_manifest WHERE name = '"
            + metric + "'").getFirst().getFirst());
    }

    /** Whether the tenant owes the metric a build. */
    boolean pending() {
        return pending(adminDs, METRIC);
    }

    static boolean pending(AgroalDataSource adminDs, String metric) {
        return !admin(adminDs, "SELECT 1 FROM core.metric_refresh WHERE tenant_id = " + TENANT + " AND metric = '"
            + metric + "'").isEmpty();
    }

    /** The tenant's obligation to build the metric. */
    Due due() {
        return due(adminDs, METRIC);
    }

    /** The tenant's obligation to build {@code metric}. */
    static Due due(AgroalDataSource adminDs, String metric) {
        return Jdbc.queryOne(adminDs, "MetricOverTimeITSupport.due", "SELECT tenant_id, metric, request_seq, "
            + "definition_version, attempts FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, metric);
            }, rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    /**
     * An obligation (unless one is pending), then the build that answers it, at the coverage the runs attest: the
     * published generation's id.
     */
    long build() {
        return build(adminDs, refreshes, materializer, METRIC);
    }

    /** {@link #build()} of {@code metric}. */
    static long build(AgroalDataSource adminDs, MetricRefreshStore refreshes, MetricMaterializer materializer,
                      String metric) {
        if (!pending(adminDs, metric)) {
            int version = version(adminDs, metric);
            Jdbc.transaction(adminDs, "MetricOverTimeITSupport.request", c -> {
                refreshes.request(c, TENANT, metric, version, "run", null);
            });
        }
        assertThat(materializer.materialize(due(adminDs, metric))).isEqualTo(PUBLISHED);
        return Long.parseLong(admin(adminDs, "SELECT id::text FROM core.metric_generation WHERE tenant_id = " + TENANT
            + " AND metric = '" + metric + "' AND current").getFirst().getFirst());
    }

    List<List<String>> admin(String query) {
        return admin(adminDs, query);
    }

    static List<List<String>> admin(AgroalDataSource adminDs, String query) {
        return TenantReads.query(adminDs, TENANT, "MetricOverTimeITSupport.admin", query, ps -> {}, MetricOverTimeITSupport::row);
    }

    static List<String> row(ResultSet rs) throws Exception {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
        return row;
    }

    void sql(String s) {
        execSql(adminDs, s);
    }
}
