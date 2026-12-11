package io.lumnik.hub.inbox;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.EventItSupport;
import io.restassured.path.json.JsonPath;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** #2223: the stock decision the explanation ITs seed, with the model there and with the AI off alike. */
final class ExplanationFixtures {

    private ExplanationFixtures() {}

    static void clear(AgroalDataSource adminDs, long... tenants) {
        for (long tenant : tenants) EventItSupport.execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id = " + tenant);
    }

    /** The replenishment decision, its message and evidence as the scenario's replay stored them; its id. */
    static long seedStock(AgroalDataSource adminDs, long tenant) {
        return seed(adminDs, tenant, "decision.article-sous-15-jours", "process:article-sous-15-jours",
            "{\"message\": \"" + ExplanationCheckTest.STOCK_MESSAGE + "\", \"process\": \"article-sous-15-jours\", "
            + "\"evidence\": " + ExplanationCheckTest.STOCK + "}");
    }

    static long seed(AgroalDataSource adminDs, long tenant, String type, String source, String payload) {
        return EventItSupport.scalar(adminDs, "INSERT INTO core.event_outbox "
            + "(tenant_id, event_type, source, entity, entity_key, payload, visible_scopes, occurred_at, created_at) VALUES ("
            + tenant + ", '" + type + "', '" + source + "', 'connector.metric_x', 'K-1', '"
            + payload.replace("'", "''") + "'::jsonb, '{}', NOW(), NOW()) RETURNING id");
    }

    /**
     * A band descent as a real Process wrote it (a fixture of {@code inbox/explanation}, captured from MetricBandProcessIT's
     * hub, #2327): its message, evidence and band in the payload; its id.
     */
    static long seedDescent(AgroalDataSource adminDs, long tenant, String fixture) throws IOException {
        try (InputStream in = ExplanationFixtures.class.getResourceAsStream("/inbox/explanation/" + fixture)) {
            JsonNode d = DecisionReading.tree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            return seed(adminDs, tenant, "decision.bands", "process:bands", "{\"message\": " + TextNode.valueOf(d.get("message").asText())
                + ", \"process\": \"bands\", \"evidence\": " + d.get("evidence") + ", \"band\": " + d.get("band") + "}");
        }
    }

    /** The detail door answers as before #2223: exactly its fields, the evidence's digits, its reading. */
    static void assertDetailUnchanged(long tenant, long id) {
        String raw = given().header("X-Tenant-Id", String.valueOf(tenant))
            .when().get("/api/inbox/" + id)
            .then().statusCode(200).extract().asString();
        assertThat(JsonPath.from(raw).getMap("").keySet()).containsExactlyInAnyOrder(
            "id", "occurredAt", "type", "process", "message", "entity", "entityKey", "acked", "evidence", "reading", "explainable");
        assertThat(raw).contains("\"distance_inside\": 7.0", "\"value\":8.0");   // the evidence as jsonb writes it, the reading compact
        assertThat(JsonPath.from(raw).getString("reading.conditions[0].endOperator")).isEqualTo(">=");
    }
}
