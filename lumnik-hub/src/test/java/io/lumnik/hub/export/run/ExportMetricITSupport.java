package io.lumnik.hub.export.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.export.MetricExportFixture;
import io.lumnik.hub.export.destination.FileDestinationRegistry;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.testsupport.TestSecrets;
import io.lumnik.hub.testsupport.YamlBody;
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
import org.testcontainers.containers.wait.strategy.Wait;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;

/**
 * What the #2242 delivery ITs share: an SFTP server, the tenant's secret for it (serving {@code purchasing}), the
 * fixture's metric, and the Export {@value #EXPORT} of it writing {@code /out/<tag>-coverage-${generation}.csv},
 * {@code <tag>} new for every test.
 */
abstract class ExportMetricITSupport {

    static final long TENANT = 1L;
    static final String EXPORT = "exp2242-supplier";
    static final String USER = "lumi";
    static final String PASS = "lumipass";
    static final String PASS_ENV = "EXPORT_METRIC_IT_SFTP_PASS";
    static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    static GenericContainer<?> sftp;
    static int port;
    static String fingerprint;

    @Inject MetricExportFixture fixture;
    @Inject ExportEntryDrainer drainer;
    @Inject ExportRunLedger ledger;
    @Inject TestSecrets testSecrets;
    @Inject FileDestinationRegistry destinations;
    @Inject ExportMetricConsumer consumer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** This test's file-name prefix, so a file of another test never answers. */
    String tag;

    @BeforeAll
    static void startSftp() throws Exception {
        sftp = new GenericContainer<>(SftpTestImage.PINNED)
            .withCommand(USER + ":" + PASS + ":1001::out")
            .withExposedPorts(22)
            .waitingFor(Wait.forLogMessage(".*Server listening on 0\\.0\\.0\\.0.*", 1));
        sftp.start();
        port = sftp.getMappedPort(22);
        fingerprint = SftpTestHelper.readHostKeyFingerprint("localhost", port, USER, PASS);
    }

    @AfterAll
    static void stopSftp() {
        if (sftp != null) sftp.stop();
    }

    @BeforeEach
    void seed() throws Exception {
        clean();
        tag = "t" + UUID.randomUUID().toString().substring(0, 8);
        testSecrets.put(TENANT, PASS_ENV, PASS, List.of(MetricExportFixture.SCOPE));
        fixture.create();
        applyExport(path("coverage-${generation}.csv")).statusCode(200);
    }

    @AfterEach
    void clean() {
        drainer.afterLock(() -> {});
        Jdbc.update(adminDs, "clean letters", "DELETE FROM core.event_dead_letter WHERE consumer_name = ?",
            ps -> ps.setString(1, ExportMetricConsumer.CONSUMER_NAME));
        Jdbc.update(adminDs, "clean holds", "DELETE FROM connector.export_queue_hold WHERE export_name LIKE 'exp2242-%'",
            ps -> {});
        fixture.clean();
    }

    /** This test's path for {@code file} on the server. */
    String path(String file) {
        return "/out/" + tag + "-" + file;
    }

    /** The Export of the fixture's metric, writing to {@code path}, with these columns and order. */
    String export(String path, String columns, String order) {
        return export(path, columns, order, port, PASS_ENV);
    }

    /** {@link #export(String, String, String)} through {@code sftpPort}, with the password {@code passwordEnv} names. */
    String export(String path, String columns, String order, int sftpPort, String passwordEnv) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: %s
            spec:
              scope: purchasing
              source:
                metric: %s
              columns: [%s]
              order: [%s]
              format:
                kind: csv
              destination:
                kind: sftp
                host: localhost
                port: %d
                user: %s
                path: %s
                password_env: %s
                host_key_fingerprint: "%s"
              mode: snapshot
            """.formatted(EXPORT, MetricExportFixture.METRIC, columns, order, sftpPort, USER, path, passwordEnv,
                fingerprint);
    }

    /** {@link #export(String, String, String)} subscribed to its metric's publication (#2243). */
    String exportOn(String path, String columns, String order) {
        return export(path, columns, order).replace("  mode: snapshot\n",
            "  mode: snapshot\n  on: {event: metric.published, metric: " + MetricExportFixture.METRIC + "}\n");
    }

    /** The Export's stored {@code on_metric} and {@code on_xact}, as {@code "metric xact"} ({@code -} for null). */
    String subscription() {
        return Jdbc.queryOne(adminDs, "subscription", "SELECT coalesce(on_metric, '-') || ' ' || coalesce(on_xact::text, "
            + "'-') FROM connector.export_manifest WHERE tenant_id = ? AND name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getString(1)).orElseThrow();
    }

    ValidatableResponse applyExport(String path) {
        return apply(export(path, "article, warehouse, stock", "article"));
    }

    static ValidatableResponse apply(String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT))
            .contentType("application/yaml").body(yaml).post("/api/exports/apply").then();
    }

    /** The destination address of the Export as stored now. */
    String address() throws Exception {
        String yaml = Jdbc.queryOne(adminDs, "yaml", "SELECT yaml_text FROM connector.export_manifest WHERE tenant_id = ? "
            + "AND name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getString(1)).orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> cfg = YAML.convertValue(YAML.readTree(yaml).path("spec").path("destination"), Map.class);
        return destinations.addressSha256(cfg);
    }

    /** Reserves a delivery of the current result, as a hand run does; its id, empty when one already waits. */
    Optional<UUID> reserve(UUID retryOf, int attemptsBefore) {
        return Jdbc.transaction(adminDs, "reserve", (Jdbc.TxFunction<Optional<UUID>>) c -> ExportObligations
            .reserveMetric(c, TENANT, EXPORT, MetricExportFixture.METRIC, MetricExportFixture.SCOPE, retryOf,
                attemptsBefore));
    }

    /** {@code status run_id} of a delivery. */
    String delivery(UUID id) {
        return Jdbc.queryOne(adminDs, "delivery", "SELECT status || ' ' || coalesce(run_id::text, '-') FROM "
            + "connector.export_obligation WHERE id = ?", ps -> ps.setObject(1, id), rs -> rs.getString(1)).orElseThrow();
    }

    /** A hand run: a delivery of the current result reserved, then drained; the run that took it, if one did. */
    Optional<ExportRunView> sendByHand() throws Exception {
        UUID id = reserve(null, 0).orElseThrow();
        drainAll();
        String[] state = delivery(id).split(" ");
        return state[1].equals("-") ? Optional.empty() : Optional.of(view(UUID.fromString(state[1])));
    }

    /** The id of the newest {@code metric.published} event of the fixture's metric. */
    long lastPublication() {
        return Jdbc.queryOne(adminDs, "lastPublication", "SELECT max(id) FROM core.event_outbox WHERE event_type = "
            + "'metric.published' AND tenant_id = ? AND payload->>'metric' = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, MetricExportFixture.METRIC);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    /** The outbox row of event {@code id}, as a replay reads it. */
    EventOutboxRow event(long id) {
        return Jdbc.queryOne(adminDs, "event", "SELECT to_jsonb(o)::text FROM core.event_outbox o WHERE id = ?",
            ps -> ps.setLong(1, id), rs -> EventOutboxRow.restored(rs.getString(1))).orElseThrow();
    }

    /**
     * Ticks {@code export-metrics} until it has read past event {@code id}: it reads decided events only, so one tick
     * may see none while another consumer's sweep holds the xmin back (as {@code ExportEntryITSupport.tickPast}).
     */
    void consumePast(long id) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            consumer.tick();
            if (Jdbc.exists(adminDs, "read past", "SELECT 1 FROM core.event_consumer c, core.event_outbox e "
                    + "WHERE c.consumer_name = ? AND e.id = ? AND (c.last_xact_id, c.last_event_id) >= (e.xact_id, e.id)",
                    ps -> {
                        ps.setString(1, ExportMetricConsumer.CONSUMER_NAME);
                        ps.setLong(2, id);
                    }))
                return;
            Thread.onSpinWait();
        } while (System.nanoTime() < deadline);
        throw new AssertionError("the export-metrics consumer never read past event " + id);
    }

    /** The deliveries of {@code export}, oldest first, each {@code "status event_id run_id"} ({@code -} for null). */
    List<String> obligations(String export) {
        return Jdbc.query(adminDs, "obligations", "SELECT status || ' ' || coalesce(event_id::text, '-') || ' ' || "
            + "coalesce(run_id::text, '-') FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ? "
            + "ORDER BY reserved_at, id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, export);
            }, rs -> rs.getString(1));
    }

    /** Holds the Export's queue as a failed run would. */
    void hold(QueueReaction reaction) {
        Jdbc.transaction(adminDs, "hold", (Jdbc.TxBody) c -> ExportQueueHold.hold(c, TENANT, EXPORT, UUID.randomUUID(),
            reaction));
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

    /** One run of the Export, as the runs door reads it. */
    ExportRunView view(UUID runId) {
        return TenantScope.get(TENANT, () -> QuarkusTransaction.requiringNew()
            .call(() -> ledger.find(TENANT, EXPORT, runId))).orElseThrow();
    }

    /** Every run of the Export, newest first. */
    List<ExportRunView> runs() {
        return TenantScope.get(TENANT, () -> QuarkusTransaction.requiringNew().call(() -> ledger.list(TENANT, EXPORT, 50)));
    }

    /** The bytes at {@code path} on the server, or null when nothing was published there. */
    static String remote(String path) throws Exception {
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            return h.exists(path) ? h.get(path) : null;
        }
    }

    /** The files of this test on the server. */
    List<String> files() throws Exception {
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            return h.list("/out").stream().filter(n -> n.startsWith(tag)).sorted().toList();
        }
    }
}
