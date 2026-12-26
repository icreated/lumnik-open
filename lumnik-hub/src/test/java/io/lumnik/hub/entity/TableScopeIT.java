package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2729: which scopes carry a table now, as the schema card says it. */
@QuarkusTest
class TableScopeIT {

    private static final long T = 7729L;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject DynamicTableRegistry registry;

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE tenant_id = " + T);
        execSql(adminDs, "DELETE FROM connector.connector WHERE tenant_id = " + T);
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name LIKE 'tablescope%'");
    }

    private void writer(String table, String tags, boolean deleted) {
        UUID id = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, org_id, name, type_id, config, tags, deleted_at) VALUES ('"
            + id + "', " + T + ", 0, '" + id + "', 'csv-file', '{}', " + tags + ", " + (deleted ? "now()" : "NULL") + ")");
        execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (" + T + ", '" + id + "', 'connector', '" + table + "', '{}'::jsonb, '" + id + "')");
    }

    private boolean carried(String scope, String table) {
        return Jdbc.transaction(adminDs, "TableScopeIT", (Jdbc.TxFunction<Boolean>) c -> {
            boolean carried = TableScope.carried(c, T, scope, table);
            assertThat(TableScope.held(c, T, scope, table)).as("one rule, held or not").isEqualTo(carried);
            return carried;
        });
    }

    @Test
    void a_table_is_carried_by_the_scopes_every_writer_has() {
        writer("t_shared", "'{desk,lab}'", false);
        assertThat(carried("desk", "connector.t_shared")).isTrue();
        assertThat(carried("finance", "connector.t_shared")).isFalse();

        writer("t_shared", "'{lab}'", false);
        assertThat(carried("desk", "connector.t_shared")).as("another connector writes it too").isFalse();
        assertThat(carried("lab", "connector.t_shared")).isTrue();
    }

    @Test
    void a_connector_without_a_scope_serves_none_and_a_deleted_one_counts_no_more() {
        writer("t_none", "'{}'", false);
        assertThat(carried("desk", "connector.t_none")).isFalse();
        writer("t_gone", "'{lab}'", true);
        assertThat(carried("desk", "connector.t_gone")).isTrue();
    }

    @Test
    void a_view_is_carried_by_its_entitys_scopes_for_the_tenants_that_read_it() {
        execSql(adminDs, "INSERT INTO connector.entity_manifest (name, yaml_text, scopes, owner_tenant_id) VALUES "
            + "('tablescopeown', 'x', '{desk}', " + T + "), ('tablescopeother', 'x', '{desk}', 1), ('tablescopeshared', 'x', '{desk}', NULL)");

        assertThat(carried("desk", "connector.v_tablescopeown")).isTrue();
        assertThat(carried("lab", "connector.v_tablescopeown")).isFalse();
        assertThat(carried("desk", "connector.v_tablescopeshared")).isTrue();
        assertThat(carried("desk", "connector.v_tablescopeother")).as("another tenant's Entity").isFalse();
        assertThat(carried("desk", "connector.v_tablescopenone")).as("no Entity").isFalse();
    }

    /** #2761: what is written on the answer is written while it is true: a re-tag, an Entity's apply wait for it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {"connector.t_heldwriter| UPDATE connector.connector SET tags = '{lab}' WHERE tenant_id = 7729",
        "connector.v_tablescopeheld| UPDATE connector.entity_manifest SET scopes = '{lab}' WHERE name = 'tablescopeheld'"})
    void a_held_answer_makes_a_move_wait(String table, String move) {
        writer("t_heldwriter", "'{desk}'", false);
        execSql(adminDs, "INSERT INTO connector.entity_manifest (name, yaml_text, scopes, owner_tenant_id) VALUES "
            + "('tablescopeheld', 'x', '{desk}', " + T + ")");

        Jdbc.transaction(adminDs, "TableScopeIT.held", c -> {
            assertThat(TableScope.held(c, T, "desk", table)).isTrue();
            assertThatThrownBy(() -> execSql(adminDs, "SET LOCAL lock_timeout = '300ms'; " + move))
                .hasStackTraceContaining("lock timeout");
            assertThat(TableScope.carried(c, T, "desk", table)).isTrue();
        });

        execSql(adminDs, move);
        assertThat(carried("desk", table)).isFalse();
    }

    private void register(Connection c, UUID connector) {
        registry.register(c, T, "race-" + connector, "connector", "t_race", Map.of("code", "TEXT"), connector);
    }

    private UUID connector(String tags) {
        UUID id = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, org_id, name, type_id, config, tags) VALUES ('" + id
            + "', " + T + ", 0, '" + id + "', 'csv-file', '{}', " + tags + ")");
        return id;
    }

    /**
     * #2761 review: a connector out of the scope writes the table for the first time. No row of it was there to lock, so
     * its registration committed between the answer and what was written on it.
     */
    @Test
    void a_new_writer_waits_for_what_is_written_on_a_held_answer() throws Exception {
        writer("t_race", "'{desk}'", false);
        UUID stranger = connector("'{lab}'");
        CompletableFuture<Void> registration = new CompletableFuture<>();

        Jdbc.transaction(adminDs, "TableScopeIT.emission", c -> {
            assertThat(TableScope.held(c, T, "desk", "connector.t_race")).isTrue();
            CompletableFuture.runAsync(() -> Jdbc.transaction(adminDs, "TableScopeIT.registration",
                    (Jdbc.TxBody) r -> register(r, stranger)), TestThreads.OWN)
                .whenComplete((_, failed) -> complete(registration, failed));
            LockWaits.awaitBlockedBy(adminDs, c);
            assertThat(registration).as("the registration waits for the emission's commit").isNotDone();
            assertThat(TableScope.carried(c, T, "desk", "connector.t_race")).isTrue();
        });

        registration.get(20, TimeUnit.SECONDS);
        assertThat(carried("desk", "connector.t_race")).isFalse();
    }

    /** The other order: the registration is in flight, and the answer waits for it instead of missing it. */
    @Test
    void a_held_answer_waits_for_a_writer_registering() throws Exception {
        writer("t_race", "'{desk}'", false);
        UUID stranger = connector("'{lab}'");
        AtomicReference<CompletableFuture<Boolean>> emission = new AtomicReference<>();

        Jdbc.transaction(adminDs, "TableScopeIT.registration", c -> {
            register(c, stranger);
            emission.set(CompletableFuture.supplyAsync(() -> Jdbc.transaction(adminDs, "TableScopeIT.emission",
                (Jdbc.TxFunction<Boolean>) e -> TableScope.held(e, T, "desk", "connector.t_race")), TestThreads.OWN));
            LockWaits.awaitBlockedBy(adminDs, c);
        });

        assertThat(emission.get().get(20, TimeUnit.SECONDS)).as("the new writer is seen").isFalse();
    }

    private static void complete(CompletableFuture<Void> f, Throwable failed) {
        if (failed == null) f.complete(null);
        else f.completeExceptionally(failed);
    }
}
