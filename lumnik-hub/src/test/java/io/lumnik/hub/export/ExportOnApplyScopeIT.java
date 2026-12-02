package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.WorkflowManifestStore;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2233 case 19: a caller bound to a scope the Workflow is not in cannot subscribe an Export to it, and is told only
 * {@code scope not granted} — never the Workflow's scope. A profile of its own: the scope roles need real tokens.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class ExportOnApplyScopeIT {

    private static final long TENANT = ExportOnEntryFixture.TENANT;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject WorkflowManifestStore workflows;

    private static RequestSpecification as(String... scopes) {
        Set<String> roles = new HashSet<>(Set.of("lm_admin", "lm_integrator"));
        for (String s : scopes) roles.add("scope:" + s);
        return given().config(YamlBody.CONFIG)
            .header("Authorization", "Bearer " + NoBypassOidcProfile.token(roles, null, TENANT));
    }

    @BeforeEach
    void seed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TENANT, "t_eoe_parcels", "v_exportonentryparcel",
            "parcel_no", "loading_no", "weight_kg");
        as().contentType("application/yaml").body(ExportOnEntryFixture.entity("logistics, sales"))
            .post("/api/entities/apply").then().statusCode(200);
        String yaml = ExportOnEntryFixture.workflow(ExportOnEntryFixture.TWO_ENTRIES);
        workflows.upsert(TENANT, new WorkflowManifestParser().parse(yaml), yaml, null);
    }

    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "clean exports", "DELETE FROM connector.export_manifest WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
        Jdbc.update(adminDs, "clean workflows", "DELETE FROM core.workflow_manifest WHERE tenant_id = ?",
            ps -> ps.setLong(1, TENANT));
    }

    @Test
    void a_caller_without_the_workflows_scope_is_refused_uniformly() {
        as("sales").contentType("application/yaml")
            .body(ExportOnEntryFixture.export("sales", ExportOnEntryFixture.on("loading", "ready-to-ship")))
            .post("/api/exports/apply")
            .then().statusCode(403).body("error", equalTo("scope not granted"));
    }

    @Test
    void a_caller_holding_the_workflows_scope_subscribes() {
        as("logistics").contentType("application/yaml")
            .body(ExportOnEntryFixture.export("logistics", ExportOnEntryFixture.on("loading", "ready-to-ship")))
            .post("/api/exports/apply")
            .then().statusCode(200);
    }

    /** #2234: {@code lm export resume} decides about a bound caller as every Export door does. */
    @Test
    void a_caller_without_the_exports_scope_resumes_nothing() {
        as("logistics").contentType("application/yaml")
            .body(ExportOnEntryFixture.export("logistics", ExportOnEntryFixture.on("loading", "ready-to-ship")))
            .post("/api/exports/apply")
            .then().statusCode(200);

        as("sales").post("/api/exports/" + ExportOnEntryFixture.EXPORT + "/resume")
            .then().statusCode(403).body("error", equalTo("scope not granted"));
    }
}
