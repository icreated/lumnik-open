package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MaterializeOutcome;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A materialised metric to export (#2242): a stock table, the entity over it, and the metric {@value #METRIC} of
 * scope {@value #SCOPE} — one point per supplier, article and warehouse, its stock summed. {@link #publish} builds and
 * publishes one generation and answers its id. Every name is this fixture's own; {@link #clean} drops them all.
 */
@ApplicationScoped
public class MetricExportFixture {

    public static final String TABLE = "t_exp2242_stock";
    public static final String ENTITY = "ExpStock2242";
    public static final String ENTITY_VIEW = "v_expstock2242";
    public static final String METRIC = "exp2242_coverage";
    public static final String SCOPE = "purchasing";

    @Inject MetricViewCompiler compiler;
    @Inject MetricMaterializer materializer;
    @Inject MetricRefreshStore refreshes;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** The tenant the metric is applied from: tenant 1's own, or the hub's shared one. */
    private long owner = 1L;

    /** The table, the entity, and the metric with these measures under {@code by: [supplier, article, warehouse]}. */
    public void create() throws Exception {
        create(1L, List.of(1L));
    }

    /** {@link #create}, the metric shared (applied from hubadmin), so tenants 1 and 2 each publish their own result. */
    public void createShared() throws Exception {
        create(DeploymentTenancy.HUBADMIN_TENANT, List.of(1L, 2L));
    }

    private void create(long owner, List<Long> tenants) throws Exception {
        clean();
        this.owner = owner;
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "line_no", "supplier", "article", "warehouse",
            "qty numeric");
        for (long tenant : tenants) RegisteredTables.register(adminDs, tenant, TABLE);
        String entity = """
            kind: Entity
            name: ExpStock2242
            scopes: [purchasing, sales]
            match: [line_no]
            sources:
              - table: t_exp2242_stock
                map: { line_no: line_no, supplier: supplier, article: article, warehouse: warehouse, qty: qty }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(entity), entity, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        applyMetric("stock: { sum: qty, unit: u }");
    }

    /** {@link #create}, with the metric live (no {@code materialize}). */
    public void createLive() throws Exception {
        create();
        applyMetric(false, "stock: { sum: qty, unit: u }");
    }

    /** (Re-)applies the metric with {@code measures}, one per line of YAML under {@code measures:}. */
    public void applyMetric(String... measures) {
        applyMetric(true, measures);
    }

    public void applyMetric(boolean materialize, String... measures) {
        applyMetricAs(materialize, SCOPE, measures);
    }

    /** The metric re-applied in {@code scope} (#2243: a scope re-checked when a delivery is reserved or taken). */
    public void applyMetricInScope(String scope, String... measures) {
        applyMetricAs(true, scope, measures);
    }

    private void applyMetricAs(boolean materialize, String scope, String... measures) {
        StringBuilder yaml = new StringBuilder("""
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: exp2242_coverage
            spec:
              scope: purchasing
              title: Coverage
              source:
                entity: ExpStock2242
              materialize: true
              by: [supplier, article, warehouse]
              measures:
            """);
        for (String m : measures) yaml.append("    ").append(m).append('\n');
        String scoped = yaml.toString().replace("  scope: purchasing\n", "  scope: " + scope + "\n");
        String text = materialize ? scoped : scoped.replace("  materialize: true\n", "");
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(text), text, null, owner))
            .isInstanceOf(MetricViewCompiler.MetricApplyResult.Applied.class);
    }

    /** Rows of the stock table, each {@code (line_no, supplier, article, warehouse, qty)} as SQL values. */
    public void rows(long tenant, String... values) {
        for (String v : values)
            execSql(adminDs, "INSERT INTO connector." + TABLE + " (tenant_id, line_no, supplier, article, warehouse, qty) "
                + "VALUES (" + tenant + ", " + v.substring(1));
    }

    /** Builds and publishes a generation for {@code tenant}; its id. */
    public long publish(long tenant) {
        int version = version();
        try (Connection c = adminDs.getConnection()) {
            refreshes.request(c, tenant, METRIC, version, "run", null);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        MetricRefreshStore.Due due = Jdbc.queryOne(adminDs, "MetricExportFixture.due", "SELECT tenant_id, metric, "
            + "request_seq, definition_version, attempts FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, METRIC);
            }, rs -> new MetricRefreshStore.Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4),
                rs.getInt(5))).orElseThrow();
        assertThat(materializer.materialize(due)).isEqualTo(MaterializeOutcome.PUBLISHED);
        return current(tenant);
    }

    /** The current generation's id for {@code tenant}. */
    public long current(long tenant) {
        return Jdbc.queryOne(adminDs, "MetricExportFixture.current", "SELECT id FROM core.metric_generation "
            + "WHERE tenant_id = ? AND metric = ? AND current", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, METRIC);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    /** A purge's withdrawal: the tenant's result goes, with no event. */
    public void withdraw(long tenant) {
        Jdbc.transaction(adminDs, "MetricExportFixture.withdraw", c -> {
            refreshes.withdraw(c, tenant, METRIC, version(), "purge");
        });
    }

    /** The metric gone, as a delete leaves it: its manifest (its generations cascade) and its views. */
    public void dropMetric() {
        execSql(adminDs, "DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
        execSql(adminDs, "DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(METRIC));
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        execSql(adminDs, "DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
    }

    public int version() {
        return Jdbc.queryOne(adminDs, "MetricExportFixture.version", "SELECT definition_version FROM "
            + "core.metric_manifest WHERE name = ?", ps -> ps.setString(1, METRIC), rs -> rs.getInt(1)).orElseThrow();
    }

    public void clean() {
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND source = 'metric:"
            + METRIC + "'");
        execSql(adminDs, "DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
        execSql(adminDs, "DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(METRIC));
        execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
        execSql(adminDs, "DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        execSql(adminDs, "DROP VIEW IF EXISTS connector." + ENTITY_VIEW);
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY.toLowerCase() + "'");
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '"
            + TABLE + "'");
        for (String t : List.of("export_obligation", "export_run", "export_manifest"))
            execSql(adminDs, "DELETE FROM connector." + t + " WHERE " + (t.equals("export_manifest") ? "name" : "export_name")
                + " LIKE 'exp2242-%'");
    }
}
