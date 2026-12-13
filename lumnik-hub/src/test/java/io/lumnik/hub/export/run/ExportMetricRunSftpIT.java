package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.export.MetricExportFixture;
import io.lumnik.hub.export.MetricSnapshotReader;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2242, spec 2026-12-01 §6, against a real SFTP server: a metric run sends the newest result, and never the same
 * bytes twice to one address — the same bytes end {@code Unchanged}, with nothing written; a new address starts over;
 * an address the Export comes back to compares with its own last file. A destination failure holds the queue, and the
 * same delivery is taken again once it is resumed.
 */
@QuarkusTest
class ExportMetricRunSftpIT extends ExportMetricITSupport {

    @Inject MetricSnapshotReader reader;

    static final String COLUMNS = "article, warehouse, stock";

    @AfterEach
    void seams() {
        ClientProxy.unwrap(reader).beforeRead(c -> {});
    }

    String file(long generation) {
        return path("coverage-" + generation + ".csv");
    }

    @Test
    void theFirstRunWritesTheFile() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g = fixture.publish(TENANT);
        ExportRunView run = sendByHand().orElseThrow();
        assertThat(run.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(run.generation()).isEqualTo(g);
        assertThat(run.location()).isEqualTo(file(g));
        assertThat(remote(file(g))).isEqualTo("\"article\",\"warehouse\",\"stock\"\r\n\"A-1\",\"LYON\",\"10\"\r\n");
    }

    @Test
    void theSameBytesEndUnchangedAndWriteNothing() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        ExportRunView first = sendByHand().orElseThrow();
        fixture.applyMetric("stock: { sum: qty, unit: u }");   // a re-apply: the same numbers, a new result
        long g2 = fixture.publish(TENANT);
        ExportRunView again = sendByHand().orElseThrow();
        assertThat(again.status()).isEqualTo(ExportRunStatus.UNCHANGED);
        assertThat(again.generation()).isEqualTo(g2);
        assertThat(again.sameAsRun()).isEqualTo(first.id());
        assertThat(again.sameAsLocation()).isEqualTo(first.location());
        assertThat(again.location()).isNull();
        assertThat(again.sha256()).isEqualTo(first.sha256());
        assertThat(files()).hasSize(1);
    }

    @Test
    void columnsChangedWithNumbersStillLeave() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        sendByHand().orElseThrow();
        apply(export(path("coverage-${generation}.csv"), "article, stock", "article")).statusCode(200);
        fixture.applyMetric("stock: { sum: qty, unit: u }");
        long g2 = fixture.publish(TENANT);
        assertThat(sendByHand().orElseThrow().status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(remote(file(g2))).isEqualTo("\"article\",\"stock\"\r\n\"A-1\",\"10\"\r\n");
    }

    @Test
    void aNewAddressStartsOver() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g = fixture.publish(TENANT);
        sendByHand().orElseThrow();
        apply(export(path("moved-${generation}.csv"), COLUMNS, "article")).statusCode(200);
        ExportRunView moved = sendByHand().orElseThrow();
        assertThat(moved.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(moved.location()).isEqualTo(path("moved-" + g + ".csv"));
    }

    @Test
    void anAddressComeBackToComparesWithItsOwnLastFile() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        ExportRunView atA = sendByHand().orElseThrow();
        apply(export(path("b-${generation}.csv"), COLUMNS, "article")).statusCode(200);
        fixture.applyMetric("stock: { sum: qty, unit: u }");
        fixture.publish(TENANT);
        assertThat(sendByHand().orElseThrow().status()).isEqualTo(ExportRunStatus.COMPLETED);
        applyExport(path("coverage-${generation}.csv")).statusCode(200);
        fixture.applyMetric("stock: { sum: qty, unit: u }");
        fixture.publish(TENANT);
        ExportRunView back = sendByHand().orElseThrow();
        assertThat(back.status()).isEqualTo(ExportRunStatus.UNCHANGED);
        assertThat(back.sameAsRun()).isEqualTo(atA.id());
    }

    @Test
    void aDefinitionBackAndForthOnOneAddressLeaves() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        sendByHand().orElseThrow();
        apply(export(path("coverage-${generation}.csv"), "article, stock", "article")).statusCode(200);
        fixture.applyMetric("stock: { sum: qty, unit: u }");
        fixture.publish(TENANT);
        sendByHand().orElseThrow();
        applyExport(path("coverage-${generation}.csv")).statusCode(200);
        fixture.applyMetric("stock: { sum: qty, unit: u }");
        long g3 = fixture.publish(TENANT);
        ExportRunView restored = sendByHand().orElseThrow();
        assertThat(restored.status()).as("the last file at this address is the two-column one")
            .isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(restored.location()).isEqualTo(file(g3));
    }

    @Test
    void aCommentOrAnotherKeyOrderKeepsTheComparison() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        sendByHand().orElseThrow();
        String reordered = "# the supplier's file\n" + export(path("coverage-${generation}.csv"), COLUMNS, "article")
            .replace("  mode: snapshot\n", "").replace("  format:\n", "  mode: snapshot\n  format:\n");
        apply(reordered).statusCode(200);
        fixture.applyMetric("stock: { sum: qty, unit: u }");
        fixture.publish(TENANT);
        assertThat(sendByHand().orElseThrow().status()).isEqualTo(ExportRunStatus.UNCHANGED);
    }

    @Test
    void anEmptyResultIsAHeaderOnlyFileThenUnchanged() throws Exception {
        fixture.publish(TENANT);
        ExportRunView first = sendByHand().orElseThrow();
        assertThat(first.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(remote(first.location())).isEqualTo("\"article\",\"warehouse\",\"stock\"\r\n");
        fixture.applyMetric("stock: { sum: qty, unit: u }");
        fixture.publish(TENANT);
        assertThat(sendByHand().orElseThrow().status()).isEqualTo(ExportRunStatus.UNCHANGED);
    }

    @Test
    void aResultWithdrawnBetweenTheClaimAndTheReadFailsDefinition() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        ClientProxy.unwrap(reader).beforeRead(c -> fixture.withdraw(TENANT));
        ExportRunView run = sendByHand().orElseThrow();
        assertThat(run.status()).isEqualTo(ExportRunStatus.FAILED);
        assertThat(run.failureCode()).isEqualTo(ExportFailureCode.DEFINITION);
        assertThat(run.failureReason()).isEqualTo("metric exp2242_coverage has no result: it was withdrawn");
        assertThat(files()).isEmpty();
    }

    @Test
    void aMetricColumnGoneFailsDefinitionNamingIt() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.applyMetric("total: { sum: qty, unit: u }");
        fixture.publish(TENANT);
        ExportRunView run = sendByHand().orElseThrow();
        assertThat(run.status()).isEqualTo(ExportRunStatus.FAILED);
        assertThat(run.failureCode()).isEqualTo(ExportFailureCode.DEFINITION);
        assertThat(run.failureReason()).isEqualTo("spec.columns: 'stock' is not a column of metric 'exp2242_coverage'");
    }

    @Test
    void anUnreachableServerPausesThenResumeDeliversTheSameDelivery() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g = fixture.publish(TENANT);
        try (TogglePort toggle = TogglePort.to(port)) {
            apply(export(path("coverage-${generation}.csv"), COLUMNS, "article", toggle.port(), PASS_ENV))
                .statusCode(200);
            UUID id = reserve(null, 0).orElseThrow();
            drainAll();
            String[] state = delivery(id).split(" ");
            assertThat(state[0]).as("put back at its turn").isEqualTo("Pending");
            ExportRunView failed = view(UUID.fromString(state[1]));
            assertThat(failed.status()).isEqualTo(ExportRunStatus.FAILED);
            assertThat(failed.failureCode()).isEqualTo(ExportFailureCode.PUBLICATION);
            assertThat(Jdbc.queryOne(adminDs, "hold", "SELECT state || ' ' || failures FROM connector.export_queue_hold "
                + "WHERE tenant_id = ? AND export_name = ?", ps -> {
                    ps.setLong(1, TENANT);
                    ps.setString(2, EXPORT);
                }, rs -> rs.getString(1)).orElseThrow()).isEqualTo("Paused 1");

            toggle.up();
            given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/resume")
                .then().statusCode(202);
            drainAll();
            String[] after = delivery(id).split(" ");
            assertThat(after[0]).isEqualTo("Taken");
            ExportRunView delivered = view(UUID.fromString(after[1]));
            assertThat(delivered.status()).isEqualTo(ExportRunStatus.COMPLETED);
            assertThat(delivered.retryOf()).isEqualTo(failed.id());
            assertThat(delivered.attempt()).isEqualTo(2);
            assertThat(delivered.generation()).isEqualTo(g);
        }
    }

    @Test
    void aHandRunReservedWhileTheRunIsInFlightIsTheOneThatWaitsAfterThePause() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        try (TogglePort toggle = TogglePort.to(port)) {
            apply(export(path("coverage-${generation}.csv"), COLUMNS, "article", toggle.port(), PASS_ENV))
                .statusCode(200);
            AtomicReference<UUID> meanwhile = new AtomicReference<>();
            ClientProxy.unwrap(reader).beforeRead(c -> {
                if (meanwhile.get() == null) meanwhile.set(reserve(null, 0).orElseThrow());
            });
            UUID id = reserve(null, 0).orElseThrow();
            drainAll();
            String[] state = delivery(id).split(" ");
            ExportRunView failed = view(UUID.fromString(state[1]));
            assertThat(failed.status()).as("its failure is recorded").isEqualTo(ExportRunStatus.FAILED);
            assertThat(failed.failureCode()).isEqualTo(ExportFailureCode.PUBLICATION);
            assertThat(state[0]).as("taken by the run that failed, as it was").isEqualTo("Taken");
            assertThat(delivery(meanwhile.get())).as("the waiting one carries the result and the lineage")
                .isEqualTo("Pending " + failed.id());
            assertThat(Jdbc.queryOne(adminDs, "hold", "SELECT state FROM connector.export_queue_hold WHERE tenant_id = ? "
                + "AND export_name = ?", ps -> {
                    ps.setLong(1, TENANT);
                    ps.setString(2, EXPORT);
                }, rs -> rs.getString(1)).orElseThrow()).isEqualTo("Paused");

            toggle.up();
            given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/resume")
                .then().statusCode(202);
            drainAll();
            ExportRunView delivered = view(UUID.fromString(delivery(meanwhile.get()).split(" ")[1]));
            assertThat(delivered.status()).isEqualTo(ExportRunStatus.COMPLETED);
            assertThat(delivered.retryOf()).isEqualTo(failed.id());
            assertThat(delivered.attempt()).isEqualTo(2);
        }
    }

    @Test
    void aReadThatBreaksIsAGenerationFailure() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        ClientProxy.unwrap(reader).beforeRead(c -> {
            throw new IllegalStateException("the connection was reset");
        });
        ExportRunView run = sendByHand().orElseThrow();
        assertThat(run.status()).isEqualTo(ExportRunStatus.FAILED);
        assertThat(run.failureCode()).as("the read failed, not the manifest").isEqualTo(ExportFailureCode.GENERATION);
    }

    @Test
    void anUnchangedThatCannotBeRecordedEndsTheRun() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g = fixture.publish(TENANT);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            "\"article\",\"warehouse\",\"stock\"\r\n\"A-1\",\"LYON\",\"10\"\r\n".getBytes(StandardCharsets.UTF_8)));
        String address = address();
        // this very result, delivered meanwhile at this address by this Export: the run finds the same bytes, and its
        // Unchanged row breaks the handled-once index
        ClientProxy.unwrap(reader).beforeRead(c -> Jdbc.update(adminDs, "delivered", "INSERT INTO connector.export_run "
            + "(tenant_id, export_id, export_name, scope, destination_kind, manifest_sha256, trigger, metric, "
            + "destination_sha256, artifact_time, attempt, status, started_at, ended_at, generation, row_count, "
            + "byte_count, sha256, location) VALUES (?, (SELECT m.id FROM connector.export_manifest m WHERE m.tenant_id = "
            + TENANT + " AND m.name = '" + EXPORT + "'), ?, 'purchasing', 'sftp', 'x', 'metric', ?, ?, "
            + "now(), 1, 'Completed', now(), now(), ?, 1, 1, ?, '/out/x.csv')", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
                ps.setString(3, MetricExportFixture.METRIC);
                ps.setString(4, address);
                ps.setLong(5, g);
                ps.setString(6, sha);
            }));
        UUID id = reserve(null, 0).orElseThrow();
        drainAll();
        ExportRunView run = view(UUID.fromString(delivery(id).split(" ")[1]));
        assertThat(run.status()).as("never left Running").isEqualTo(ExportRunStatus.FAILED);
        assertThat(run.failureCode()).isEqualTo(ExportFailureCode.INTERRUPTED);
    }

    @Test
    void aRefusedPasswordSuspendsAndTheDeliveryWaits() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        testSecrets.put(TENANT, "EXPORT_METRIC_IT_WRONG", "not-the-password", List.of("purchasing"));
        apply(export(path("coverage-${generation}.csv"), COLUMNS, "article", port, "EXPORT_METRIC_IT_WRONG"))
            .statusCode(200);
        UUID id = reserve(null, 0).orElseThrow();
        drainAll();
        assertThat(delivery(id)).startsWith("Pending ");
        assertThat(Jdbc.queryOne(adminDs, "hold", "SELECT state FROM connector.export_queue_hold WHERE tenant_id = ? "
            + "AND export_name = ?", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getString(1)).orElseThrow()).isEqualTo("Suspended");
    }
}
