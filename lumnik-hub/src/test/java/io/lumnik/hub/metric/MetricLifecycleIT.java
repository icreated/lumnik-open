package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricViewCompiler.MetricDelete;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.ConnectionGate;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TenantReads;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/**
 * #2150: a metric follows its entity. An entity re-apply drops the metric views over it, rebuilds its own view and
 * compiles each metric again, the invalid ones too; a metric that no longer compiles against it is invalid, and the
 * entity is never refused. An entity delete leaves its metrics invalid, with no view. RlsEnforcedProfile, the profile
 * {@link MetricApplyIT} uses: only there does {@code lumnik_readonly} exist, which the metric views are granted to.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricLifecycleIT {

    private static final String TABLE = "t_metric2150_life";
    private static final String ENTITY = "AcmeLife2150";
    private static final String ENTITY_VIEW = "v_acmelife2150";
    private static final long HUB = DeploymentTenancy.HUBADMIN_TENANT;

    private static final String FULL = """
        kind: Entity
        name: AcmeLife2150
        scopes: [desk]
        match: [order_no]
        sources:
          - table: t_metric2150_life
            map: { order_no: order_no, status: status, amount: amount }
        """;
    private static final String NO_AMOUNT = """
        kind: Entity
        name: AcmeLife2150
        scopes: [desk]
        match: [order_no]
        sources:
          - table: t_metric2150_life
            map: { order_no: order_no, status: status }
        """;
    private static final String OTHER_SCOPE = """
        kind: Entity
        name: AcmeLife2150
        scopes: [shelf]
        match: [order_no]
        sources:
          - table: t_metric2150_life
            map: { order_no: order_no, status: status, amount: amount }
        """;

    @Inject MetricViewCompiler compiler;
    @Inject MetricStore store;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final MetricManifestParser parser = new MetricManifestParser();

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "order_no", "status", "amount bigint", "at timestamptz");
        entity(FULL, HUB);
    }

    @AfterEach
    void clean() {
        compiler.afterDropOver(c -> {});
        for (String m : metricViews()) sql("DROP VIEW IF EXISTS connector." + quoteIdent(m));
        Jdbc.query(adminDs, "compute views", "SELECT c.relname FROM pg_catalog.pg_class c WHERE c.relnamespace = "
            + "'core'::regnamespace AND c.relname LIKE 'metric\\_compute\\_metric2150\\_life%'", ps -> {},
            rs -> rs.getString(1)).forEach(v -> sql("DROP VIEW IF EXISTS core." + quoteIdent(v)));
        sql("DROP TYPE IF EXISTS connector.metric_metric2150_life_boom");
        sql("DELETE FROM core.metric_manifest WHERE name LIKE 'metric2150_life%' OR lower(entity) = 'acmelife2150'");
        sql("DELETE FROM core.metric_definition WHERE name LIKE 'metric2150_life%'");
        sql("DROP VIEW IF EXISTS connector." + quoteIdent(ENTITY_VIEW));
        sql("DELETE FROM connector.entity_manifest WHERE name = 'acmelife2150'");
        sql("DROP TABLE IF EXISTS connector." + TABLE);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
    }

    @Test
    void entityReapplyRecompilesAndBumpsVersion() {
        applied(metric("metric2150_life_sum", "measures:\n  total: { sum: amount, unit: EUR }"));

        entity(FULL, HUB);

        assertThat(store.find(1L, "metric2150_life_sum")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.invalidReason()).isNull();
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        assertThat(comment("metric2150_life_sum")).isEqualTo("lumnik metric v2");
        assertThat(versions("metric2150_life_sum")).containsExactly(1, 2);
        consistent();
    }

    @Test
    void a_reshape_widening_a_source_column_keeps_the_metric_version() throws Exception {
        applied(metric("metric2150_life_sum", "measures:\n  total: { sum: amount, unit: EUR }\n  top: { max: amount, unit: EUR }"));
        String comment = comment("metric2150_life_sum");
        assertThat(viewColumnType("metric2150_life_sum", "top")).isEqualTo("bigint");

        widenAmount();

        assertThat(viewColumnType("metric2150_life_sum", "top")).as("the published view reads the widened type")
            .isEqualTo("numeric");
        assertThat(store.find(1L, "metric2150_life_sum")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(comment("metric2150_life_sum")).isEqualTo(comment);
        assertThat(versions("metric2150_life_sum")).containsExactly(1);
        consistent();
    }

    /**
     * #2711: a widening compiles the metric by this hub's rules: over one an earlier hub compiled, the figures move, so
     * it is a new version with a build owed, never other figures under the old number.
     */
    @Test
    void a_reshape_over_a_metric_compiled_by_other_rules_is_a_new_version() throws Exception {
        entity(FULL.replace("match: [order_no]", "match: [order_no]\nzone: Europe/Paris")
            .replace("amount: amount }", "amount: amount, at: at }"), HUB);
        String august = "materialize: true\nwhere: [\"at>=2026-08-01\"]\nmeasures:\n  top: { max: amount, unit: EUR }";
        applied(metric("metric2150_life_before", august));
        applied(metric("metric2150_life_since", august));
        sql("UPDATE core.metric_definition SET citation = citation - 'rules' WHERE name = 'metric2150_life_before'");
        sql("DELETE FROM core.metric_refresh WHERE metric LIKE 'metric2150_life%'");

        widenAmount();

        assertThat(versions("metric2150_life_before")).containsExactly(1, 2);
        assertThat(comment("metric2150_life_before")).isEqualTo("lumnik metric v2");
        assertThat(versions("metric2150_life_since")).as("compiled by the same rules").containsExactly(1);
        assertThat(Jdbc.query(adminDs, "owed", "SELECT DISTINCT metric FROM core.metric_refresh WHERE metric LIKE "
            + "'metric2150_life%'", ps -> {}, rs -> rs.getString(1))).isSubsetOf("metric2150_life_before");
        consistent();
    }

    /**
     * #2156: a materialised metric's compute view reads the entity's view, so a widening finds it, as the metric's own:
     * the run completes, both views are compiled again at the same version, the published one under the widened type,
     * and the stored generation still serves.
     */
    @Test
    void a_reshape_keeps_a_materialised_metric_its_views_and_its_generation() throws Exception {
        applied(metric("metric2150_life_mat", "materialize: true\nmeasures:\n  top: { max: amount, unit: EUR }"));
        sql("WITH g AS (INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, "
            + "request_seq, watermark, computed_at, points, current) VALUES (1, 'metric2150_life_mat', "
            + MetricBuilds.idOf("metric2150_life_mat") + ", 1, 1, '{}', now(), 1, true) "
            + "RETURNING id) INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed) "
            + "SELECT id, 1, '{}', '{\"top\": 5}', 0 FROM g");
        assertThat(viewColumnType("metric2150_life_mat", "top")).isEqualTo("bigint");

        widenAmount();

        assertThat(store.find(1L, "metric2150_life_mat")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(relationExists(MetricCompiler.computeViewName("metric2150_life_mat"))).isTrue();
        assertThat(comment("metric2150_life_mat")).isEqualTo("lumnik metric v1");
        assertThat(viewColumnType("metric2150_life_mat", "top")).as("the published view reads the widened type")
            .isEqualTo("numeric");
        assertThat(TenantReads.query(adminDs, 1, "top", "SELECT top::text FROM " + MetricCompiler.viewName("metric2150_life_mat"),
            ps -> {}, rs -> rs.getString(1))).as("the generation of the same version still serves").containsExactly("5");
        consistent();
    }

    /** #2156: an entity re-apply compiles both views of a materialised metric again, at the next version. */
    @Test
    void an_entity_reapply_recompiles_both_views_of_a_materialised_metric() {
        applied(metric("metric2150_life_mat", "materialize: true\nmeasures:\n  total: { sum: amount, unit: EUR }"));

        entity(FULL, HUB);

        assertThat(store.find(1L, "metric2150_life_mat")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        assertThat(relationExists(MetricCompiler.computeViewName("metric2150_life_mat"))).isTrue();
        assertThat(comment("metric2150_life_mat")).isEqualTo("lumnik metric v2");
        consistent();
    }

    /** #2156: invalid, a materialised metric keeps its row but neither view, nor any tenant's generation or obligation. */
    @Test
    void an_invalidation_drops_both_views_and_forgets_what_was_stored() {
        applied(metric("metric2150_life_mat", "materialize: true\nmeasures:\n  total: { sum: amount, unit: EUR }"));
        // the apply already owes its universe a build: start from none, so the seeded rows are the whole count
        sql("DELETE FROM core.metric_refresh WHERE metric = 'metric2150_life_mat'");
        for (long tenant : List.of(1L, 2L)) {
            sql("INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, request_seq, "
                + "watermark, computed_at, points, current) VALUES (" + tenant + ", 'metric2150_life_mat', "
                + MetricBuilds.idOf("metric2150_life_mat") + ", 1, 1, '{}', now(), 0, true)");
            sql("INSERT INTO core.metric_refresh (tenant_id, metric, request_seq, definition_version, reason, "
                + "requested_at, next_attempt_at) VALUES (" + tenant + ", 'metric2150_life_mat', 1, 1, 'apply', now(), now())");
        }

        entity(NO_AMOUNT, HUB);

        assertThat(store.find(1L, "metric2150_life_mat")).hasValueSatisfying(s ->
            assertThat(s.status()).isEqualTo("invalid"));
        assertThat(relationExists(MetricCompiler.computeViewName("metric2150_life_mat"))).isFalse();
        assertThat(viewExists("metric2150_life_mat")).isFalse();
        assertThat(Jdbc.queryOne(adminDs, "stored", "SELECT (SELECT count(*) FROM core.metric_generation "
            + "WHERE metric = 'metric2150_life_mat') + (SELECT count(*) FROM core.metric_refresh "
            + "WHERE metric = 'metric2150_life_mat')", ps -> {}, rs -> rs.getLong(1))).contains(0L);
        consistent();
    }

    /**
     * Nothing was served at the version of an invalid metric, so a reshape that makes it valid again is a new
     * definition, not the same one. Left invalid directly, as an earlier entity change would leave it, so the reshape
     * is the first recompilation that can compile it.
     */
    @Test
    void a_reshape_recompiling_an_invalid_metric_is_a_new_version() throws Exception {
        applied(metric("metric2150_life_sum", "measures:\n  total: { sum: amount, unit: EUR }"));
        Jdbc.transaction(adminDs, "MetricLifecycleIT.invalid", c -> {
            store.markInvalid(c, "metric2150_life_sum", "left invalid");
            return null;
        });

        widenAmount();

        assertThat(store.find(1L, "metric2150_life_sum")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        assertThat(comment("metric2150_life_sum")).isEqualTo("lumnik metric v2");
        assertThat(versions("metric2150_life_sum")).containsExactly(1, 2);
    }

    @Test
    void an_entity_reapply_still_bumps_the_version() {
        applied(metric("metric2150_life_sum", "measures:\n  total: { sum: amount, unit: EUR }"));

        entity(FULL, HUB);

        assertThat(store.find(1L, "metric2150_life_sum")).hasValueSatisfying(s ->
            assertThat(s.definitionVersion()).isEqualTo(2));
        assertThat(versions("metric2150_life_sum")).containsExactly(1, 2);
    }

    @Test
    void entityReapplyDroppingTheColumnInvalidatesTheMetricNotTheEntity() {
        applied(metric("metric2150_life_sum", "measures:\n  total: { sum: amount, unit: EUR }"));
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));

        entity(NO_AMOUNT, HUB);

        assertThat(entityColumns()).doesNotContain("amount");
        assertThat(store.find(1L, "metric2150_life_sum")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).contains("amount");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(viewExists("metric2150_life_sum")).isFalse();
        assertThat(versions("metric2150_life_sum")).containsExactly(1);
        // the metric that still compiles is untouched by its neighbour's failure
        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        consistent();
    }

    /**
     * The entity door says which metrics its apply turned invalid, and why: the ones its caller reads, valid before.
     * Another tenant's metric over the shared entity is invalid too, and never named to the hub's own tenant; one that
     * was invalid already and stays so is not news. A clean apply says nothing.
     */
    @Test
    void theEntityDoorNamesTheMetricsItsCallerReadsThatItLeftInvalid() {
        appliedAs(metric("metric2150_life_shared", "measures:\n  total: { sum: amount, unit: EUR }"), HUB);
        appliedAs(metric("metric2150_life_stale", "measures:\n  total: { sum: amount, unit: EUR }"), HUB);
        applied(metric("metric2150_life_mine", "measures:\n  total: { sum: amount, unit: EUR }"));
        sql("DROP VIEW " + MetricCompiler.viewName("metric2150_life_stale"));
        sql("UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'invalid before' "
            + "WHERE name = 'metric2150_life_stale'");

        entityDoor(NO_AMOUNT).then().statusCode(200)
            .body("metricsInvalidated.name", contains("metric2150_life_shared"))
            .body("metricsInvalidated.reason", contains("spec.measures.total.sum: AcmeLife2150 has no column 'amount'"));
        assertThat(store.find(1L, "metric2150_life_mine")).hasValueSatisfying(s ->
            assertThat(s.status()).as("invalid, and not the hub tenant's to be told").isEqualTo("invalid"));

        entityDoor(FULL).then().statusCode(200).body("$", not(hasKey("metricsInvalidated")));
    }

    /**
     * A metric that fails in the database, not in its validation (here a type holding its view's name, 42710), is
     * invalid with its SQLSTATE only: the entity applies, and its neighbour over the same entity compiles, v + 1.
     */
    @Test
    void aMetricFailingInTheDatabaseNeverRefusesTheEntity() {
        applied(metric("metric2150_life_boom", "measures:\n  n: { count: rows }"));
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));
        sql("DROP VIEW connector.metric_metric2150_life_boom");
        sql("CREATE TYPE connector.metric_metric2150_life_boom AS ENUM ('x')");

        entity(FULL, HUB);

        assertThat(store.find(1L, "metric2150_life_boom")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).endsWith("failed (SQLSTATE 42710)").doesNotContain("already exists");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(versions("metric2150_life_boom")).containsExactly(1);
        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        assertThat(comment("metric2150_life_n")).isEqualTo("lumnik metric v2");
        consistent();
    }

    /** Entity names are case-insensitive on the hub: the entity applied again under another case keeps its metrics. */
    @Test
    void anEntityAppliedUnderAnotherCaseKeepsItsMetrics() {
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));

        entity(FULL.replace("name: AcmeLife2150", "name: acmelife2150"), HUB);

        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        consistent();
    }

    @Test
    void entityReapplyDroppingTheScopeInvalidates() {
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));

        entity(OTHER_SCOPE, HUB);

        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).isEqualTo("spec.scope 'desk' is not a scope of AcmeLife2150");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(viewExists("metric2150_life_n")).isFalse();
        consistent();
    }

    @Test
    void entityDeleteInvalidates() {
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));

        assertThat(entities.delete(HUB, ENTITY, null)).isTrue();

        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).isEqualTo("entity deleted");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(viewExists("metric2150_life_n")).isFalse();
        assertThat(relationExists("connector." + ENTITY_VIEW)).isFalse();
        consistent();
    }

    /** Re-applying the repaired entity is enough: the metric is not applied again. */
    @Test
    void fixingTheEntityAloneMakesItValid() {
        applied(metric("metric2150_life_sum", "measures:\n  total: { sum: amount, unit: EUR }"));
        entity(NO_AMOUNT, HUB);

        entity(FULL, HUB);

        assertThat(store.find(1L, "metric2150_life_sum")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.invalidReason()).isNull();
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        assertThat(comment("metric2150_life_sum")).isEqualTo("lumnik metric v2");
        assertThat(versions("metric2150_life_sum")).containsExactly(1, 2);
        consistent();
    }

    /** A deleted entity applied again brings its metrics back, as a repair does. */
    @Test
    void anEntityAppliedAgainAfterItsDeleteRevivesItsMetrics() {
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));
        assertThat(entities.delete(HUB, ENTITY, null)).isTrue();

        entity(FULL, HUB);

        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        consistent();
    }

    /**
     * An entity deleted, then applied again under its name by another tenant, is that tenant's: a metric of the first
     * never compiles over it, as its apply could not (the entity is not one its owner reads).
     */
    @Test
    void anEntityTakenByAnotherTenantNeverRevivesTheMetric() {
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));
        assertThat(entities.delete(HUB, ENTITY, null)).isTrue();
        RegisteredTables.register(adminDs, 2L, TABLE);

        entity(FULL, 2L);

        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).isEqualTo("spec.source.entity: no entity 'AcmeLife2150' on this hub");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(viewExists("metric2150_life_n")).isFalse();
        consistent();
    }

    /**
     * The metric apply holds the entity's shared lock and waits on its own; the entity delete waits for the apply's
     * commit, then finds the metric it wrote: the view the apply made goes with the entity's, never left behind.
     */
    @Test
    void deleteRacingAnApplyLeavesNoOrphanView() throws Exception {
        String yaml = metric("metric2150_life_race", "measures:\n  n: { count: rows }");
        CompletableFuture<MetricApplyResult> apply;
        CompletableFuture<Boolean> delete;
        try (Connection metricLock = holdingMetric("metric2150_life_race")) {
            apply = CompletableFuture.supplyAsync(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L),
                TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, MetricDefinitionLock.key("metric2150_life_race"), 1);
            delete = CompletableFuture.supplyAsync(() -> entities.delete(HUB, ENTITY, null), TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(ENTITY), 1);
            metricLock.commit();
        }

        assertThat(apply.get(10, TimeUnit.SECONDS)).isInstanceOf(MetricApplyResult.Applied.class);
        assertThat(delete.get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(store.find(1L, "metric2150_life_race")).hasValueSatisfying(s -> {
            assertThat(s.status()).isEqualTo("invalid");
            assertThat(s.invalidReason()).isEqualTo("entity deleted");
        });
        assertThat(viewExists("metric2150_life_race")).isFalse();
        consistent();
    }

    /** The entity delete holds its lock past its drops; the metric apply waiting on it then finds no entity. */
    @Test
    void anApplyRacingADeleteFindsNoEntity() throws Exception {
        String yaml = metric("metric2150_life_race", "measures:\n  n: { count: rows }");
        ConnectionGate gate = new ConnectionGate();
        compiler.afterDropOver(gate);
        CompletableFuture<Boolean> delete;
        CompletableFuture<MetricApplyResult> apply;
        try {
            delete = CompletableFuture.supplyAsync(() -> entities.delete(HUB, ENTITY, null), TestThreads.OWN);
            gate.awaitReached();
            apply = CompletableFuture.supplyAsync(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L),
                TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(ENTITY), 1);
        } finally {
            gate.release();
        }

        assertThat(delete.get(10, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> apply.get(10, TimeUnit.SECONDS)).hasRootCauseInstanceOf(NotFoundException.class);
        assertThat(store.find(1L, "metric2150_life_race")).isEmpty();
        assertThat(viewExists("metric2150_life_race")).isFalse();
        consistent();
    }

    /**
     * The entity re-apply holds its locks past its drops; a metric delete waits for its commit, then deletes the
     * metric the re-apply compiled again: nothing is recreated after the delete, and neither waits on the other.
     */
    @Test
    void metricDeleteRacingEntityReapply() throws Exception {
        applied(metric("metric2150_life_race", "measures:\n  n: { count: rows }"));
        ConnectionGate gate = new ConnectionGate();
        compiler.afterDropOver(gate);
        CompletableFuture<ScopeGuardedUpsert> reapply;
        CompletableFuture<MetricDelete> delete;
        try {
            reapply = CompletableFuture.supplyAsync(() -> entities.apply(new EntityManifestParser().parse(FULL), FULL,
                null, HUB), TestThreads.OWN);
            gate.awaitReached();
            delete = CompletableFuture.supplyAsync(() -> compiler.delete(1L, "metric2150_life_race", null),
                TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(ENTITY), 1);
        } finally {
            gate.release();
        }

        assertThat(reapply.get(10, TimeUnit.SECONDS)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        assertThat(delete.get(10, TimeUnit.SECONDS)).isInstanceOf(MetricDelete.Deleted.class);
        assertThat(store.find(1L, "metric2150_life_race")).isEmpty();
        assertThat(viewExists("metric2150_life_race")).isFalse();
        // the re-apply compiled v2 before the delete took the row; the history stays
        assertThat(versions("metric2150_life_race")).containsExactly(1, 2);
        consistent();
    }

    /** An entity name is never stripped: blank or padded, it names no entity, and no metric is touched. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", " AcmeLife2150 "})
    void aBlankOrPaddedEntityTouchesNoMetric(String entity) {
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));

        Jdbc.transaction(adminDs, "MetricLifecycleIT.blank", c -> {
            List<StoredMetric> over = compiler.dropOver(c, entity);
            assertThat(over).isEmpty();
            compiler.invalidateOver(c, over, "entity deleted");
            return null;
        });

        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> assertThat(s.status()).isEqualTo("valid"));
        assertThat(viewExists("metric2150_life_n")).isTrue();
    }

    /** An invalidation names its reason: none, or a blank one, is refused, and nothing changes. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void anInvalidationWithoutAReasonIsRefused(String reason) {
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));

        assertThatThrownBy(() -> Jdbc.transaction(adminDs, "MetricLifecycleIT.reason", c -> {
            compiler.invalidateOver(c, store.overEntity(c, ENTITY), reason);
            return null;
        })).isInstanceOf(IllegalArgumentException.class).hasMessage("an invalidation names its reason");

        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s -> assertThat(s.status()).isEqualTo("valid"));
    }

    /** A reason is free text: kept stripped. */
    @Test
    void aPaddedReasonIsStripped() {
        applied(metric("metric2150_life_n", "measures:\n  n: { count: rows }"));

        Jdbc.transaction(adminDs, "MetricLifecycleIT.padded", c -> {
            compiler.invalidateOver(c, compiler.dropOver(c, ENTITY), "  entity deleted ");
            return null;
        });

        assertThat(store.find(1L, "metric2150_life_n")).hasValueSatisfying(s ->
            assertThat(s.invalidReason()).isEqualTo("entity deleted"));
    }

    @Test
    void recompilingOverNoEntityIsRefused() {
        assertThatThrownBy(() -> Jdbc.transaction(adminDs, "MetricLifecycleIT.null", c -> {
            return compiler.recompileOver(c, null, List.of(), MetricViewCompiler.Recompilation.SEMANTIC);
        })).isInstanceOf(NullPointerException.class).hasMessage("entity");
    }

    // --- helpers ---

    /**
     * The production reshape of the source table: {@code amount} widened {@code bigint} to {@code numeric}
     * ({@code DynamicTableWriter.widenings}), a recompilation of the metrics over it.
     */
    private void widenAmount() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            entities.reshape(c, "connector", TABLE, List.of("amount"),
                tx -> execOn(tx, "ALTER TABLE connector." + TABLE + " ALTER COLUMN amount TYPE numeric"));
        }
    }

    /** After any event: a {@code metric_} view for every valid metric, and none for any other. */
    private void consistent() {
        List<String> valid = Jdbc.query(adminDs, "valid", "SELECT 'metric_' || name FROM core.metric_manifest "
            + "WHERE name LIKE 'metric2150_life%' AND status = 'valid'", ps -> {}, rs -> rs.getString(1));
        assertThat(metricViews()).containsExactlyInAnyOrderElementsOf(valid);
    }

    private List<String> metricViews() {
        return Jdbc.query(adminDs, "views", "SELECT c.relname FROM pg_catalog.pg_class c "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
            + "WHERE n.nspname = 'connector' AND c.relname LIKE 'metric\\_metric2150\\_life%'", ps -> {},
            rs -> rs.getString(1));
    }

    private List<String> entityColumns() {
        return Jdbc.query(adminDs, "columns", "SELECT attname FROM pg_catalog.pg_attribute WHERE attrelid = "
            + "to_regclass(?) AND attnum > 0 AND NOT attisdropped", ps -> ps.setString(1, "connector." + ENTITY_VIEW),
            rs -> rs.getString(1));
    }

    /** A transaction of its own on the admin pool, holding the metric's definition lock until it ends. */
    private Connection holdingMetric(String metric) throws SQLException {
        Connection c = adminDs.getConnection();
        c.setAutoCommit(false);
        MetricDefinitionLock.exclusive(c, metric);
        return c;
    }

    private static String metric(String name, String spec) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Orders
              source:
                entity: AcmeLife2150
            """.formatted(name) + spec.indent(2);
    }

    private void applied(String yaml) {
        appliedAs(yaml, 1L);
    }

    private void appliedAs(String yaml, long tenant) {
        assertThat(compiler.apply(parser.parse(yaml), yaml, null, tenant)).isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** The entity applied through its door, by the hub's own tenant: it owns the shared entity. */
    private static Response entityDoor(String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(HUB)).contentType("application/yaml")
            .body(yaml).post("/api/entities/apply");
    }

    private void entity(String yaml, long tenant) {
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, tenant))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    private String comment(String metric) {
        return Jdbc.queryOne(adminDs, "comment", "SELECT obj_description(to_regclass(?), 'pg_class')",
            ps -> ps.setString(1, MetricCompiler.viewName(metric)), rs -> rs.getString(1)).orElse(null);
    }

    private String viewColumnType(String metric, String column) {
        return Jdbc.queryOne(adminDs, "type", "SELECT format_type(a.atttypid, a.atttypmod) FROM pg_attribute a "
            + "WHERE a.attrelid = to_regclass(?) AND a.attname = ?", ps -> {
                ps.setString(1, MetricCompiler.viewName(metric));
                ps.setString(2, column);
            }, rs -> rs.getString(1)).orElse(null);
    }

    private boolean viewExists(String metric) {
        return relationExists(MetricCompiler.viewName(metric));
    }

    private boolean relationExists(String qualified) {
        return Jdbc.exists(adminDs, "relation", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, qualified));
    }

    private List<Integer> versions(String metric) {
        return Jdbc.query(adminDs, "versions", "SELECT version FROM core.metric_definition WHERE name = ? "
            + "ORDER BY version", ps -> ps.setString(1, metric), rs -> rs.getInt(1));
    }

    private static void execOn(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
