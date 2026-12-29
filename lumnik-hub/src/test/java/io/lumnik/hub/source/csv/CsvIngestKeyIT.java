package io.lumnik.hub.source.csv;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.api.sources.CsvIngestForm;
import io.lumnik.hub.api.sources.CsvIngestResult;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.connector.mapping.writer.MultiTargetWriter;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * #2755: a one-shot loaded with a key it is told: a later load of the name updates its rows. A file where the key does not
 * identify one row is refused before anything is written, and a one-shot never changes how it knows its rows.
 */
@QuarkusTest
class CsvIngestKeyIT {

    @Inject CsvIngestService service;
    @Inject HybridJsonbWriter hybrid;
    @InjectSpy MultiTargetWriter targets;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @TempDir Path dir;

    private String name;

    @BeforeEach
    void name() {
        name = "keyed_" + System.nanoTime();
    }

    private CsvIngestResult ingest(String key, String... lines) throws Exception {
        Path csv = dir.resolve(name + ".csv");
        Files.writeString(csv, String.join("\n", lines) + "\n");
        CsvIngestForm form = new CsvIngestForm();
        form.file = csv.toFile();
        form.name = name;
        form.key = key;
        return TenantContext.callAsSystem(() -> service.execute(form, 1L));
    }

    private List<String> rows() {
        return Jdbc.query(adminDs, "rows", "SELECT code || '=' || coalesce(montant::text, '-') FROM ext." + name + " ORDER BY 1",
            _ -> { }, rs -> rs.getString(1));
    }

    private boolean nothingWritten() throws Exception {
        return scalar(adminDs, "SELECT count(*) FROM connector.connector WHERE name = '" + name + "'") == 0
            && scalar(adminDs, "SELECT count(*) FROM pg_class WHERE relname = '" + name + "'") == 0;
    }

    @Test
    void aSecondLoadUpdatesTheRowsOfItsKeys() throws Exception {
        ingest("code", "code,montant", "A1,10", "A2,20");

        CsvIngestResult again = ingest("code", "code,montant", "A1,10", "A2,25", "A3,30");

        assertThat(rows()).containsExactly("A1=10", "A2=25", "A3=30");
        assertThat(List.of(again.rowsRead(), again.rowsWritten(), (int) again.tableRows())).containsExactly(3, 2, 3);
    }

    /** The key is stored: a later load that does not name it goes on updating. */
    @Test
    void aLoadThatNamesNoKeyKeepsTheOneShots() throws Exception {
        ingest("code", "code,montant", "A1,10");

        ingest(null, "code,montant", "A1,11");

        assertThat(rows()).containsExactly("A1=11");
    }

    /** The cell as the file writes it: typed, 01000 and 1000 were one number, so one row. */
    @Test
    void theKeyIsTheCellAsWritten() throws Exception {
        ingest("code", "code,montant", "01000,1", "1000,2", " 1000,3");

        assertThat(scalar(adminDs, "SELECT count(*) FROM ext." + name)).isEqualTo(3);
        ingest("code", "code,montant", "1000,9");
        assertThat(Jdbc.query(adminDs, "rows", "SELECT external_id || '=' || montant FROM ext." + name + " ORDER BY 1", _ -> { },
            rs -> rs.getString(1))).contains("01000=1", "1000=9");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NIL", value = {
        "client | A1,10 | A2,20 | the file has no column 'client'",
        "code   | A1,10 | ,20   | record 2 of the file has no value in 'code'",
        "code   | A1,10 | '   ,20' | record 2 of the file has no value in 'code'",
        "code   | A1,10 | A1,20 | records 1 and 2 of the file hold the same 'code'",
        "code   | A1,10 | A1,10 | records 1 and 2 of the file hold the same 'code'"})
    void aKeyThatDoesNotIdentifyOneRowIsRefusedBeforeAnythingIsWritten(String key, String one, String two, String why)
        throws Exception {
        assertThatThrownBy(() -> ingest(key, "code,montant", one, two)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(why).hasMessageNotContaining("A1");
        assertThat(nothingWritten()).isTrue();
    }

    /** Stored, a mistyped key would hold the name until its load is deleted. */
    @Test
    void aFileWithoutARowTakesNoKey() throws Exception {
        assertThatThrownBy(() -> ingest("cod", "code,montant")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("the file has no row");
        assertThat(nothingWritten()).isTrue();
    }

    /** PostgreSQL's unique index would refuse it, with the batches before it written. */
    @Test
    void aKeyTooLongForTheTablesIndexIsRefused() throws Exception {
        assertThatThrownBy(() -> ingest("code", "code,montant", "A1,10", "x".repeat(1001) + ",20"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("record 2 of the file has a value longer than 1000");
        assertThat(nothingWritten()).isTrue();
    }

    /** By its key, a load would replace the rows of a REST endpoint that writes the table too. */
    @Test
    void aKeyedLoadIsRefusedBesideAnotherConnector() throws Exception {
        ingest(null, "code,montant", "A1,10");
        Jdbc.update(adminDs, "rename", "UPDATE connector.connector SET name = name || '_rest' WHERE name = ?",
            ps -> ps.setString(1, name));

        assertThatThrownBy(() -> ingest("code", "code,montant", "A1,11")).isInstanceOfSatisfying(WebApplicationException.class,
            e -> {
                assertThat(e.getResponse().getStatus()).isEqualTo(409);
                assertThat(e.getResponse().getEntity().toString()).contains("another connector writes ext." + name);
            });
        assertThat(rows()).containsExactly("A1=10");
    }

    /**
     * A REST endpoint of the tenant writes the table once the load has been let in: before its first batch, or between two
     * (500 rows each). The batch after it is not written.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aKeyedLoadStopsWhenAnotherConnectorArrivesDuringIt(int batch) throws Exception {
        CsvIngestResult rest = otherConnector();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(call -> {
            if (calls.incrementAndGet() == batch) writeAsRest(rest, "B" + batch, 99);
            return call.callRealMethod();
        }).when(targets).writeHybridCounted(any(), anyList(), anyList(), anyLong(), anyString(), anyString(), any());
        List<String> lines = new ArrayList<>(List.of("code,montant"));
        for (int b = 1; b <= 2; b++) {
            lines.add("B" + b + ",10");
            for (int i = 1; i < 500; i++) lines.add("B" + b + "-" + i + ",10");
        }

        assertThatThrownBy(() -> ingest("code", lines.toArray(String[]::new))).isInstanceOfSatisfying(
            WebApplicationException.class, e -> {
                assertThat(e.getResponse().getStatus()).isEqualTo(409);
                assertThat(e.getResponse().getEntity().toString())
                    .contains("another connector started to write ext." + name + " during this load")
                    .contains(batch == 1 ? "delete the one-shot '" + name + "', left empty" : "what it had written stays");
            });

        assertThat(rows()).as("its row is not replaced").contains("B" + batch + "=99");
        assertThat(rows()).as("the batches before it stay").hasSize((batch - 1) * 500 + 1);
    }

    /** It arrives before the load's table is ready: the one-shot is not recorded beside it, no row is written. */
    @Test
    void aKeyedLoadIsNeverRecordedBesideAConnectorThatArrivedBeforeItsFirstRow() throws Exception {
        CsvIngestResult rest = otherConnector();
        doAnswer(call -> {
            writeAsRest(rest, "A1", 99);
            return call.callRealMethod();
        }).when(targets).prepareHybrid(any(), anyLong(), any());

        assertThatThrownBy(() -> ingest("code", "code,montant,ville", "A1,10,Lyon")).isInstanceOfSatisfying(
            WebApplicationException.class, e -> {
                assertThat(e.getResponse().getStatus()).isEqualTo(409);
                assertThat(e.getResponse().getEntity().toString()).contains("nothing of the file was written")
                    .contains("delete the one-shot '" + name + "'");
            });

        assertThat(rows()).containsExactly("A1=99");
        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.dynamic_table WHERE table_name = '" + name + "'"))
            .as("a writer recorded for nothing would take the table out of the other's schema card").isEqualTo(1);
        assertThat(scalar(adminDs, "SELECT count(*) FROM pg_attribute WHERE attrelid = 'ext." + name + "'::regclass "
            + "AND attname = 'ville'")).as("nor does it leave a column in the other's table").isZero();
    }

    /** PostgreSQL keeps 63 bytes of a name: two longer ones that begin the same are one table. */
    @Test
    void aConnectorUnderALongerNameOfTheSameTableIsAnotherWriter() throws Exception {
        String kept = (name + "_" + "x".repeat(63)).substring(0, 63);
        CsvIngestResult rest = otherConnector();
        name = kept + "_rest";
        writeAsRest(rest, "A1", 99);
        name = kept + "_csv";

        assertThatThrownBy(() -> ingest("code", "code,montant", "A1,10")).isInstanceOfSatisfying(
            WebApplicationException.class, e -> assertThat(e.getResponse().getStatus()).isEqualTo(409));
        assertThat(rows()).containsExactly("A1=99");
    }

    /** The other connector arrives while a batch is being written: it is let in after it, never under it. */
    @Test
    void aWriterThatArrivesDuringABatchWaitsForIt() throws Exception {
        CsvIngestResult rest = otherConnector();
        ingest("code", "code,montant", "A1,10");
        CompletableFuture<CsvIngestResult> load;
        CompletableFuture<Void> arrival;
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            Jdbc.queryOne(holder, "row", "SELECT id FROM ext." + name + " WHERE external_id = 'A1' FOR UPDATE", _ -> { },
                rs -> rs.getLong(1));
            load = CompletableFuture.supplyAsync(() -> {
                try {
                    return ingest("code", "code,montant", "A1,11", "A2,20");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, TestThreads.OWN);
            int batch = LockWaits.awaitBlockedBy(adminDs, holder);   // at A1, A2 not written yet
            arrival = CompletableFuture.runAsync(() -> writeAsRest(rest, "A2", 99), TestThreads.OWN);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!arrival.isDone() && !Jdbc.exists(adminDs, "waits", "SELECT 1 FROM pg_locks WHERE NOT granted AND ? = "
                + "ANY(pg_blocking_pids(pid))", ps -> ps.setInt(1, batch))) {
                assertThat(System.nanoTime()).as("neither written nor waiting").isLessThan(deadline);
                Thread.sleep(50);
            }
            holder.commit();
        }
        load.get(60, TimeUnit.SECONDS);
        arrival.get(60, TimeUnit.SECONDS);

        assertThat(rows()).as("the REST row is written last, not replaced").containsExactly("A1=11", "A2=99");
    }

    private CsvIngestResult otherConnector() throws Exception {
        String table = name;
        name = table + "_rest";
        CsvIngestResult other = ingest(null, "code,montant", "Z9,1");
        name = table;
        return other;
    }

    /** A page of a REST endpoint: its writer, under its own connector. */
    private void writeAsRest(CsvIngestResult rest, String code, int montant) {
        hybrid.write(new HybridJsonbSpec("ext." + name, "$.code", List.of(
            new PromotedColumn("code", "$.code", SqlType.TEXT, Optional.empty()),
            new PromotedColumn("montant", "$.montant", SqlType.BIGINT, Optional.empty())), Optional.empty()),
            List.of(Map.of("code", code, "montant", montant)), 1L, rest.connectorId(), rest.endpointId());
    }

    /** A key guessed before v1.24 replaces rows as a declared one does. */
    @Test
    void aGuessedKeyIsRefusedBesideAnotherConnectorToo() throws Exception {
        ingest(null, "code,montant", "A1,10");
        Jdbc.update(adminDs, "guess", "UPDATE connector.connector_endpoint SET config = jsonb_set(config, '{target,unique_key}', "
            + "'\"$.code\"') WHERE connector_id = (SELECT id FROM connector.connector WHERE name = ?)", ps -> ps.setString(1, name));
        // another connector of the tenant is recorded as a writer of the table
        String table = name;
        name = table + "_rest";
        UUID other = ingest(null, "code,montant", "Z9,1").connectorId();
        name = table;
        Jdbc.update(adminDs, "writer", "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
            + "schema_inferred, connector_id) VALUES (1, ?, 'ext', ?, '{}', ?)", ps -> {
                ps.setString(1, "test:" + table);
                ps.setString(2, table);
                ps.setObject(3, other);
            });

        assertThatThrownBy(() -> ingest(null, "code,montant", "A1,11")).isInstanceOfSatisfying(WebApplicationException.class,
            e -> assertThat(e.getResponse().getStatus()).isEqualTo(409));
        assertThat(rows()).containsExactly("A1=10");
    }

    /** The load says the key it took: an older hub, which ignores the field, says none. */
    @Test
    void theLoadSaysItsKey() throws Exception {
        assertThat(ingest("code", "code,montant", "A1,10").key()).isEqualTo("code");
        assertThat(ingest(null, "code,montant", "A1,11").key()).isEqualTo("code");
    }

    /** Known by their content, or by another key, the rows there would stay beside the new ones. */
    @ParameterizedTest
    @CsvSource(nullValues = "NIL", value = {"NIL, code, by their whole content", "montant, code, by 'montant'"})
    void aOneShotNeverChangesHowItKnowsItsRows(String first, String second, String knows) throws Exception {
        ingest(first, "code,montant", "A1,10");

        assertThatThrownBy(() -> ingest(second, "code,montant", "A1,11")).isInstanceOfSatisfying(WebApplicationException.class,
            e -> {
                assertThat(e.getResponse().getStatus()).isEqualTo(409);
                assertThat(e.getResponse().getEntity().toString()).contains(knows);
            });
        assertThat(rows()).containsExactly("A1=10");
    }

    @ParameterizedTest
    @CsvSource({"''", "'  '"})
    void aBlankKeyIsNone(String blank) throws Exception {
        ingest(blank, "code,montant", "A1,10", "A1,11");

        assertThat(rows()).containsExactly("A1=10", "A1=11");
    }
}
