package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.error.Throwables;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricDelete;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.testsupport.ConnectionGate;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TenantReads;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #1600 (design: docs/superpowers/specs/2026-10-27-widen-under-view-design.md). A whole-number column is {@code bigint}
 * (#497) and widens on its first fractional value; a view over the column made Postgres refuse the {@code ALTER … TYPE},
 * and the source stopped landing rows. Entity views are rebuilt around the widening from their stored manifests; any
 * other view refuses it by name, before any DDL. A metric's view over an entity's is the hub's too (#2150): dropped
 * with the entity views and compiled again after them.
 */
@QuarkusTest
class WidenUnderViewIT {

    @Inject DynamicTableWriter writer;
    @Inject EntityViewCompiler compiler;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject MetricViewCompiler metrics;
    @Inject MetricStore metricStore;

    @AfterEach
    void seams() {
        compiler.afterWalk(c -> {});
        compiler.afterDrops(c -> {});
    }

    private void writeChunk(String table, String hash, Map<String, Object> row) {
        writeChunk(1L, table, hash, row);
    }

    /** One chunk, one row, committed — the production shape the writer expects; rolled back when it fails. */
    private void writeChunk(long tenant, String table, String hash, Map<String, Object> row) {
        MappingTarget.Table spec = new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP,
            List.of());
        Map<String, Object> sys = Map.of(
            "_row_hash", hash, "_tenant", tenant, "_mapping", table,
            "_run_id", UUID.randomUUID(), "_mapping_version", 1, "_source", "test");
        TenantContext.runAsSystem(() -> {
            try {
                utx.begin();
                writer.write(spec, List.of(row), List.of(sys), tenant);
                utx.commit();
            } catch (Exception e) {
                try {
                    if (utx.getStatus() != Status.STATUS_NO_TRANSACTION) utx.rollback();
                } catch (Exception _) {
                    // the failure that matters is the write's
                }
                throw e instanceof RuntimeException r ? r : new RuntimeException(e);
            }
        });
    }

    private void sql(String s) throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(s);
        }
    }

    private String one(String query) throws Exception {
        try (Connection c = TenantReads.connection(adminDs, 1); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(query)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    /** {@code bigint}, {@code numeric}, {@code numeric(18,4)} — the type as Postgres formats it, null when absent. */
    private String type(String relation, String column) throws Exception {
        return one("SELECT format_type(a.atttypid, a.atttypmod) FROM pg_attribute a "
            + "WHERE a.attrelid = to_regclass('connector." + relation + "') AND a.attname = '" + column + "'");
    }

    private void applyEntity(String yaml) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(yaml).post("/api/entities/apply").then().statusCode(200);
    }

    private static String entity(String name, String table, String map) {
        return "kind: Entity\nname: " + name + "\nmatch: [no]\nscopes: [widen]\nsources:\n"
            + "  - table: " + table + "\n    map: { " + map + " }\n";
    }

    private String viewDef(String view) throws Exception {
        return one("SELECT pg_get_viewdef('connector." + view + "'::regclass, true)");
    }

    /** 1: the view comes back compiled from the widened source, exactly as an apply compiles it. */
    @Test
    void an_entity_over_the_column_is_rebuilt_as_an_apply_would_compile_it() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_entity_" + n, name = "WidenOrder" + n, view = "v_widenorder" + n;
        writeChunk(table, "w1", Map.of("no", "A1", "qty", 1000));
        applyEntity(entity(name, table, "no: no, qty: qty"));

        writeChunk(table, "w2", Map.of("no", "A2", "qty", 748.5d));

        assertThat(type(table, "qty")).isEqualTo("numeric");
        String rebuilt = viewDef(view);
        applyEntity(entity(name, table, "no: no, qty: qty"));
        assertThat(rebuilt).as("the rebuilt view is the one an apply compiles").isEqualTo(viewDef(view));
        assertThat(one("SELECT qty::text FROM connector." + view + " WHERE no = 'A1'")).isEqualTo("1000");
        assertThat(new BigDecimal(one("SELECT qty::text FROM connector." + view + " WHERE no = 'A2'")))
            .isEqualByComparingTo("748.5");
    }

    /** 2: the stored manifest is the one compiled, not this instance's cached copy (another replica's apply). */
    @Test
    void the_stored_manifest_is_compiled_not_a_cached_copy() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_stale_" + n, name = "WidenStale" + n, view = "v_widenstale" + n;
        writeChunk(table, "s1", Map.of("no", "S1", "qty", 1000, "note", "kept"));
        applyEntity(entity(name, table, "no: no, qty: qty"));
        sql("UPDATE connector.entity_manifest SET yaml_text = '" + entity(name, table, "no: no, qty: qty, note: note")
            + "' WHERE name = '" + name.toLowerCase() + "'");

        writeChunk(table, "s2", Map.of("no", "S2", "qty", 2.5d, "note", "new"));

        assertThat(type(view, "note")).as("the stored definition's column").isNotNull();
    }

    /** 3: an entity deleted while the widening waits for its lock is not brought back as an orphan view. */
    @Test
    void an_entity_deleted_meanwhile_leaves_no_orphan_view() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_deleted_" + n, name = "WidenDeleted" + n, view = "v_widendeleted" + n;
        writeChunk(table, "d1", Map.of("no", "D1", "qty", 1000));
        applyEntity(entity(name, table, "no: no, qty: qty"));
        compiler.afterWalk(c -> compiler.delete(1L, name, null));

        writeChunk(table, "d2", Map.of("no", "D2", "qty", 1.5d));

        assertThat(type(table, "qty")).isEqualTo("numeric");
        assertThat(one("SELECT to_regclass('connector." + view + "')::text")).as("no orphan").isNull();
    }

    /** 4: another tenant's first chunk widens in the evolve step, never inside the creation transaction. */
    @Test
    void another_tenants_first_chunk_widens_after_its_creation_transaction() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_create_" + n, view = "v_widencreate" + n;
        writeChunk(1L, table, "c1", Map.of("no", "C1", "qty", 1000));
        applyEntity(entity("WidenCreate" + n, table, "no: no, qty: qty"));

        writeChunk(2L, table, "c2", Map.of("no", "C2", "qty", 12.25d));

        assertThat(type(table, "qty")).isEqualTo("numeric");
        assertThat(type(view, "qty")).isEqualTo("numeric");
    }

    /** 5: a view the hub did not make, directly or over the entity's view, refuses by name before any DDL. */
    @Test
    void a_foreign_view_at_any_depth_refuses_before_any_ddl() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_foreign_" + n, view = "v_widenforeign" + n;
        String direct = "r_direct_" + n, stacked = "r_stacked_" + n;
        writeChunk(table, "f1", Map.of("no", "F1", "qty", 1000));
        applyEntity(entity("WidenForeign" + n, table, "no: no, qty: qty"));
        sql("CREATE VIEW connector." + direct + " AS SELECT qty FROM connector." + table);
        sql("CREATE VIEW connector." + stacked + " AS SELECT qty FROM connector." + view);
        try {
            assertThatThrownBy(() -> writeChunk(table, "f2", Map.of("no", "F2", "qty", 3.5d)))
                .hasStackTraceContaining("connector." + direct)
                .hasStackTraceContaining("connector." + stacked)
                .hasStackTraceContaining("cannot widen");
            assertThat(type(table, "qty")).isEqualTo("bigint");
            assertThat(type(view, "qty")).as("the entity's view untouched").isEqualTo("bigint");
        } finally {
            sql("DROP VIEW IF EXISTS connector." + stacked);
            sql("DROP VIEW IF EXISTS connector." + direct);
        }
    }

    /** 5b: a materialized view is named as one, so the gesture (DROP MATERIALIZED VIEW) is the right one. */
    @Test
    void a_foreign_materialized_view_is_named_as_one() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_matview_" + n, mat = "m_report_" + n;
        writeChunk(table, "m1", Map.of("no", "M1", "qty", 1000));
        sql("CREATE MATERIALIZED VIEW connector." + mat + " AS SELECT qty FROM connector." + table);
        try {
            assertThatThrownBy(() -> writeChunk(table, "m2", Map.of("no", "M2", "qty", 3.5d)))
                .hasStackTraceContaining("materialized view connector." + mat);
            assertThat(type(table, "qty")).isEqualTo("bigint");
        } finally {
            sql("DROP MATERIALIZED VIEW IF EXISTS connector." + mat);
        }
    }

    /** 5c: the walk has no depth cap: the last of seventeen stacked views is still found, and named. */
    @Test
    void a_view_seventeen_levels_up_is_still_found() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_deep_" + n;
        writeChunk(table, "z1", Map.of("no", "Z1", "qty", 1000));
        String below = "connector." + table;
        for (int i = 1; i <= 17; i++) {
            sql("CREATE VIEW connector.r_deep_" + n + "_" + i + " AS SELECT qty FROM " + below);
            below = "connector.r_deep_" + n + "_" + i;
        }
        try {
            assertThatThrownBy(() -> writeChunk(table, "z2", Map.of("no", "Z2", "qty", 9.5d)))
                .hasStackTraceContaining("view connector.r_deep_" + n + "_17");
        } finally {
            sql("DROP VIEW IF EXISTS connector.r_deep_" + n + "_1 CASCADE");
        }
    }

    /** 5d: a lattice of views (two per level, each reading both below) is walked once per view, not once per path. */
    @Test
    void a_lattice_of_views_is_walked_without_enumerating_its_paths() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_lattice_" + n;
        writeChunk(table, "q1", Map.of("no", "Q1", "qty", 1000));
        String a = "connector." + table, b = "connector." + table;
        for (int i = 1; i <= 24; i++) {   // 2^24 paths to the top
            String na = "connector.r_lat_" + n + "_" + i + "a", nb = "connector.r_lat_" + n + "_" + i + "b";
            sql("CREATE VIEW " + na + " AS SELECT x.qty FROM " + a + " x, " + b + " y LIMIT 0");
            sql("CREATE VIEW " + nb + " AS SELECT x.qty FROM " + a + " x, " + b + " y LIMIT 0");
            a = na;
            b = nb;
        }
        try {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> writeChunk(table, "q2", Map.of("no", "Q2", "qty", 1.5d)))
                .hasStackTraceContaining("r_lat_" + n + "_24a");
            assertThat((System.nanoTime() - t0) / 1_000_000).as("ms").isLessThan(10_000);
        } finally {
            sql("DROP VIEW IF EXISTS connector.r_lat_" + n + "_1a, connector.r_lat_" + n + "_1b CASCADE");
        }
    }

    /** 6: an entity built on another entity's view is rebuilt after it. */
    @Test
    void an_entity_over_another_entitys_view_is_rebuilt_in_order() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_base_" + n, base = "v_widenbase" + n, top = "v_widentop" + n;
        writeChunk(table, "b1", Map.of("no", "B1", "qty", 1000));
        applyEntity(entity("WidenBase" + n, table, "no: no, qty: qty"));
        applyEntity(entity("WidenTop" + n, base, "no: no, qty: qty"));

        writeChunk(table, "b2", Map.of("no", "B2", "qty", 0.25d));

        assertThat(type(base, "qty")).isEqualTo("numeric");
        assertThat(type(top, "qty")).isEqualTo("numeric");
    }

    /** 7: a failure after the drops rolls everything back; the entity's view is as it was, and its metric's (#2150). */
    @Test
    void a_failure_after_the_drops_leaves_the_entity_view_as_it_was() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_atomic_" + n, view = "v_widenatomic" + n, metric = "widen_atomic_" + n;
        writeChunk(table, "a1", Map.of("no", "A1", "qty", 1000));
        applyEntity(entity("WidenAtomic" + n, table, "no: no, qty: qty"));
        applyMetric(metric(metric, "WidenAtomic" + n, "n: { count: rows }"));
        compiler.afterDrops(c -> {
            throw new IllegalStateException("injected after the drops");
        });

        assertThatThrownBy(() -> writeChunk(table, "a2", Map.of("no", "A2", "qty", 4.5d)))
            .hasStackTraceContaining("injected after the drops");

        assertThat(type(view, "qty")).isEqualTo("bigint");
        assertThat(type(table, "qty")).isEqualTo("bigint");
        assertThat(metricStore.find(1L, metric)).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        consistent(metric);
    }

    /** 8: a column another tenant already widened needs no DDL, even under a foreign view. */
    @Test
    void a_column_already_widened_by_another_tenant_needs_no_ddl() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_twice_" + n, report = "r_twice_" + n;
        writeChunk(2L, table, "t0", Map.of("no", "T0", "qty", 7));          // tenant 2 registers it BIGINT
        writeChunk(1L, table, "t1", Map.of("no", "T1", "qty", 7.5d));       // tenant 1 widens it
        sql("CREATE VIEW connector." + report + " AS SELECT qty FROM connector." + table);
        try {
            writeChunk(2L, table, "t2", Map.of("no", "T2", "qty", 8.5d));   // tenant 2's registry is stale

            assertThat(one("SELECT schema_inferred->>'qty' FROM connector.dynamic_table WHERE tenant_id = 2 "
                + "AND mapping_id = '" + table + "'")).isEqualTo("NUMERIC");
        } finally {
            sql("DROP VIEW IF EXISTS connector." + report);
        }
    }

    /** 9: plain numeric has no 10^14 ceiling: a large whole value widens. */
    @Test
    void a_bigint_past_ten_to_the_fourteenth_widens() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_large_" + n;
        writeChunk(table, "l1", Map.of("no", "L1", "qty", 123_456_789_012_345L));

        writeChunk(table, "l2", Map.of("no", "L2", "qty", 0.5d));

        assertThat(type(table, "qty")).isEqualTo("numeric");
        assertThat(one("SELECT qty::text FROM connector." + table + " WHERE no = 'L1'")).isEqualTo("123456789012345");
    }

    /** 10: a view appearing after the walk makes the ALTER fail; all rolls back, and the next run refuses it by name. */
    @Test
    void a_view_appearing_after_the_walk_rolls_back_and_is_refused_next_time() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_race_" + n, view = "v_widenrace" + n, late = "r_late_" + n;
        writeChunk(table, "r1", Map.of("no", "R1", "qty", 1000));
        applyEntity(entity("WidenRace" + n, table, "no: no, qty: qty"));
        compiler.afterWalk(c -> {
            try (Connection other = adminDs.getConnection(); Statement st = other.createStatement()) {
                st.execute("CREATE VIEW connector." + late + " AS SELECT qty FROM connector." + table);
            }
        });
        try {
            assertThatThrownBy(() -> writeChunk(table, "r2", Map.of("no", "R2", "qty", 5.5d)));
            assertThat(type(view, "qty")).as("rolled back").isEqualTo("bigint");
            compiler.afterWalk(c -> {});

            assertThatThrownBy(() -> writeChunk(table, "r3", Map.of("no", "R3", "qty", 6.5d)))
                .hasStackTraceContaining("connector." + late);
        } finally {
            sql("DROP VIEW IF EXISTS connector." + late);
        }
    }

    /** 11: the registry says the physical type: plain NUMERIC, widened or created as a decimal (#1862). */
    @Test
    void the_registry_labels_a_widened_column_and_a_created_decimal_numeric() throws Exception {
        long n = System.nanoTime();
        String widened = "t_widen_label_" + n, created = "t_decimal_label_" + n;
        writeChunk(widened, "x1", Map.of("no", "X1", "qty", 1));
        writeChunk(widened, "x2", Map.of("no", "X2", "qty", 1.5d));
        writeChunk(widened, "x3", Map.of("no", "X3", "qty", 2.5d));      // a second fraction: nothing to widen
        writeChunk(created, "y1", Map.of("no", "Y1", "qty", 1.5d));

        assertThat(one("SELECT schema_inferred->>'qty' FROM connector.dynamic_table WHERE tenant_id = 1 "
            + "AND mapping_id = '" + widened + "'")).isEqualTo("NUMERIC");
        assertThat(type(widened, "qty")).isEqualTo("numeric");
        assertThat(one("SELECT schema_inferred->>'qty' FROM connector.dynamic_table WHERE tenant_id = 1 "
            + "AND mapping_id = '" + created + "'")).isEqualTo("NUMERIC");
        assertThat(type(created, "qty")).isEqualTo("numeric");
    }

    /**
     * 12 (#1862): a table created before the fix has a NUMERIC(18,4) decimal. The first value with a fifth decimal
     * widens it, losslessly, and the value lands as read; a value that fits the scale rewrites nothing.
     */
    @Test
    void a_legacy_numeric_18_4_column_is_widened_by_the_first_fifth_decimal() throws Exception {
        String t = "t_legacy_dec_" + System.nanoTime();
        writeChunk(t, "z1", Map.of("no", "Z1", "mz", new BigDecimal("524.2650")));
        sql("ALTER TABLE connector." + t + " ALTER COLUMN mz TYPE numeric(18,4)");
        sql("UPDATE connector.dynamic_table SET schema_inferred = jsonb_set(schema_inferred, '{mz}', "
            + "'\"NUMERIC(18,4)\"') WHERE tenant_id = 1 AND mapping_id = '" + t + "'");

        writeChunk(t, "z2", Map.of("no", "Z2", "mz", new BigDecimal("524.2")));       // fits the scale: no DDL
        assertThat(type(t, "mz")).isEqualTo("numeric(18,4)");

        writeChunk(t, "z3", Map.of("no", "Z3", "mz", new BigDecimal("524.26496")));
        assertThat(type(t, "mz")).isEqualTo("numeric");
        assertThat(one("SELECT mz::text FROM connector." + t + " WHERE _row_hash = 'z3'")).isEqualTo("524.26496");
        assertThat(one("SELECT mz::text FROM connector." + t + " WHERE _row_hash = 'z1'")).isEqualTo("524.2650");
        assertThat(one("SELECT schema_inferred->>'mz' FROM connector.dynamic_table WHERE tenant_id = 1 "
            + "AND mapping_id = '" + t + "'")).isEqualTo("NUMERIC");
    }

    /**
     * 13 (#2150, #2156): a metric over the widened column is the hub's: the run completes and the metric is compiled
     * again at the SAME version (a widening is representational: no new definition row). A measure's output type may
     * change at that version, by design.
     */
    @Test
    void widensUnderAMetric() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_metric_" + n, entity = "WidenMetric" + n, metric = "widen_metric_" + n;
        writeChunk(table, "k1", Map.of("no", "K1", "qty", 1000));
        applyEntity(entity(entity, table, "no: no, qty: qty"));
        applyMetric(metric(metric, entity, "total: { sum: qty, unit: EUR }\ntop: { max: qty, unit: EUR }"));
        assertThat(type("metric_" + metric, "top")).isEqualTo("bigint");

        writeChunk(table, "k2", Map.of("no", "K2", "qty", 748.5d));

        assertThat(type(table, "qty")).isEqualTo("numeric");
        assertThat(metricStore.find(1L, metric)).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(one("SELECT obj_description(to_regclass('" + MetricCompiler.viewName(metric) + "'), 'pg_class')"))
            .isEqualTo("lumnik metric v1");
        assertThat(one("SELECT count(*) FROM core.metric_definition WHERE name = '" + metric + "'")).isEqualTo("1");
        assertThat(type("metric_" + metric, "top")).as("compiled again over the widened view").isEqualTo("numeric");
        assertThat(new BigDecimal(one("SELECT total::text FROM " + MetricCompiler.viewName(metric))))
            .isEqualByComparingTo("1748.5");
        consistent(metric);
    }

    /**
     * 13b (#2150): a stored metric that no longer compiles (its measure names a column the entity does not have) is
     * left invalid by the widening, under its own savepoint: ingestion goes on, and its neighbour compiles again at its
     * own version (v1, a widening keeps it).
     */
    @Test
    void aMetricFailingAfterAWideningNeverStopsIngestion() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_broken_" + n, entity = "WidenBroken" + n;
        String broken = "widen_broken_" + n, sound = "widen_sound_" + n;
        writeChunk(table, "b1", Map.of("no", "B1", "qty", 1000));
        applyEntity(entity(entity, table, "no: no, qty: qty"));
        applyMetric(metric(broken, entity, "total: { sum: qty, unit: EUR }"));
        Jdbc.update(adminDs, "break the metric", "UPDATE core.metric_manifest SET yaml_text = ? WHERE name = ?", ps -> {
            ps.setString(1, metric(broken, entity, "total: { sum: no_such_column, unit: EUR }"));
            ps.setString(2, broken);
        });
        applyMetric(metric(sound, entity, "top: { max: qty, unit: EUR }"));

        writeChunk(table, "b2", Map.of("no", "B2", "qty", 748.5d));

        assertThat(type(table, "qty")).isEqualTo("numeric");
        assertThat(metricStore.find(1L, broken)).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).isNotBlank();
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        consistent(broken);
        assertThat(metricStore.find(1L, sound)).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(type("metric_" + sound, "top")).as("compiled again over the widened view").isEqualTo("numeric");
        consistent(sound);
    }

    /**
     * 13c (#2150): a materialized view made by hand under a stored metric's view name is foreign, and named as one: the
     * hub's {@code DROP VIEW} would fail on it (42809) at every run.
     */
    @Test
    void aMaterializedViewUnderAMetricNameRefuses() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_matmetric_" + n, entity = "WidenMatMetric" + n, metric = "widen_matmetric_" + n;
        writeChunk(table, "m1", Map.of("no", "M1", "qty", 1000));
        applyEntity(entity(entity, table, "no: no, qty: qty"));
        applyMetric(metric(metric, entity, "n: { count: rows }"));
        sql("DROP VIEW " + MetricCompiler.viewName(metric));
        sql("CREATE MATERIALIZED VIEW " + MetricCompiler.viewName(metric) + " AS SELECT qty FROM connector.v_"
            + entity.toLowerCase());
        try {
            assertThatThrownBy(() -> writeChunk(table, "m2", Map.of("no", "M2", "qty", 3.5d)))
                .hasStackTraceContaining("materialized view connector.metric_" + metric
                    + " reads it and the hub did not make it");
            assertThat(type(table, "qty")).isEqualTo("bigint");
        } finally {
            sql("DROP MATERIALIZED VIEW IF EXISTS " + MetricCompiler.viewName(metric));
        }
    }

    /** 14 (#2150): a view made by hand over a metric's view is still foreign, and named; the metric is untouched. */
    @Test
    void aForeignViewOverAMetricStillRefuses() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_overmetric_" + n, entity = "WidenOverMetric" + n, metric = "widen_over_" + n;
        String report = "r_over_metric_" + n;
        writeChunk(table, "o1", Map.of("no", "O1", "qty", 1000));
        applyEntity(entity(entity, table, "no: no, qty: qty"));
        applyMetric(metric(metric, entity, "n: { count: rows }"));
        sql("CREATE VIEW connector." + report + " AS SELECT * FROM " + MetricCompiler.viewName(metric));
        try {
            assertThatThrownBy(() -> writeChunk(table, "o2", Map.of("no", "O2", "qty", 3.5d)))
                .hasStackTraceContaining("cannot widen")
                .hasStackTraceContaining("view connector." + report)
                .satisfies(t -> assertThat(refusal(t)).as("the metric is the hub's").doesNotContain("metric_" + metric));
            assertThat(type(table, "qty")).isEqualTo("bigint");
            assertThat(metricStore.find(1L, metric)).hasValueSatisfying(s -> {
                assertThat(s.status()).isEqualTo("valid");
                assertThat(s.definitionVersion()).isEqualTo(1);
            });
            consistent(metric);
        } finally {
            sql("DROP VIEW IF EXISTS connector." + report);
        }
    }

    /** 15 (#2150): a view only named like a metric's, with no stored metric of that name, is foreign. */
    @Test
    void aViewNamedLikeAMetricWithoutARowRefuses() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_fakemetric_" + n, fake = "metric_widen_fake_" + n;
        writeChunk(table, "x1", Map.of("no", "X1", "qty", 1000));
        sql("CREATE VIEW connector." + fake + " AS SELECT qty FROM connector." + table);
        try {
            assertThatThrownBy(() -> writeChunk(table, "x2", Map.of("no", "X2", "qty", 3.5d)))
                .hasStackTraceContaining("view connector." + fake + " reads it and the hub did not make it");
            assertThat(type(table, "qty")).isEqualTo("bigint");
        } finally {
            sql("DROP VIEW IF EXISTS connector." + fake);
        }
    }

    /**
     * 16 (#2150): a stored metric's name on a view that reads the table, while the metric is over another entity the
     * widening does not rebuild: the hub would never compile that view again, so it is foreign, and named.
     */
    @Test
    void aMetricNamedViewOverAnEntityNotRebuiltRefuses() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_elsewhere_" + n, other = "t_widen_other_" + n, entity = "WidenElsewhere" + n;
        String metric = "widen_elsewhere_" + n;
        writeChunk(table, "e1", Map.of("no", "E1", "qty", 1000));
        writeChunk(other, "e1", Map.of("no", "E1", "qty", 1000));
        applyEntity(entity(entity, other, "no: no, qty: qty"));
        applyMetric(metric(metric, entity, "n: { count: rows }"));
        sql("DROP VIEW " + MetricCompiler.viewName(metric));
        sql("CREATE VIEW " + MetricCompiler.viewName(metric) + " AS SELECT qty FROM connector." + table);
        try {
            assertThatThrownBy(() -> writeChunk(table, "e2", Map.of("no", "E2", "qty", 3.5d)))
                .hasStackTraceContaining("view connector.metric_" + metric + " reads it and the hub did not make it");
            assertThat(type(table, "qty")).isEqualTo("bigint");
        } finally {
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(metric));
        }
    }

    /**
     * 17 (#2150): the widening holds its locks past the drops; a metric delete waits for its commit, then deletes the
     * metric the widening compiled again: nothing is recreated after the delete, and neither waits on the other.
     */
    @Test
    void metricDeleteRacingReshape() throws Exception {
        long n = System.nanoTime();
        String table = "t_widen_mrace_" + n, entity = "WidenMRace" + n, metric = "widen_mrace_" + n;
        writeChunk(table, "p1", Map.of("no", "P1", "qty", 1000));
        applyEntity(entity(entity, table, "no: no, qty: qty"));
        applyMetric(metric(metric, entity, "n: { count: rows }"));
        ConnectionGate gate = new ConnectionGate();
        compiler.afterDrops(gate);
        CompletableFuture<Void> widen;
        CompletableFuture<MetricDelete> delete;
        try {
            widen = CompletableFuture.runAsync(() -> writeChunk(table, "p2", Map.of("no", "P2", "qty", 2.5d)),
                TestThreads.OWN);
            gate.awaitReached();
            delete = CompletableFuture.supplyAsync(() -> metrics.delete(1L, metric, null), TestThreads.OWN);
            // the delete takes the entity's lock, shared, before the metric's: that is the one it waits on
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(entity), 1);
        } finally {
            gate.release();
        }

        widen.get(10, TimeUnit.SECONDS);
        assertThat(delete.get(10, TimeUnit.SECONDS)).isInstanceOf(MetricDelete.Deleted.class);
        assertThat(type(table, "qty")).isEqualTo("numeric");
        assertThat(metricStore.find(1L, metric)).isEmpty();
        // the widening compiled the same v1 again (no new row) before the delete took the row; the history stays
        assertThat(Jdbc.query(adminDs, "versions", "SELECT version FROM core.metric_definition WHERE name = ? "
            + "ORDER BY version", ps -> ps.setString(1, metric), rs -> rs.getInt(1))).containsExactly(1);
        consistent(metric);
    }

    // --- metric helpers ---

    private static String metric(String name, String entity, String measures) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: widen
              title: Widened
              source:
                entity: %s
              measures:
            """.formatted(name, entity) + measures.indent(4);
    }

    private void applyMetric(String yaml) {
        assertThat(metrics.apply(new MetricManifestParser().parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** A view for the metric when its row is valid, none otherwise. */
    private void consistent(String metric) throws Exception {
        boolean valid = Jdbc.exists(adminDs, "valid", "SELECT 1 FROM core.metric_manifest WHERE name = ? "
            + "AND status = 'valid'", ps -> ps.setString(1, metric));
        assertThat(one("SELECT to_regclass('" + MetricCompiler.viewName(metric) + "')::text") != null)
            .as("a view for metric " + metric + " exactly when it is valid").isEqualTo(valid);
    }

    /** The widening's refusal, as the hub words it. */
    private static String refusal(Throwable t) {
        return Throwables.causeChain(t).stream().filter(ConfigValidationException.class::isInstance)
            .map(Throwable::getMessage).findFirst().orElseThrow();
    }
}
