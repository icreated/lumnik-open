package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.EventItSupport;
import io.lumnik.hub.testsupport.TestSecrets;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.WorkflowManifestStore;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.containers.GenericContainer;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.export.ExportOnEntryFixture.EXPORT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TWO_ENTRIES;
import static io.lumnik.hub.export.ExportOnEntryFixture.entity;
import static io.lumnik.hub.export.ExportOnEntryFixture.export;
import static io.lumnik.hub.export.ExportOnEntryFixture.on;
import static io.lumnik.hub.export.ExportOnEntryFixture.workflow;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The half the #2233 delivery ITs share: an SFTP server, the tenant's secret for it (serving the Export's scope), the
 * parcels entity and its rows, the loading Workflow with its entries, and an Export subscribed to {@code ready-to-ship}
 * writing {@code /out/<tag>-loading-${doc_key}-${entry_seq}.csv}, {@code <tag>} new for every test.
 */
abstract class ExportEntryITSupport {

    static final String USER = "lumi";
    static final String PASS = "lumipass";
    static final String PASS_ENV = "EXPORT_ENTRY_IT_SFTP_PASS";
    static GenericContainer<?> sftp;
    static int port;
    static String fingerprint;

    @Inject ExportRunner runner;
    @Inject ExportEntryConsumer consumer;
    @Inject ExportEntryDrainer drainer;
    @Inject ExportRunLedger ledger;
    @Inject WorkflowManifestStore workflows;
    @Inject TestSecrets testSecrets;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** This test's file-name prefix, so a file of another test never answers. */
    String tag;

    @BeforeAll
    static void startSftp() throws Exception {
        sftp = SftpTestImage.container(USER + ":" + PASS + ":1001::out");
        sftp.start();
        port = sftp.getMappedPort(22);
        fingerprint = SftpTestImage.hostKeyFingerprint(sftp);
    }

    @AfterAll
    static void stopSftp() {
        if (sftp != null) sftp.stop();
    }

    @BeforeEach
    void seedTheEntry() throws Exception {
        clean();
        tag = "t" + UUID.randomUUID().toString().substring(0, 8);
        testSecrets.put(TENANT, PASS_ENV, PASS, List.of("logistics"));
        EntitySourceTableFixture.create(adminDs, TENANT, "t_eoe_parcels", "v_exportonentryparcel",
            "parcel_no", "loading_no", "weight_kg");
        applyEntity("logistics");
        declareWorkflow(TWO_ENTRIES);
        applyExport(path("loading-${doc_key}-${entry_seq}.csv")).statusCode(200);
    }

    @AfterEach
    void clean() {
        drainer.afterLock(() -> {});
        for (String sql : List.of("DELETE FROM connector.export_queue_hold WHERE tenant_id = ?",
                "DELETE FROM connector.export_obligation WHERE tenant_id = ?",
                "DELETE FROM connector.connector_run WHERE tenant_id = ?",
                "DELETE FROM connector.connector_endpoint WHERE tenant_id = ?",
                "DELETE FROM connector.connector WHERE tenant_id = ?",
                "DELETE FROM connector.export_run WHERE tenant_id = ?",
                "DELETE FROM connector.export_manifest WHERE tenant_id = ?",
                "DELETE FROM core.workflow_manifest WHERE tenant_id = ?"))
            Jdbc.update(adminDs, "clean", sql, ps -> ps.setLong(1, TENANT));
    }

    static void applyEntity(String scopes) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT))
            .contentType("application/yaml").body(entity(scopes))
            .post("/api/entities/apply").then().statusCode(200);
    }

    void declareWorkflow(String entries) {
        String yaml = workflow(entries);
        workflows.upsert(TENANT, new WorkflowManifestParser().parse(yaml), yaml, null);
    }

    /** This test's path for {@code file} on the server. */
    String path(String file) {
        return "/out/" + tag + "-" + file;
    }

    /** Applies the Export, subscribed to {@code ready-to-ship}, writing to {@code path}. */
    ValidatableResponse applyExport(String path) {
        return applyExport(path, "ready-to-ship");
    }

    ValidatableResponse applyExport(String path, String entry) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT))
            .contentType("application/yaml")
            .body(export(EXPORT, "logistics", on("loading", entry), destinationAt(path)))
            .post("/api/exports/apply").then();
    }

    /** Applies the Export {@code name}, subscribed to {@code ready-to-ship}, writing to {@code destination}. */
    ValidatableResponse applyExportAs(String name, String destination) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT))
            .contentType("application/yaml")
            .body(export(name, "logistics", on("loading", "ready-to-ship"), destination))
            .post("/api/exports/apply").then();
    }

    /** This test's SFTP destination block, writing to {@code path}. */
    static String destinationAt(String path) {
        return destination(path, port, fingerprint);
    }

    /** An SFTP destination block on {@code port}, checking the server against {@code hostKey}. */
    static String destination(String path, int port, String hostKey) {
        return """
                kind: sftp
                host: localhost
                port: %d
                user: %s
                path: %s
                password_env: %s
                host_key_fingerprint: "%s"
            """.formatted(port, USER, path, PASS_ENV, hostKey);
    }

    /** One parcel row of {@code loading}. */
    void parcel(String loading, String parcelNo, String weight) {
        Jdbc.update(adminDs, "parcel", "INSERT INTO connector.t_eoe_parcels (tenant_id, parcel_no, loading_no, "
            + "weight_kg) VALUES (?, ?, ?, ?)", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, parcelNo);
                ps.setString(3, loading);
                ps.setString(4, weight);
            });
    }

    /** A {@code workflow.entered} fact of loading {@code key}, as {@code EntryEvaluator.emit} writes it; its id. */
    long emit(String key, long seq) {
        return Jdbc.queryOne(adminDs, "emit", "INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, "
                + "entity_key, payload, dedup_key, occurred_at, created_at) VALUES (?, "
                + "'workflow.entered.loading.ready-to-ship', 'workflow:loading', 'connector.t_eoe_loadings', ?, "
                + "?::jsonb, ?, now(), now()) RETURNING id",
            ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, key);
                ps.setString(3, "{\"workflow\":\"loading\",\"entry\":\"ready-to-ship\",\"doc_key\":\"" + key
                    + "\",\"entry_seq\":" + seq + ",\"state\":\"READY\",\"from_state\":\"PREPARING\","
                    + "\"definition\":\"d\",\"observed_at\":\"" + Instant.now() + "\",\"source_event\":0}");
                ps.setString(4, "it2233:" + UUID.randomUUID());
            },
            rs -> rs.getLong(1)).orElseThrow();
    }

    /** Loadings that entered, one fact each in this order, read by the consumer: their deliveries wait. */
    void enter(String... keys) {
        long last = 0;
        for (String key : keys) last = emit(key, 1);
        tickPast(last);
    }

    /** {@link EventItSupport#tickPast} for the export-entries consumer. */
    void tickPast(long id) {
        EventItSupport.tickPast(adminDs, ExportEntryConsumer.CONSUMER_NAME, consumer::tick, id);
    }

    /** Drains until nothing more starts; every run started has ended. */
    void drainAll() throws Exception {
        for (int i = 0; i < 100; i++) {
            List<CompletableFuture<?>> started = drainer.drain();
            if (started.isEmpty()) return;
            CompletableFuture.allOf(started.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        }
        throw new AssertionError("the drainer never settled");
    }

    /** The deliveries still waiting. */
    long pending() {
        return Jdbc.queryOne(adminDs, "pending", "SELECT count(*) FROM connector.export_obligation "
            + "WHERE tenant_id = ? AND status = 'Pending'", ps -> ps.setLong(1, TENANT), rs -> rs.getLong(1))
            .orElseThrow();
    }

    /** The bytes at {@code path} on the server, or null when nothing was published there. */
    static String remote(String path) throws Exception {
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            return h.exists(path) ? h.get(path) : null;
        }
    }

    /** A file somebody else left at {@code path}. */
    static void put(String path, String content) throws Exception {
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            h.put(path, content);
        }
    }

    /** The files of this test on the server, temporary ones included. */
    List<String> files() throws Exception {
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            return h.list("/out").stream().filter(n -> n.startsWith(tag)).sorted().toList();
        }
    }

    static void awaitWorker(CompletableFuture<?> worker) throws Exception {
        worker.get(60, TimeUnit.SECONDS);
    }

    /** One run of the Export, as the runs door reads it. */
    ExportRunView view(UUID runId) {
        return TenantScope.get(TENANT, () -> QuarkusTransaction.requiringNew()
            .call(() -> ledger.find(StoredExports.row(adminDs, TENANT, EXPORT), runId))).orElseThrow();
    }

    /** Every run of the Export, oldest start first. */
    List<ExportRunView> runs() {
        List<ExportRunView> newestFirst = TenantScope.get(TENANT, () -> QuarkusTransaction.requiringNew()
            .call(() -> ledger.list(StoredExports.row(adminDs, TENANT, EXPORT), 200)));
        assertThat(newestFirst).isNotNull();
        return newestFirst.reversed();
    }
}
