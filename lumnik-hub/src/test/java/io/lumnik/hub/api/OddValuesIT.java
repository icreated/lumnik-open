package io.lumnik.hub.api;

import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import io.vertx.ext.web.Router;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.both;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;

/** #2747: an odd value is the caller's to correct: 400 with its reason, on each door where it was a 500 with an error id. */
@QuarkusTest
class OddValuesIT {

    /** A route that fails with something no door expects. */
    @ApplicationScoped
    static class Broken {
        void on(@Observes Router router) {
            router.get("/odd-values-it/broken").handler(c -> {
                throw new IllegalStateException("not the caller's");
            });
            router.get("/odd-values-it/untranslatable").handler(c -> {
                throw new IllegalStateException(new SQLException("character with byte sequence 0xe2 has no equivalent", "22P05"));
            });
        }
    }

    private static RequestSpecification caller() {
        return given().headers(TestIdentity.tenantAndUser(1)).urlEncodingEnabled(false);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/api/inbox?scope=a%00b", "/api/views?scope=a%00b", "/api/views/a%00b", "/api/platform/workflows/a%00b/transitions",
        "/api/platform/workflows/a%00b/observations", "/api/processes/a%00b", "/api/workflows/a%00b", "/api/metrics/a%00b",
        "/api/exports/a%00b", "/api/platform/dlq?endpoint=a%00b"})
    void aNulInTheAddressIsRefused(String path) {
        caller().get(path).then().statusCode(both(greaterThanOrEqualTo(400)).and(lessThan(500)));
    }

    @Test
    void aNulStoredFromJsonIsRefusedWithItsReason() {
        caller().contentType("application/json")
            .body("{\"name\":\"odd\\u0000name\",\"targetUrl\":\"https://hooks.example/x\",\"authMode\":\"NONE\",\"eventTypes\":[\"data.*\"]}")
            .post("/api/platform/integrations").then().statusCode(400).body("error", is("the request holds a NUL character (\\u0000), which the hub cannot store: remove it"));
    }

    /** Any other failure keeps Quarkus' own answer: a 500 with its error id. */
    @Test
    void anotherFailureIsStillA500WithItsId() {
        caller().get("/odd-values-it/broken").then().statusCode(500).body(containsString("Error id"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"targetUrl\":\"https://hooks.example/x\",\"authMode\":\"NONE\"}                 | name is required",
        "{\"name\":\"  \",\"targetUrl\":\"https://hooks.example/x\",\"authMode\":\"NONE\"} | name is required",
        "{\"name\":\"LONG\",\"targetUrl\":\"https://hooks.example/x\",\"authMode\":\"NONE\"} | name takes at most 120 characters",
        "{\"name\":\"odd\",\"targetUrl\":\"https://hooks.example/LONGLONGLONGLONG\",\"authMode\":\"NONE\"} | targetUrl takes at most 500 characters",
        "{\"name\":\"odd\",\"targetUrl\":\"https://hooks.example/x\",\"platform\":\"LONG\",\"authMode\":\"NONE\"} | platform takes at most 32 characters"})
    void anIntegrationSaysWhatItsNameAndTargetTake(String body, String why) {
        caller().contentType("application/json").body(body.replace("LONG", "x".repeat(130)))
            .post("/api/platform/integrations").then().statusCode(400).body("error", is(why));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"eventPattern\":\"decision.LONG\",\"recipient\":\"a@b.example\"}                             | eventPattern takes at most 120 characters",
        "{\"eventPattern\":\"decision.x\",\"recipient\":\"a@LONGLONGLONG.example\"}                     | recipient takes at most 320 characters",
        "{\"eventPattern\":\"decision.x\",\"recipient\":\"a@b.example\",\"entityFilter\":\"t_LONG\"}    | entityFilter takes at most 120 characters"})
    void aNotificationRuleSaysWhatItsFieldsTake(String body, String why) {
        caller().contentType("application/json").body(body.replace("LONG", "x".repeat(130)))
            .post("/api/notifications").then().statusCode(400).body("error", is(why));
    }

    /** The length is that of what is stored: spaces around a filter are not. */
    @Test
    void aPaddedFilterIsMeasuredWithoutItsSpaces() {
        caller().contentType("application/json").body("{\"eventPattern\":\"decision.odd-values\",\"recipient\":\"a@b.example\","
            + "\"template\":\"" + " ".repeat(130) + "\",\"entityFilter\":\"t_odd" + " ".repeat(130) + "\"}")
            .post("/api/notifications").then().statusCode(201);
    }

    /** The same SQLSTATE over another character is not the caller's NUL: the 500 and its log stay. */
    @Test
    void anotherCharacterTheDatabaseRefusesIsNotANul() {
        caller().get("/odd-values-it/untranslatable").then().statusCode(500).body(containsString("Error id"));
    }

    @ParameterizedTest
    @CsvSource({
        "/api/platform/connectors, null", "/api/platform/connectors, ''", "/api/platform/integrations, null",
        "/api/platform/integrations, ''", "/api/platform/sources/jdbc/test, null", "/api/platform/sources/jdbc/test, ''",
        "/api/platform/sources/jdbc/discover, null", "/api/platform/sources/jdbc/discover, ''",
        "/api/platform/sources/jdbc/add, null", "/api/platform/sources/jdbc/add, ''"})
    void aDoorWithoutItsBodySaysSo(String door, String body) {
        caller().contentType("application/json").body(body).post(door)
            .then().statusCode(400).body("error", is("the request needs a JSON body"));
    }

    @Test
    void aConnectorNeedsItsName() {
        caller().contentType("application/json").body("{\"typeId\":\"csv-file\",\"config\":{}}")
            .post("/api/platform/connectors").then().statusCode(400).body("error", is("name is required"));
    }
}
