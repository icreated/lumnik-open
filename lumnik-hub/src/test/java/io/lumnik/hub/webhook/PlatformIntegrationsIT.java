package io.lumnik.hub.webhook;

import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * The lm-callable integrations family (chantier C2/P17): tenant from the request context,
 * never a URL parameter — lm carries no numeric tenant against a real hub (the same reason
 * PlatformDeliveryResource exists). Delegates to the tenant-in-URL family's logic.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PlatformIntegrationsIT {

    private static final String TENANT = "6001";
    private static Long createdId;

    private static RequestSpecification asAdmin() {
        return given().header("X-Tenant-ID", TENANT).header("X-User-ID", "1")
                      .header("Content-Type", "application/json");
    }

    @Test @Order(1)
    void create_via_platform_path_is_201() {
        createdId = ((Number) asAdmin()
            .body("{\"name\":\"n8n-it\",\"targetUrl\":\"http://localhost:9/webhook\","
                + "\"eventTypes\":[\"decision.*\"],\"secret\":\"s3cret\"}")
            .post("/api/platform/integrations")
        .then()
            .statusCode(201)
            .body("name", equalTo("n8n-it"))
            .extract().path("id")).longValue();
    }

    @Test @Order(2)
    void list_shows_it_and_never_the_secret() {
        asAdmin().get("/api/platform/integrations")
        .then().statusCode(200)
            .body("find { it.name == 'n8n-it' }.eventTypes", hasItem("decision.*"))
            .body("find { it.name == 'n8n-it' }.secret", nullValue());
    }

    @Test @Order(3)
    void another_tenant_does_not_see_it() {
        given().headers(TestIdentity.tenantAndUser(6002))
            .get("/api/platform/integrations")
        .then().statusCode(200)
            .body("find { it.name == 'n8n-it' }", nullValue());
    }

    @Test @Order(3)
    void create_with_an_unknown_key_is_refused_by_name() {
        // `url` for `targetUrl`: the door must name the key, not store a target without a URL.
        asAdmin()
            .body("{\"name\":\"n8n-misspelt\",\"url\":\"http://localhost:9/webhook\","
                + "\"eventTypes\":[\"decision.*\"],\"secret\":\"s3cret\"}")
            .post("/api/platform/integrations")
        .then().statusCode(400)
            .contentType("application/json")
            .body("error", containsString("unknown key: url —"))
            .body("error", containsString("targetUrl"))
            .body("error", not(containsString("s3cret")))
            .body("error", not(containsString("localhost:9")));
        asAdmin().get("/api/platform/integrations")
        .then().body("find { it.name == 'n8n-misspelt' }", nullValue());
    }

    @Test @Order(3)
    void update_with_an_unknown_key_is_refused_by_name() {
        // An integration has no entity filter on this door: dropping the key would answer 200
        // and leave the target receiving every table's events.
        asAdmin()
            .body("{\"enabled\":false,\"entityFilter\":\"connector.t_orders\"}")
            .put("/api/platform/integrations/" + createdId)
        .then().statusCode(400)
            .body("error", containsString("unknown key: entityFilter —"))
            .body("error", containsString("eventTypes"));
        asAdmin().get("/api/platform/integrations/" + createdId)
        .then().statusCode(200).body("enabled", is(true));
    }

    @ParameterizedTest @Order(3)
    @ValueSource(strings = {",\"eventTypes\":[]", "", ",\"eventTypes\":null"})
    void create_without_an_event_type_is_refused_by_name(String eventTypes) {
        // #2896: the empty list came back as a 500.
        asAdmin()
            .body("{\"name\":\"n8n-deaf\",\"targetUrl\":\"http://localhost:9/webhook\",\"secret\":\"s3cret\"" + eventTypes + "}")
            .post("/api/platform/integrations")
        .then().statusCode(400).body("error", startsWith("eventTypes"));
        asAdmin().get("/api/platform/integrations")
        .then().body("find { it.name == 'n8n-deaf' }", nullValue());
    }

    @Test @Order(3)
    void update_to_no_event_type_is_refused_by_name() {
        asAdmin().body("{\"eventTypes\":[]}").put("/api/platform/integrations/" + createdId)
        .then().statusCode(400).body("error", startsWith("eventTypes"));
        asAdmin().get("/api/platform/integrations/" + createdId)
        .then().statusCode(200).body("eventTypes", contains("decision.*"));
    }

    @Test @Order(3)
    void a_type_nothing_publishes_is_said_on_create_and_on_update_only() {
        long id = ((Number) asAdmin()
            .body("{\"name\":\"n8n-typo\",\"targetUrl\":\"http://localhost:9/webhook\",\"secret\":\"s3cret\","
                + "\"eventTypes\":[\"conector.run.failed\",\"connector.run.failed\",\"workflow.*\",\"repair.*\"]}")
            .post("/api/platform/integrations")
        .then().statusCode(201)
            .body("warnings", contains(containsString("'conector.run.failed'"), containsString("'repair.*'")))
            .extract().path("id")).longValue();

        asAdmin().get("/api/platform/integrations/" + id).then().body("$", not(hasKey("warnings")));
        asAdmin().body("{\"enabled\":false}").put("/api/platform/integrations/" + id)
        .then().statusCode(200).body("$", not(hasKey("warnings")));
        asAdmin().body("{\"eventTypes\":[\"decision.litige\",\"org.create\"]}").put("/api/platform/integrations/" + id)
        .then().statusCode(200).body("warnings", contains(containsString("'org.create'")));
        asAdmin().delete("/api/platform/integrations/" + id).then().statusCode(204);
    }

    @Test @Order(4)
    void delete_via_platform_path_is_204() {
        asAdmin().delete("/api/platform/integrations/" + createdId)
        .then().statusCode(204);
        asAdmin().get("/api/platform/integrations")
        .then().body("find { it.name == 'n8n-it' }", nullValue());
    }
}
