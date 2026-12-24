package io.lumnik.hub.hook;

import io.lumnik.common.tenant.Caller;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static io.restassured.RestAssured.given;

@QuarkusTest
class HookToggleIT {

    static final Long TENANT = 999930L;
    static final Caller CALLER = new Caller(TENANT, null, Set.of());

    @Test
    void unknown_hook_returns_404() {
        CALLER.run(() ->
            given().contentType("application/json")
                .header("X-Tenant-ID", TENANT.toString())
                .body("{\"enabled\": false}")
            .when().post("/api/platform/hooks/no-such-hook/toggle")
            .then().statusCode(404));
    }

    @Test
    void toggling_known_hook_returns_204() {
        CALLER.run(() -> {
            String firstId = given().header("X-Tenant-ID", TENANT.toString())
            .when().get("/api/platform/hooks")
            .then().statusCode(200).extract().jsonPath().getString("hooks[0].id");

            if (firstId == null) return; // no hooks loaded — skip

            given().contentType("application/json")
                .header("X-Tenant-ID", TENANT.toString())
                .body("{\"enabled\": false}")
            .when().post("/api/platform/hooks/" + firstId + "/toggle")
            .then().statusCode(204);

            // re-enable
            given().contentType("application/json")
                .header("X-Tenant-ID", TENANT.toString())
                .body("{\"enabled\": true}")
            .when().post("/api/platform/hooks/" + firstId + "/toggle")
            .then().statusCode(204);
        });
    }
}
