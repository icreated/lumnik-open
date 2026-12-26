package io.lumnik.hub.api.connector;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.unit.UnitsManifestParser;
import io.lumnik.hub.unit.UnitsStore;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class ConnectorApplyValidationTest {

    @Inject UnitsStore units;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test void applyInvalidManifest_returns400_withValidationResult() {
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: bad
              connector_type: rest-generic
            spec:
              base_url: https://api.example.com
              auth: { kind: bearer }
              endpoints:
                - { id: x, path: /x, method: GET }
              target: { table_prefix: x_ }
            """;
        given().config(YamlBody.CONFIG).contentType("application/yaml").body(yaml)
            .header("X-Tenant-Id", "1")   // tenant now required in context before validation
            .when().post("/api/platform/connectors/apply")
            .then().statusCode(400)
                  .body("errors.path", hasItem("spec.auth"));
    }

    /** #2675: a body that does not parse is a 400 said by its kind and line, never the parser's text nor a 500. */
    @Test void applyBodyThatDoesNotParse_returns400_byItsLine() {
        given().config(YamlBody.CONFIG).contentType("application/yaml")
            .body("apiVersion: connectors.lumnik.io/v1\nkind: Connector\nmetadata:\n  name: \"unterminated\n")
            .header("X-Tenant-Id", "1")
            .when().post("/api/platform/connectors/apply")
            .then().statusCode(400)
                  .body("error", equalTo("invalid kind:Connector manifest: line 4: it is not well-formed"));
    }

    /** #2675: the JSON form too, read by the hub's JSON mapper: a 400 by its line, never Jackson's text, which quotes the token. */
    @Test void applyJsonBodyThatDoesNotParse_returns400_byItsLine() {
        given().contentType("application/json")
            .body("{\"apiVersion\": \"connectors.lumnik.io/v1\",\n \"kind\": }")
            .header("X-Tenant-Id", "1")
            .when().post("/api/platform/connectors/apply")
            .then().statusCode(400)
                  .body("error", equalTo("invalid kind:Connector manifest: line 2: it is not well-formed"));
    }

    /** #1489: a scope named no is text through the apply door — only the bearer-without-a-token error (on the auth block) is left. */
    @Test void applyReadsYaml11BooleanWordsAsText() {
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: bad
              connector_type: rest-generic
              scopes: [no]
            spec:
              base_url: https://api.example.com
              auth: { kind: bearer }
              endpoints:
                - { id: x, path: /x, method: GET }
              target: { table_prefix: x_ }
            """;
        given().config(YamlBody.CONFIG).contentType("application/yaml").body(yaml)
            .header("X-Tenant-Id", "1")
            .when().post("/api/platform/connectors/apply")
            .then().statusCode(400)
                  .body("errors.path", hasItem("spec.auth"))
                  .body("errors.path", not(hasItem("metadata.scopes[0]")));
    }

    /**
     * The 500 this closure removes, pinned at the door rather than at the tier. Measured before
     * the change: `auth: bearer` validated clean — `validateAuth` returns early on a non-object —
     * and this endpoint answered **500**, a Jackson `IllegalArgumentException` raised by
     * `RestConnectorApplyHandler`'s `convertValue(..., Map.class)`. Only three exception mappers
     * exist and none covers it. Declaring `auth` as a block gives the runner the type check, so the
     * refusal lands here as a named 400 — the same lesson as #469: the tier that is supposed to
     * refuse must be the one that does.
     */
    @Test void applyRestAuthThatIsNotABlock_returns400_notAJacksonFailure() {
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: auth-not-a-block
              connector_type: rest-generic
              scopes: [crm]
            spec:
              base_url: https://api.example.com
              auth: bearer
              endpoints:
                - id: x
                  path: /x
                  method: GET
                  pagination: { kind: offset, offset_param: offset, limit_param: limit, size: 50, response_path: "$.data" }
                  target: { kind: hybrid, table: ext.x, unique_key: "$.id" }
            """;
        // The ONLY defect in this manifest is auth's shape, so the refusal cannot be credited to
        // something else: exactly one error, on exactly that path.
        given().config(YamlBody.CONFIG).contentType("application/yaml").body(yaml)
            .header("X-Tenant-Id", "1")
            .when().post("/api/platform/connectors/apply")
            .then().statusCode(400)
                  .body("errors.size()", equalTo(1))
                  .body("errors[0].path", equalTo("spec.auth"));
    }

    /**
     * #2547 review: the units parse-quantity lists are judged in the units its tenant reads cells in, by the apply door
     * and the validator alike. Sac, a near miss of tenant 1's sac, would match no cell; tenant 2 defines none, and Sac is
     * a word there.
     */
    @Test void aListedUnitIsJudgedInTheTenantsUnits() {
        String depot = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: depot }\nspec:\n"
            + "  units: { sac: { is: 25 kg } }\n";
        units.apply(UnitsManifestParser.INSTANCE.parse(depot), depot, 1, null);
        try {
            String yaml = """
                apiVersion: connectors.lumnik.io/v1
                kind: Connector
                metadata:
                  name: listed-sacks
                  connector_type: csv-file
                  scopes: [crm]
                spec:
                  transport: { kind: local, path: export/sacks.csv }
                  after_process: none
                  mapping:
                    cell:
                      - parse-quantity: { column: quantity, value: qty, unit: unit, units: [Sac] }
                """;
            String refusal = "parse-quantity hook: 'units': Sac is not as the hub writes it — did you mean sac?";
            given().config(YamlBody.CONFIG).contentType("application/yaml").body(yaml)
                .header("X-Tenant-Id", "1")
                .when().post("/api/platform/connectors/apply")
                .then().statusCode(400)
                      .body("errors.path", hasItem("spec.mapping.cell[0].parse-quantity"))
                      .body("errors.message", hasItem(refusal));
            given().config(YamlBody.CONFIG).contentType("application/yaml").body(yaml)
                .header("X-Tenant-Id", "1")
                .when().post("/api/platform/validator/validate")
                .then().statusCode(200).body("errors.message", hasItem(refusal));
            given().config(YamlBody.CONFIG).contentType("application/yaml").body(yaml)
                .header("X-Tenant-Id", "2")
                .when().post("/api/platform/validator/validate")
                .then().statusCode(200).body("errors", empty());
        } finally {
            Jdbc.update(adminDs, "ConnectorApplyValidationTest.units",
                "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1", ps -> {});
        }
    }

    @Test void applyJdbcTableNameThatCannotBecomeAHubTable_isRefusedByTheDeclarativeValidator() {
        // Why this door is the one that matters: see SourceBlockValidator.perTableDef(). The refusal
        // lands at the declarative tier, which ConnectorApplyResource runs BEFORE it dispatches to the
        // handler — so nothing persists, though that ordering is what this test reads, not an assertion
        // it makes.
        String yaml = """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata:
              name: jdbc-bad-table
              connector_type: jdbc-generic
            spec:
              connection:
                url: jdbc:postgresql://db/erp
                user: reader
                password_env: PGPASSWORD
              source:
                tables:
                  - name: 9orders
                    mode: full
                    pk_columns: [id]
            """;
        given().config(YamlBody.CONFIG).contentType("application/yaml").body(yaml)
            .header("X-Tenant-Id", "1")
            .when().post("/api/platform/connectors/apply")
            .then().statusCode(400)
                  .body("errors.path", hasItem("spec.source.tables[0].name"));
    }

    // The kafka twin of the test above lives in KafkaConnectorApplyResourceIT, not here, and must
    // stay there: kafka is closed-edition only. This class sits in an OPEN package, so it survives
    // extract-open-edition.sh while the pro tree is pruned by path — a kafka manifest posted from
    // here would reach a deployment with no kafka validator and turn proof 1/5 of the publish
    // ritual red, twenty minutes in.
    //
    // check-bounded-contexts.sh 1b could not have caught that: it scans test sources for DOTTED
    // references to the closed packages, and a connector_type is a bare string in a text block.
    // Spelling that package name out here would itself trip 1b — which is how this comment came to
    // describe the rule without naming it, and is the sharpest proof of what 1b does and does not
    // see. The rule that does hold is LOCATION: a test that exercises a closed type lives under the
    // pro tree, or it outlives its subject.
}
