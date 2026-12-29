package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.event.RunTableStats;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2164: a hybrid row carries the run that last changed it ({@code _changed_run_id}), written only when the upsert
 * changes the row (#903 stands), {@code NULL} when no run wrote it; and each write is counted for its run, so the
 * run's ending names the table.
 */
@QuarkusTest
class HybridJsonbWriterRunColumnIT {

    private static final long TENANT = 1L;

    @Inject HybridJsonbWriter writer;
    @Inject RunTableStats stats;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void aRowCarriesTheRunThatWroteIt() {
        String table = table();
        UUID a = UUID.randomUUID();

        write(table, a, item("A", 10), "h1");

        assertThat(runOf(table, "A")).isEqualTo(a);
    }

    @Test
    void anUnchangedRowKeepsTheRunThatLastChangedIt() {
        String table = table();
        UUID a = UUID.randomUUID();
        write(table, a, item("A", 10), "h1");
        String writtenAt = indexedAt(table, "A");

        write(table, UUID.randomUUID(), item("A", 10), "h1");

        assertThat(runOf(table, "A")).isEqualTo(a);
        assertThat(indexedAt(table, "A")).as("the row was left alone").isEqualTo(writtenAt);
    }

    @Test
    void aChangedRowTakesTheNewRun() {
        String table = table();
        write(table, UUID.randomUUID(), item("A", 10), "h1");
        UUID b = UUID.randomUUID();

        write(table, b, item("A", 11), "h2");

        assertThat(runOf(table, "A")).isEqualTo(b);
    }

    /** #2812, #2603: a hash rewritten alone is no business change, so the row changes hands no more than it does run. */
    @Test
    void aHashRewrittenAloneLeavesTheRowToWhoWroteIt() {
        String table = table();
        write(table, UUID.randomUUID(), item("A", 10), "h1");
        String author = authorOf(table, "A");

        write(table, UUID.randomUUID(), item("A", 10), "h1-of-another-form");

        assertThat(authorOf(table, "A")).isEqualTo(author);
    }

    @Test
    void aWriteWithoutARunLeavesTheProvenanceUnknown() {
        String table = table();
        write(table, UUID.randomUUID(), item("A", 10), "h1");

        runInTxAsSystem(utx, () -> writer.write(spec(table), List.of(item("A", 11)), TENANT, UUID.randomUUID(),
            UUID.randomUUID()));

        assertThat(runOf(table, "A")).isNull();
    }

    @Test
    void aTableCreatedBeforeTheColumnGetsItOnItsNextWriteAndItsOldRowsStayUnknown() {
        String bare = "rc_old_" + System.nanoTime();
        String table = "ext." + bare;
        Jdbc.update(adminDs, "create", HybridJsonbWriter.createTableSql(table, List.of(
            new PromotedColumn("amount", "$.amount", SqlType.BIGINT, Optional.empty()))), ps -> {});
        Jdbc.update(adminDs, "before", "ALTER TABLE " + table + " DROP COLUMN " + HybridJsonbSpec.RUN_COLUMN, ps -> {});
        Jdbc.update(adminDs, "record", "INSERT INTO connector.hybrid_table (table_schema, table_name) VALUES ('ext', ?)",
            ps -> ps.setString(1, bare));
        Jdbc.update(adminDs, "old row", "INSERT INTO " + table + " (tenant_id, external_id, data, connector_id, "
            + "endpoint_id) VALUES (1, 'OLD', '{}', gen_random_uuid(), gen_random_uuid())", ps -> {});
        UUID a = UUID.randomUUID();

        write(table, a, item("A", 10), "h1");

        assertThat(runOf(table, "OLD")).as("never a run invented").isNull();
        assertThat(runOf(table, "A")).isEqualTo(a);
    }

    @Test
    void aWriteIsCountedForItsRun() {
        String table = table();
        write(table, UUID.randomUUID(), item("A", 10), "h1");
        UUID a = UUID.randomUUID();

        runInTxAsSystem(utx, () -> writer.write(spec(table), List.of(item("A", 10), item("B", 20)),
            List.of(sys("h1", a), sys("hb", a)), TENANT, UUID.randomUUID(), UUID.randomUUID()));

        assertThat(stats.drain(a)).isEqualTo(Map.of(table, Map.of("written", 1L, "skipped", 1L)));
    }

    @Test
    void aWriteThatFailsIsNotCounted() {
        String table = table();
        write(table, UUID.randomUUID(), item("A", 10), "h1");
        UUID a = UUID.randomUUID();
        Jdbc.update(adminDs, "break", "ALTER TABLE " + table + " ADD CONSTRAINT rc_no_b CHECK (external_id <> 'B')",
            ps -> {});

        assertThatThrownBy(() -> write(table, a, item("B", 20), "hb"));

        assertThat(stats.drain(a)).isEmpty();
    }

    private static String table() {
        return "ext.rc_" + System.nanoTime();
    }

    private static HybridJsonbSpec spec(String table) {
        return new HybridJsonbSpec(table, "$.id", List.of(
            new PromotedColumn("amount", "$.amount", SqlType.BIGINT, Optional.empty())));
    }

    private static Map<String, Object> item(String id, int amount) {
        return Map.of("id", id, "amount", amount);
    }

    private static Map<String, Object> sys(String hash, UUID runId) {
        Map<String, Object> sys = new HashMap<>();
        sys.put("_row_hash", hash);
        sys.put("_run_id", runId);
        return sys;
    }

    private void write(String table, UUID run, Map<String, Object> item, String hash) {
        runInTxAsSystem(utx, () -> writer.write(spec(table), List.of(item), List.of(sys(hash, run)), TENANT,
            UUID.randomUUID(), UUID.randomUUID()));
    }

    private UUID runOf(String table, String key) {
        return Jdbc.queryOne(adminDs, "run", "SELECT " + HybridJsonbSpec.RUN_COLUMN + " FROM " + table
            + " WHERE external_id = ?", ps -> ps.setString(1, key), rs -> (UUID) rs.getObject(1)).orElse(null);
    }

    /** The connector, the endpoint and the run the row names. */
    private String authorOf(String table, String key) {
        return Jdbc.queryOne(adminDs, "author", "SELECT concat_ws(' ', connector_id, endpoint_id, "
            + HybridJsonbSpec.RUN_COLUMN + ") FROM " + table + " WHERE external_id = ?", ps -> ps.setString(1, key),
            rs -> rs.getString(1)).orElseThrow();
    }

    private String indexedAt(String table, String key) {
        return Jdbc.queryOne(adminDs, "indexed_at", "SELECT indexed_at::text FROM " + table + " WHERE external_id = ?",
            ps -> ps.setString(1, key), rs -> rs.getString(1)).orElseThrow();
    }
}
