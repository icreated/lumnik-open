package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.transport.sftp.SftpTestHelper;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.MetricExportFixture;
import io.lumnik.hub.export.MetricHandRun;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasToString;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * #2242: {@code lm export run} and {@code lm export retry} on an Export of a metric reserve a delivery of the current
 * result and answer its id, which {@code GET …/deliveries/{id}} follows to the run that took it. Each refusal names why.
 * The drainer's wake is off in {@code %test}: each test drains by itself.
 */
@QuarkusTest
class ExportMetricRunResourceIT extends ExportMetricITSupport {

    static ValidatableResponse run() {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/runs").then();
    }

    static ValidatableResponse retry(UUID run) {
        return given().headers(TestIdentity.tenantAndUser(TENANT))
            .post("/api/exports/" + EXPORT + "/runs/" + run + "/retry").then();
    }

    static ValidatableResponse deliveryOf(String id) {
        return given().headers(TestIdentity.tenantAndUser(TENANT))
            .get("/api/exports/" + EXPORT + "/deliveries/" + id).then();
    }

    String reserved() {
        return run().statusCode(202).body("status", equalTo("Pending")).extract().path("deliveryId");
    }

    UUID runOf(String delivery) {
        return UUID.fromString(deliveryOf(delivery).statusCode(200).extract().path("runId"));
    }

    @Inject MetricHandRun metricRuns;

    static void removeTheExport() {
        given().headers(TestIdentity.tenantAndUser(TENANT)).delete("/api/exports/" + EXPORT).then().statusCode(204);
    }

    /** #2394: a hand run authorised on an Export removed since reserves nothing: it is not found. */
    @Test
    void aHandRunOfAnExportRemovedSinceItWasReadIsNotFound() {
        ExportManifestStore.Row read = StoredExports.row(adminDs, TENANT, EXPORT);
        removeTheExport();

        Response refused = (Response) metricRuns.reserve(TENANT, read, null, 0);

        assertThat(refused.getStatus()).isEqualTo(404);
        assertThat(refused.getEntity()).isEqualTo(Map.of("error", "no export named '" + EXPORT + "'"));
        assertThat(obligations(EXPORT)).isEmpty();
    }

    /** #2394: removed and applied again since it was read, the hand run is told to run again — never sent as the new one. */
    @Test
    void aHandRunOfAnExportAppliedAgainSinceItWasReadIsAConflictToRunAgain() {
        ExportManifestStore.Row read = StoredExports.row(adminDs, TENANT, EXPORT);
        removeTheExport();
        applyExport(path("coverage-${generation}.csv")).statusCode(200);

        Response refused = (Response) metricRuns.reserve(TENANT, read, null, 0);

        assertThat(refused.getStatus()).isEqualTo(409);
        assertThat(refused.getEntity()).isEqualTo(Map.of("error",
            "export '" + EXPORT + "' changed while the run was starting: run it again"));
        assertThat(obligations(EXPORT)).isEmpty();
    }

    /** #2394: a reservation made under a stale Export id never takes the place of the delivery the Export stored owes. */
    @Test
    void aDeliveryTheStoredExportOwesSurvivesAReservationUnderAStaleId() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        String owed = reserved();

        Optional<UUID> stale = Jdbc.transaction(adminDs, "stale", (Jdbc.TxFunction<Optional<UUID>>) c ->
            ExportObligations.reserveMetric(c, TENANT, EXPORT, UUID.randomUUID(), MetricExportFixture.METRIC,
                MetricExportFixture.SCOPE, null, 0));

        deliveryOf(owed).statusCode(200).body("status", equalTo("Pending"));
        drainAll();
        deliveryOf(owed).statusCode(200).body("status", equalTo("Taken"));
        assertThat(obligations(EXPORT)).as("the stale one dropped, never delivered").hasSize(1);
        assertThat(stale).isPresent();
    }

    /**
     * #2394: the removed Export's waiting delivery, held by a drainer while the removal ran (so the removal skipped it),
     * never takes the one waiting place of the Export applied again under its name: a hand run of the new one reserves
     * its own. The held one is dropped once the drainer lets it go.
     */
    @Test
    void aWaitingDeliveryOfTheRemovedExportHeldByADrainerDoesNotBlockTheNewOne() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        String old = reserved();
        String fresh;
        try (Connection drainer = adminDs.getConnection()) {
            drainer.setAutoCommit(false);
            try {
                Jdbc.queryOne(drainer, "take", "SELECT id FROM connector.export_obligation WHERE id = ?::uuid FOR UPDATE",
                    ps -> ps.setString(1, old), rs -> rs.getObject(1, UUID.class)).orElseThrow();
                removeTheExport();
                applyExport(path("coverage-${generation}.csv")).statusCode(200);
                fresh = reserved();
            } finally {
                drainer.rollback();
                drainer.setAutoCommit(true);
            }
        }
        assertThat(fresh).isNotEqualTo(old);
        drainAll();
        assertThat(obligations(EXPORT)).as("the removed Export's dropped").hasSize(1);
        deliveryOf(fresh).statusCode(200).body("status", equalTo("Taken"));
    }

    /**
     * #2394: an Export applied again after {@code lm export rm} is a new Export: the result the removed one delivered is
     * delivered again (here once the partner took the first file away), and the runs door shows that run only.
     */
    @Test
    void aResultTheRemovedExportDeliveredIsDeliveredAgainByTheExportAppliedUnderItsName() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g = fixture.publish(TENANT);
        runOf(reservedThenDrained());
        removeTheExport();
        try (SftpTestHelper h = new SftpTestHelper("localhost", port, USER, PASS)) {
            h.remove(path("coverage-" + g + ".csv"));
        }
        applyExport(path("coverage-${generation}.csv")).statusCode(200);

        UUID again = runOf(reservedThenDrained());

        assertThat(view(again).status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(view(again).generation()).isEqualTo(g);
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/" + EXPORT + "/runs").then()
            .statusCode(200).body("size()", equalTo(1)).body("[0].id", equalTo(again.toString()));
        assertThat(remote(path("coverage-" + g + ".csv"))).isNotNull();
    }

    /**
     * #2394: removed and applied again while the hand run waited on the Export's row: the row it waited on is gone, the
     * name holds another Export — a 409 to run again, never a 404.
     */
    @Test
    void aHandRunWaitingOnARemovalAndAReApplyIsToldToRunAgain() throws Exception {
        ExportManifestStore.Row read = StoredExports.row(adminDs, TENANT, EXPORT);
        try (Connection holder = adminDs.getConnection()) {
            holder.setAutoCommit(false);
            boolean committed = false;
            try {
                assertThat(ExportManifestStore.lockForRemoval(holder, TENANT, EXPORT)).isPresent();
                ExportManifestStore.delete(holder, TENANT, read.id());
                Jdbc.update(holder, "again", "INSERT INTO connector.export_manifest (tenant_id, name, scope, source_metric, "
                    + "destination_kind, yaml_text) VALUES (?, ?, ?, ?, 'sftp', 'kind: Export')", ps -> {
                        ps.setLong(1, TENANT);
                        ps.setString(2, EXPORT);
                        ps.setString(3, MetricExportFixture.SCOPE);
                        ps.setString(4, MetricExportFixture.METRIC);
                    });
                CompletableFuture<Object> reserve = CompletableFuture.supplyAsync(() ->
                    metricRuns.reserve(TENANT, read, null, 0), TestThreads.OWN);
                LockWaits.awaitBlockedBy(adminDs, holder);
                holder.commit();
                committed = true;
                Response refused = (Response) reserve.get(30, TimeUnit.SECONDS);
                assertThat(refused.getStatus()).isEqualTo(409);
                assertThat(refused.getEntity()).isEqualTo(Map.of("error",
                    "export '" + EXPORT + "' changed while the run was starting: run it again"));
            } finally {
                if (!committed) holder.rollback();
                holder.setAutoCommit(true);
            }
        }
    }

    @Test
    void aHandRunReservesTheCurrentResultAndItLeaves() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g = fixture.publish(TENANT);
        String delivery = reserved();
        deliveryOf(delivery).statusCode(200).body("status", equalTo("Pending")).body("runId", nullValue());
        drainAll();
        deliveryOf(delivery).statusCode(200).body("status", equalTo("Taken")).body("runId", notNullValue());
        ExportRunView run = view(runOf(delivery));
        assertThat(run.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(remote(path("coverage-" + g + ".csv"))).isNotNull();
    }

    @Test
    void aWaitingDeliveryIsListedAsTheMetricsNotAnEntry() {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        reserved();
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/" + EXPORT + "/runs/pending").then()
            .statusCode(200)
            .body("size()", equalTo(1))
            .body("[0].metric", equalTo("exp2242_coverage"))
            .body("[0].docKey", nullValue());
    }

    @Test
    void aSecondHandRunWhileOneWaitsIsRefused() {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        reserved();
        run().statusCode(409).body("error", equalTo("a delivery of export '" + EXPORT + "' is already waiting"));
    }

    @Test
    void aResultAlreadyDeliveredAnswersWhere() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g = fixture.publish(TENANT);
        reserved();
        drainAll();
        run().statusCode(409).body("error", equalTo("already delivered: " + path("coverage-" + g + ".csv")));
    }

    @Test
    void aMetricNotComputedYetIsRefused() {
        run().statusCode(409).body("error", equalTo("metric exp2242_coverage is not computed yet"));
    }

    @Test
    void aRetryReservesTheCurrentResultAndKeepsTheLineage() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.applyMetric("total: { sum: qty, unit: u }");   // 'stock' gone: the run fails definition, no hold
        fixture.publish(TENANT);
        UUID failed = runOf(reservedThenDrained());
        assertThat(view(failed).status()).isEqualTo(ExportRunStatus.FAILED);
        fixture.applyMetric("stock: { sum: qty, unit: u }");
        fixture.publish(TENANT);
        String delivery = retry(failed).statusCode(202).body("status", equalTo("Pending"))
            .body("retryOf", equalTo(failed.toString())).extract().path("deliveryId");
        drainAll();
        ExportRunView again = view(runOf(delivery));
        assertThat(again.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(again.retryOf()).isEqualTo(failed);
        assertThat(again.attempt()).isEqualTo(2);
        assertThat(Jdbc.queryOne(adminDs, "root", "SELECT root_run_id FROM connector.export_run WHERE id = ?",
            ps -> ps.setObject(1, again.id()), rs -> rs.getObject(1, UUID.class)).orElseThrow()).isEqualTo(failed);
    }

    String reservedThenDrained() throws Exception {
        String delivery = reserved();
        drainAll();
        return delivery;
    }

    @Test
    void anUnchangedRunIsNotRetriedAndItsDetailNamesTheFile() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        long g1 = fixture.publish(TENANT);
        UUID first = runOf(reservedThenDrained());
        long g2 = fixture.publish(TENANT);
        UUID same = runOf(reservedThenDrained());
        given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/" + EXPORT + "/runs/" + same).then()
            .statusCode(200)
            .body("status", equalTo("Unchanged"))
            .body("generation", hasToString(String.valueOf(g2)))
            .body("sameAsRun", equalTo(first.toString()))
            .body("sameAsLocation", equalTo(path("coverage-" + g1 + ".csv")));
        retry(same).statusCode(409).body("error", equalTo("run " + same + " is Unchanged; only a Failed run can be retried"));
    }

    @Test
    void aClosedDeliveryNamesTheRunThatHandledItsResult() throws Exception {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        UUID delivered = runOf(reservedThenDrained());
        UUID id = reserve(null, 0).orElseThrow();   // the result's event arriving late: nothing more to send
        drainAll();
        deliveryOf(id.toString()).statusCode(200).body("status", equalTo("Closed"))
            .body("runId", equalTo(delivered.toString()));
    }

    @Test
    void aRunMadeBeforeTheExportSentAMetricIsNotRedone() {
        UUID manual = Jdbc.queryOne(adminDs, "manual", "INSERT INTO connector.export_run (tenant_id, export_id, "
            + "export_name, scope, destination_kind, manifest_sha256, trigger, entity_name, artifact_time, attempt, "
            + "status, started_at, ended_at, failure_code, failure_reason) SELECT tenant_id, id, name, 'purchasing', "
            + "'sftp', 'x', 'manual', 'ExpStock2242', now(), 1, 'Failed', now(), now(), 'publication', 'down' "
            + "FROM connector.export_manifest WHERE tenant_id = ? AND name = ? "   // a run of this Export, before a re-apply
            + "RETURNING id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        retry(manual).statusCode(409).body("error", equalTo("export '" + EXPORT + "' now sends metric "
            + "exp2242_coverage: a run of an entity cannot be redone"));
    }

    @Test
    void aRunOfAnotherMetricIsNotRedone() {
        UUID other = Jdbc.queryOne(adminDs, "other", "INSERT INTO connector.export_run (tenant_id, export_id, "
            + "export_name, scope, destination_kind, manifest_sha256, trigger, metric, artifact_time, attempt, status, "
            + "started_at, ended_at, failure_code, failure_reason) SELECT tenant_id, id, name, 'purchasing', 'sftp', "
            + "'x', 'metric', 'exp2242_other', now(), 1, 'Failed', now(), now(), 'publication', 'down' "
            + "FROM connector.export_manifest WHERE tenant_id = ? AND name = ? RETURNING id",
            ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        retry(other).statusCode(409).body("error", equalTo("export '" + EXPORT + "' now sends metric "
            + "exp2242_coverage: a run of metric exp2242_other cannot be redone"));
    }

    @Test
    void aHandRunWhileTheQueueIsSuspendedNamesTheHold() {
        fixture.rows(TENANT, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.publish(TENANT);
        Jdbc.transaction(adminDs, "hold", (Jdbc.TxBody) c -> ExportQueueHold.hold(c, TENANT, EXPORT, UUID.randomUUID(),
            QueueReaction.SUSPEND));
        run().statusCode(409).body("error", equalTo("export '" + EXPORT + "' is suspended: lm export resume " + EXPORT
            + " once its destination is fixed"));
    }

    @Test
    void anUnknownDeliveryIs404() {
        deliveryOf(UUID.randomUUID().toString()).statusCode(404);
        deliveryOf("not-a-uuid").statusCode(400);
    }
}
