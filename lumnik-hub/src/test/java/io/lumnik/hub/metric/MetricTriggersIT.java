package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.event.ConnectorRunCompleted;
import io.lumnik.hub.connector.mapping.writer.RunMutations;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.resolution.CascadeResolver;
import io.lumnik.hub.metric.Availability.State;
import io.lumnik.hub.metric.MetricMaterializer.Stage;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.event.Event;
import io.quarkus.arc.Arc;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2156: every event that makes a materialised metric stale leaves a durable obligation: a landed run, a resolution
 * decision (in its own transaction), a purge (a withdrawal in the purge's transaction), and nothing for a reshape.
 * RlsEnforcedProfile, an existing profile: the purge's JPA transaction runs as the real {@code lumnik_app}.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricTriggersIT {

    private static final String TABLE = "t_metric2156_trg";
    private static final String OTHER_TABLE = "t_metric2156_trg_o";
    private static final String ENTITY = "AcmeTrig2156";
    private static final String ENTITY_VIEW = "v_acmetrig2156";
    private static final String METRIC = "metric2156_trg";
    private static final String SHARED = "metric2156_trg_shared";
    /** A materialised metric over {@code OUTER_ENTITY}, an Entity that reads {@code ENTITY}'s view. */
    private static final String OUTER = "metric2156_trg_outer";
    private static final String OUTER_ENTITY = "AcmeTrigOuter2156";
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000021560081");
    private static final UUID ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000021560082");
    /** When the runs of the #2168 tests end, in order. */
    private static final Instant T1 = Instant.parse("2026-11-01T10:00:00Z");
    private static final Instant T2 = Instant.parse("2026-11-02T10:00:00Z");
    private static final Instant T3 = Instant.parse("2026-11-03T10:00:00Z");

    @Inject MetricViewCompiler compiler;
    @Inject MetricMaterializer materializer;
    @Inject MetricReader reader;
    @Inject EntityViewCompiler entities;
    @Inject CascadeResolver resolver;
    @Inject Event<ConnectorRunCompleted> runCompleted;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        // a hybrid-shaped table, so an endpoint can purge it, that an entity also reads
        EntitySourceTableFixture.create(adminDs, TABLE, ENTITY_VIEW, "id bigint", "external_id", "data jsonb",
            "connector_id uuid", "endpoint_id uuid", "order_no", "segment", "amount numeric(12, 2)");
        sql("GRANT DELETE ON connector." + TABLE + " TO lumnik_app");
        sql("INSERT INTO connector.hybrid_table (table_schema, table_name) VALUES ('connector', '" + TABLE + "')");
        EntitySourceTableFixture.create(adminDs, OTHER_TABLE, "v_unused2156", "order_no");
        RegisteredTables.register(adminDs, 1L, TABLE);
        appliedEntity("order_no: order_no, segment: segment, amount: amount");
        applied(METRIC, "materialize: true\nby: [segment]\nmeasures:\n  n: { count: rows }");
        sql("DELETE FROM core.metric_refresh WHERE metric = '" + METRIC + "'"); // start from none
    }

    @AfterEach
    void clean() {
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, null);
        sql("DROP TRIGGER IF EXISTS metric2156_trg_fail ON core.metric_refresh");
        sql("DROP TRIGGER IF EXISTS metric2156_trg_check ON connector." + TABLE);
        sql("DROP FUNCTION IF EXISTS core.metric2156_trg_fail()");
        sql("DROP FUNCTION IF EXISTS core.metric2156_trg_check()");
        for (String m : List.of(METRIC, SHARED, OUTER, "metric2156_trg_off", "metric2156_trg_bad")) {
            sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(m));
            sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(m));
        }
        sql("DELETE FROM core.event_outbox WHERE event_type = 'metric.published' AND source LIKE 'metric:metric2156\\_trg%'");
        sql("DELETE FROM core.metric_manifest WHERE name LIKE 'metric2156\\_trg%'");
        sql("DELETE FROM core.metric_definition WHERE name LIKE 'metric2156\\_trg%'");
        sql("DELETE FROM core.entity_identity WHERE entity_type = 'acmetrig2156'");
        sql("DROP VIEW IF EXISTS connector.v_" + OUTER_ENTITY.toLowerCase());
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + OUTER_ENTITY.toLowerCase() + "'");
        sql("DROP VIEW IF EXISTS connector." + ENTITY_VIEW);
        sql("DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY.toLowerCase() + "'");
        sql("DELETE FROM connector.connector WHERE id = '" + CONNECTOR + "'"); // cascades to its endpoint
        for (String t : List.of(TABLE, OTHER_TABLE)) {
            sql("DROP TABLE IF EXISTS connector." + t);
            sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + t + "'");
            sql("DELETE FROM connector.hybrid_table WHERE table_name = '" + t + "'");
        }
    }

    @Test
    void a_completed_run_writes_obligations_for_the_metrics_over_its_tables() throws Exception {
        UUID run = UUID.randomUUID();
        fire(run, Set.of("connector." + TABLE));

        assertThat(obligation()).isEqualTo("run " + run);
    }

    /** A Partial ending fires the same event as a Completed one; the table list is the engine's, as the writer spelled it. */
    @ParameterizedTest
    @ValueSource(strings = {"CONNECTOR.T_METRIC2156_TRG", "connector.t_metric2156_trg"})
    void a_partial_run_does_too_whatever_the_case_of_its_tables(String table) throws Exception {
        UUID run = UUID.randomUUID();
        fire(run, Set.of(table, "connector.some_other_table"));

        assertThat(obligation()).isEqualTo("run " + run);
    }

    @Test
    void a_run_of_unknown_tables_owes_every_materialised_metric() throws Exception {
        UUID run = UUID.randomUUID();
        fire(run, null);

        assertThat(obligation()).isEqualTo("run " + run);
    }

    @Test
    void a_run_of_other_tables_writes_none() throws Exception {
        fire(UUID.randomUUID(), Set.of("connector." + OTHER_TABLE));
        fire(UUID.randomUUID(), Set.of());

        assertThat(obligation()).isNull();
    }

    @Test
    void a_hook_that_fails_is_swallowed() throws Exception {
        failEveryCommitOfTheMetric();

        fire(UUID.randomUUID(), Set.of("connector." + TABLE)); // returns: the failure is the hook's, logged

        assertThat(obligation()).as("rolled back with its transaction").isNull();
    }

    /** One-shot CSV tables are {@code ext.*}; an Entity reads {@code connector.*} only, so no metric is ever over one. */
    @Test
    void an_entity_cannot_read_a_one_shot_csv_table() {
        sql("CREATE TABLE IF NOT EXISTS ext.t_metric2156_oneshot (tenant_id bigint, order_no text)");
        try {
            String yaml = """
                kind: Entity
                name: AcmeTrigOneShot2156
                scopes: [desk]
                match: [order_no]
                sources:
                  - table: ext.t_metric2156_oneshot
                    map: { order_no: order_no }
                """;
            assertThatThrownBy(() -> entities.apply(new EntityManifestParser().parse(yaml), yaml, null, 1L))
                .hasMessageContaining("relation \"connector.ext.t_metric2156_oneshot\" does not exist");
        } finally {
            sql("DROP TABLE IF EXISTS ext.t_metric2156_oneshot");
            sql("DELETE FROM connector.entity_manifest WHERE name = 'acmetrigoneshot2156'");
        }
    }

    @Test
    void a_shared_metric_reaches_tenant_2s_run_and_an_own_metric_of_tenant_1_does_not() throws Exception {
        String yaml = metricYaml(SHARED, "materialize: true\nmeasures:\n  n: { count: rows }");
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
        sql("DELETE FROM core.metric_refresh WHERE metric IN ('" + SHARED + "', '" + METRIC + "')");
        UUID run = UUID.randomUUID();

        runCompleted.fireAsync(new ConnectorRunCompleted(CONNECTOR, 2L, run, Instant.now(),
            Set.of("connector." + TABLE))).toCompletableFuture().get(30, TimeUnit.SECONDS);

        assertThat(Jdbc.query(adminDs, "owed", "SELECT tenant_id || ' ' || metric FROM core.metric_refresh "
            + "ORDER BY 1", ps -> {}, rs -> rs.getString(1)).stream().filter(o -> o.contains("metric2156_trg")))
            .containsExactly("2 " + SHARED);
    }

    @Test
    void the_metrics_a_tenant_is_owed_are_the_valid_materialised_ones_of_its_universe() throws Exception {
        applied("metric2156_trg_off", "measures:\n  n: { count: rows }");
        applied("metric2156_trg_bad", "materialize: true\nmeasures:\n  n: { count: rows }");
        sql("UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'x' WHERE name = 'metric2156_trg_bad'");
        String shared = metricYaml(SHARED, "materialize: true\nmeasures:\n  n: { count: rows }");
        compiler.apply(MetricManifestParser.INSTANCE.parse(shared), shared, null, DeploymentTenancy.HUBADMIN_TENANT);
        MetricRefreshStore store = Arc.container().instance(MetricRefreshStore.class).get();

        try (Connection c = adminDs.getConnection()) {
            assertThat(store.materialisedOver(c, 1L, null)).extracting("metric").containsExactly(METRIC, SHARED);
            assertThat(store.materialisedOver(c, 1L, Set.of("connector." + TABLE))).extracting("metric")
                .containsExactly(METRIC, SHARED);
            assertThat(store.materialisedOver(c, DeploymentTenancy.HUBADMIN_TENANT, null))
                .as("the hub's own tenant is no member of a shared metric's universe").isEmpty();
            assertThat(store.materialisedOverEntity(c, DeploymentTenancy.HUBADMIN_TENANT, ENTITY)).isEmpty();
        }
    }

    @Test
    void a_resolution_decision_writes_the_obligation_in_its_transaction() {
        resolve("A1");

        assertThat(obligation()).startsWith("resolution ");
    }

    @Test
    void a_resolution_decision_rolled_back_leaves_none() {
        failEveryCommitOfTheMetric();

        assertThatThrownBy(() -> resolve("A2"))
            .hasStackTraceContaining("metric2156 trg refused");

        assertThat(obligation()).isNull();
        assertThat(Jdbc.exists(adminDs, "identity", "SELECT 1 FROM core.entity_identity WHERE entity_type = 'acmetrig2156'",
            ps -> {})).as("the decision itself rolled back").isFalse();
    }

    @Test
    void an_endpoint_purge_withdraws_the_generation_in_its_transaction() {
        seedEndpointWithRows();
        publishedGeneration();
        // at commit, inside the purge's own transaction: a current generation left would fail the commit
        sql("CREATE FUNCTION core.metric2156_trg_check() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER AS "
            + "$$ BEGIN IF EXISTS (SELECT 1 FROM core.metric_generation WHERE tenant_id = OLD.tenant_id "
            + "AND metric = '" + METRIC + "' AND current) THEN RAISE EXCEPTION 'metric2156 still serving at commit'; "
            + "END IF; RETURN NULL; END $$");
        sql("CREATE CONSTRAINT TRIGGER metric2156_trg_check AFTER DELETE ON connector." + TABLE
            + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION core.metric2156_trg_check()");
        assertThat(read()).isNotEmpty();

        assertThat(purge(true).statusCode()).as("a dry run withdraws nothing").isEqualTo(200);
        assertThat(currentGenerations()).isEqualTo(1);
        assertThat(obligation()).isNull();

        assertThat(purge(false).statusCode()).isEqualTo(200);

        assertThat(currentGenerations()).as("no read after the commit sees the old value").isZero();
        assertThat(read()).isEmpty();
        assertThat(obligation()).isEqualTo("purge null");
        assertThat(Jdbc.queryOne(adminDs, "floor", "SELECT withdrawn_seq IS NOT NULL FROM core.metric_refresh "
            + "WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC), rs -> rs.getBoolean(1)))
            .contains(true);
    }

    @Test
    void the_next_generation_reflects_the_purge() {
        seedEndpointWithRows();
        publishedGeneration();
        assertThat(read()).containsExactly(List.of("retail", "2"));

        assertThat(purge(false).statusCode()).isEqualTo(200);
        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.PUBLISHED);

        assertThat(read()).as("the purged rows are gone from the new generation").isEmpty();
        assertThat(currentGenerations()).isEqualTo(1);
    }

    /** #2855: the table stays for its other writer, and the metric over it stops serving the rows that left. */
    @Test
    void deleting_one_of_two_connectors_withdraws_the_generation() {
        seedEndpointWithRows();
        sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
        String second = "00000000-0000-0000-0000-000021560083";
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + second + "', 1, 'trg2-" + second
            + "', 'rest-generic')");
        try {
            for (String writer : List.of(CONNECTOR.toString(), second)) {
                sql("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
                    + "connector_id) VALUES (1, 'hybrid:connector." + TABLE + "', 'connector', '" + TABLE + "', '{}'::jsonb, '"
                    + writer + "')");
            }
            sql("UPDATE connector." + TABLE + " SET connector_id = '" + CONNECTOR + "'");
            publishedGeneration();
            assertThat(read()).isNotEmpty();

            given().headers(TestIdentity.tenantAndUser(1L)).when().delete("/api/platform/connectors/" + CONNECTOR)
                .then().statusCode(204);

            assertThat(currentGenerations()).as("no read sees the rows that left").isZero();
            assertThat(obligation()).isEqualTo("purge null");
            assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.PUBLISHED);
            assertThat(read()).isEmpty();
        } finally {
            sql("DELETE FROM connector.connector WHERE id = '" + second + "'");
        }
    }

    @Test
    void a_connector_delete_feeding_the_entity_is_still_refused() {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + CONNECTOR
            + "', 1, 'trg-" + CONNECTOR + "', 'rest-generic')");
        sql("UPDATE connector.dynamic_table SET connector_id = '" + CONNECTOR + "' WHERE table_schema = 'connector' "
            + "AND table_name = '" + TABLE + "' AND tenant_id = 1");

        given().headers(TestIdentity.tenantAndUser(1L))
            .when().delete("/api/platform/connectors/" + CONNECTOR)
            .then().statusCode(409);

        assertThat(Jdbc.exists(adminDs, "still there", "SELECT 1 FROM connector.connector WHERE id = ?",
            ps -> ps.setObject(1, CONNECTOR))).isTrue();
    }

    /** The production reshape of the source table (a widened column, same version): the numbers are the same. */
    @Test
    void a_reshape_writes_no_obligation() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            entities.reshape(c, "connector", TABLE, List.of("amount"),
                tx -> Jdbc.update(tx, "MetricTriggersIT.widen", "ALTER TABLE connector." + TABLE
                    + " ALTER COLUMN amount TYPE numeric", ps -> {}));
        }

        assertThat(obligation()).as("a reshape of the same computation").isNull();
        assertThat(Jdbc.queryOne(adminDs, "valid", "SELECT status FROM core.metric_manifest WHERE name = ?",
            ps -> ps.setString(1, METRIC), rs -> rs.getString(1))).contains("valid");
    }

    @Test
    void materialisedOver_finds_by_table_and_universe() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            MetricRefreshStore store = Arc.container().instance(MetricRefreshStore.class).get();
            assertThat(store.materialisedOver(c, 1L, Set.of("connector." + TABLE))).extracting("metric").containsExactly(METRIC);
            assertThat(store.materialisedOver(c, 1L, Set.of("connector." + OTHER_TABLE))).isEmpty();
            assertThat(store.materialisedOver(c, 1L, null)).extracting("metric").contains(METRIC);
        }
    }

    // ---- an Entity over another's view (final review, #2156 PR 2)

    @Test
    void a_run_on_the_inner_entitys_table_obliges_a_metric_over_the_outer_one() throws Exception {
        anOuterMetric();
        UUID run = UUID.randomUUID();

        fire(run, Set.of("connector." + TABLE));

        assertThat(obligation(OUTER)).isEqualTo("run " + run);
    }

    @Test
    void a_resolution_decision_on_the_inner_entity_obliges_a_metric_over_the_outer_one() {
        anOuterMetric();

        resolve("A3");

        assertThat(obligation(OUTER)).startsWith("resolution ");
    }

    @Test
    void the_outer_entity_reads_the_inner_ones_base_table() throws Exception {
        anOuterMetric();
        try (Connection c = adminDs.getConnection()) {
            assertThat(MetricWatermark.reads(c, 1L, OUTER_ENTITY)).hasValueSatisfying(r -> {
                assertThat(r.tables()).containsExactly("connector." + TABLE);
                assertThat(r.entities()).containsExactly(OUTER_ENTITY.toLowerCase(), ENTITY.toLowerCase());
            });
            MetricRefreshStore store = Arc.container().instance(MetricRefreshStore.class).get();
            assertThat(store.materialisedOver(c, 1L, Set.of("connector." + TABLE))).extracting("metric")
                .containsExactly(METRIC, OUTER);
            assertThat(store.materialisedOverEntity(c, 1L, ENTITY)).extracting("metric").containsExactly(METRIC, OUTER);
            assertThat(store.materialisedOverEntity(c, 1L, OUTER_ENTITY)).extracting("metric").containsExactly(OUTER);
        }
    }

    // ---- a run that changed nothing moves the date to what it attests, a mutation owes a build (#2168, #2343)

    /** A newer file holding the same rows: the date moves to when that file was written, never to the run's end. */
    @Test
    void an_unchanged_run_moves_the_date_to_what_it_attests_and_builds_nothing() throws Exception {
        builtOverAMutatingRun();
        Generation built = generation();
        assertThat(built.asOf()).isEqualTo(T1);
        assertThat(published()).as("the build published once").isEqualTo(1);

        for (Instant at : List.of(T2, T3)) { // alone, then in a series
            UUID unchanged = run("Completed", at);
            fire(unchanged, Set.of("connector." + TABLE));

            Generation now = generation();
            assertThat(now.asOf()).isEqualTo(at);
            assertThat(now.watermark()).contains(unchanged.toString());
            assertThat(List.of(now.id(), now.points(), now.computedAt()))
                .as("the same generation, not rebuilt").isEqualTo(List.of(built.id(), 1, built.computedAt()));
            assertThat(obligation()).as("no build is owed").isNull();
            assertThat(published()).as("a moved date publishes nothing (#2210)").isEqualTo(1);
        }
    }

    /** The expected file did not come: the run completed, read nothing, attests nothing. The date stays. */
    @Test
    void an_unchanged_run_that_attests_nothing_moves_no_date() throws Exception {
        builtOverAMutatingRun();
        Generation built = generation();

        UUID nothing = run("Completed", T2, null);
        fire(nothing, Set.of("connector." + TABLE));

        Generation now = generation();
        assertThat(now.watermark()).as("advanced: the generation names the run as read").contains(nothing.toString());
        assertThat(now.asOf()).as("the file did not come: the date stays").isEqualTo(T1);
        assertThat(List.of(now.id(), now.computedAt())).isEqualTo(List.of(built.id(), built.computedAt()));
        assertThat(obligation()).as("no build is owed").isNull();
    }

    @Test
    void a_changing_run_is_owed() throws Exception {
        builtOverAMutatingRun();
        Generation built = generation();
        UUID changing = run("Completed", T2);
        mutates(changing);

        fire(changing, Set.of("connector." + TABLE));

        assertThat(obligation()).isEqualTo("run " + changing);
        assertThat(generation()).as("the date waits for the build").isEqualTo(built);
    }

    @Test
    void an_unchanged_run_while_an_obligation_is_pending_advances_nothing() throws Exception {
        builtOverAMutatingRun();
        Generation built = generation();
        resolve("A4");
        String pending = obligation();
        assertThat(pending).startsWith("resolution ");

        fire(run("Completed", T2), Set.of("connector." + TABLE));

        assertThat(generation()).as("another path made it stale: no date moves").isEqualTo(built);
        assertThat(obligation()).isEqualTo(pending);
    }

    /** The hook's advance waits on the row a publish demotes, then finds it no longer current: it moves nothing. */
    @Test
    void an_advance_never_moves_a_generation_that_stopped_being_current() throws Exception {
        builtOverAMutatingRun();
        Generation built = generation();
        UUID unchanged = run("Completed", T2);

        CompletableFuture<?> hook = Jdbc.transaction(adminDs, "MetricTriggersIT.demote", c -> {
            Jdbc.update(c, "MetricTriggersIT.demote", "UPDATE core.metric_generation SET current = false WHERE id = ?",
                ps -> ps.setLong(1, built.id()));
            CompletableFuture<?> fired = runCompleted.fireAsync(new ConnectorRunCompleted(CONNECTOR, 1L, unchanged,
                Instant.now(), Set.of("connector." + TABLE))).toCompletableFuture();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Jdbc.exists(adminDs, "MetricTriggersIT.advanceWaits", "SELECT 1 FROM pg_stat_activity "
                + "WHERE wait_event_type = 'Lock' AND query LIKE 'UPDATE core.metric_generation SET watermark%'",
                ps -> {})) {
                if (fired.isDone() || System.nanoTime() > deadline) throw new AssertionError("no advance waited");
                Thread.sleep(20);
            }
            return fired;
        });
        hook.get(30, TimeUnit.SECONDS);

        assertThat(Jdbc.queryOne(adminDs, "MetricTriggersIT.asOf", "SELECT as_of FROM core.metric_generation "
            + "WHERE id = ?", ps -> ps.setLong(1, built.id()), rs -> Jdbc.instant(rs, 1))).contains(T1);
        assertThat(obligation()).as("a newer generation won: nothing is owed").isNull();
    }

    /** Ended one after the other, each event fired as its run ends: the changing run owes, whichever ends first. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_changed_and_an_unchanged_run_in_either_order_are_owed(boolean changedFirst) throws Exception {
        builtOverAMutatingRun();
        UUID changed = run("Running", null);
        mutates(changed); // its chunks committed while it runs
        UUID unchanged = run("Running", null);

        List<UUID> order = changedFirst ? List.of(changed, unchanged) : List.of(unchanged, changed);
        end(order.get(0), T2);
        fire(order.get(0), Set.of("connector." + TABLE));
        end(order.get(1), T3);
        fire(order.get(1), Set.of("connector." + TABLE));

        assertThat(obligation()).isEqualTo("run " + changed);
    }

    // --- a run ending during a build (#2170) ---

    /** The run's hook finds the build's obligation pending and does nothing; the recheck after the build owes it. */
    @Test
    void a_changing_run_ending_during_the_build_is_owed_once_it_publishes() throws Exception {
        builtOverAMutatingRun();
        owed();
        duringTheBuild(c -> {
            fire(changingRun(), Set.of("connector." + TABLE));
            assertThat(obligation()).as("the run's hook found the build's obligation pending").isEqualTo("run null");
        });

        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.PUBLISHED);

        assertThat(obligation()).isEqualTo("recheck null");
        assertThat(state()).isEqualTo(State.REFRESHING);
    }

    @Test
    void the_pending_obligation_keeps_its_cause_while_a_changing_run_ends() throws Exception {
        builtOverAMutatingRun();
        resolve("A1");
        String cause = obligation();
        assertThat(cause).startsWith("resolution ");
        duringTheBuild(c -> {
            fire(changingRun(), Set.of("connector." + TABLE));
            assertThat(obligation()).isEqualTo(cause);
        });

        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.PUBLISHED);

        assertThat(obligation()).isEqualTo("recheck null");
    }

    @Test
    void an_unchanged_run_ending_during_the_build_moves_the_date_and_owes_nothing() throws Exception {
        builtOverAMutatingRun();
        owed();
        duringTheBuild(c -> fire(run("Completed", T2), Set.of("connector." + TABLE)));

        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.PUBLISHED);

        assertThat(obligation()).isNull();
        assertThat(generation().asOf()).isEqualTo(T2);
    }

    /** {@code forget} dropped the generations and the obligations: the recheck never brings the metric back. */
    @ParameterizedTest
    @ValueSource(strings = {"off", "invalid"})
    void a_metric_switched_off_or_invalidated_during_the_build_is_not_owed_again(String how) throws Exception {
        builtOverAMutatingRun();
        owed();
        duringTheBuild(c -> {
            changingRun();
            if (how.equals("off")) applied(METRIC, "materialize: false\nby: [segment]\nmeasures:\n  n: { count: rows }");
            else appliedEntity("order_no: order_no, amount: amount"); // the metric grouping by segment turns invalid
        });

        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.SUPERSEDED);

        assertThat(obligation()).isNull();
        assertThat(allGenerations()).isZero();
    }

    /** The re-apply's obligation is newer than the build's: the ending leaves it, and the recheck never replaces it. */
    @Test
    void a_reapply_during_the_build_keeps_its_apply_obligation() throws Exception {
        builtOverAMutatingRun();
        owed();
        duringTheBuild(c -> {
            changingRun();
            applied(METRIC, "materialize: true\nby: [segment]\nmeasures:\n  n: { count: rows }", "Orders again");
        });

        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.SUPERSEDED);

        assertThat(obligation()).isEqualTo("apply null");
    }

    @Test
    void a_recheck_that_fails_leaves_the_build_published() throws Exception {
        builtOverAMutatingRun();
        owed();
        failEveryCommitOfTheMetric(); // after owed(): only the recheck's write fails
        duringTheBuild(c -> changingRun());

        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.PUBLISHED);

        assertThat(obligation()).isNull();
        assertThat(currentGenerations()).isEqualTo(1);
    }

    // ---- after a failed computation (#2897)

    /** A corrected file waited for the retry, up to an hour. */
    @Test
    void a_run_that_changes_rows_makes_a_failed_computation_due_now() throws Exception {
        builtOverAMutatingRun();
        owed();
        failed(6);
        long token = due().requestSeq();
        UUID corrected = changingRun();

        fire(corrected, Set.of("connector." + TABLE));

        assertThat(nextAttemptIsDue()).isTrue();
        assertThat(obligation()).isEqualTo("run " + corrected);
        assertThat(due().requestSeq()).as("a build of the old rows still running never pushes it back").isGreaterThan(token);
    }

    /** The same file again, or a run of another table: the same rows would fail again, and the retry keeps its time. */
    @Test
    void a_run_that_changes_nothing_the_metric_reads_leaves_the_retry_where_it_is() throws Exception {
        builtOverAMutatingRun();
        owed();
        failed(6);

        fire(run("Completed", T2), Set.of("connector." + TABLE));
        assertThat(nextAttemptIsDue()).as("the run changed nothing").isFalse();

        UUID elsewhere = run("Completed", T3);
        try (Connection c = adminDs.getConnection()) {
            RunMutations.record(c, 1L, elsewhere, "connector", OTHER_TABLE, 1, 0);
        }
        fire(elsewhere, Set.of("connector." + TABLE, "connector." + OTHER_TABLE));
        assertThat(nextAttemptIsDue()).as("the run changed another table").isFalse();
        assertThat(obligation()).startsWith("run ").doesNotContain(elsewhere.toString());
    }

    /** Too heavy for its budget: every run would hold the one worker for the whole of it again. */
    @Test
    void a_run_that_changes_rows_leaves_a_computation_out_of_time_to_its_retry() throws Exception {
        builtOverAMutatingRun();
        owed();
        failed(6);
        sql("UPDATE core.metric_refresh SET last_error = 'timeout' WHERE tenant_id = 1 AND metric = '" + METRIC + "'");

        fire(changingRun(), Set.of("connector." + TABLE));

        assertThat(nextAttemptIsDue()).isFalse();
    }

    /** The worker writes the timeout while the hook judges the row as it was: the timeout stands, and its wait with it. */
    @Test
    void a_timeout_written_while_the_run_lands_keeps_its_wait() throws Exception {
        builtOverAMutatingRun();
        owed();
        failed(1);
        UUID corrected = changingRun();
        CompletableFuture<?> hook;
        try (Connection worker = adminDs.getConnection()) {
            worker.setAutoCommit(false);
            Jdbc.update(worker, "timeout", "UPDATE core.metric_refresh SET last_error = 'timeout', attempts = attempts + 1, "
                + "next_attempt_at = now() + interval '1 hour' WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC));
            hook = runCompleted.fireAsync(new ConnectorRunCompleted(CONNECTOR, 1L, corrected, Instant.now(),
                Set.of("connector." + TABLE))).toCompletableFuture();
            LockWaits.awaitBlockedBy(adminDs, worker);
            worker.commit();
        }
        hook.get(30, TimeUnit.SECONDS);

        assertThat(nextAttemptIsDue()).isFalse();
    }

    /** The other order: the run lands during the build, then the build runs out of time. Neither does the next run restart it. */
    @Test
    void a_run_that_lands_before_the_timeout_does_not_skip_its_wait() throws Exception {
        builtOverAMutatingRun();
        owed();
        failed(1);
        Due building = due();
        fire(changingRun(), Set.of("connector." + TABLE));
        assertThat(nextAttemptIsDue()).isTrue();

        Arc.container().instance(MetricRefreshStore.class).get().ended(1L, METRIC, building.requestSeq(),
            building.definitionVersion(), MaterializeOutcome.TIMEOUT, "timeout");
        assertThat(nextAttemptIsDue()).isFalse();

        fire(changingRun(), Set.of("connector." + TABLE));
        assertThat(nextAttemptIsDue()).isFalse();
    }

    /** A computation never tried yet reads the corrected rows by itself: its request is left as it is. */
    @Test
    void a_run_that_changes_rows_leaves_a_computation_not_tried_yet_alone() throws Exception {
        builtOverAMutatingRun();
        owed();
        long token = due().requestSeq();

        fire(changingRun(), Set.of("connector." + TABLE));

        assertThat(due().requestSeq()).isEqualTo(token);
    }

    // ---- helpers

    /** Tenant 1's owed build failed {@code attempts} times, the next one an hour away. */
    private void failed(int attempts) {
        sql("UPDATE core.metric_refresh SET attempts = " + attempts + ", last_error = 'x', next_attempt_at = now() + "
            + "interval '1 hour' WHERE tenant_id = 1 AND metric = '" + METRIC + "'");
    }

    private boolean nextAttemptIsDue() {
        return Jdbc.queryOne(adminDs, "due", "SELECT next_attempt_at <= now() FROM core.metric_refresh WHERE tenant_id = 1 "
            + "AND metric = ?", ps -> ps.setString(1, METRIC), rs -> rs.getBoolean(1)).orElseThrow();
    }

    /** A build of tenant 1's metric is owed, at version 1, for a run. */
    private void owed() {
        sql("INSERT INTO core.metric_refresh (tenant_id, metric, request_seq, definition_version, reason, requested_at, "
            + "next_attempt_at) VALUES (1, '" + METRIC + "', nextval('core.metric_request_seq'), 1, 'run', now(), now())");
    }

    /** Runs {@code body} between the next build's commit and its publish. */
    private void duringTheBuild(Jdbc.TxBody body) {
        materializer.hookForTest(Stage.BETWEEN_BUILD_AND_PUBLISH, body);
    }

    private State state() {
        return reader.read(1L, METRIC, 100).materialized().orElseThrow().state();
    }

    /** Every generation of tenant 1's metric, current or not. */
    private long allGenerations() {
        return Jdbc.queryOne(adminDs, "generations", "SELECT count(*) FROM core.metric_generation WHERE tenant_id = 1 "
            + "AND metric = ?", ps -> ps.setString(1, METRIC), rs -> rs.getLong(1)).orElseThrow();
    }

    /** The shared Entity over the table, mapping {@code map}. */
    private void appliedEntity(String map) {
        String yaml = """
            kind: Entity
            name: AcmeTrig2156
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_metric2156_trg
                map: { %s }
            """.formatted(map);
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    /** A run of the connector that changed the table, ended at T2: what a build's snapshot taken before misses. */
    private UUID changingRun() throws SQLException {
        UUID changing = run("Completed", T2);
        mutates(changing);
        return changing;
    }

    /** A current generation, as the #2168 tests compare it. */
    private record Generation(long id, int points, Instant computedAt, Instant asOf, String watermark) {}

    /** Tenant 1's {@code metric.published} events of the metric. */
    private long published() {
        return Jdbc.queryOne(adminDs, "MetricTriggersIT.published", "SELECT count(*) FROM core.event_outbox "
            + "WHERE tenant_id = 1 AND event_type = 'metric.published' AND source = ?",
            ps -> ps.setString(1, "metric:" + METRIC), rs -> rs.getLong(1)).orElseThrow();
    }

    private Generation generation() {
        return Jdbc.queryOne(adminDs, "MetricTriggersIT.generation", "SELECT id, points, computed_at, as_of, "
            + "watermark::text FROM core.metric_generation WHERE tenant_id = 1 AND metric = ? AND current",
            ps -> ps.setString(1, METRIC), rs -> new Generation(rs.getLong(1), rs.getInt(2), Jdbc.instant(rs, 3),
                Jdbc.instant(rs, 4), rs.getString(5))).orElseThrow();
    }

    /** A connector of tenant 1 writing the table, a row in it, a run of it that changed it, and a generation over it. */
    private void builtOverAMutatingRun() throws SQLException {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + CONNECTOR
            + "', 1, 'trg-" + CONNECTOR + "', 'csv-file')");
        sql("UPDATE connector.dynamic_table SET connector_id = '" + CONNECTOR + "' WHERE table_schema = 'connector' "
            + "AND table_name = '" + TABLE + "' AND tenant_id = 1");
        sql("INSERT INTO connector." + TABLE + " (tenant_id, id, external_id, order_no, segment, amount) "
            + "VALUES (1, 1, 'A', 'A', 'retail', 10)");
        mutates(run("Completed", T1));
        publishedGeneration();
    }

    /**
     * A run of the connector that read a file written at {@code at}: started then, ended a minute later; a completed
     * one attests {@code at}. {@code at} null for one still running, started now.
     */
    private UUID run(String status, Instant at) {
        return run(status, at, "Completed".equals(status) ? at : null);
    }

    /** {@link #run(String, Instant)}, attesting {@code attested} (null: nothing, as a run that found no new file). */
    private UUID run(String status, Instant at, Instant attested) {
        return Jdbc.queryOne(adminDs, "MetricTriggersIT.run", "INSERT INTO connector.connector_run (tenant_id, "
            + "connector_id, status, sync_mode, triggered_by, started_at, ended_at, source_coverage_at) VALUES (1, ?, ?, "
            + "'Incremental', 'test', coalesce(?, now()), ?, ?) RETURNING id", ps -> {
                ps.setObject(1, CONNECTOR);
                ps.setString(2, status);
                ps.setTimestamp(3, at == null ? null : Timestamp.from(at));
                ps.setTimestamp(4, at == null ? null : Timestamp.from(at.plusSeconds(60)));
                ps.setTimestamp(5, attested == null ? null : Timestamp.from(attested));
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private void end(UUID run, Instant endedAt) {
        Jdbc.update(adminDs, "MetricTriggersIT.end", "UPDATE connector.connector_run SET status = 'Completed', "
            + "ended_at = ? WHERE id = ?", ps -> {
                ps.setTimestamp(1, Timestamp.from(endedAt));
                ps.setObject(2, run);
            });
    }

    /** The run changed a row of the table, as a write records it. */
    private void mutates(UUID run) throws SQLException {
        try (Connection c = adminDs.getConnection()) {
            RunMutations.record(c, 1L, run, "connector", TABLE, 1, 0);
        }
    }

    /** An Entity over {@code ENTITY}'s view, shared, and tenant 1's materialised metric over it; no obligation pending. */
    private void anOuterMetric() {
        String entity = """
            kind: Entity
            name: AcmeTrigOuter2156
            scopes: [desk]
            match: [order_no]
            sources:
              - table: v_acmetrig2156
                map: { order_no: order_no, segment: segment }
            """;
        assertThat(entities.apply(new EntityManifestParser().parse(entity), entity, null,
            DeploymentTenancy.HUBADMIN_TENANT)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        String yaml = metricYaml(OUTER, "materialize: true\nby: [segment]\nmeasures:\n  n: { count: rows }")
            .replace("entity: " + ENTITY, "entity: " + OUTER_ENTITY);
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
        sql("DELETE FROM core.metric_refresh WHERE metric IN ('" + METRIC + "', '" + OUTER + "')");
    }

    /** The metric's obligations fail the transaction that wrote them, at its commit: scoped to it, so no other test's write is hit. */
    private void failEveryCommitOfTheMetric() {
        sql("CREATE FUNCTION core.metric2156_trg_fail() RETURNS trigger LANGUAGE plpgsql AS "
            + "$$ BEGIN RAISE EXCEPTION 'metric2156 trg refused'; END $$");
        sql("CREATE CONSTRAINT TRIGGER metric2156_trg_fail AFTER INSERT ON core.metric_refresh "
            + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.metric = '" + METRIC + "') "
            + "EXECUTE FUNCTION core.metric2156_trg_fail()");
    }

    private void fire(UUID run, Set<String> tables) throws Exception {
        runCompleted.fireAsync(new ConnectorRunCompleted(CONNECTOR, 1L, run, Instant.now(), tables))
            .toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private void resolve(String key) {
        EntityManifest.CascadeRule rule = new EntityManifest.CascadeRule("code",
            new EntityManifest.Exact(List.of("order_no"), List.of("clean")), null);
        resolver.resolve(1L, "acmetrig2156", "erp", key, List.of(rule), Map.of("order_no", key), null);
    }

    /** {@code "<reason> <triggering run or null>"} of tenant 1's obligation for the metric, or null when there is none. */
    private String obligation() {
        return obligation(METRIC);
    }

    private String obligation(String metric) {
        return Jdbc.queryOne(adminDs, "obligation", "SELECT reason || ' ' || coalesce(triggering_run_id::text, 'null') "
            + "FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, metric),
            rs -> rs.getString(1)).orElse(null);
    }

    private int currentGenerations() {
        return Jdbc.queryOne(adminDs, "current", "SELECT count(*) FROM core.metric_generation WHERE tenant_id = 1 "
            + "AND metric = ? AND current", ps -> ps.setString(1, METRIC), rs -> rs.getInt(1)).orElseThrow();
    }

    private Due due() {
        return Jdbc.queryOne(adminDs, "due", "SELECT tenant_id, metric, request_seq, definition_version, attempts "
            + "FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, METRIC),
            rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5))).orElseThrow();
    }

    /** Two rows of the endpoint (retail) and a current generation built from them. */
    private void publishedGeneration() {
        owed();
        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.PUBLISHED);
        assertThat(obligation()).isNull();
    }

    private void seedEndpointWithRows() {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + CONNECTOR
            + "', 1, 'trg-" + CONNECTOR + "', 'rest-generic')");
        sql("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('"
            + ENDPOINT + "', '" + CONNECTOR + "', 1, 'ep', '/', "
            + "'{\"target\":{\"table\":\"connector." + TABLE + "\"}}'::jsonb)");
        for (String key : List.of("A", "B")) {
            sql("INSERT INTO connector." + TABLE + " (tenant_id, id, external_id, endpoint_id, connector_id, order_no, "
                + "segment, amount) VALUES (1, 1, '" + key + "', '" + ENDPOINT + "', '" + CONNECTOR + "', '" + key
                + "', 'retail', 10)");
        }
    }

    private Response purge(boolean dryRun) {
        return given().headers(TestIdentity.tenantAndUser(1L)).when().post("/api/platform/connectors/" + CONNECTOR
            + "/endpoints/" + ENDPOINT + "/purge" + (dryRun ? "?dryRun=true" : ""));
    }

    /** The published view's rows as text: segment, n, read as the Ask reads, the readonly pool bound to tenant 1. */
    private List<List<String>> read() {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, 1L);
                return Jdbc.query(c, "MetricTriggersIT.read", "SELECT segment, n::text FROM "
                    + MetricCompiler.viewName(METRIC) + " ORDER BY segment", ps -> {},
                    rs -> List.of(rs.getString(1), rs.getString(2)));
            }
        });
    }

    private void applied(String name, String spec) {
        applied(name, spec, "Orders");
    }

    private void applied(String name, String spec, String title) {
        String yaml = metricYaml(name, spec, title);
        assertThat(compiler.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    private static String metricYaml(String name, String spec) {
        return metricYaml(name, spec, "Orders");
    }

    private static String metricYaml(String name, String spec, String title) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: %s
              source:
                entity: AcmeTrig2156
            """.formatted(name, title) + spec.indent(2);
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
