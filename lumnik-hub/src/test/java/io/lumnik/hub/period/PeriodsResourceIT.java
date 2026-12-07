package io.lumnik.hub.period;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.period.CloseSnapshot.Source;
import io.lumnik.hub.period.CloseSnapshot.Subject;
import io.lumnik.hub.period.CloseSnapshot.Tier;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;

/**
 * #2302: the closes a caller may read — its tenant's, in its scopes. Another scope's or another tenant's close is not
 * shown to exist ({@code 404}); the list keeps the caller's scopes and leaves the subjects out.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class PeriodsResourceIT {

    @Inject CloseSnapshotStore store;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @AfterEach
    void clean() throws SQLException {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM core.close_snapshot_subject WHERE name LIKE 'it-%'");
            for (int i = 0; i < 3; i++)
                st.execute("DELETE FROM core.close_snapshot s WHERE name LIKE 'it-%' AND NOT EXISTS (SELECT 1 FROM "
                    + "core.close_snapshot r WHERE r.tenant_id = s.tenant_id AND r.replaces = s.name)");
        }
    }

    private static CloseSnapshot close(String name, String scope, String replaces, Instant at) {
        return new CloseSnapshot(name, scope, new Source("entity", "ScenarioCommercial"),
            List.of(new Tier("gold", "bonus-gold", 3L)), "standard", List.of(), List.of(), at, 1L, replaces, null, 1,
            List.of(new Subject(Map.of("commercial", "V-02"), "gold", Map.of("gold", "INSIDE"),
                List.of(Map.of("column", "ca", "value", new BigDecimal("125000.00"), "unit", "EUR")))));
    }

    private static RequestSpecification as(long tenant, String... roles) {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of(roles), null, tenant));
    }

    @Test
    void theListKeepsTheCallersScopesNewestFirstWithoutSubjects() {
        store.insert(1, close("it-q2", "desk", null, Instant.parse("2026-06-30T18:00:00Z")));
        store.insert(1, close("it-q3", "desk", null, Instant.parse("2026-09-30T18:00:00Z")));
        store.insert(1, close("it-stock", "stock", null, Instant.parse("2026-09-30T19:00:00Z")));
        store.insert(2, close("it-other", "desk", null, Instant.parse("2026-09-30T20:00:00Z")));

        as(1, "lm_user", "scope:desk").get("/api/periods").then().statusCode(200)
            .body("name", contains("it-q3", "it-q2"))
            .body("[0].subjects", hasSize(0))
            .body("[0].subjectCount", equalTo(1));
        as(1, "lm_user").get("/api/periods").then().statusCode(200)
            .body("name", hasItem("it-stock")).body("name", not(hasItem("it-other")));
    }

    @Test
    void oneCloseReadsWholeWithItsSuccessor() {
        store.insert(1, close("it-q3", "desk", null, Instant.parse("2026-09-30T18:00:00Z")));
        store.insert(1, close("it-q3-fix", "desk", "it-q3", Instant.parse("2026-10-02T09:00:00Z")));

        as(1, "lm_user", "scope:desk").get("/api/periods/it-q3").then().statusCode(200)
            .body("name", equalTo("it-q3"))
            .body("replacedBy", equalTo("it-q3-fix"))
            .body("replaces", nullValue())
            .body("tiers[0].name", equalTo("gold"))
            .body("subjects[0].tier", equalTo("gold"))
            .body(containsString("\"value\":125000.00"));   // the scale over the wire, not a float's
    }

    @Test
    void anotherScopesOrTenantsCloseIsNotShownToExist() {
        store.insert(1, close("it-stock", "stock", null, Instant.parse("2026-09-30T18:00:00Z")));
        store.insert(2, close("it-other", "desk", null, Instant.parse("2026-09-30T18:00:00Z")));

        as(1, "lm_user", "scope:desk").get("/api/periods/it-stock").then().statusCode(404)
            .body("error", equalTo("no period it-stock"));
        as(1, "lm_user", "scope:desk").get("/api/periods/it-other").then().statusCode(404)
            .body("error", equalTo("no period it-other"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"%20", "%20it-q3%20", "IT-Q3", "it!q3",
        "a-name-much-longer-than-sixty-three-characters-is-refused-by-the-rule"})
    void aNameOutsideTheRuleIsABadRequest(String name) {
        as(1, "lm_user").get("/api/periods/" + name).then().statusCode(400);
    }

    @Test
    void readingNeedsTheUserRole() {
        as(1, "lm_viewer").get("/api/periods").then().statusCode(403);
    }
}
