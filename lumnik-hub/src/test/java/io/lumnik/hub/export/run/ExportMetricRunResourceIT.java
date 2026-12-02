package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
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
            .body("generation", equalTo((int) g2))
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
            + "status, started_at, ended_at, failure_code, failure_reason) VALUES (?, gen_random_uuid(), ?, 'purchasing', "
            + "'sftp', 'x', 'manual', 'ExpStock2242', now(), 1, 'Failed', now(), now(), 'publication', 'down') "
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
            + "started_at, ended_at, failure_code, failure_reason) VALUES (?, gen_random_uuid(), ?, 'purchasing', 'sftp', "
            + "'x', 'metric', 'exp2242_other', now(), 1, 'Failed', now(), now(), 'publication', 'down') RETURNING id",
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
