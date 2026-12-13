package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.event.EventOutboxRow.Position;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * #1351, the apply-after-cursor case: a Process applied once the consumer has passed a run's mark
 * never saw that run's rows, so the run must not read as evaluated.
 */
@QuarkusTest
class RunEvaluationIT {

    private static final long TENANT = 13510L;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessManifestStore store;
    @Inject EntityProcessTargets targets;
    @Inject EntityRegistry entities;

    @Test
    void a_process_applied_after_the_run_started_does_not_make_it_evaluated() {
        apply("p-" + System.nanoTime());
        // Mark 0: whatever the process cursor is, it has passed it.
        UUID run = seedEndedRun(store.processSet(TENANT, null).fingerprint());
        given().headers(TestIdentity.tenantAndUser(TENANT)).when().get("/api/platform/runs/" + run)
            .then().statusCode(200).body("evaluated", equalTo(true));

        // Applied after the run started — no clock involved: the set itself changed.
        apply("q-" + System.nanoTime());
        given().headers(TestIdentity.tenantAndUser(TENANT)).when().get("/api/platform/runs/" + run)
            .then().statusCode(200).body("evaluated", nullValue());
    }

    @Test
    void re_applying_or_disabling_a_process_after_the_run_started_changes_the_set() {
        String name = "r-" + System.nanoTime();
        apply(name);
        String atStart = store.processSet(TENANT, null).fingerprint();
        apply(name);
        String reApplied = store.processSet(TENANT, null).fingerprint();
        store.setEnabled(TENANT, name, false);
        assertThat(reApplied).isNotEqualTo(atStart);
        assertThat(store.processSet(TENANT, null).fingerprint()).isNotEqualTo(reApplied);
    }

    /**
     * #2391, the read: a run is judged against the processes on the readers it stored. One on another table applied,
     * re-applied or disabled leaves it evaluated; one on its own table applied makes it unknowable.
     */
    @Test
    void only_a_process_reading_the_run_s_table_changes_its_answer() {
        String own = "connector.t_own_" + System.nanoTime();
        String other = "connector.t_other_" + System.nanoTime();
        apply("own-" + System.nanoTime(), own);
        UUID run = seedEndedRun(targets.readersOf(TENANT, own));
        assertThat(evaluated(run)).isTrue();

        String elsewhere = "other-" + System.nanoTime();
        apply(elsewhere, other);
        apply(elsewhere, other);
        store.setEnabled(TENANT, elsewhere, false);
        assertThat(evaluated(run)).as("a process on another table is none of the run's").isTrue();

        apply("own-" + System.nanoTime(), own);
        assertThat(evaluated(run)).as("a process on its own table may never have seen its rows").isNull();
    }

    /**
     * #2422: a row the consumer has passed but a Process holds parked — its watch baselining, a clock's run reading
     * every row (#2409) — is not evaluated yet: the run says so until the row is decided, whatever the cursor says. Any
     * parked subject holds it: a parked row keeps its event's id, not its place in the outbox's order.
     */
    @Test
    void a_run_whose_rows_a_process_holds_parked_is_not_evaluated_until_they_are_decided() {
        String table = "connector.t_parked_" + System.nanoTime();
        String name = "parked-" + System.nanoTime();
        apply(name, table);
        Position cursor = Jdbc.queryOne(adminDs, "RunEvaluationIT.cursor",
            "SELECT last_xact_id, last_event_id FROM core.event_consumer WHERE consumer_name = ?",
            ps -> ps.setString(1, ProcessConsumer.CONSUMER_NAME),
            rs -> new Position(rs.getLong(1), rs.getLong(2))).orElse(Position.ORIGIN);
        List<String> readers = targets.readersOf(TENANT, table);
        UUID run = seedEndedRun(readers, store.processSet(TENANT, readers).fingerprint(), cursor);
        assertThat(evaluated(run)).isTrue();

        RowWatchFixture.baselining(adminDs, TENANT, name);
        UUID process = Jdbc.queryOne(adminDs, "RunEvaluationIT.process", "SELECT id FROM core.process_manifest WHERE "
            + "tenant_id = ? AND name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, name);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        try {
            Jdbc.transaction(adminDs, "RunEvaluationIT.park", c -> {
                RowWatchStore.park(c, TENANT, process, RowSubject.ofRow(7), cursor.id() + 1);
            });
            assertThat(evaluated(run)).as("a subject held parked, whatever event parked it: not decided yet").isFalse();
        } finally {
            Jdbc.transaction(adminDs, "RunEvaluationIT.unpark", c -> {
                RowWatchStore.unpark(c, TENANT, process, 10);
            });
        }
        assertThat(evaluated(run)).as("decided: the run is evaluated").isTrue();
    }

    /** #2391: an enabled process elsewhere in the tenant evaluates nothing of a run whose table none reads. */
    @Test
    void a_run_whose_table_no_enabled_process_reads_is_not_claimed_evaluated() {
        apply("elsewhere-" + System.nanoTime(), "connector.t_x");
        UUID run = seedEndedRun(targets.readersOf(TENANT, "connector.t_unread_" + System.nanoTime()));
        assertThat(store.processSet(TENANT, null).anyEnabled()).isTrue();
        assertThat(evaluated(run)).isNull();
    }

    /**
     * #2391: a process on an Entity that fuses the run's table reads it as the consumer passes; one on an Entity that
     * only joins it is evaluated later, by the lookup fan-out — the run cannot tell, and says so.
     */
    @Test
    void an_entity_fusing_the_table_reads_it_one_joining_it_does_not() {
        long n = System.nanoTime();
        String source = "t_src_" + n;
        String lookup = "t_lookup_" + n;
        String entity = "Eval" + n;
        entities.put(new EntityManifestParser().parse("""
            kind: Entity
            name: %s
            match: [code]
            scopes: [s]
            sources:
              - table: %s
                map: { code: code, ref: ref }
            joins:
              - table: %s
                from: ref
                to: ref
                map: { label: label }
            """.formatted(entity, source, lookup)), TENANT);
        try {
            apply("on-entity-" + n, "connector.v_" + entity.toLowerCase(Locale.ROOT));
            UUID onSource = seedEndedRun(targets.readersOf(TENANT, "connector." + source));
            UUID onLookup = seedEndedRun(targets.readersOf(TENANT, "connector." + lookup));

            assertThat(evaluated(onSource)).as("the fusing Entity's process reads the source as the cursor passes").isTrue();
            assertThat(evaluated(onLookup)).as("the joining Entity's process decides after the fan-out").isNull();
        } finally {
            entities.remove(entity);
        }
    }

    /**
     * #2391: the readers are taken once, at the start. An Entity fusing the run's table applied afterwards, with a
     * process on its view, does not turn the run's final answer into another.
     */
    @Test
    void an_entity_applied_after_the_start_does_not_change_a_final_answer() {
        long n = System.nanoTime();
        String table = "connector.t_late_" + n;
        String entity = "Late" + n;
        apply("own-" + n, table);
        UUID run = seedEndedRun(targets.readersOf(TENANT, table));
        assertThat(evaluated(run)).isTrue();

        entities.put(new EntityManifestParser().parse("""
            kind: Entity
            name: %s
            match: [code]
            scopes: [s]
            sources:
              - table: %s
                map: { code: code }
            """.formatted(entity, table.substring("connector.".length()))), TENANT);
        try {
            apply("on-late-" + n, "connector.v_" + entity.toLowerCase(Locale.ROOT));
            assertThat(evaluated(run)).isTrue();
        } finally {
            entities.remove(entity);
        }
    }

    /** #2212, §13: a Process watching a metric reads no run's rows, so it changes nothing a run reports. */
    @Test
    void a_metric_process_is_not_evaluated_by_a_run() {
        String name = "eval-on-metric-" + UUID.randomUUID().toString().substring(0, 8);
        ProcessManifestStore.ProcessSet before = store.processSet(TENANT, null);
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_metric, emit_type, enabled) "
            + "VALUES (" + TENANT + ", '" + name + "', 'x', 'supply', 'coverage_by_article', 'decision.low', true)");
        try {
            assertThat(store.processSet(TENANT, null).anyEnabled()).isEqualTo(before.anyEnabled());
            assertThat(store.processSet(TENANT, null).fingerprint()).isEqualTo(before.fingerprint());
        } finally {
            exec("DELETE FROM core.process_manifest WHERE tenant_id = " + TENANT + " AND name = '" + name + "'");
        }
    }

    private void apply(String name) {
        apply(name, "connector.t_x");
    }

    private void apply(String name, String table) {
        store.upsert(TENANT, new ProcessManifestParser().parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: s
              on: { event: data.row.changed, table: %s }
              when: ["a=1"]
              emit: { type: decision.x, message: m }
            """.formatted(name, table)), "kind: Process", null);
    }

    private Boolean evaluated(UUID run) {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).when().get("/api/platform/runs/" + run)
            .then().statusCode(200).extract().path("evaluated");
    }

    /** A run from before V139, or whose table is not known: judged against every row process of the tenant. */
    private UUID seedEndedRun(String processSet) {
        return seedEndedRun(null, processSet);
    }

    /** A run that started with {@code readers} as its start computes them: their fingerprint, taken now. */
    private UUID seedEndedRun(List<String> readers) {
        return seedEndedRun(readers, store.processSet(TENANT, readers).fingerprint());
    }

    /** A run that started with {@code readers} and ended; mark 0, which the cursor has passed. */
    private UUID seedEndedRun(List<String> readers, String processSet) {
        return seedEndedRun(readers, processSet, null);
    }

    /** {@link #seedEndedRun(List, String)}, its mark {@code mark} when given: the cursor's own place. */
    private UUID seedEndedRun(List<String> readers, String processSet,
                              Position mark) {
        UUID connector = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        exec("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, sync_mode, skip_policy) "
           + "VALUES ('" + connector + "', " + TENANT + ", 'eval-" + connector + "', 'csv-file', '{}'::jsonb, true, "
           + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":100}'::jsonb)");
        Jdbc.update(adminDs, "RunEvaluationIT", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, status, "
           + "sync_mode, triggered_by, started_at, ended_at, outbox_high_water, outbox_high_water_xact, process_set, "
           + "process_readers) VALUES (?, ?, ?, 'Completed', 'Incremental', 'manual', NOW() - INTERVAL '30 minutes', "
           + "NOW() - INTERVAL '29 minutes', ?, ?, ?, ?::text[])", ps -> {
               ps.setObject(1, run);
               ps.setLong(2, TENANT);
               ps.setObject(3, connector);
               ps.setLong(4, mark == null ? 0 : mark.id());
               if (mark == null) ps.setNull(5, Types.BIGINT);
               else ps.setLong(5, mark.xact());
               ps.setString(6, processSet);
               ProcessManifestStore.bindTables(ps, 7, readers);
           });
        return run;
    }

    private void exec(String sql) {
        Jdbc.update(adminDs, "RunEvaluationIT", sql, ps -> {});
    }
}
