package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.api.sources.CsvIngestForm;
import io.lumnik.hub.api.sources.CsvIngestResult;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.naming.JsonPaths;
import io.lumnik.hub.source.csv.CsvIngestService;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * #2765: two tenants load the same new name at the same moment. Neither sees a table, each types its file on its own, and
 * the first makes the table: the second's rows are written, said and recorded in the types the table really has.
 */
@QuarkusTest
class OneShotFirstLoadsIT {

    private static final long SECOND = 2L;

    @Inject CsvIngestService service;
    @Inject HybridJsonbWriter writer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @TempDir Path dir;

    @Test
    void theSecondFirstLoadTakesTheTypesTheTableWasMadeWith() throws Exception {
        String name = "first_loads_" + System.nanoTime();
        CsvIngestResult r = loadLosingTheRace(name, () -> { }, "code,montant,ville", "A1,2.5,Lyon", "A2,7,Brest")
            .get(60, TimeUnit.SECONDS);

        assertThat(Jdbc.query(adminDs, "it", "SELECT code || '=' || coalesce(montant::text, 'empty') || '/' || (data->>'montant') "
            + "|| '/' || ville FROM ext." + name + " WHERE tenant_id = " + SECOND + " ORDER BY 1", ps -> { }, rs -> rs.getString(1)))
            .as("2.5 is no whole number: empty in its column, whole in data, never rounded")
            .containsExactly("A1=empty/2.5/Lyon", "A2=7/7/Brest");
        assertThat(r.promoteColumns()).extracting("name", "type")
            .contains(tuple("montant", "bigint"));
        assertThat(r.warnings()).singleElement().asString().contains("column 'montant' of the table is bigint");
        assertThat(r.refreshed()).as("this tenant's first load").isFalse();
        assertThat(Jdbc.queryOne(adminDs, "it", "SELECT config::text FROM connector.connector_endpoint WHERE tenant_id = ? "
            + "AND name = ?", ps -> {
                ps.setLong(1, SECOND);
                ps.setString(2, name);
            }, rs -> rs.getString(1)).orElseThrow().toLowerCase()).contains("bigint").doesNotContain("decimal");
        assertThat(registeredType(name, "montant")).as("the registry").contains("BIGINT");
    }

    /** The hub, or the load, stops once the table is ready: no row, no second read, and no resend to put the record right. */
    @Test
    void aLoadThatStopsOnceItsTableIsReadyLeavesTheTypesTheTableHas() throws Exception {
        String name = "first_loads_" + System.nanoTime();

        CompletableFuture<CsvIngestResult> second = loadLosingTheRace(name, () -> Files.delete(dir.resolve(name + ".csv")),
            "code,montant", "A1,2.5");

        assertThat(second).as("its file is gone when it reads it again").failsWithin(60, TimeUnit.SECONDS);
        assertThat(Jdbc.queryOne(adminDs, "it", "SELECT count(*) FROM ext." + name, ps -> { }, rs -> rs.getLong(1)))
            .contains(0L);
        assertThat(registeredType(name, "montant")).contains("BIGINT");
    }

    /** The same race on a column: this tenant's connector is recorded already, the table gains the column from another. */
    @Test
    void aColumnAnotherLoadAddsMeanwhileIsRegisteredInTheTypeItHas() throws Exception {
        String name = "first_loads_" + System.nanoTime();
        load(name, "code", "A1");
        CompletableFuture<CsvIngestResult> refresh;
        try (Connection other = adminDs.getConnection()) {
            other.setAutoCommit(false);
            DynamicTableWriter.firstWriteLock(other, "ext", name);
            refresh = CompletableFuture.supplyAsync(() -> load(name, "code,montant", "A1,2.5"), TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, other);
            Jdbc.update(other, "it", "ALTER TABLE ext." + name + " ADD COLUMN montant BIGINT", ps -> { });
            other.commit();
        }
        refresh.get(60, TimeUnit.SECONDS);

        assertThat(registeredType(name, "montant")).contains("BIGINT");
    }

    /** Two loads of one name cross: the one that knows fewer columns is recorded last, and takes none from the other. */
    @Test
    void aLoadRecordedLastKeepsTheColumnAnotherLoadOfTheNameAdded() {
        String name = "first_loads_" + System.nanoTime();
        UUID connector = load(name, "code", "A1").connectorId();
        PromotedColumn code = column("code", SqlType.TEXT);

        writer.prepare(oneShot(name, code, column("montant", SqlType.BIGINT)), SECOND, connector, null);
        writer.prepare(oneShot(name, code), SECOND, connector, null);

        assertThat(registeredType(name, "montant")).contains("BIGINT");
        assertThat(registeredType(name, "code")).contains("TEXT");
    }

    /** The same crossing, the older load at its batches: none is recorded again while the newer load records its column. */
    @Test
    void aBatchOfTheOlderLoadNeverTakesTheColumnTheNewerOneIsRecording() throws Exception {
        String name = "first_loads_" + System.nanoTime();
        CsvIngestResult first = load(name, "code", "A1");
        PromotedColumn code = column("code", SqlType.TEXT);
        CompletableFuture<?> newer;
        CompletableFuture<Long> olderBatch;
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            Jdbc.advisoryXactLock(holder, "it", DynamicTableRegistry.writersKey(SECOND, "ext." + name));
            newer = CompletableFuture.supplyAsync(() -> writer.prepare(oneShot(name, code, column("montant", SqlType.BIGINT)),
                SECOND, first.connectorId(), null), TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, holder);   // the column is made, about to be recorded

            olderBatch = CompletableFuture.supplyAsync(() -> writer.write(oneShot(name, code), List.of(Map.of("code", "A2")),
                List.of(Map.of("_row_hash", "a2")), SECOND, first.connectorId(), first.endpointId()), TestThreads.OWN);
            assertThat(olderBatch).as("recorded already: it asks the registry nothing").succeedsWithin(20, TimeUnit.SECONDS);
            holder.commit();
        }
        newer.get(60, TimeUnit.SECONDS);

        assertThat(registeredType(name, "montant")).contains("BIGINT");
    }

    private static HybridJsonbSpec oneShot(String name, PromotedColumn... columns) {
        return new HybridJsonbSpec("ext." + name, null, List.of(columns), Optional.empty());
    }

    /** A load that stopped once its endpoint was recorded, before its table was made: the next one types against that. */
    @Test
    void aLoadAfterOneThatMadeNoTableSaysWhatTheRecordedTypesDoNotHold() {
        String name = "first_loads_" + System.nanoTime();
        load(name, "code,montant", "A1,7");
        execSql(adminDs, "DROP TABLE ext." + name);
        execSql(adminDs, "DELETE FROM connector.hybrid_table WHERE table_name = '" + name + "'");
        writer.forget("ext." + name);

        CsvIngestResult r = load(name, "code,montant", "A2,2.5");

        assertThat(r.promoteColumns()).extracting("name", "type").contains(tuple("montant", "bigint"));
        assertThat(r.warnings()).singleElement().asString().contains("column 'montant' of the table is bigint");
    }

    /**
     * The second tenant's load, which typed its file while no table was there and waited for the first's. That one makes
     * whole amounts, and no « ville ».
     */
    private CompletableFuture<CsvIngestResult> loadLosingTheRace(String name, ThrowingRunnable whileItWaits, String... lines)
        throws Exception {
        try (Connection first = adminDs.getConnection()) {
            first.setAutoCommit(false);
            DynamicTableWriter.firstWriteLock(first, "ext", name);
            CompletableFuture<CsvIngestResult> second = CompletableFuture.supplyAsync(() -> load(name, lines), TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, first);
            whileItWaits.run();
            Jdbc.update(first, "it", HybridJsonbWriter.createTableSql("ext." + name,
                List.of(column("code", SqlType.TEXT), column("montant", SqlType.BIGINT))), ps -> { });
            DynamicTableRegistry.recordHybridTable(first, "ext", name);
            first.commit();
            return second;
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private Optional<String> registeredType(String name, String column) {
        return Jdbc.queryOne(adminDs, "it", "SELECT schema_inferred->>? FROM connector.dynamic_table WHERE tenant_id = ? "
            + "AND table_schema = 'ext' AND table_name = ?", ps -> {
                ps.setString(1, column);
                ps.setLong(2, SECOND);
                ps.setString(3, name);
            }, rs -> Optional.ofNullable(rs.getString(1))).flatMap(type -> type);
    }

    private static PromotedColumn column(String name, SqlType type) {
        return new PromotedColumn(name, JsonPaths.member(name), type, Optional.empty());
    }

    private CsvIngestResult load(String name, String... lines) {
        try {
            Path csv = dir.resolve(name + ".csv");
            Files.writeString(csv, String.join("\n", lines) + "\n");
            CsvIngestForm form = new CsvIngestForm();
            form.file = csv.toFile();
            form.name = name;
            return TenantContext.callAsSystem(() -> service.execute(form, SECOND));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
