package io.lumnik.hub.admin;

import io.lumnik.common.tenant.Caller;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.greaterThan;

@QuarkusTest
class TenantListResourceIT {

    private static final Caller SUPERADMIN = new Caller(null, null, Set.of("lm_superadmin"));

    @BeforeEach
    void setup() {
        SUPERADMIN.run(() -> {
            // Ensure at least one tenant exists in the DB
            given().contentType("application/json")
                .body("""
                    {"code":"ADMIN-IT-TENANT","name":"Admin IT Tenant"}""")
            .when().post("/api/tenants")
            .then(); // ignore 201 or 409-conflict if already exists
        });
    }

    @Test
    void lists_at_least_one_tenant() {
        SUPERADMIN.run(() ->
            given()
            .when().get("/api/platform/admin/tenants")
            .then().statusCode(200)
                .body("size()", greaterThan(0)));
    }
}
