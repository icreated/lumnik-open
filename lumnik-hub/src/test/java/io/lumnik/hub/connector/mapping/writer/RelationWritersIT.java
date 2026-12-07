package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.RelationWriters.Writer;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2284: the connectors that wrote the rows of a relation, followed down through every entity view — the lineage a
 * Workflow decision's sources are judged on. A writer of another table, a deleted writer and another tenant's writer of
 * the same table are not its writers.
 */
@QuarkusTest
class RelationWritersIT {

    private static final UUID A = UUID.fromString("22840000-0000-0000-0000-0000000000a1");
    private static final UUID B = UUID.fromString("22840000-0000-0000-0000-0000000000a2");
    private static final UUID OTHER = UUID.fromString("22840000-0000-0000-0000-0000000000a3");
    private static final UUID DELETED = UUID.fromString("22840000-0000-0000-0000-0000000000a4");
    private static final UUID ELSEWHERE = UUID.fromString("22840000-0000-0000-0000-0000000000a5");
    private static final String TABLE_A = "t_relw_a";
    private static final String TABLE_B = "t_relw_b";
    private static final String TABLE_OTHER = "t_relw_other";

    @Inject RelationWriters writers;
    @Inject DynamicTableWriter writer;
    @Inject EntityViewCompiler compiler;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void twoWritersFuseADocument() {
        clean();
        connector(A, 1, "relw-a");
        connector(B, 1, "relw-b");
        connector(OTHER, 1, "relw-other");
        connector(DELETED, 1, "relw-deleted");
        connector(ELSEWHERE, 2, "relw-elsewhere");
        write(A, 1, TABLE_A);
        write(B, 1, TABLE_B);
        write(OTHER, 1, TABLE_OTHER);
        write(ELSEWHERE, 2, TABLE_A);
        // a writer registered on the same table, as V72 recorded the writers of a table before one writer per table,
        // then deleted: it wrote rows, it is not a writer any more
        sql("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) SELECT tenant_id, mapping_id, table_schema, table_name, schema_inferred, '" + DELETED + "' "
            + "FROM connector.dynamic_table WHERE tenant_id = 1 AND table_name = '" + TABLE_A + "'");
        sql("UPDATE connector.connector SET deleted_at = now() WHERE id = '" + DELETED + "'");
        String yaml = """
            kind: Entity
            name: relwdoc
            scopes: [relw]
            match: [code]
            sources:
              - { table: t_relw_a, map: { code: code } }
              - { table: t_relw_b, map: { code: code } }
            """;
        assertThat(compiler.apply(new EntityManifestParser().parse(yaml), yaml, null, 1L))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    @AfterEach
    void clean() {
        sql("DELETE FROM connector.entity_manifest WHERE name = 'relwdoc'");
        sql("DROP VIEW IF EXISTS connector.v_relwdoc");
        sql("DELETE FROM connector.dynamic_table WHERE table_name IN ('" + TABLE_A + "', '" + TABLE_B + "', '"
            + TABLE_OTHER + "')");
        for (String t : List.of(TABLE_A, TABLE_B, TABLE_OTHER)) sql("DROP TABLE IF EXISTS connector." + t);
        sql("DELETE FROM connector.connector WHERE id IN ('" + A + "', '" + B + "', '" + OTHER + "', '" + DELETED
            + "', '" + ELSEWHERE + "')");
    }

    @Test
    void a_fused_view_is_written_by_its_tables_writers_only() {
        assertThat(writers.of(1, List.of("connector.v_relwdoc"))).extracting(Writer::name)
            .containsExactly("relw-a", "relw-b");
        assertThat(writers.of(1, List.of("connector.v_relwdoc"))).extracting(Writer::id).containsExactly(A, B);
    }

    @Test
    void a_table_is_written_by_its_own_writer_in_its_own_tenant() {
        assertThat(writers.of(1, List.of("connector." + TABLE_A))).extracting(Writer::name).containsExactly("relw-a");
        assertThat(writers.of(2, List.of("connector." + TABLE_A))).extracting(Writer::name)
            .containsExactly("relw-elsewhere");
    }

    @Test
    void a_relation_nobody_writes_has_no_writer() {
        sql("CREATE TABLE IF NOT EXISTS connector.t_relw_nobody (tenant_id bigint)");
        try {
            assertThat(writers.of(1, List.of("connector.t_relw_nobody"))).isEmpty();
            assertThat(writers.of(1, List.of("connector.does_not_exist"))).isEmpty();
            assertThat(writers.of(1, List.of())).isEmpty();
        } finally {
            sql("DROP TABLE IF EXISTS connector.t_relw_nobody");
        }
    }

    private void connector(UUID id, long tenant, String name) {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
            + "VALUES ('" + id + "', " + tenant + ", '" + name + "', 'csv-file', '{}'::jsonb, true, ARRAY['relw'], "
            + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
    }

    private void write(UUID connector, long tenant, String table) {
        MappingTarget.Table spec = new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of());
        Map<String, Object> sys = Map.of("_row_hash", table + tenant + connector, "_tenant", tenant, "_mapping", table,
            "_run_id", UUID.randomUUID(), "_mapping_version", 1, "_source", "test");
        runInTxAsSystem(utx, () -> writer.write(spec, List.of(Map.of("code", "D1")), List.of(sys), tenant, connector));
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}
