package io.lumnik.hub.source.csv;

import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.transport.TestDirFileSourceFactory;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.event.SecondAskGate;
import io.lumnik.hub.testsupport.ConnectionGate;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #2635: a one-shot ingest commits its dormant connector and its endpoint before its first batch, which the admin pool
 * writes outside any transaction under that owner's record, and holds the connector while each batch is written.
 * Whatever fails after, every row written has a living owner: its delete takes them, a resend completes them, and no
 * batch is written after a delete.
 */
@QuarkusTest
class OneShotOwnerFirstIT {

    @Inject RowEventGate gate;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @InjectSpy DynamicTableRegistry registry;
    @InjectSpy ConnectorRepository connectors;

    /** 1,001 rows: three batches, the gate asked once for each. */
    private static Path thousandAndOne(Path dir, String file) throws Exception {
        Path csv = dir.resolve(file);
        Files.writeString(csv, "id,email\n" + IntStream.rangeClosed(1, 1001).mapToObj(i -> i + ",a" + i + "@x")
            .collect(Collectors.joining("\n")) + "\n");
        return csv;
    }

    /** What happens when the gate is asked about {@code table}'s second batch. */
    private void atTheSecondBatchOf(String table, Runnable then) {
        QuarkusMock.installMockForType(new SecondAskGate(ClientProxy.unwrap(gate), table, then), RowEventGate.class);
    }

    /** The second batch of {@code table} fails as on a dry pool: the door answers 503. */
    private void failAtTheSecondBatchOf(String table) {
        atTheSecondBatchOf(table, () -> { throw SecondAskGate.unread(table); });
    }

    private static RequestSpecification door() {
        return given().headers(TestIdentity.tenantAndUser(1));
    }

    private static Response upload(Path csv, String name) {
        return door().multiPart("file", csv.toFile()).multiPart("name", name).multiPart("scope", "system")
            .post("/api/platform/sources/csv/ingest");
    }

    private static Response remote(String glob) {
        return door().multiPart("transport", "{\"kind\":\"" + TestDirFileSourceFactory.KIND + "\",\"path\":\"" + glob + "\"}")
            .multiPart("scope", "system").post("/api/platform/sources/csv/ingest");
    }

    private static int delete(String connectorId) {
        return door().delete("/api/platform/connectors/" + connectorId).statusCode();
    }

    private String text(String sql) {
        return Jdbc.queryOne(adminDs, "OneShotOwnerFirstIT", sql, ps -> { }, rs -> rs.getString(1)).orElse(null);
    }

    /** The dormant one-shot of that name, as committed. */
    private String connectorOf(String name) {
        return text("SELECT id::text FROM connector.connector WHERE tenant_id = 1 AND name = '" + name + "'");
    }

    private String endpointOf(String connectorId) {
        return text("SELECT id::text FROM connector.connector_endpoint WHERE connector_id = '" + connectorId + "'");
    }

    /** The rows of {@code table} whose owner is not that connector and its endpoint. */
    private long ownedElsewhere(String table, String connectorId) {
        return scalar(adminDs, "SELECT count(*) FROM " + table + " WHERE connector_id::text <> '" + connectorId
            + "' OR endpoint_id::text <> '" + endpointOf(connectorId) + "'");
    }

    private boolean exists(String table) {
        return Jdbc.exists(adminDs, "OneShotOwnerFirstIT.exists", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, table));
    }

    /** Sergey's first scenario: a request that fails after its first batch, then the delete, with no resend. */
    @Test
    void a_failed_ingest_leaves_its_dormant_connector_whose_delete_takes_every_row(@TempDir Path dir) throws Exception {
        String name = "owner_failed_" + System.nanoTime();
        String table = "ext." + name;
        failAtTheSecondBatchOf(table);

        upload(thousandAndOne(dir, "once.csv"), name).then().statusCode(503);

        String id = connectorOf(name);
        assertThat(id).as("the dormant connector was committed before the first batch").isNotNull();
        assertThat(scalar(adminDs, "SELECT count(*) FROM " + table)).as("the first batch is written").isBetween(1L, 1000L);
        assertThat(ownedElsewhere(table, id)).as("every row written is that connector's").isZero();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.audit_outbox WHERE entity_type = 'Connector' AND entity_key = '"
            + id + "' AND changes->>'via' = 'csv-ingest'")).as("its write is audited, though the load failed").isEqualTo(1);

        assertThat(delete(id)).isEqualTo(204);
        assertThat(exists(table)).as("its delete takes the table and every row in it").isFalse();
    }

    /**
     * Guarantee 1 whatever the registry does: a batch is written only once its table is recorded under its owner, which
     * a delete finds its rows by. A record that cannot be written stops the load before its first row.
     */
    @Test
    void a_batch_is_not_written_unless_its_table_is_recorded_under_its_owner(@TempDir Path dir) throws Exception {
        String name = "owner_unrecorded_" + System.nanoTime();
        String table = "ext." + name;
        doThrow(new IllegalStateException("the registry cannot be written")).when(registry)
            .register(any(Connection.class), anyLong(), anyString(), eq("ext"), eq(name), anyMap(), any());

        upload(thousandAndOne(dir, "unrecorded.csv"), name).then().statusCode(500);

        assertThat(exists(table) ? scalar(adminDs, "SELECT count(*) FROM " + table) : 0L).as("no row is written").isZero();
    }

    /** Sergey's second scenario: the same file again completes the same connector, whose delete then takes it all. */
    @Test
    void a_resend_completes_the_same_connector_whose_delete_takes_every_row(@TempDir Path dir) throws Exception {
        String name = "owner_resent_" + System.nanoTime();
        String table = "ext." + name;
        Path csv = thousandAndOne(dir, "twice.csv");
        failAtTheSecondBatchOf(table);
        upload(csv, name).then().statusCode(503);
        String id = connectorOf(name);
        String endpoint = endpointOf(id);

        upload(csv, name).then().statusCode(200).body("refreshed", equalTo(true)).body("connectorId", equalTo(id))
            .body("endpointId", equalTo(endpoint));

        assertThat(scalar(adminDs, "SELECT count(*) FROM " + table)).isEqualTo(1001);
        assertThat(ownedElsewhere(table, id)).as("the kept rows and the rest have one owner").isZero();
        assertThat(delete(id)).isEqualTo(204);
        assertThat(exists(table)).isFalse();
    }

    /**
     * A delete during a batch waits for it, then takes every row, and the descriptor with them (#2638 review). The load
     * is held inside its second and last batch (1,000 rows), the delete seen waiting on the connector. Then the delete
     * and the descriptor's publication come in either order: a descriptor the delete did not clear is withdrawn (409),
     * or the delete clears it (200). Either way nothing is left.
     */
    @Test
    void a_delete_during_the_last_batch_waits_for_it_then_takes_every_row_and_the_descriptor(@TempDir Path dir)
        throws Exception {
        String name = "owner_raced_" + System.nanoTime();
        String table = "ext." + name;
        ConnectionGate held = new ConnectionGate();
        atTheSecondBatchOf(table, () -> held.run(null));
        Path csv = dir.resolve("raced.csv");
        Files.writeString(csv, "id,email\n" + IntStream.rangeClosed(1, 1000).mapToObj(i -> i + ",a" + i + "@x")
            .collect(Collectors.joining("\n")) + "\n");
        CompletableFuture<Integer> ingest = CompletableFuture.supplyAsync(() -> upload(csv, name).statusCode(), TestThreads.OWN);
        held.awaitReached();
        String id = connectorOf(name);

        CompletableFuture<Integer> deleted = CompletableFuture.supplyAsync(() -> delete(id), TestThreads.OWN);
        try {
            LockWaits.awaitWaiterOn(adminDs, "connector.connector");
            assertThat(deleted).as("the delete waits for the batch being written").isNotDone();
        } finally {
            held.release();
        }

        assertThat(ingest.get(60, SECONDS)).isIn(200, 409);
        assertThat(deleted.get(60, SECONDS)).isEqualTo(204);
        assertThat(exists(table)).as("the delete took every row, the batch it waited for too").isFalse();
        assertThat(descriptors(table)).as("and no descriptor of the table is left in the corpus").isZero();
    }

    /** The descriptor chunks of {@code table} in the corpus; none where the build has no corpus (lumnik Open). */
    private long descriptors(String table) {
        if (!exists("rag.chunk")) return 0;
        return scalar(adminDs, "SELECT count(*) FROM rag.chunk WHERE tenant_id = 1 AND source = 'oneshot:" + table + "'");
    }

    /** A delete between two batches takes what was written; the next batch finds its connector gone and is not written. */
    @Test
    void a_batch_after_a_delete_is_not_written(@TempDir Path dir) throws Exception {
        String name = "owner_between_" + System.nanoTime();
        String table = "ext." + name;
        AtomicInteger holds = new AtomicInteger();
        AtomicInteger deleted = new AtomicInteger();
        doAnswer(hold -> {
            if (holds.incrementAndGet() == 2) deleted.set(delete(hold.getArgument(0, UUID.class).toString()));
            return hold.callRealMethod();
        }).when(connectors).findByIdForTenantForShare(any(), any());

        upload(thousandAndOne(dir, "between.csv"), name).then().statusCode(409);

        assertThat(deleted.get()).as("the delete, between the first batch and the second").isEqualTo(204);
        assertThat(exists(table)).as("it took the first batch, and no batch was written after it").isFalse();
    }

    /** The remote path, file by file: the file that failed keeps its first batch under its own connector, as the one before. */
    @Test
    void a_remote_ingest_owns_each_file_before_its_first_batch(@TempDir Path dir) throws Exception {
        String first = "owner_remote_a_" + System.nanoTime();
        String second = "owner_remote_b_" + System.nanoTime();
        Path a = dir.resolve(first + ".csv");
        Files.writeString(a, "id,email\n1,a@x\n2,b@x\n3,c@x\n");
        Files.setLastModifiedTime(a, FileTime.from(Instant.now().minusSeconds(60)));   // listed first
        thousandAndOne(dir, second + ".csv");
        failAtTheSecondBatchOf("ext." + second);

        remote(dir.toAbsolutePath() + "/*.csv").then().statusCode(503);

        for (String name : new String[] {first, second}) {
            String id = connectorOf(name);
            assertThat(id).as(name + " has its dormant connector").isNotNull();
            assertThat(ownedElsewhere("ext." + name, id)).isZero();
            assertThat(delete(id)).isEqualTo(204);
            assertThat(exists("ext." + name)).isFalse();
        }
    }
}
