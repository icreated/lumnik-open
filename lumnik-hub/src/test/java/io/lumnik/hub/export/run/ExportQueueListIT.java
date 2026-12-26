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
}
