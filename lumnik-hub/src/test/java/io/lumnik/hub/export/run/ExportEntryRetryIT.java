package io.lumnik.hub.export.run;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.export.ExportOnEntryFixture.ENTITY_NAME;
import static io.lumnik.hub.export.ExportOnEntryFixture.EXPORT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TENANT;
import static io.lumnik.hub.export.ExportOnEntryFixture.TWO_ENTRIES;
import static io.lumnik.hub.export.ExportOnEntryFixture.entity;
import static io.lumnik.hub.export.ExportOnEntryFixture.export;
import static io.lumnik.hub.export.ExportOnEntryFixture.on;
import static io.lumnik.hub.export.ExportOnEntryFixture.workflow;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2233 case 16d: {@code lm export retry} acts on the delivery, never beside it — a failed delivery goes back to the
 * head of its Export's queue and the drainer takes it next; it is refused while the delivery waits, while an attempt
 * is in flight, once it is delivered, and when the Export no longer subscribes to that entry. The waiting deliveries
 * have a door of their own.
 */
@QuarkusTest
class ExportEntryRetryIT extends ExportEntryITSupport {

    private static ValidatableResponse retry(UUID run) {
        return given().headers(TestIdentity.tenantAndUser(TENANT))
            .post("/api/exports/" + EXPORT + "/runs/" + run + "/retry").then();
    }

    private static List<Map<String, Object>> pendingDoor() {
        return given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports/" + EXPORT + "/runs/pending")
            .then().statusCode(200).extract().jsonPath().getList("$");
    }

    /** Loading 42 entered with no parcel: its first delivery failed empty. */
    private UUID failedFortyTwo() throws Exception {
        enter("L-42");
        drainAll();
        ExportRunView failed = runs().getFirst();
        assertThat(failed.failureCode()).isEqualTo(ExportFailureCode.EMPTY);
        return failed.id();
    }

    @Test
    void a_retried_delivery_goes_next_and_the_queue_follows() throws Exception {
        UUID failed = failedFortyTwo();
        parcel("L-43", "P43", "1");
        enter("L-43");
        assertThat(pendingDoor()).extracting(p -> p.get("docKey")).containsExactly("L-43");
        parcel("L-42", "P42", "1");

        retry(failed).statusCode(202).body("status", equalTo("Pending"));
        assertThat(pendingDoor()).extracting(p -> p.get("docKey")).as("back at the head").containsExactly("L-42", "L-43");
        drainAll();

        List<ExportRunView> runs = runs();
        assertThat(runs).extracting(r -> r.docKey() + ":" + r.attempt() + ":" + r.status().sqlValue())
            .containsExactly("L-42:1:Failed", "L-42:2:Completed", "L-43:1:Completed");
        assertThat(runs.get(1).retryOf()).isEqualTo(failed);
        assertThat(pendingDoor()).isEmpty();
        assertThat(remote(path("loading-L-42-1.csv"))).isNotNull();
    }

    @Test
    void a_waiting_delivery_is_not_retried_again() throws Exception {
        UUID failed = failedFortyTwo();
        retry(failed).statusCode(202);

        retry(failed).statusCode(409)
            .body("error", equalTo("the delivery of this document is already waiting in its queue"));
    }

    @Test
    void a_delivery_with_an_attempt_in_flight_is_not_retried() throws Exception {
        UUID failed = failedFortyTwo();
        UUID running = Jdbc.queryOne(adminDs, "running", "INSERT INTO connector.export_run (tenant_id, export_id, "
            + "export_name, scope, entity_name, destination_kind, manifest_sha256, trigger, artifact_time, status, "
            + "started_at, event_id, doc_key, entry_seq) SELECT tenant_id, export_id, export_name, scope, entity_name, "
            + "destination_kind, manifest_sha256, trigger, artifact_time, 'Running', now(), event_id, doc_key, "
            + "entry_seq FROM connector.export_run WHERE id = ? RETURNING id", ps -> ps.setObject(1, failed),
            rs -> rs.getObject(1, UUID.class)).orElseThrow();
        Jdbc.update(adminDs, "taken by it", "UPDATE connector.export_obligation SET run_id = ? WHERE tenant_id = ?",
            ps -> {
                ps.setObject(1, running);
                ps.setLong(2, TENANT);
            });

        retry(failed).statusCode(409)
            .body("error", equalTo("the delivery of this document has an attempt in flight"))
            .body("runId", equalTo(running.toString()));
    }

    @Test
    void a_delivered_document_is_not_retried() throws Exception {
        UUID failed = failedFortyTwo();
        parcel("L-42", "P42", "1");
        retry(failed).statusCode(202);
        drainAll();

        retry(failed).statusCode(409).body("error", equalTo("already delivered"));
    }

    @Test
    void a_delivery_the_export_no_longer_subscribes_to_is_not_retried() throws Exception {
        UUID failed = failedFortyTwo();
        String cron = """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: %s
            spec:
              scope: logistics
              schedule: "0 2 * * *"
              source:
                entity: %s
              columns: [parcel_no]
              order: [parcel_no]
              format: { kind: csv }
              mode: snapshot
              destination:
            %s
            """.formatted(EXPORT, ENTITY_NAME, destinationAt(path("parcels-${date}.csv")).stripTrailing());
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(cron).post("/api/exports/apply").then().statusCode(200);

        retry(failed).statusCode(409).body("error", equalTo(NO_LONGER));
    }

    private static final String NO_LONGER = "export '" + EXPORT + "' no longer subscribes as this delivery was "
        + "reserved: it cannot be redone";

    /** The drainer's rule, not a part of it: another entity is refused here, not accepted then failed. */
    @Test
    void a_delivery_reserved_under_another_entity_is_not_retried() throws Exception {
        UUID failed = failedFortyTwo();
        EntitySourceTableFixture.create(adminDs, TENANT, "t_eoe_crates", "v_exportonentrycrate",
            "parcel_no", "loading_no", "weight_kg");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(entity("logistics").replace(ENTITY_NAME, "ExportOnEntryCrate").replace("t_eoe_parcels", "t_eoe_crates"))
            .post("/api/entities/apply").then().statusCode(200);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(export(EXPORT, "logistics", on("loading", "ready-to-ship"),
                destinationAt(path("loading-${doc_key}-${entry_seq}.csv")))
                .replace("entity: " + ENTITY_NAME, "entity: ExportOnEntryCrate"))
            .post("/api/exports/apply").then().statusCode(200);

        retry(failed).statusCode(409).body("error", equalTo(NO_LONGER));
    }

    /** A run made before the Export subscribed has no document: redoing it under an entry definition is refused. */
    @Test
    void a_run_without_a_document_is_not_retried_once_the_export_runs_on_entries() {
        UUID manual = Jdbc.queryOne(adminDs, "manual run", "INSERT INTO connector.export_run (tenant_id, export_id, "
            + "export_name, scope, entity_name, destination_kind, manifest_sha256, trigger, triggered_by, artifact_time, "
            + "status, started_at, ended_at, failure_code, failure_reason) SELECT tenant_id, id, name, scope, "
            + "entity_name, destination_kind, 'old', 'manual', 7, now(), 'Failed', now(), now(), 'publication', 'x' "
            + "FROM connector.export_manifest WHERE tenant_id = ? AND name = ? RETURNING id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            }, rs -> rs.getObject(1, UUID.class)).orElseThrow();

        retry(manual).statusCode(409).body("error", equalTo("export '" + EXPORT + "' runs when a document enters "
            + "loading/ready-to-ship: a run without a document cannot be redone"));
    }

    /** A delivery reserved under another scope is never shown to a caller of the Export's new scope. */
    @Test
    void the_waiting_deliveries_are_those_of_the_exports_scope() {
        enter("L-42");
        String moved = workflow(TWO_ENTRIES).replace("scope: logistics", "scope: sales");
        workflows.upsert(TENANT, new WorkflowManifestParser().parse(moved), moved, null);
        applyEntity("logistics, sales");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(export(EXPORT, "sales", on("loading", "ready-to-ship"),
                destinationAt(path("loading-${doc_key}-${entry_seq}.csv"))))
            .post("/api/exports/apply").then().statusCode(200);

        assertThat(pending()).as("still owed — it fails when its turn comes").isEqualTo(1);
        assertThat(pendingDoor()).as("but not shown under the new scope").isEmpty();
    }

    @Test
    void a_cron_export_has_no_waiting_delivery() {
        assertThat(pendingDoor()).isEmpty();
    }
}
