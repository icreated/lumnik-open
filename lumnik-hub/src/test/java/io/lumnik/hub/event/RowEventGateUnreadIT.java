package io.lumnik.hub.event;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.connector.transport.TestDirFileSourceFactory;
import io.lumnik.hub.process.EntityProcessTargets;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #2627: when the row-event gate cannot read the subscriptions — its admin pool run dry, as #2576's IT saw it — the
 * write fails instead of landing rows without their events, and each writer's next attempt writes them with their
 * events. The gate is the real one, on a pool that gives no connection: what fails is its own read.
 */
@QuarkusTest
class RowEventGateUnreadIT {

    /** Agroal's own words when its pool runs dry. */
    private static final SQLException DRY = new SQLException("Sorry, acquisition timeout!");

    /** What the one-shot door adds to the gate's words: an ingest is written batch by batch. */
    private static final String EARLIER_BATCHES = ". Earlier batches of this ingest may already be written, with their"
        + " events; sending it again keeps them, once, and writes the rest";

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject EntityProcessTargets targets;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /**
     * A drop folder writes each chunk as read ({@code DynamicTableWriter}); one plain file is a full refresh, staged as
     * read and published at the end ({@code RefreshStage}). Each asks the gate before writing to the table.
     */
    @ParameterizedTest(name = "{1}")
    @CsvSource({"'*.csv', drop", "orders.csv, refresh"})
    void a_run_the_gate_cannot_tell_about_writes_no_row_and_the_next_one_writes_them_with_their_events(String path,
        String kind, @TempDir Path dir) throws Exception {
        String name = "unread_" + kind + "_" + System.nanoTime();
        String table = "connector.t_" + name;
        Files.writeString(dir.resolve("orders.csv"), "code,label\nC1,a\nC2,b\nC3,c\n");
        UUID id = seed(dir.resolve(path).toString(), name);
        subscribe(table);
        try {
            gate(dry(), targets);
            RunStatus failed = run(id);
            assertThat(failed).isInstanceOf(RunStatus.Failed.class);
            assertThat(((RunStatus.Failed) failed).message()).isEqualTo(unread(table, DRY));
            assertThat(rows(table)).as("no row was written").isZero();

            gate(adminDs, targets);
            assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
            assertThat(rows(table)).isEqualTo(3);
            assertThat(events(table)).as("every row with its event").isEqualTo(3);
        } finally {
            unsubscribe(table);
        }
    }

    /**
     * The one-shot door writes an {@code ext.} table ({@code HybridJsonbWriter}), uploaded or read from a source: the
     * caller is told, and sends again. 501 rows, so the first batch is written from inside the reader.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource({"upload", "remote"})
    void a_one_shot_ingest_the_gate_cannot_tell_about_is_a_503_in_words_and_the_same_file_again_lands_with_its_events(
        String door, @TempDir Path dir) throws Exception {
        String name = "unread_" + door + "_" + System.nanoTime();
        String table = "ext." + name;
        Path csv = dir.resolve("once.csv");
        Files.writeString(csv, "id,email\n" + IntStream.rangeClosed(1, 501).mapToObj(i -> i + ",a" + i + "@x")
            .collect(Collectors.joining("\n")) + "\n");
        BiFunction<Path, String, Response> ingest = door.equals("upload") ? RowEventGateUnreadIT::upload
            : RowEventGateUnreadIT::remote;
        subscribe(table);
        try {
            gate(dry(), targets);
            ingest.apply(csv, name).then().statusCode(503).body("error", equalTo(unread(table, DRY) + EARLIER_BATCHES));
            assertThat(rows(table)).as("no row was written").isZero();

            gate(adminDs, targets);
            ingest.apply(csv, name).then().statusCode(200).body("rowsWritten", equalTo(501));
            assertThat(events(table)).as("every row with its event").isEqualTo(501);
        } finally {
            unsubscribe(table);
        }
    }

    /**
     * A failure on the second batch: the first is written, with its events, and the 503 says so. The same file again
     * keeps those rows, once, and writes the rest with its events.
     */
    @Test
    void a_one_shot_ingest_that_fails_on_its_second_batch_keeps_the_first_and_the_same_file_again_writes_the_rest(
        @TempDir Path dir) throws Exception {
        String name = "unread_second_" + System.nanoTime();
        String table = "ext." + name;
        Path csv = dir.resolve("twice.csv");
        Files.writeString(csv, "id,email\n" + IntStream.rangeClosed(1, 1001).mapToObj(i -> i + ",a" + i + "@x")
            .collect(Collectors.joining("\n")) + "\n");
        subscribe(table);
        try {
            QuarkusMock.installMockForType(dryFromItsSecondAsk(table), RowEventGate.class);
            upload(csv, name).then().statusCode(503).body("error", equalTo(unread(table, DRY) + EARLIER_BATCHES));
            long first = rows(table);
            assertThat(first).as("the batch before the refused one is written").isBetween(1L, 1000L);
            assertThat(events(table)).as("with its events").isEqualTo(first);

            gate(adminDs, targets);
            upload(csv, name).then().statusCode(200);
            assertThat(rows(table)).as("the kept rows once, and the rest").isEqualTo(1001);
            assertThat(events(table)).as("one event per row: the kept rows get no second one").isEqualTo(1001);
        } finally {
            unsubscribe(table);
        }
    }

    /** A failure that is not the database's is told in the hub's words too: no Java message reaches the run. */
    @Test
    void a_lookup_that_fails_is_told_in_the_hubs_words(@TempDir Path dir) throws Exception {
        String name = "unread_lookup_" + System.nanoTime();
        Files.writeString(dir.resolve("a.csv"), "code,label\nC1,a\n");
        UUID id = seed(dir.resolve("*.csv").toString(), name);
        IllegalStateException lookup = new IllegalStateException("registry reload failed");
        EntityProcessTargets broken = mock(EntityProcessTargets.class);
        when(broken.keyColumns(anyLong(), anyString(), any())).thenThrow(lookup);
        gate(noSubscription(), broken);   // whatever another test left subscribed: the Entity processes are asked

        RunStatus failed = run(id);

        assertThat(failed).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) failed).message()).isEqualTo(unread("connector.t_" + name, lookup));
    }

    /** What the gate says when {@code cause} stops its read: the wording is pinned by {@code RowEventGateUnreadTest}. */
    private static String unread(String table, Exception cause) {
        return RowEventGate.unread(table, cause).getMessage();
    }

    /** The real gate, reading {@code ds} and asking {@code processes}. */
    private static void gate(AgroalDataSource ds, EntityProcessTargets processes) {
        RowEventGate gate = new RowEventGate();
        gate.adminDs = ds;
        gate.entityTargets = processes;
        QuarkusMock.installMockForType(gate, RowEventGate.class);
    }

    /** A pool run dry. */
    private static AgroalDataSource dry() throws SQLException {
        AgroalDataSource ds = mock(AgroalDataSource.class);
        when(ds.getConnection()).thenThrow(DRY);
        return ds;
    }

    /** The real gate on the hub's pool for the first batch of {@code table}, on a dry pool from the second on. */
    private RowEventGate dryFromItsSecondAsk(String table) throws SQLException {
        RowEventGate real = new RowEventGate();
        real.adminDs = adminDs;
        real.entityTargets = targets;
        AgroalDataSource dry = dry();
        return new SecondAskGate(real, table, () -> real.adminDs = dry);
    }

    /** A database that holds no subscription: no workflow, webhook, rule or process. */
    private static AgroalDataSource noSubscription() throws SQLException {
        AgroalDataSource ds = mock(AgroalDataSource.class);
        Connection c = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(c);
        when(c.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(mock(ResultSet.class));
        return ds;
    }

    private RunStatus run(UUID id) {
        return engine.runSync(id, new RunTrigger.Manual(1L));
    }

    private static Response upload(Path csv, String name) {
        return door().multiPart("file", csv.toFile()).multiPart("name", name).multiPart("scope", "system")
            .post("/api/platform/sources/csv/ingest");
    }

    private static Response remote(Path csv, String name) {
        return door().multiPart("transport", "{\"kind\":\"" + TestDirFileSourceFactory.KIND + "\",\"path\":\""
                + csv.toAbsolutePath() + "\"}")
            .multiPart("name", name).multiPart("scope", "system")
            .post("/api/platform/sources/csv/ingest");
    }

    private static RequestSpecification door() {
        return RestAssured.given().header("X-Tenant-Id", "1");
    }

    /** A local csv connector of tenant 1 reading {@code path} into {@code connector.t_<name>}. */
    private UUID seed(String path, String name) {
        return runInTxAsSystem(utx, () -> {
            var c = new Connector();
            c.setTenantId(1L); c.setName(name); c.setTypeId("csv-file");
            c.setConfig(new HashMap<>(Map.of("kind", "csv-file",
                "transport", Map.of("kind", "local", "path", path), "parser", Map.of("has_header", true))));
            connectors.persist(c); connectors.flush();
            var ep = new ConnectorEndpoint();
            ep.setConnectorId(c.getId()); ep.setTenantId(1L); ep.setName("default");
            ep.setMethod("GET"); ep.setPath(path); ep.setEnabled(true);
            ep.setConfig(Map.of("name", name));
            endpoints.persist(ep);
            return c.getId();
        });
    }

    private void subscribe(String table) {
        Jdbc.update(adminDs, "subscribe", "INSERT INTO core.notification_rule "
            + "(tenant_id, event_pattern, recipient, enabled, entity_filter) VALUES (1, ?, 'it@unread.local', TRUE, ?)",
            ps -> {
                ps.setString(1, RowEventGate.DATA_ROW_CHANGED);
                ps.setString(2, table);
            });
    }

    private void unsubscribe(String table) {
        Jdbc.update(adminDs, "unsubscribe", "DELETE FROM core.notification_rule WHERE entity_filter = ?",
            ps -> ps.setString(1, table));
    }

    /** The table's rows of tenant 1; none when the write never made the table. */
    private long rows(String table) {
        boolean made = Jdbc.exists(adminDs, "made", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, table));
        return made ? scalar(adminDs, "SELECT count(*) FROM " + table + " WHERE tenant_id = 1") : 0;
    }

    private long events(String table) {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE event_type = 'data.row.changed'"
            + " AND entity = '" + table + "'");
    }
}
