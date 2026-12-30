package io.lumnik.hub.connector.runtime;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.testsupport.TestSecrets;
import io.lumnik.hub.testsupport.TestServers;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * #2832: a connector applied again toward another source, or another hub table, is read from its start. Resumed from the
 * old source's position it read nothing, and ended Completed over the old source's rows.
 */
@QuarkusTest
class SourceMovedIT {

    @Inject ConnectorEngine engine;
    @Inject TestSecrets secrets;
    @Inject @DataSource("admin") AgroalDataSource ds;

    private final String id = Long.toString(System.nanoTime(), 36);
    private final String table = "fact_" + id;

    @Test
    void a_jdbc_connector_pointed_from_test_to_production_reads_production_whole() throws Exception {
        source("test", 40);
        source("prod", 50);
        UUID connector = applied(jdbc("test", null)).body("warnings.message", nullValue()).extract().jsonPath().getUUID("connectorId");
        run(connector);

        applied(jdbc("test", null)).body("warnings.message", nullValue());
        applied(jdbc("prod", null)).body("warnings.message", contains(startsWith("endpoint " + table + ": schema changed")));
        run(connector);

        assertThat(text("SELECT count(*) FILTER (WHERE name LIKE 'prod%') || ' of ' || count(*) FROM connector.t_" + table))
            .isEqualTo("50 of 50");
        assertThat(readByTheLastRun(connector)).isEqualTo("50");
        run(connector);
        assertThat(readByTheLastRun(connector)).as("its own position, from then on").isNotEqualTo("50");
    }

    @Test
    void a_new_hub_table_is_filled_from_the_start() throws Exception {
        source("test", 40);
        UUID connector = applied(jdbc("test", table + "_a")).extract().jsonPath().getUUID("connectorId");
        run(connector);

        applied(jdbc("test", table + "_b")).body("warnings.message", contains(startsWith("endpoint " + table + ": target changed")));
        run(connector);

        assertThat(text("SELECT count(*)::text FROM connector.t_" + table + "_b")).isEqualTo("40");
    }

    /** The position an earlier release stored names no place: the apply that moves the connector says it all the same. */
    @Test
    void a_position_stored_before_the_upgrade_is_seen_moving() throws Exception {
        source("test", 40);
        source("prod", 50);
        UUID connector = applied(jdbc("test", null)).extract().jsonPath().getUUID("connectorId");
        run(connector);
        execSql(ds, "UPDATE connector.connector_cursor SET place = NULL WHERE connector_id = '" + connector + "'");
        run(connector);
        assertThat(readByTheLastRun(connector)).as("resumed: nothing says it moved").isNotEqualTo("40");
        execSql(ds, "UPDATE connector.connector_cursor SET place = NULL WHERE connector_id = '" + connector + "'");

        applied(jdbc("prod", null)).body("warnings.message", contains(startsWith("endpoint " + table + ": schema changed")));
        run(connector);

        assertThat(readByTheLastRun(connector)).isEqualTo("50");
    }

    /** Read whole, the new source ends at the very key the old one did: the run moved, and is no stall. */
    @Test
    void a_full_read_that_ends_at_the_same_key_completes() throws Exception {
        source("test", 40);
        source("prod", 40);
        UUID connector = applied(jdbcFull("test")).extract().jsonPath().getUUID("connectorId");
        run(connector);

        applied(jdbcFull("prod"));
        run(connector);

        assertThat(readByTheLastRun(connector)).isEqualTo("40");
    }

    /** The flat doors apply no manifest: a position stored before the upgrade is given its place before they change it. */
    @Test
    void a_position_stored_before_the_upgrade_is_seen_moving_through_the_endpoint_door() throws Exception {
        source("test", 40);
        source("prod", 50);
        UUID connector = applied(jdbc("test", null)).extract().jsonPath().getUUID("connectorId");
        run(connector);
        execSql(ds, "UPDATE connector.connector_cursor SET place = NULL WHERE connector_id = '" + connector + "'");
        String endpoint = text("SELECT id::text FROM connector.connector_endpoint WHERE connector_id = '" + connector + "'");
        String config = text("SELECT jsonb_set(config, '{schema}', '\"prod_" + id + "\"')::text FROM connector.connector_endpoint WHERE id = '"
            + endpoint + "'");

        given().headers(TestIdentity.tenantAndUser(1)).contentType("application/json")
            .body("{\"enabled\": true, \"config\": " + config + "}")
            .put("/api/platform/connectors/" + connector + "/endpoints/" + endpoint).then().statusCode(200);
        run(connector);

        assertThat(readByTheLastRun(connector)).isEqualTo("50");
    }

    /** A connector of a type this edition lacks can still be switched off, its position left as it was. */
    @Test
    void a_connector_of_a_type_this_edition_lacks_is_still_changed() throws Exception {
        source("test", 40);
        UUID connector = applied(jdbc("test", null)).extract().jsonPath().getUUID("connectorId");
        run(connector);
        execSql(ds, "UPDATE connector.connector_cursor SET place = NULL WHERE connector_id = '" + connector + "'");
        execSql(ds, "UPDATE connector.connector SET type_id = 'not-in-this-edition' WHERE id = '" + connector + "'");
        String endpoint = text("SELECT id::text FROM connector.connector_endpoint WHERE connector_id = '" + connector + "'");

        given().headers(TestIdentity.tenantAndUser(1)).contentType("application/json").body("{\"enabled\": false}")
            .put("/api/platform/connectors/" + connector + "/endpoints/" + endpoint).then().statusCode(200);

        assertThat(text("SELECT count(*)::text FROM connector.connector_cursor WHERE place IS NULL AND connector_id = '" + connector + "'"))
            .isEqualTo("1");
    }

    /** A run may be storing its next position on the row an apply gives a place to: its version is the run's. */
    @Test
    void giving_a_position_its_place_leaves_its_version() throws Exception {
        source("test", 40);
        UUID connector = applied(jdbc("test", null)).extract().jsonPath().getUUID("connectorId");
        run(connector);
        String stored = "SELECT version::text FROM connector.connector_cursor WHERE place IS %s NULL AND connector_id = '" + connector + "'";
        execSql(ds, "UPDATE connector.connector_cursor SET place = NULL WHERE connector_id = '" + connector + "'");
        String version = text(stored.formatted(""));

        applied(jdbc("test", null));

        assertThat(version).isNotNull().isEqualTo(text(stored.formatted("NOT")));
    }

    @Test
    void a_rest_endpoint_moved_to_another_path_asks_for_everything() {
        WireMockServer api = new WireMockServer(TestServers.onLoopback());
        api.start();
        try {
            // the source filters on `since`: past the old path's mark, the new one has nothing
            for (String path : new String[] {"/a", "/b"}) {
                api.stubFor(get(urlPathEqualTo(path)).willReturn(okJson("{\"items\":[{\"id\":\"" + path + "1\",\"u\":\"2026-06-01T00:00:00Z\"},"
                    + "{\"id\":\"" + path + "2\",\"u\":\"2026-11-01T00:00:00Z\"}]}")));
                api.stubFor(get(urlPathEqualTo(path)).withQueryParam("since", matching(".+"))
                    .willReturn(okJson("{\"items\":[]}")));
            }
            UUID connector = applied(rest(api.baseUrl(), "/a")).extract().jsonPath().getUUID("connectorId");
            run(connector);

            applied(rest(api.baseUrl(), "/b")).body("warnings.message", contains(startsWith("endpoint items: path changed")));
            run(connector);

            assertThat(text("SELECT count(*) FILTER (WHERE data->>'id' LIKE '/b%') || ' of ' || count(*) FROM ext." + table))
                .isEqualTo("2 of 4");
        } finally {
            api.stop();
        }
    }

    /** Only {@code response_path} changes: the other list of the same answer is older, and past the first one's mark there is none. */
    @Test
    void a_rest_endpoint_that_reads_another_list_of_the_answer_asks_for_everything() {
        WireMockServer api = new WireMockServer(TestServers.onLoopback());
        api.start();
        try {
            api.stubFor(get(urlPathEqualTo("/a")).willReturn(okJson("{\"items\":[{\"id\":\"now1\",\"u\":\"2026-11-01T00:00:00Z\"}],"
                + "\"archive\":[{\"id\":\"old1\",\"u\":\"2026-06-01T00:00:00Z\"},{\"id\":\"old2\",\"u\":\"2026-06-02T00:00:00Z\"}]}")));
            api.stubFor(get(urlPathEqualTo("/a")).withQueryParam("since", matching(".+"))
                .willReturn(okJson("{\"items\":[],\"archive\":[]}")));
            UUID connector = applied(rest(api.baseUrl(), "/a")).extract().jsonPath().getUUID("connectorId");
            run(connector);

            applied(rest(api.baseUrl(), "/a").replace("$.items", "$.archive"))
                .body("warnings.message", contains(startsWith("endpoint items: pagination.response_path changed")));
            run(connector);

            api.verify(0, getRequestedFor(urlPathEqualTo("/a")).withQueryParam("since", matching(".+")));
            assertThat(text("SELECT string_agg(data->>'id', ',' ORDER BY data->>'id') FROM ext." + table)).isEqualTo("now1,old1,old2");
            run(connector);
            api.verify(1, getRequestedFor(urlPathEqualTo("/a")).withQueryParam("since", matching(".+")));
        } finally {
            api.stop();
        }
    }

    private void source(String schema, int rows) throws Exception {
        secrets.put(1L, "MOVED_DB_PW", "lumnik_app_dev_password", List.of("crm"));
        String name = schema + "_" + id;
        execSql(ds, "CREATE SCHEMA " + name);
        execSql(ds, "CREATE TABLE " + name + "." + table + " (k int PRIMARY KEY, name text, u timestamp)");
        // production's rows are older than the test database's: past its mark there is none
        execSql(ds, "INSERT INTO " + name + "." + table + " SELECT i, '" + schema + "' || i, timestamp '2026-"
            + (schema.equals("test") ? "11" : "06") + "-01' + i * interval '1 h' FROM generate_series(1, " + rows + ") i");
        execSql(ds, "GRANT USAGE ON SCHEMA " + name + " TO lumnik_app");
        execSql(ds, "GRANT SELECT ON " + name + "." + table + " TO lumnik_app");
    }

    private String jdbcFull(String schema) {
        return jdbc(schema, null).replace("mode: watermark, watermark_column: u", "mode: full");
    }

    private String jdbc(String schema, String target) {
        return """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata: { name: moved-%s, connector_type: jdbc-generic, scopes: [crm] }
            spec:
              connection: { url: "%s", user: lumnik_app, password_env: MOVED_DB_PW }
              source:
                tables:
                  - { name: %s, schema: %s%s, mode: watermark, watermark_column: u, pk_columns: [k] }
            """.formatted(id, ds.getConfiguration().connectionPoolConfiguration().connectionFactoryConfiguration().jdbcUrl(),
            table, schema + "_" + id, target == null ? "" : ", target: " + target);
    }

    private String rest(String baseUrl, String path) {
        return """
            apiVersion: connectors.lumnik.io/v1
            kind: Connector
            metadata: { name: moved-rest-%s, connector_type: rest-generic, scopes: [crm] }
            spec:
              base_url: %s
              auth: { kind: none }
              endpoints:
                - id: items
                  method: GET
                  path: %s
                  pagination: { kind: none, response_path: $.items }
                  incremental: { mode: watermark, param: since, watermark_path: $.u }
                  target: { kind: hybrid, table: ext.%s, unique_key: $.id }
            """.formatted(id, baseUrl, path, table);
    }

    private ValidatableResponse applied(String manifest) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(manifest).post("/api/platform/connectors/apply").then().statusCode(200);
    }

    private void run(UUID connector) {
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
    }

    private String readByTheLastRun(UUID connector) {
        return text("SELECT records_in::text FROM connector.connector_run WHERE connector_id = '" + connector
            + "' ORDER BY started_at DESC LIMIT 1");
    }

    private String text(String sql) {
        return Jdbc.queryOne(ds, "SourceMovedIT.text", sql, _ -> { }, rs -> rs.getString(1)).orElse(null);
    }
}
