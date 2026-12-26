package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.ExportManifestFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class ExportRegistryResourceIT {

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private static final String ENTITY = """
        kind: Entity
        name: ExportRegistryEntity676
        match: [code]
        scopes: [sales]
        sources:
          - table: t_exportregistry_erp
            map:
              cust_id: code
        """;

    @BeforeEach
    void applyFixtureEntity() throws Exception {
        EntitySourceTableFixture.create(adminDs, "t_exportregistry_erp",
            "v_exportregistryentity676", "cust_id");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply")
            .then().statusCode(200);
    }

    private String applyExport(String name) {
        String manifest = ExportManifestFixture.sftpManifest(
            name, "sales", "ExportRegistryEntity676", "code");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(manifest)
            .post("/api/exports/apply")
            .then().statusCode(200);
        return name;
    }

    @Test
    void listIncludesAnAppliedExport() {
        String name = applyExport("export-list-" + System.nanoTime());
        given().headers(TestIdentity.tenantAndUser(1))
            .get("/api/exports")
            .then().statusCode(200)
            .body("find { it.name == '" + name + "' }.scope", equalTo("sales"));
    }

    /** #2697: how the last run ended — never a run in flight, a removed Export's, nor another tenant's. */
    @Test
    void listSaysHowTheLastRunEnded() {
        String name = applyExport("export-last-" + System.nanoTime());
        lastRun(name, nullValue());

        run(1, name, idOf(name), "Failed", 60);
        lastRun(name, equalTo("Failed"));
        given().headers(TestIdentity.tenantAndUser(1)).get("/api/exports").then().statusCode(200)
            .body("find { it.name == '" + name + "' }.lastRun.failureCode", equalTo("publication"))
            .body("find { it.name == '" + name + "' }.lastRun.endedAt", notNullValue());

        run(1, name, "gen_random_uuid()", "Completed", 40);   // of an Export removed since, under the same name
        run(2, name, idOf(name), "Completed", 30);
        run(1, name, idOf(name), "Running", 20);
        lastRun(name, equalTo("Failed"));

        execSql(adminDs, "DELETE FROM connector.export_run WHERE status = 'Running' AND export_name = '" + name + "'");
        run(1, name, idOf(name), "Completed", 10);
        lastRun(name, equalTo("Completed"));
        given().headers(TestIdentity.tenantAndUser(1)).get("/api/exports").then()
            .body("find { it.name == '" + name + "' }.lastRun.failureCode", nullValue());
    }

    private static void lastRun(String name, Matcher<?> status) {
        given().headers(TestIdentity.tenantAndUser(1)).get("/api/exports").then().statusCode(200)
            .body("find { it.name == '" + name + "' }.lastRun?.status", status);
    }

    private static String idOf(String name) {
        return "(SELECT id FROM connector.export_manifest WHERE tenant_id = 1 AND name = '" + name + "')";
    }

    /** A run of {@code name} started {@code minutesAgo}, under the Export id {@code exportId} (SQL). */
    private void run(long tenant, String name, String exportId, String status, int minutesAgo) {
        boolean failed = "Failed".equals(status);
        boolean completed = "Completed".equals(status);
        execSql(adminDs, "INSERT INTO connector.export_run (tenant_id, export_id, export_name, scope, entity_name, "
            + "destination_kind, manifest_sha256, trigger, artifact_time, status, started_at, ended_at, row_count, "
            + "byte_count, sha256, location, failure_code, failure_reason) SELECT " + tenant + ", " + exportId + ", '"
            + name + "', 'sales', 'ExportRegistryEntity676', 'sftp', 'x', 'manual', now(), '" + status + "', now() - "
            + "interval '" + minutesAgo + " minutes', " + ("Running".equals(status) ? "NULL" : "now()") + ", "
            + (completed ? "1, 1, 'x', 'x'" : "NULL, NULL, NULL, NULL") + ", "
            + (failed ? "'publication', 'refused'" : "NULL, NULL"));
    }

    @Test
    void getReturnsTheStoredYamlForAKnownName() {
        String name = applyExport("export-get-" + System.nanoTime());
        given().headers(TestIdentity.tenantAndUser(1))
            .accept("application/yaml")
            .get("/api/exports/" + name)
            .then().statusCode(200)
            .body(containsString("kind: Export"));
    }

    @Test
    void getReturns404ForAnUnknownName() {
        given().headers(TestIdentity.tenantAndUser(1))
            .get("/api/exports/no-such-export-676")
            .then().statusCode(404);
    }

    /**
     * ExportApplyResource normalizes metadata.name (strip + lowercase) before storing — matching
     * View/App's own precedent — so a caller who types the manifest's ORIGINAL casing (or just
     * assumes case doesn't matter, the way every other lookup in this app behaves) must still
     * resolve the row. The store itself does the normalizing, not this door, so the fix is
     * structural rather than a per-caller reminder to lowercase first.
     */
    @Test
    void getResolvesRegardlessOfCallerCasing() {
        String mixedCase = "Export-Case-Sensitivity-" + System.nanoTime();
        applyExport(mixedCase);

        given().headers(TestIdentity.tenantAndUser(1))
            .accept("application/yaml")
            .get("/api/exports/" + mixedCase)
            .then().statusCode(200)
            .body(containsString("kind: Export"));
    }
}
