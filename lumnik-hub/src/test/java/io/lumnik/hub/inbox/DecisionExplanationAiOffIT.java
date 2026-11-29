package io.lumnik.hub.inbox;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.is;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.rag.AiDisabledProfile;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2223: with the AI switched off ({@code LUMNIK_AI_ENABLED=false}) — as in the Open edition, where no model exists — no
 * explanation is offered, the door says why, and a decision's detail is what it was.
 */
@QuarkusTest
@TestProfile(AiDisabledProfile.class)
class DecisionExplanationAiOffIT {

    private static final long TENANT = 5210;

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private long stock;

    @BeforeEach
    void seed() {
        ExplanationFixtures.clear(adminDs, TENANT);
        stock = ExplanationFixtures.seedStock(adminDs, TENANT);
    }

    @Test
    void noModel() {
        given().header("X-Tenant-Id", String.valueOf(TENANT)).when().post("/api/inbox/" + stock + "/explanation?lang=fr")
            .then().statusCode(503).body("error", is("no model"));
    }

    @Test
    void meSaysThereIsNone() {
        given().header("X-Tenant-Id", "1").when().get("/api/bff/v1/me")
            .then().statusCode(200).body("decisionExplanation", is(false));
    }

    @Test
    void theDetailIsUnchanged() {
        ExplanationFixtures.assertDetailUnchanged(TENANT, stock);
    }
}
