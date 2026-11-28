package io.lumnik.hub.entity.resolution;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.event.consumer.SchedulerPausedProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2164: the incremental pass reads a source by the run column its table carries. A {@code t_*} table filters on
 * {@code _run_id}; a hybrid (REST) table on {@code _changed_run_id}, the run that last changed each row. A recorded
 * hybrid table with neither (one no write has retrofitted yet) holds no row of this run: skipped, its entity covered
 * (the pass returns; a failed entity rethrows and is never covered, #748). Any other table with neither fails closed.
 */
@QuarkusTest
@TestProfile(SchedulerPausedProfile.class)
class EntityResolutionRunColumnIT {

    private static final AtomicLong NEXT_TENANT = new AtomicLong(98_400);

    @Inject EntityResolutionPass pass;
    @Inject EntityRegistry registry;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final List<String> tables = new ArrayList<>();
    private final Map<String, EntityManifest> entities = new HashMap<>();

    @AfterEach
    void clean() {
        entities.values().forEach(m -> registry.remove(m.name()));
        for (String t : tables) {
            sql("DROP TABLE IF EXISTS connector." + t);
            sql("DELETE FROM connector.hybrid_table WHERE table_schema = 'connector' AND table_name = '" + t + "'");
            sql("DELETE FROM core.entity_identity WHERE source = '" + t + "'");
        }
    }

    @Test
    void a_hybrid_source_resolves_the_rows_its_run_changed() {
        long tenant = NEXT_TENANT.incrementAndGet();
        UUID run = UUID.randomUUID();
        String table = hybridTable(true);
        row(table, tenant, "c1", "a@x.test", "_changed_run_id", run);
        row(table, tenant, "c2", "b@x.test", "_changed_run_id", UUID.randomUUID());

        pass.runIncremental(tenant, run, Set.of("connector." + table));

        assertThat(resolved(tenant, table)).containsExactly("c1");
    }

    @Test
    void a_hybrid_source_is_read_when_the_run_cannot_name_its_tables() {
        long tenant = NEXT_TENANT.incrementAndGet();
        UUID run = UUID.randomUUID();
        String table = hybridTable(true);
        row(table, tenant, "c1", "a@x.test", "_changed_run_id", run);

        pass.resolveEntityIncremental(tenant, entity(table), run, null);

        assertThat(resolved(tenant, table)).containsExactly("c1");
    }

    @Test
    void an_old_hybrid_source_without_the_column_is_skipped_and_its_run_covered() {
        long tenant = NEXT_TENANT.incrementAndGet();
        UUID run = UUID.randomUUID();
        String table = hybridTable(false);
        row(table, tenant, "c1", "a@x.test", null, null);

        // an entity whose pass fails rethrows and is never covered: returning is the covered path
        assertThatCode(() -> pass.runIncremental(tenant, run, Set.of("connector." + table))).doesNotThrowAnyException();
        assertThat(resolved(tenant, table)).isEmpty();
    }

    @Test
    void a_table_with_no_run_column_that_is_not_hybrid_fails_closed() {
        long tenant = NEXT_TENANT.incrementAndGet();
        UUID run = UUID.randomUUID();
        String table = table("t_res2164_bare_", "");

        assertThatThrownBy(() -> pass.runIncremental(tenant, run, Set.of("connector." + table)))
            .hasMessage("source table connector." + table + " carries no run column");
    }

    @Test
    void a_dynamic_source_still_reads_its_run_id() {
        long tenant = NEXT_TENANT.incrementAndGet();
        UUID run = UUID.randomUUID();
        String table = table("t_res2164_dyn_", ", _run_id uuid");
        row(table, tenant, "c1", "a@x.test", "_run_id", run);
        row(table, tenant, "c2", "b@x.test", "_run_id", UUID.randomUUID());

        pass.runIncremental(tenant, run, Set.of("connector." + table));

        assertThat(resolved(tenant, table)).containsExactly("c1");
    }

    /**
     * A REST endpoint may promote a source field named {@code _run_id}: the hybrid writer does not reserve it. The table
     * is still the writer's, so its rows name their run in {@code _changed_run_id}, never in that business column.
     */
    @Test
    void a_rest_source_that_promotes_a_run_id_field_is_read_by_the_run_that_changed_its_rows() {
        long tenant = NEXT_TENANT.incrementAndGet();
        UUID run = UUID.randomUUID();
        String table = hybridTable(", _run_id text, _changed_run_id uuid");
        sql("INSERT INTO connector." + table + " (tenant_id, \"CUSTOMER_ID\", \"EMAIL_COL\", _run_id, _changed_run_id) "
            + "VALUES (" + tenant + ", 'c1', 'a@x.test', 'source-batch-7', '" + run + "'), "
            + "(" + tenant + ", 'c2', 'b@x.test', '" + run + "', '" + UUID.randomUUID() + "')");

        pass.runIncremental(tenant, run, Set.of("connector." + table));

        assertThat(resolved(tenant, table)).containsExactly("c1");
    }

    /** The writer's record of a table that is gone is no proof its rows are elsewhere: fail closed, never cover. */
    @Test
    void a_recorded_rest_table_that_no_longer_exists_fails_closed() {
        long tenant = NEXT_TENANT.incrementAndGet();
        UUID run = UUID.randomUUID();
        String table = hybridTable("");
        sql("DROP TABLE connector." + table);

        assertThatThrownBy(() -> pass.runIncremental(tenant, run, Set.of("connector." + table)))
            .hasMessage("source table connector." + table + " does not exist");
    }

    /** A REST table's shape, recorded as the hybrid writer's; with or without its run column. */
    private String hybridTable(boolean withRunColumn) {
        return hybridTable(withRunColumn ? ", _changed_run_id uuid" : "");
    }

    /** A REST table with {@code extraColumns} after its key, recorded as the hybrid writer's. */
    private String hybridTable(String extraColumns) {
        String table = table("res2164_rest_", ", external_id text" + extraColumns);
        sql("INSERT INTO connector.hybrid_table (table_schema, table_name) VALUES ('connector', '" + table + "')");
        return table;
    }

    private String table(String prefix, String extraColumns) {
        String table = prefix + System.nanoTime();
        tables.add(table);
        sql("CREATE TABLE connector." + table + " (id BIGSERIAL PRIMARY KEY, tenant_id bigint NOT NULL, "
            + "\"CUSTOMER_ID\" text, \"EMAIL_COL\" text" + extraColumns + ")");
        entity(table);
        return table;
    }

    /** The entity over {@code table}, registered with it. */
    private EntityManifest entity(String table) {
        EntityManifest known = entities.get(table);
        if (known != null) return known;
        String name = "Res2164" + table.replaceAll("\\D", "");
        EntityManifest m = new EntityManifestParser().parse("""
            kind: Entity
            name: %s
            sources:
              - table: %s
                map:
                  CUSTOMER_ID: customer_id
                  EMAIL_COL: email
            resolution:
              identity:
                %s: customer_id
              cascade:
                - id: email
                  exact: { fields: [email] }
            """.formatted(name, table, table));
        registry.put(m, null);
        entities.put(table, m);
        return m;
    }

    private void row(String table, long tenant, String id, String email, String runColumn, UUID run) {
        String cols = "tenant_id, \"CUSTOMER_ID\", \"EMAIL_COL\"" + (runColumn == null ? "" : ", " + runColumn);
        String vals = tenant + ", '" + id + "', '" + email + "'" + (runColumn == null ? "" : ", '" + run + "'");
        sql("INSERT INTO connector." + table + " (" + cols + ") VALUES (" + vals + ")");
    }

    private List<String> resolved(long tenant, String table) {
        return Jdbc.query(adminDs, "resolved", "SELECT source_id FROM core.entity_identity "
            + "WHERE tenant_id = ? AND source = ? ORDER BY source_id", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, table);
            }, rs -> rs.getString(1));
    }

    private void sql(String statement) {
        Jdbc.update(adminDs, "EntityResolutionRunColumnIT", statement, ps -> {});
    }
}
