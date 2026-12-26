package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.WorkflowManifestStore;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
 * #2233: an Export subscribes to a Workflow entry (spec 2026-11-30 §5, §12) — the apply door checks the subscription
 * and answers how many deliveries wait, {@code lm export list} says why one cannot fire, and a run by hand is refused.
 * Cases 13a, 13b, 16 (the list) and 20.
 */
@QuarkusTest
class ExportOnApplyIT {

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject WorkflowManifestStore workflows;

    private static final String CRON = """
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
            kind: sftp
            host: sftp.carrier.example
            user: lumnik
            path: /inbound/parcels-${date}.csv
            key_env: CARRIER_SFTP_KEY
            host_key_fingerprint: "SHA256:AAAA"
        """.formatted(EXPORT, ENTITY_NAME);

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TENANT, "t_eoe_parcels", "v_exportonentryparcel",
            "parcel_no", "loading_no", "weight_kg");
        applyEntity("logistics, sales");
        declareWorkflow(TWO_ENTRIES);
    }

    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "clean obligations", "DELETE FROM connector.export_obligation WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
        Jdbc.update(adminDs, "clean exports", "DELETE FROM connector.export_manifest WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
        Jdbc.update(adminDs, "clean workflows", "DELETE FROM core.workflow_manifest WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
    }

    void applyEntity(String scopes) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT))
            .contentType("application/yaml").body(entity(scopes))
            .post("/api/entities/apply").then().statusCode(200);
    }

    void declareWorkflow(String entries) {
        String yaml = workflow(entries);
        workflows.upsert(TENANT, new WorkflowManifestParser().parse(yaml), yaml, null);
    }

    private static ValidatableResponse apply(String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT))
            .contentType("application/yaml").body(yaml).post("/api/exports/apply").then();
    }

    private Map<String, Object> stored() {
        return Jdbc.queryOne(adminDs, "stored subscription", "SELECT on_workflow, on_entry, on_xact "
                + "FROM connector.export_manifest WHERE tenant_id = ? AND name = ?",
            ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, EXPORT);
            },
            rs -> {
                Map<String, Object> m = new HashMap<>();
                m.put("workflow", rs.getString(1));
                m.put("entry", rs.getString(2));
                m.put("xact", rs.getObject(3));
                return m;
            }).orElseThrow();
    }

    private long lastEventXact() {
        return Jdbc.queryOne(adminDs, "last event", "SELECT COALESCE(max(xact_id), 0) FROM core.event_outbox",
            ps -> {}, rs -> rs.getLong(1)).orElseThrow();
    }

    private Map<String, Object> listed() {
        List<Map<String, Object>> all = given().headers(TestIdentity.tenantAndUser(TENANT)).get("/api/exports")
            .then().statusCode(200).extract().jsonPath().getList("$");
        return all.stream().filter(e -> EXPORT.equals(e.get("name"))).findFirst().orElseThrow();
    }

    @Test
    void an_export_subscribes_from_its_apply_on() {
        long before = lastEventXact();

        apply(export("logistics", on("loading", "ready-to-ship"))).statusCode(200)
            .body("name", equalTo(EXPORT)).body("waiting", equalTo(0));

        Map<String, Object> row = stored();
        assertThat(row.get("workflow")).isEqualTo("loading");
        assertThat(row.get("entry")).isEqualTo("ready-to-ship");
        assertThat((Long) row.get("xact")).as("the apply's position comes after every event already written")
            .isGreaterThan(before);
    }

    @Test
    void the_subscription_moves_only_when_it_changes() {
        apply(export("logistics", on("loading", "ready-to-ship"))).statusCode(200);
        Object first = stored().get("xact");

        apply(export("logistics", on("loading", "ready-to-ship"))).statusCode(200);
        assertThat(stored().get("xact")).as("an identical re-apply").isEqualTo(first);

        apply(export("logistics", on("loading", "shipped"))).statusCode(200);
        assertThat((Long) stored().get("xact")).as("another entry").isGreaterThan((Long) first);

        apply(CRON).statusCode(200);
        assertThat(stored()).as("a cron subscribes to nothing")
            .containsEntry("workflow", null).containsEntry("entry", null).containsEntry("xact", null);
    }

    @Test
    void a_subscription_that_cannot_fire_is_refused() {
        apply(export("logistics", on("nope", "ready-to-ship"))).statusCode(400)
            .body("error", equalTo("spec.on: workflow nope does not exist"));
        apply(export("logistics", on("loading", "nope"))).statusCode(400)
            .body("error", equalTo("spec.on: workflow loading has no entry nope"));
        apply(export("sales", on("loading", "ready-to-ship"))).statusCode(400)
            .body("error", equalTo("spec.on: scope sales is not workflow loading's"));
    }

    @Test
    void the_list_says_why_a_subscription_cannot_fire() {
        apply(export("logistics", on("loading", "ready-to-ship"))).statusCode(200);
        assertThat(listed()).containsEntry("on", "loading/ready-to-ship").containsEntry("waiting", null);

        workflows.setEnabled(TENANT, "loading", false);
        assertThat(listed()).as("13a").containsEntry("waiting", "workflow loading is disabled")
            .doesNotContainKey("waitingPasses");
        workflows.setEnabled(TENANT, "loading", true);

        declareWorkflow("");
        assertThat(listed()).as("16").containsEntry("waiting", "workflow loading has no entry ready-to-ship");
        declareWorkflow(TWO_ENTRIES);

        applyEntity("sales");
        assertThat(listed()).as("13b")
            .containsEntry("waiting", "scope logistics is not declared by entity " + ENTITY_NAME);
    }

    @Test
    void a_cron_export_lists_no_subscription() {
        apply(CRON).statusCode(200);

        assertThat(listed()).containsEntry("on", null).containsEntry("waiting", null)
            .containsEntry("schedule", "0 2 * * *");
    }

    @Test
    void an_entry_export_is_never_run_by_hand() {
        apply(export("logistics", on("loading", "ready-to-ship"))).statusCode(200);

        given().headers(TestIdentity.tenantAndUser(TENANT)).post("/api/exports/" + EXPORT + "/runs")
            .then().statusCode(409)
            .body("error", equalTo("export '" + EXPORT + "' runs when a document enters loading/ready-to-ship: it "
                + "has no document to run by hand — lm export retry <run> redoes a failed delivery"));
    }
}
