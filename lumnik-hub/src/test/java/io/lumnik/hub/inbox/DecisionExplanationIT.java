package io.lumnik.hub.inbox;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.LogProbe;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatMessage;
import io.lumnik.llm.spi.ChatPort;
import io.lumnik.llm.spi.ModelUnavailableException;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * #2223: {@code POST /api/inbox/{id}/explanation} with the analytic model there (its test double, answering what each test
 * says): the sentence when the check lets it through, the reason alone when it does not, and the detail unchanged.
 */
@QuarkusTest
class DecisionExplanationIT {

    private static final long TENANT = 5200;
    private static final long OTHER = 5201;
    private static final String SENTENCE = "A-1002 à Lyon : 8 jours de stock, 7 sous le seuil de 15.";

    @InjectMock @Analytic ChatPort model;

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private long stock;

    @BeforeEach
    void seed() {
        ExplanationFixtures.clear(adminDs, TENANT, OTHER);
        stock = ExplanationFixtures.seedStock(adminDs, TENANT);
    }

    private static Response explain(long tenant, long id, String query) {
        return given().header("X-Tenant-Id", String.valueOf(tenant))
            .when().post("/api/inbox/" + id + "/explanation" + query);
    }

    @SuppressWarnings("unchecked")
    private List<ChatMessage> askedOnce() {
        ArgumentCaptor<List<ChatMessage>> asked = ArgumentCaptor.forClass(List.class);
        Mockito.verify(model).chat(asked.capture());
        return asked.getValue();
    }

    @Test
    void explained() {
        Mockito.when(model.chat(Mockito.anyList())).thenReturn("\n  " + SENTENCE + "  \n");
        explain(TENANT, stock, "?lang=fr").then().statusCode(200)
            .body("text", is(SENTENCE))
            .body("lang", is("fr"))
            .body("refused", nullValue());
        assertThat(askedOnce().get(0).content()).contains("French");
    }

    @Test
    void englishWhenNoLanguageIsAsked() {
        Mockito.when(model.chat(Mockito.anyList())).thenReturn(SENTENCE);
        explain(TENANT, stock, "").then().statusCode(200).body("lang", is("en"));
        assertThat(askedOnce().get(0).content()).contains("English");
    }

    @Test
    void refused_withNoTextAnywhere() {
        Mockito.when(model.chat(Mockito.anyList())).thenReturn("9 jours de stock");
        List<LogProbe.Line> lines = LogProbe.capture(DecisionExplainer.class, () -> {
            String body = explain(TENANT, stock, "?lang=fr").then().statusCode(200)
                .body("refused", is("figure"))
                .extract().asString();
            assertThat(body).doesNotContain("9 jours").doesNotContain("text");
        });
        assertThat(lines).extracting(LogProbe.Line::message)
            .anySatisfy(m -> assertThat(m).contains("explanation refused (figure)"))
            .noneSatisfy(m -> assertThat(m).contains("9 jours"));
    }

    @Test
    void aWorkflowDecisionIsEvidence_withoutAModelCall() {
        long dormant = ExplanationFixtures.seed(adminDs, TENANT, "decision.dormant.po", "workflow:po", "{\"message\": \"m\"}");
        explain(TENANT, dormant, "").then().statusCode(200).body("refused", is("evidence"));
        Mockito.verifyNoInteractions(model);
    }

    @Test
    void anAckedDecisionIsExplainedTheSame() {
        given().header("X-Tenant-Id", String.valueOf(TENANT)).when().post("/api/inbox/" + stock + "/ack")
            .then().statusCode(200);
        Mockito.when(model.chat(Mockito.anyList())).thenReturn(SENTENCE);
        explain(TENANT, stock, "?lang=fr").then().statusCode(200).body("text", is(SENTENCE));
    }

    @Test
    void anotherTenantsDecisionAndAnUnknownIdAnswerAsTheDetail() {
        long foreign = ExplanationFixtures.seedStock(adminDs, OTHER);
        for (long id : new long[]{foreign, Long.MAX_VALUE}) {
            Response detail = given().header("X-Tenant-Id", String.valueOf(TENANT)).when().get("/api/inbox/" + id);
            Response explanation = explain(TENANT, id, "?lang=fr");
            assertThat(explanation.statusCode()).isEqualTo(detail.statusCode()).isEqualTo(404);
            assertThat(explanation.asString()).isEqualTo(detail.asString());
        }
        Mockito.verifyNoInteractions(model);
    }

    @ParameterizedTest
    @ValueSource(strings = {"?lang=", "?lang=%20fr", "?lang=fr%20", "?lang=FR", "?lang=de", "?lang=fr&lang=en"})
    void langRefusals(String query) {
        given().urlEncodingEnabled(false).header("X-Tenant-Id", String.valueOf(TENANT))
            .when().post("/api/inbox/" + stock + "/explanation" + query)
            .then().statusCode(400);
        Mockito.verifyNoInteractions(model);
    }

    @Test
    void theModelFailing() {
        Mockito.when(model.chat(Mockito.anyList())).thenThrow(new ModelUnavailableException("mock", null));
        explain(TENANT, stock, "?lang=fr").then().statusCode(503).body("error", is("model unavailable"));
    }

    @Test
    void meSaysTheModelIsThere() {
        given().header("X-Tenant-Id", "1").when().get("/api/bff/v1/me")
            .then().statusCode(200).body("decisionExplanation", is(true));
    }

    @Test
    void theDetailIsUnchanged() {
        ExplanationFixtures.assertDetailUnchanged(TENANT, stock);
    }
}
