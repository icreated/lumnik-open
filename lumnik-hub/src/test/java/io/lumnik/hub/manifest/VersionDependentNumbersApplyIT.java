package io.lumnik.hub.manifest;

import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * #2594, #2615 at the doors: an apply refuses a value the readers read apart with a 400 naming its line and key and
 * the remedy, before the manifest is read, so nothing is written. The validator says the same, as an error. One door
 * of each shape: the Entity's parser, a {@code readTree} kind, the connector's own reader.
 */
@QuarkusTest
class VersionDependentNumbersApplyIT {

    private static final String MANIFEST = "kind: Entity\nmetadata:\n  name: n2594\nspec:\n  code: 010\n";
    private static final String REFUSED = "line 5, spec.code: this value is not read the same";

    /** Refused by line and key, never echoing the value: an unquoted value may be a secret. */
    @ParameterizedTest
    @ValueSource(strings = {"/api/entities/apply", "/api/views/apply", "/api/platform/connectors/apply"})
    void an_apply_refuses_it_by_line_and_key(String door) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(MANIFEST)
        .when().post(door)
        .then().statusCode(400).body(containsString(REFUSED)).body(not(containsString("010")));
    }

    /** #2618: an alias is refused at the same doors, by line and key; the anchored value is never echoed. */
    @ParameterizedTest
    @ValueSource(strings = {"/api/entities/apply", "/api/platform/connectors/apply"})
    void an_apply_refuses_an_alias_by_line_and_key(String door) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body("kind: Entity\nmetadata:\n  name: n2618\nspec:\n  code: &c s3cret\n  other: *c\n")
        .when().post(door)
        .then().statusCode(400).body(containsString("line 6, spec.other: this alias is not read the same"))
            .body(not(containsString("s3cret")));
    }

    /** The connector's apply answers as it answers a manifest's other faults: one error per field, as lm prints. */
    @Test
    void the_connector_apply_names_it_as_an_error_at_its_key() {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(MANIFEST)
        .when().post("/api/platform/connectors/apply")
        .then().statusCode(400)
            .body("errors.find { it.path == 'spec.code' }.message", containsString(REFUSED));
    }

    /** The validator names it as an error at its key, the remedy a recommendation, beside its own findings. */
    @Test
    void the_validator_names_it_as_an_error_at_its_key() {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(MANIFEST)
        .when().post("/api/platform/validator/validate")
        .then().statusCode(200)
            .body("errors.find { it.path == 'spec.code' }.message", containsString(REFUSED))
            .body("errors.find { it.path == 'spec.code' }.recommendations[0]",
                equalTo(new HubYaml.VersionDependentValue(5, "spec.code", HubYaml.Form.VALUE).remedy()));
    }
}
