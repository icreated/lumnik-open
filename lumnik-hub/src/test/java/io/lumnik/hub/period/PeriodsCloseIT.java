package io.lumnik.hub.period;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.period.CloseSnapshot.Source;
import io.lumnik.hub.period.CloseSnapshot.Tier;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2302: closing a period over the door — an integrator holding the tiers' scope closes it; the close names who closed
 * it and is audited. A caller without the role, without the scope, or correcting another scope's close it does not
 * hold is refused as every door refuses them.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class PeriodsCloseIT {

    private static final String BODY = """
        {"name": "pc-q3", "tiers": [{"name": "gold", "process": "pc-gold"}, {"name": "silver", "process": "pc-silver"}],
         "default": "standard"}""";

    @Inject PeriodSourceFixture source;
    @Inject CloseSnapshotStore store;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void seed() throws Exception {
        source.seed();
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.audit_outbox WHERE entity_type = 'period'");
        source.clean();
    }

    private static RequestSpecification as(String... roles) {
        return given().auth().oauth2(NoBypassOidcProfile.token(Set.of(roles), null, PeriodSourceFixture.T))
            .contentType(ContentType.JSON);
    }

    @Test
    void anIntegratorHoldingTheScopeClosesItAndItIsAudited() {
        source.owes("C-1", "1500");
        source.owes("C-2", "500");
        source.publish();

        as("lm_integrator", "lm_user", "scope:credit").body(BODY).post("/api/periods").then().statusCode(201)
            .body("name", equalTo("pc-q3"))
            .body("closedBy", equalTo(1))
            .body("subjects", hasSize(4))
            .body("tiers[0].process", equalTo("pc-gold"));
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.audit_outbox WHERE entity_type = 'period' "
            + "AND entity_key = 'pc-q3' AND operation = 'close' AND actor_id = 1")).isEqualTo(1);
        as("lm_user", "scope:credit").get("/api/periods/pc-q3").then().statusCode(200).body("subjectCount", equalTo(4));
    }

    @Test
    void closingNeedsTheIntegratorRole() {
        as("lm_user", "scope:credit").body(BODY).post("/api/periods").then().statusCode(403);
    }

    /** A bound caller without the tiers' scope learns nothing of their Processes: « no process », as if absent. */
    @Test
    void aBoundCallerWithoutTheTiersScopeIsToldNoProcess() {
        source.owes("C-1", "1500");
        source.publish();
        as("lm_integrator", "lm_user", "scope:desk").body(BODY).post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no process pc-gold"));
        assertThat(store.find(PeriodSourceFixture.T, "pc-q3")).isEmpty();
    }

    /** Another scope's close is not shown to exist: correcting it, without its scope, is « no period ». */
    @Test
    void correctingAnotherScopesCloseOneDoesNotHoldIsNotFound() {
        source.owes("C-1", "1500");
        source.publish();
        store.insert(PeriodSourceFixture.T, new CloseSnapshot("pc-stock", "stock", new Source("entity", "x"),
            List.of(new Tier("a", "p", 1L)), "standard", List.of(), List.of(), Instant.now(), null, null, null, 0,
            List.of()));
        as("lm_integrator", "lm_user", "scope:credit").body(BODY.replace("\"default\": \"standard\"",
            "\"default\": \"standard\", \"replaces\": \"pc-stock\"")).post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no period pc-stock"));
    }

    /** A correction naming another scope's close that was already replaced: still « no period », its successor unsaid. */
    @Test
    void anotherScopesReplacedCloseIsNotFoundEither() {
        source.owes("C-1", "1500");
        source.publish();
        CloseSnapshot stock = new CloseSnapshot("pc-stock", "stock", new Source("entity", "x"),
            List.of(new Tier("a", "p", 1L)), "standard", List.of(), List.of(), Instant.now(), null, null, null, 0,
            List.of());
        store.insert(PeriodSourceFixture.T, stock);
        store.insert(PeriodSourceFixture.T, new CloseSnapshot("pc-stock-v2", "stock", stock.source(), stock.tiers(),
            "standard", List.of(), List.of(), Instant.now(), null, "pc-stock", null, 0, List.of()));
        as("lm_integrator", "lm_user", "scope:credit").body(BODY.replace("\"default\": \"standard\"",
            "\"default\": \"standard\", \"replaces\": \"pc-stock\"")).post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no period pc-stock"));
    }

    @Test
    void aNameTakenOrAStateNotReadyIsAConflict() {
        as("lm_integrator", "lm_user").body(BODY).post("/api/periods").then().statusCode(409)
            .body("error", equalTo("not ready: metric pc_echu has no result yet"));
        source.owes("C-1", "1500");
        source.publish();
        as("lm_integrator", "lm_user").body(BODY).post("/api/periods").then().statusCode(201);
        as("lm_integrator", "lm_user").body(BODY).post("/api/periods").then().statusCode(409)
            .body("error", equalTo("period pc-q3 exists"));
    }

    @Test
    void aMalformedBodyNamesItsField() {
        as("lm_integrator", "lm_user").body("{\"name\": \"pc-q3\", \"tiers\": [], \"default\": \"standard\"}")
            .post("/api/periods").then().statusCode(400).body("error", startsWith("tiers"));
        as("lm_integrator", "lm_user").body("{\"name\": \"pc-q3\", \"tiers\": [{\"name\": \"gold\", \"process\": \"nope\"}], "
            + "\"default\": \"standard\"}").post("/api/periods").then().statusCode(404)
            .body("error", equalTo("no process nope"));
    }
}
