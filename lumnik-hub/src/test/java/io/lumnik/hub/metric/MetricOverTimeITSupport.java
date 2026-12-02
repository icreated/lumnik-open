package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.quarkus.agroal.DataSource;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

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

    @Inject MetricViewCompiler compiler;
    @Inject MetricStore store;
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
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    /** Sales of the tenant, each {@code line_no, article, ordered_on, quantite} as SQL literals. */
    void rows(String... values) {
        sql("INSERT INTO connector." + TABLE + " (tenant_id, line_no, article, ordered_on, quantite) VALUES "
            + Stream.of(values).map(v -> "(" + TENANT + ", " + v + ")").collect(joining(", ")));
    }

    /** A live connector registered as a writer of {@code table}, one that queries its source; its id. */
    UUID writer(String name, String table) {
        return writer(name, table, "jdbc-generic");
    }

    /** A live connector of {@code type} registered as a writer of {@code table}; its id. */
    UUID writer(String name, String table, String type) {
        UUID id = UUID.randomUUID();
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + id + "', 1, '" + name + "', '" + type + "', '{}'::jsonb, true, ARRAY['desk'], "
            + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        sql("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (1, 'w2248:" + id + "', 'connector', '" + table + "', '{}', '" + id + "')");
        return id;
    }

    UUID endpoint(UUID connector, String name) {
        UUID id = UUID.randomUUID();
        sql("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('" + id
            + "', '" + connector + "', 1, '" + name + "', '/" + name + "', '{}'::jsonb)");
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

    List<List<String>> admin(String query) {
        return Jdbc.query(adminDs, "MetricOverTimeITSupport.admin", query, ps -> {}, MetricOverTimeITSupport::row);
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
