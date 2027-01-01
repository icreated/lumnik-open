package io.lumnik.hub.api.connector.handler;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Locale;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2859: an apply that changes how rows are written, over a table that already holds some, says what the next run will do to
 * them and the gesture. It said nothing, and the rows doubled or every run failed.
 */
@QuarkusTest
class ChangedManifestApplyIT {

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final String name = "chg" + System.nanoTime();
    private final String table = "connector.t_" + name;
    private final String hybrid = "ext." + name;

    @AfterEach
    void drop() {
        sql("DROP TABLE IF EXISTS " + table);
        sql("DELETE FROM connector.dynamic_table WHERE table_schema || '.' || table_name = '" + table + "'");
        sql("DROP TABLE IF EXISTS " + hybrid);
        sql("DELETE FROM connector.connector WHERE name = '" + name + "'");
    }

    private static final String UPPER = "  mapping: { cell: [ { upper: { columns: [town] } } ] }\n";

    @Test
    void a_changed_mapping_on_a_folder_says_the_rows_will_double() {
        apply(csv("prices/*.csv", ""));
        rows(table, "town text", 1);

        assertThat(apply(csv("prices/*.csv", UPPER))).singleElement().asString()
            .contains("the mapping changed", table + " holds rows", "adds each row it now writes differently");
        assertThat(apply(csv("prices/*.csv", UPPER))).as("the same manifest again changes nothing").isEmpty();
    }

    /** One local file is its table's whole state: the run that reads it again removes the rows it no longer writes. */
    @Test
    void a_changed_mapping_on_one_file_says_nothing() {
        apply(csv("prices/one.csv", ""));
        rows(table, "town text", 1);

        assertThat(apply(csv("prices/one.csv", UPPER))).isEmpty();
    }

    @Test
    void a_table_without_a_row_of_the_callers_says_nothing() {
        apply(csv("prices/*.csv", ""));
        assertThat(apply(csv("prices/*.csv", UPPER))).as("no table yet").isEmpty();
        rows(table, "town text", 2);

        assertThat(apply(csv("prices/*.csv", ""))).as("another tenant's rows are not told").isEmpty();
    }

    @Test
    void a_column_its_mapping_types_no_more_is_said() {
        apply(csv("prices/one.csv", "  mapping: { cell: [ { parse-date: { column: due, formats: [\"dd/MM/yyyy\"] } } ] }\n"));
        rows(table, "due date", 1);

        assertThat(apply(csv("prices/one.csv", ""))).singleElement().asString()
            .contains("column \"due\" is date", "types it no more", "fails");
    }

    /**
     * #2932 review: the table goes with its connector, or stays for another writer of the name, and its types with it. Then
     * deleting the connector would take the rows and change nothing: a table of its own is what works, and who writes the
     * other rows is not said.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void the_gesture_to_retype_a_column_works_for_the_table_it_is_said_of(boolean shared) {
        apply(csv("prices/one.csv", "  mapping: { cell: [ { parse-date: { column: due, formats: [\"dd/MM/yyyy\"] } } ] }\n"));
        rows(table, "due date", 1);
        if (shared) RegisteredTables.register(adminDs, 2L, table.substring("connector.".length()));

        String gesture = applied(csv("prices/one.csv", "")).<List<List<String>>>path("warnings.recommendations").getFirst().getFirst();

        if (shared) assertThat(gesture).contains("would leave this table with its types", "another metadata.name", "point the entities")
            .doesNotContain("lm connector delete", "tenant");
        else assertThat(gesture).contains("to retype it", "lm connector delete " + name + " --force");
    }

    @Test
    void a_changed_unique_key_says_the_rows_will_double() {
        apply(rest("$.id"));
        rows(hybrid, "external_id text", 1);
        assertThat(apply(rest("$.id"))).isEmpty();

        assertThat(apply(rest("$.code"))).singleElement().asString()
            .contains("unique_key changed", hybrid, "adds every row it reads beside them");
    }

    @Test
    void a_changed_rename_is_said() {
        apply(jdbc(""));
        rows(table, "k int", 1);
        assertThat(apply(jdbc(""))).isEmpty();

        assertThat(apply(jdbc(", rename: { k: kk }"))).singleElement().asString()
            .contains("the name of k changed", table, "under the old one");
        assertThat(apply(jdbc(", rename: { k: kk }"))).as("applied: nothing changes any more").isEmpty();
        assertThat(apply(jdbc(", rename: { k: kk, j: j }"))).as("a name given to itself is no change").isEmpty();
    }

    /** The hub table takes the source's name letter for letter: an Oracle table is upper case. */
    @Test
    void a_changed_rename_is_said_for_a_table_in_capitals() {
        String capitals = name.toUpperCase(Locale.ROOT);
        String manifest = jdbc("").replace("name: " + name + ", mode", "name: " + capitals + ", mode");
        apply(manifest);
        rows("connector.\"t_" + capitals + "\"", "k int", 1);
        try {
            assertThat(apply(manifest.replace("[k]", "[k], rename: { k: kk }"))).singleElement().asString()
                .contains("connector.t_" + capitals + " holds rows");
        } finally {
            sql("DROP TABLE connector.\"t_" + capitals + "\"");
        }
    }

    /** #2874: what a manifest no longer names is read no more; its rows stay, and naming it again starts it again. */
    @ParameterizedTest
    @ValueSource(strings = {"jdbc-generic", "rest-generic"})
    void what_leaves_the_manifest_stops_running_and_is_said(String type) {
        boolean jdbc = type.equals("jdbc-generic");
        String one = jdbc ? jdbc("") : rest("$.id");
        String second = jdbc ? "      - { schema: public, name: other, mode: full, pk_columns: [k] }\n"
            : "    - id: other\n      method: GET\n      path: /other\n      pagination: { kind: none, response_path: \"$.items\" }\n"
                + "      target: { kind: hybrid, table: " + hybrid + "_b, unique_key: \"$.id\" }\n";
        assertThat(apply(one + second)).isEmpty();
        assertThat(enabled("other")).isTrue();

        assertThat(apply(one)).singleElement().asString()
            .contains("other is no longer in the manifest: no run reads it any more", "The rows it wrote stay, and date their table from its last run");
        assertThat(enabled("other")).isFalse();
        assertThat(enabled(jdbc ? name : "rows")).isTrue();
        assertThat(apply(one)).as("said once").isEmpty();

        assertThat(apply(one + second)).isEmpty();
        assertThat(enabled("other")).as("named again").isTrue();
    }

    private boolean enabled(String endpoint) {
        return Jdbc.queryOne(adminDs, "enabled", "SELECT e.enabled FROM connector.connector_endpoint e JOIN connector.connector c "
            + "ON c.id = e.connector_id WHERE c.name = ? AND e.name = ? AND e.deleted_at IS NULL", ps -> {
                ps.setString(1, name);
                ps.setString(2, endpoint);
            }, rs -> rs.getBoolean(1)).orElseThrow();
    }

    /** A new connector changed nothing: the rows of the table are another one's. */
    @Test
    void a_new_connector_over_anothers_table_is_not_told_its_mapping_changed() {
        rows(table, "town text", 1);

        assertThat(apply(csv("prices/*.csv", UPPER))).isEmpty();
    }

    /** An endpoint stored under older rules must not stop the apply that corrects it. */
    @Test
    void an_endpoint_stored_with_a_target_refused_today_is_corrected() {
        apply(rest("$.id"));
        sql("UPDATE connector.connector_endpoint SET config = jsonb_set(config, '{target,table}', '\"public.partners\"') "
            + "WHERE connector_id = (SELECT id FROM connector.connector WHERE name = '" + name + "')");

        assertThat(apply(rest("$.code"))).isEmpty();
    }

    private String csv(String path, String mapping) {
        return head("csv-file") + "  transport: { kind: local, path: \"" + path + "\" }\n  after_process: none\n" + mapping;
    }

    private String rest(String key) {
        return head("rest-generic") + "  base_url: \"http://127.0.0.1:9\"\n  auth: { kind: none }\n  endpoints:\n    - id: rows\n"
            + "      method: GET\n      path: /rows\n      pagination: { kind: none, response_path: \"$.items\" }\n      target:\n"
            + "        kind: hybrid\n        table: " + hybrid + "\n        unique_key: \"" + key + "\"\n"
            + "        promote: [ { name: label, path: \"$.label\", type: text } ]\n";
    }

    private String jdbc(String more) {
        return head("jdbc-generic") + "  connection: { url: \"jdbc:postgresql://127.0.0.1:9/x\", user: u, password_env: P }\n"
            + "  source:\n    tables:\n      - { schema: public, name: " + name + ", mode: full, pk_columns: [k]" + more + " }\n";
    }

    private String head(String type) {
        return "apiVersion: connectors.lumnik.io/v1\nkind: Connector\nmetadata: { name: " + name + ", connector_type: " + type
            + ", scopes: [crm] }\nspec:\n";
    }

    /** The warnings of an apply, but for those about its position, which another ticket holds. */
    private List<String> apply(String yaml) {
        List<String> said = applied(yaml).path("warnings.message");
        return said == null ? List.of() : said;
    }

    private ExtractableResponse<Response> applied(String yaml) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(yaml).post("/api/platform/connectors/apply").then().log().ifError().statusCode(200).extract();
    }

    private void rows(String fqn, String column, long tenant) {
        sql("CREATE TABLE " + fqn + " (tenant_id bigint NOT NULL, " + column + ")");
        sql("INSERT INTO " + fqn + " (tenant_id) VALUES (" + tenant + ")");
    }

    private void sql(String s) {
        Jdbc.update(adminDs, "ChangedManifestApplyIT", s, ps -> { });
    }
}
