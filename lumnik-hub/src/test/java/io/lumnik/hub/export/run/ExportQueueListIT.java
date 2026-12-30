package io.lumnik.hub.export.run;

import static io.lumnik.hub.export.ExportOnEntryFixture.ENTITY_NAME;
import static io.lumnik.hub.export.ExportOnEntryFixture.EXPORT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * #2234 (spec 2026-11-30 §12): a held queue shows wherever an Export does — in {@code GET /api/exports} and in a run's
 * detail, the same object in every format: paused or suspended, its cause, the next attempt, how many deliveries
 * wait. A delivery waiting behind a connector run says so too.
 */
@QuarkusTest
class ExportQueueListIT extends ExportEntryITSupport {

    private static final String WRONG_KEY = "SHA256:PnqbSTfTnUIsj9hthQnLoFIT3BRkCbegRFVt/1XwEqg";
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000000007351");
    private static final UUID ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000000007352");

    String loadings() {
        return path("loading-${doc_key}-${entry_seq}.csv");
    }

    /** The Export as {@code lm export list} reads it. */
    static Map<String, Object> listed() {
        List<Map<String, Object>> all = given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports")
            .then().statusCode(200).extract().jsonPath().getList("$");
        return all.stream().filter(e -> EXPORT.equals(e.get("name"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> queue(Map<String, Object> shown) {
        return (Map<String, Object>) shown.get("queue");
    }

    static Map<String, Object> detail(UUID run) {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/" + EXPORT + "/runs/" + run)
            .then().statusCode(200).extract().jsonPath().getMap("$");
    }

    static List<Map<String, Object>> runsPage() {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/" + EXPORT + "/runs")
            .then().statusCode(200).extract().jsonPath().getList("$");
    }

    void suspended() throws Exception {
        applyExportAs(EXPORT, destination(loadings(), port, WRONG_KEY)).statusCode(200);
        parcel("42", "P-1", "1.5");
        parcel("43", "P-2", "2.5");
        enter("42", "43");
        drainAll();
    }

    @Test
    void aPausedQueueIsListedWithItsCauseNextAttemptAndWaiting() throws Exception {
        try (TogglePort down = TogglePort.to(port)) {
            applyExportAs(EXPORT, destination(loadings(), down.port(), fingerprint)).statusCode(200);
            parcel("42", "P-1", "1.5");
            parcel("43", "P-2", "2.5");
            enter("42", "43");
            drainAll();
        }
        ExportRunView first = runs().getFirst();

        Map<String, Object> queue = queue(listed());

        assertThat(queue).containsEntry("state", "paused").containsEntry("waiting", 2).containsEntry("failures", 1)
            .containsEntry("runId", first.id().toString()).containsEntry("cause", first.failureReason());
        assertThat(queue.get("nextAttemptAt")).isNotNull();
        assertThat(queue.get("since")).isNotNull();
    }

    @Test
    void aSuspendedQueueHasNoNextAttempt() throws Exception {
        suspended();

        Map<String, Object> queue = queue(listed());

        assertThat(queue).containsEntry("state", "suspended").containsEntry("waiting", 2);
        assertThat(queue.get("nextAttemptAt")).isNull();
        assertThat((String) queue.get("cause")).contains("host key");
    }

    @Test
    void aFlowingQueueListsNoQueue() throws Exception {
        parcel("42", "P-1", "1.5");
        enter("42");
        drainAll();

        assertThat(listed()).doesNotContainKey("queue");
    }

    @Test
    void aRunsDetailCarriesItsExportsQueue() throws Exception {
        suspended();
        ExportRunView failed = runs().getFirst();

        Map<String, Object> queue = queue(detail(failed.id()));

        assertThat(queue).containsEntry("state", "suspended").containsEntry("waiting", 2)
            .containsEntry("cause", failed.failureReason());
        assertThat(runsPage()).as("a list row carries no queue").allSatisfy(r -> assertThat(r).doesNotContainKey("queue"));
    }

    @Test
    void aRunsDetailOfAFlowingExportHasNoQueueKey() throws Exception {
        parcel("42", "P-1", "1.5");
        enter("42");
        drainAll();

        assertThat(detail(runs().getFirst().id())).doesNotContainKey("queue");
    }

    @Test
    void deliveriesBehindAConnectorRunSaySo() throws Exception {
        parcel("42", "P-1", "1.5");
        Jdbc.update(adminDs, "connector", "INSERT INTO connector.connector (id, tenant_id, name, type_id, config) "
            + "VALUES (?, ?, 'erp', 'jdbc-generic', '{}'::jsonb)", ps -> {
                ps.setObject(1, CONNECTOR);
                ps.setLong(2, TENANT);
            });
        Jdbc.update(adminDs, "endpoint", "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, "
            + "path, config) VALUES (?, ?, ?, 'parcels', '/', '{\"name\":\"eoe_parcels\",\"pk_columns\":"
            + "[\"parcel_no\"]}'::jsonb)", ps -> {
                ps.setObject(1, ENDPOINT);
                ps.setObject(2, CONNECTOR);
                ps.setLong(3, TENANT);
            });
        Jdbc.update(adminDs, "running", "INSERT INTO connector.connector_run (id, tenant_id, connector_id, "
            + "endpoint_id, status, sync_mode, triggered_by, started_at) VALUES (?, ?, ?, ?, 'Running', 'Full', "
            + "'test', now())", ps -> {
                ps.setObject(1, UUID.randomUUID());
                ps.setLong(2, TENANT);
                ps.setObject(3, CONNECTOR);
                ps.setObject(4, ENDPOINT);
            });
        enter("42");

        assertThat(listed()).containsEntry("waiting", "a run is writing a table of entity " + ENTITY_NAME)
            .containsEntry("waitingPasses", true);
    }

    /** #2843: a failed document stays said once a later one leaves, and while its retry waits, until it is delivered. */
    @Test
    void aFailedDocumentIsCountedUntilItIsDelivered() throws Exception {
        parcel("43", "P-2", "2.5");
        enter("42", "43");
        drainAll();
        assertThat(((Map<?, ?>) listed().get("lastRun")).get("status")).isEqualTo("Completed");
        assertThat(listed().get("undelivered")).as("failed").isEqualTo(1);

        parcel("42", "P-1", "1.5");
        given().headers(TestIdentity.tenantAndUser(TENANT))
            .post("/api/exports/" + EXPORT + "/runs/" + runs().getFirst().id() + "/retry").then().statusCode(202);
        assertThat(pending()).isEqualTo(1);
        assertThat(listed().get("undelivered")).as("its retry waits for its turn").isEqualTo(1);
        drainAll();

        assertThat(listed().get("undelivered")).as("delivered").isNull();
        assertThat(remote(path("loading-42-1.csv"))).isNotNull();
    }

    /** A document in its first run, or waiting for it, has not failed; one whose retry is running has. */
    @Test
    void aRunningRetryIsStillCountedAndAFirstRunIsNot() {
        enter("42");
        assertThat(listed().get("undelivered")).as("it waits for its first run").isNull();
        UUID first = running(1);
        assertThat(listed().get("undelivered")).as("its first run").isNull();

        end(first, "publication");
        running(2);

        assertThat(listed().get("undelivered")).as("its second").isEqualTo(1);
    }

    /** The run the hub lost had published the file: the next attempt finds its own bytes there, and says it delivered. */
    @Test
    void theFileOfALostRunIsConfirmedByItsBytes() throws Exception {
        parcel("42", "P-1", "1.5");
        enter("42");
        drainAll();
        String published = remote(path("loading-42-1.csv"));
        UUID lost = runs().getFirst().id();
        lose(lost);
        assertThat(listed().get("undelivered")).isEqualTo(1);

        retry(lost);

        ExportRunView confirmed = runs().getLast();
        assertThat(confirmed.status()).isEqualTo(ExportRunStatus.COMPLETED);
        assertThat(confirmed.location()).isEqualTo(path("loading-42-1.csv"));
        assertThat(listed().get("undelivered")).isNull();
        assertThat(remote(path("loading-42-1.csv"))).isEqualTo(published);
        assertThat(files()).containsExactly(tag + "-loading-42-1.csv");
    }

    /** The hub stopped before it sent anything, and the partner has another file of that name: nothing was delivered. */
    @Test
    void anotherFileUnderTheNameOfALostRunDeliversNothing() throws Exception {
        parcel("42", "P-1", "1.5");
        put(path("loading-42-1.csv"), "somebody else's\n");
        enter("42");
        UUID lost = running(1);
        end(lost, "interrupted");

        retry(lost);

        ExportRunView refused = runs().getLast();
        assertThat(refused.failureCode()).isEqualTo(ExportFailureCode.COLLISION);
        assertThat(listed().get("undelivered")).isEqualTo(1);
        assertThat(remote(path("loading-42-1.csv"))).isEqualTo("somebody else's\n");
    }

    /** The same bytes with no lost run before: another gesture put them there, and the name is taken, as always. */
    @Test
    void theSameBytesAreACollisionWhenNoRunWasLost() throws Exception {
        parcel("42", "P-1", "1.5");
        enter("42");
        drainAll();
        UUID first = runs().getFirst().id();
        undeliver(first, "publication");

        retry(first);

        assertThat(runs().getLast().failureCode()).isEqualTo(ExportFailureCode.COLLISION);
        assertThat(listed().get("undelivered")).isEqualTo(1);
    }

    private void retry(UUID run) throws Exception {
        given().headers(TestIdentity.tenantAndUser(TENANT))
            .post("/api/exports/" + EXPORT + "/runs/" + run + "/retry").then().statusCode(202);
        drainAll();
    }

    /** The waiting document taken by a run that is not over, its {@code attempt}th. */
    private UUID running(int attempt) {
        UUID run = Jdbc.queryOne(adminDs, "running", "INSERT INTO connector.export_run (tenant_id, export_id, export_name, "
            + "scope, entity_name, destination_kind, manifest_sha256, trigger, artifact_time, status, started_at, event_id, "
            + "doc_key, entry_seq, attempt, retry_of, root_run_id) SELECT tenant_id, export_id, export_name, scope, entity_name, "
            + "'sftp', 'x', 'entry', observed_at, 'Running', now(), event_id, doc_key, entry_seq, ?, run_id, run_id "
            + "FROM connector.export_obligation WHERE tenant_id = ? RETURNING id", ps -> {
                ps.setInt(1, attempt);
                ps.setLong(2, TENANT);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        Jdbc.update(adminDs, "taken", "UPDATE connector.export_obligation SET status = 'Taken', run_id = ?, attempts = ? "
            + "WHERE tenant_id = ?", ps -> {
                ps.setObject(1, run);
                ps.setInt(2, attempt);
                ps.setLong(3, TENANT);
            });
        return run;
    }

    /** {@code run} ends as {@code code}. */
    private void end(UUID run, String code) {
        Jdbc.update(adminDs, "end", "UPDATE connector.export_run SET status = 'Failed', ended_at = now(), failure_code = ?, "
            + "failure_reason = 'it' WHERE id = ?", ps -> {
                ps.setString(1, code);
                ps.setObject(2, run);
            });
    }

    /** The hub died between the file's publication and its record. */
    private void lose(UUID run) {
        undeliver(run, "interrupted");
    }

    private void undeliver(UUID run, String code) {
        Jdbc.update(adminDs, "no receipt", "UPDATE connector.export_run SET status = 'Failed', failure_code = ?, "
            + "failure_reason = 'it', row_count = NULL, byte_count = NULL, sha256 = NULL, location = NULL WHERE id = ?", ps -> {
                ps.setString(1, code);
                ps.setObject(2, run);
            });
    }

    /** One the Export no longer owes — its subscription changed since, so its retry is refused — needs no hand. */
    @Test
    void aFailedDocumentOfAnotherSubscriptionIsNotCounted() throws Exception {
        enter("42");
        drainAll();
        assertThat(listed().get("undelivered")).isEqualTo(1);

        applyExport(loadings(), "shipped").statusCode(200);

        assertThat(listed().get("undelivered")).isNull();
    }
}
