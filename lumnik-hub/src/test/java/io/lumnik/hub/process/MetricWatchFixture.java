package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MaterializeOutcome;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.ProcessManifestStore.Watching;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.lumnik.hub.process.watch.WatchTransition.Action;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.EventItSupport;
import io.lumnik.hub.testsupport.RegisteredTables;

import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2212: a real materialised metric over a real Entity, each generation built and published by the materializer from
 * rows landed by hand, and Processes watching it. A test bean, shared by the ITs of the evaluator, the consumer and the
 * doors.
 */
@ApplicationScoped
public class MetricWatchFixture {

    static final String TABLE = "t_watch2212";
    static final String ENTITY = "AcmeWatch2212";
    static final String ENTITY_VIEW = "v_acmewatch2212";
    static final String METRIC = "watch2212";
    /** A second metric over the same rows: one a Process may be applied on again. */
    static final String OTHER_METRIC = "watch2212other";
    static final String PROCESS = "low-stock";
    static final String STOCK = "stock: { sum: stock, unit: u }";

    /** Reads a decision as a webhook does: every number as written, so 8.00 keeps its decimals. */
    private static final ObjectMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .build();

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler compiler;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject ProcessManifestStore store;
    @Inject MetricProcessFit fit;
    @Inject MetricWatchEvaluator evaluator;

    /** The table, the Entity over it (shared from the hub), and the metric {@code stock} by {@code code}. */
    void setUp() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "code", "stock numeric", "qty numeric", "seen date", "at timestamptz");
        RegisteredTables.register(adminDs, 2L, TABLE);
        applyEntity("{ code: code, stock: stock, qty: qty }");
        applyMetric(metric(STOCK));
    }

    void clean() {
        sql("DELETE FROM core.process_manifest WHERE name LIKE '" + PROCESS + "%'");   // cascades to the watches
        sql("DELETE FROM core.event_dead_letter WHERE target_key LIKE 'process:" + PROCESS + "%'");
        for (String metric : List.of(METRIC, OTHER_METRIC)) {
            sql("DELETE FROM core.event_outbox WHERE source LIKE 'process:" + PROCESS + "%' OR source = 'metric:" + metric
                + "'");
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(metric));
            sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(metric));
            sql("DELETE FROM core.metric_manifest WHERE name = '" + metric + "'");   // cascades
            sql("DELETE FROM core.metric_definition WHERE name = '" + metric + "'");
        }
        sql("DROP VIEW IF EXISTS connector." + ENTITY_VIEW);
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY.toLowerCase() + "'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
    }

    void applyEntity(String map) {
        applyEntity(map, "UTC");
    }

    void applyEntity(String map, String zone) {
        String yaml = """
            kind: Entity
            name: AcmeWatch2212
            scopes: [supply]
            match: [code]
            zone: %s
            sources:
              - table: t_watch2212
                map: %s
            """.formatted(zone, map);
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
    }

    static String metric(String measures) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: watch2212
            spec:
              scope: supply
              title: Stock
              source:
                entity: AcmeWatch2212
              materialize: true
              by: [code]
              measures:
                %s
            """.formatted(measures);
    }

    /** Shared from the hub, so every tenant reads it, each with its own generations. */
    void applyMetric(String yaml) {
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(MetricApplyResult.Applied.class);
    }

    static String process(String name, String condition) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata:
              name: %s
            spec:
              scope: supply
              on: { event: metric.published, metric: watch2212 }
              when: [ "%s" ]
              emit: { type: decision.low-stock, message: "{code}: {stock}" }
            """.formatted(name, condition);
    }

    void declare(long tenant, String name, String condition) {
        String yaml = process(name, condition);
        store.upsert(tenant, new ProcessManifestParser().parse(yaml), yaml, null);
    }

    UUID id(long tenant, String name) {
        return Jdbc.transaction(adminDs, "MetricWatchFixture.id", c -> {
            return store.idOf(c, tenant, name);
        });
    }

    Watching watching(long tenant, String name) {
        UUID id = id(tenant, name);
        return Jdbc.transaction(adminDs, "MetricWatchFixture.watching", c -> {
            return store.findWatching(c, tenant, id).orElseThrow();
        });
    }

    /** The door's baseline: the Process declared (or declared again) with {@code condition}, then reset. */
    boolean apply(long tenant, String name, String condition, String cause) {
        declare(tenant, name, condition);
        UUID id = id(tenant, name);
        return Jdbc.transaction(adminDs, "MetricWatchFixture.apply", c -> {
            Watching w = store.findWatching(c, tenant, id).orElseThrow();
            return evaluator.reset(c, tenant, w, (Fits) fit.check(c, tenant, w.process()), cause);
        });
    }

    Action evaluate(long tenant, String name) {
        return evaluator.evaluate(tenant, id(tenant, name));
    }

    /** {@link #evaluate}, its changes written {@code chunk} at a time. */
    Action evaluate(long tenant, String name, int chunk) {
        return evaluator.evaluate(tenant, id(tenant, name), chunk);
    }

    /** The tenant's rows replaced by {@code code=stock} pairs ({@code null} is a null stock), then one generation. */
    long publish(long tenant, String... pairs) {
        sql("DELETE FROM connector." + TABLE + " WHERE tenant_id = " + tenant);
        for (String pair : pairs) {
            String[] kv = pair.split("=");
            sql("INSERT INTO connector." + TABLE + " (tenant_id, code, stock) VALUES (" + tenant + ", '" + kv[0] + "', "
                + kv[1] + ")");
        }
        return build(tenant);
    }

    /** One build and publish of the tenant's current rows: the generation's id. */
    long build(long tenant) {
        return build(tenant, METRIC);
    }

    /** {@link #build(long)}, of another metric over the same rows. */
    long build(long tenant, String metric) {
        int version = (int) scalar("SELECT definition_version FROM core.metric_manifest WHERE name = '" + metric + "'");
        Jdbc.transaction(adminDs, "MetricWatchFixture.request", c -> {
            refreshes.request(c, tenant, metric, version, "run", null);
        });
        Due due = Jdbc.queryOne(adminDs, "MetricWatchFixture.due", "SELECT tenant_id, metric, request_seq, "
            + "definition_version, attempts FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
        assertThat(materializer.materialize(due)).isEqualTo(MaterializeOutcome.PUBLISHED);
        return scalar("SELECT id FROM core.metric_generation WHERE tenant_id = " + tenant + " AND metric = '" + metric
            + "' AND current");
    }

    int version() {
        return (int) scalar("SELECT definition_version FROM core.metric_manifest WHERE name = '" + METRIC + "'");
    }

    record Decision(String entity, String entityKey, String dedupKey, JsonNode payload) {}

    private record Stamp(Instant asOf, Instant computedAt) {}

    /**
     * The evidence of an entry of A into {@code stock < 15} (#2213, spec §11): the generation it was read from, as its row
     * stands, the value read with its unit and definition, the margin, and the generation A was last definitely outside.
     */
    void assertEvidence(Decision d, long generation, long enteredSince, String value, String distance) {
        JsonNode ev = d.payload().path("evidence");
        JsonNode m = ev.path("metric");
        assertThat(m.path("name").asText()).isEqualTo(METRIC);
        assertThat(m.path("title").asText()).isEqualTo("Stock");
        assertThat(m.path("definition_version").asInt()).isEqualTo(version());
        assertThat(m.path("generation").asLong()).isEqualTo(generation);
        assertThat(m.path("by").toString()).as("the group's keys, stored and read back (#2225)").isEqualTo("[\"code\"]");
        Stamp stamp = Jdbc.queryOne(adminDs, "MetricWatchFixture.stamp",
            "SELECT as_of, computed_at FROM core.metric_generation WHERE id = ?", ps -> ps.setLong(1, generation),
            rs -> new Stamp(Jdbc.instant(rs, 1), Jdbc.instant(rs, 2))).orElseThrow();
        if (stamp.asOf() == null) assertThat(m.path("as_of").isNull()).as("no as_of: a JSON null").isTrue();
        else assertThat(Instant.parse(m.path("as_of").asText())).isEqualTo(stamp.asOf());
        assertThat(Instant.parse(m.path("computed_at").asText())).isEqualTo(stamp.computedAt());
        assertThat(ev.path("subject").toString()).isEqualTo("{\"code\":\"A\"}");
        assertThat(ev.path("condition").toString()).isEqualTo("[\"stock < 15\"]");
        JsonNode read = ev.path("values");
        assertThat(read.size()).isEqualTo(1);
        assertThat(read.get(0).path("column").asText()).isEqualTo("stock");
        assertThat(read.get(0).path("value").asText()).isEqualTo(value);
        assertThat(read.get(0).path("unit").asText()).isEqualTo("u");
        assertThat(read.get(0).path("definition").asText()).startsWith("sum(stock)");
        assertThat(ev.path("margin").path("distance_inside").asText()).isEqualTo(distance);
        assertThat(ev.path("entered_since").path("last_outside_generation").asLong()).isEqualTo(enteredSince);
        assertThat(ev.path("disputed").asLong()).isZero();
        assertThat(ev.path("scope").asText()).isEqualTo("supply");
    }

    List<Decision> decisions(long tenant, String name) {
        return Jdbc.query(adminDs, "MetricWatchFixture.decisions", "SELECT entity, entity_key, dedup_key, "
            + "payload::text FROM core.event_outbox WHERE tenant_id = ? AND source = ? ORDER BY id", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, "process:" + name);
            }, rs -> new Decision(rs.getString(1), rs.getString(2), rs.getString(3), JSON.readTree(rs.getString(4))));
    }

    Watch watch(long tenant, String name) {
        UUID id = id(tenant, name);
        return Jdbc.transaction(adminDs, "MetricWatchFixture.watch", c -> {
            return ProcessWatchStore.lock(c, tenant, id).orElseThrow();
        });
    }

    Map<String, Row> rows(long tenant, String name) {
        UUID id = id(tenant, name);
        return Jdbc.transaction(adminDs, "MetricWatchFixture.rows", c -> {
            return ProcessWatchStore.rows(c, tenant, id);
        });
    }

    void sql(String s) {
        execSql(adminDs, s);
    }

    long scalar(String sql) {
        return EventItSupport.scalar(adminDs, sql);
    }
}
