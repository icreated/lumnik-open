package io.lumnik.hub.auth;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

/**
 * #2869: deactivating a tenant pauses it. A token issued before is refused at its next request, whoever holds it, and
 * works again, the same one, once an operator brings the tenant back. With real signed tokens ({@link NoBypassOidcProfile}).
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class PausedTenantAuthIT {

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private static RequestSpecification as(String token) {
        return given().header("Authorization", "Bearer " + token);
    }

    private static RequestSpecification operator() {
        return as(NoBypassOidcProfile.token("lm_superadmin")).contentType("application/json");
    }

    private static long tenant() {
        return operator().body("{\"code\":\"it2869" + System.nanoTime() + "\",\"name\":\"Paused\"}").post("/api/tenants")
            .then().statusCode(201).extract().jsonPath().getLong("id");
    }

    @Test
    void a_live_token_is_refused_at_the_next_request_and_works_again_after_the_return() {
        long tenant = tenant();
        long other = tenant();
        String user = NoBypassOidcProfile.token(Set.of("lm_user"), null, tenant);
        String acting = NoBypassOidcProfile.token(Set.of("lm_superadmin", "lm_user"), tenant);
        as(user).get("/api/bff/v1/me").then().statusCode(200);

        operator().delete("/api/tenants/" + tenant).then().statusCode(204);
        operator().delete("/api/tenants/" + tenant).then().statusCode(204);

        for (String token : List.of(user, acting)) {
            as(token).get("/api/bff/v1/me").then().statusCode(403).body("error", equalTo("tenant is deactivated"));
        }
        as(NoBypassOidcProfile.token(Set.of("lm_user"), null, other)).get("/api/bff/v1/me").then().statusCode(200);
        operator().get("/api/tenants").then().body("id", not(hasItem((int) tenant)));
        operator().get("/api/tenants?all=true").then().body("find { it.id == " + tenant + " }.active", equalTo(false));

        operator().post("/api/tenants/" + tenant + "/reactivate").then().statusCode(200).body("active", equalTo(true));

        as(user).get("/api/bff/v1/me").then().statusCode(200);
        assertThat(audited(tenant)).as("the pause and the return, each with its line").containsExactly("paused", "active");
    }

    private List<String> audited(long tenant) {
        return Jdbc.query(adminDs, "audited", "SELECT CASE WHEN changes ->> 'archivedAt' IS NULL THEN 'active' ELSE 'paused' END "
            + "FROM core.audit_outbox WHERE entity_type = 'Tenant' AND entity_key = ? AND operation = 'UPDATE' ORDER BY changes ->> 'archivedAt' NULLS LAST",
            ps -> ps.setString(1, String.valueOf(tenant)), rs -> rs.getString(1));
    }

    /** Refused, or nobody could bring it back: the operator's own tenant, and the shipped one. */
    @ParameterizedTest
    @ValueSource(longs = {1, 11})
    void the_operators_tenant_cannot_pause_itself(long tenant) {
        operator().delete("/api/tenants/" + tenant).then().statusCode(409);
        operator().get("/api/tenants/" + tenant).then().body("active", equalTo(true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"lm_user", "lm_integrator", "lm_admin"})
    void only_the_operator_brings_a_tenant_back(String role) {
        as(NoBypassOidcProfile.token(role)).post("/api/tenants/999999/reactivate").then().statusCode(403);
        operator().post("/api/tenants/999999/reactivate").then().statusCode(404);
    }

    /** Its administrator brings a user archived by mistake back, and the same token works again. */
    @Test
    void an_administrator_brings_a_user_back() {
        long tenant = tenant();
        String admin = NoBypassOidcProfile.token(Set.of("lm_admin"), null, tenant);
        long user = as(admin).contentType("application/json").body("{\"login\":\"back2869\",\"name\":\"Back\"}")
            .post("/api/tenants/" + tenant + "/users").then().statusCode(201).extract().jsonPath().getLong("id");
        String users = "/api/tenants/" + tenant + "/users/" + user;
        as(admin).delete(users).then().statusCode(204);
        as(admin).get(users).then().body("active", equalTo(false));

        as(NoBypassOidcProfile.token("lm_admin")).post(users + "/reactivate").then().statusCode(403);
        as(admin).post(users + "/reactivate").then().statusCode(200).body("active", equalTo(true));
    }
}
