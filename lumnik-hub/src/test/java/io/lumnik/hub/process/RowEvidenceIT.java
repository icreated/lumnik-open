package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;

/**
 * #2411: a decision on a row freezes what it decided on — each value it cites with the unit and the instant its
 * Entity's column declares, and the date of the data beneath the row, the oldest source's, with the source holding it.
 * The pool scenario's shape: readings from the platform, each basin's limits from the operator's configuration, each
 * table written by its own connector. The decision is the clock's (#2409), so time is moved, never waited for.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RowEvidenceIT {

    private static final long T = 1L;

    private static final String ENTITY = """
        kind: Entity
        name: ReBasin
        match: [basin]
        scopes: [re]
        columns:
          free_chlorine: { unit: "{free_chlorine_unit}", observed_at: seen }
          free_chlorine_min: { unit: mg/L }
        sources:
          - table: t_re_reading
            map: { basin: basin, free_chlorine: free_chlorine, free_chlorine_unit: free_chlorine_unit, seen: seen }
        joins:
          - table: t_re_config
            from: basin
            to: basin
            map: { free_chlorine_min: free_chlorine_min, valid_hours: valid_hours }
        """;

    private static String process(String name, String on) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: %s }
            spec:
              scope: re
              on: { event: data.row.changed, table: %s }
              when: [ "seen<now-{valid_hours}h" ]
              emit: { type: decision.%s, key: basin, message: "{basin}: {free_chlorine} since {seen}",
                      fields: [free_chlorine_min] }
            """.formatted(name, on, name);
    }

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RowBaseline baseline;
    @Inject ProcessClockSweep sweep;

    private final ObjectMapper json = new ObjectMapper();
    private Instant now = Instant.parse("2026-12-09T07:00:00Z");

    private void exec(String sql) {
        execSql(adminDs, sql);
    }

    @BeforeEach
    void seed() {
        QuarkusMock.installMockForType(new ProcessClock() {
            @Override
            public Instant now() {
                return now;
            }
        }, ProcessClock.class);
        clean();
        table("t_re_reading", "basin text, free_chlorine numeric, free_chlorine_unit text, seen timestamptz, "
            + "valid_hours integer, free_chlorine_min numeric");
        table("t_re_config", "basin text, free_chlorine_min numeric, valid_hours integer");
        exec("INSERT INTO connector.t_re_reading (tenant_id, _row_hash, basin, free_chlorine, free_chlorine_unit, seen, "
            + "valid_hours, free_chlorine_min) VALUES (1, 'r-d', 'BAS-D', 0.90, 'mg/L', '2026-12-08T20:00:00Z', 12, 0.6)");
        exec("INSERT INTO connector.t_re_config (tenant_id, _row_hash, basin, free_chlorine_min, valid_hours) VALUES "
            + "(1, 'c-d', 'BAS-D', 0.6, 12)");
        // the platform's reads attest up to 07:00 today, the configuration's only up to a week ago: the oldest dates
        attested("t_re_reading", "re-platform", "2026-12-09T07:00:00Z");
        attested("t_re_config", "re-config", "2026-12-02T09:00:00Z");
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name IN ('re-entity', 're-table')");
        exec("DELETE FROM core.event_outbox WHERE event_type IN ('decision.re-entity', 'decision.re-table')");
        exec("DELETE FROM connector.connector_run WHERE connector_id IN (SELECT id FROM connector.connector "
            + "WHERE name IN ('re-platform', 're-config'))");
        exec("DELETE FROM connector.dynamic_table WHERE table_name IN ('t_re_reading', 't_re_config')");
        exec("DELETE FROM connector.connector WHERE name IN ('re-platform', 're-config')");
        exec("DELETE FROM connector.entity_manifest WHERE name = 'rebasin'");   // shared: never left over dropped relations
        exec("DROP VIEW IF EXISTS connector.v_rebasin");
        TestTables.dropHeld(adminDs, "connector", "t_re_reading", "t_re_config");
    }

    /** A dynamic table as a connector makes it: its id, its hash, RLS. */
    private void table(String table, String columns) {
        exec("CREATE TABLE connector." + table + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
            + columns + ")");
        exec("ALTER TABLE connector." + table + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON connector." + table
            + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON connector." + table + " TO lumnik_app, lumnik_readonly");
    }

    /** {@code table} written by its own connector, whose one completed run attests its source up to {@code coverage}. */
    private void attested(String table, String connector, String coverage) {
        UUID writer = UUID.randomUUID();
        exec("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, "
            + "skip_policy) VALUES ('" + writer + "', " + T + ", '" + connector + "', 'jdbc-generic', '{}'::jsonb, true, "
            + "ARRAY['re'], 'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
            + "connector_id) VALUES (" + T + ", 're:" + writer + "', 'connector', '" + table + "', '{}', '" + writer + "')");
        Instant at = Instant.parse(coverage);
        exec("INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, started_at, "
            + "ended_at, source_coverage_at) VALUES (" + T + ", '" + writer + "', 'Completed', 'Incremental', 'test', '"
            + at + "', '" + at.plusSeconds(60) + "', '" + at + "')");
    }

    /** The Process stored as an apply stores it, its silent starting point read; then time passes to 08:30. */
    private JsonNode decidedAt830(String name, String on) {
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, '"
            + name + "', '" + process(name, on).replace("'", "''") + "', 're', '" + on + "', 'decision." + name + "')");
        RowWatchFixture.baselining(adminDs, T, name);
        UUID id = Jdbc.queryOne(adminDs, "RowEvidenceIT.process", "SELECT id FROM core.process_manifest WHERE "
            + "tenant_id = 1 AND name = ?", ps -> ps.setString(1, name), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        baseline.runFor(id);
        now = Instant.parse("2026-12-09T08:30:00Z");   // D's reading of 20:00 yesterday is past its 12 hours
        sweep.sweepFor(id);
        baseline.runFor(id);
        List<JsonNode> decisions = Jdbc.query(adminDs, "RowEvidenceIT.decided", "SELECT payload::text FROM "
            + "core.event_outbox WHERE tenant_id = 1 AND event_type = ? ORDER BY id", ps -> ps.setString(1,
                "decision." + name), rs -> {
                try {
                    return json.readTree(rs.getString(1));
                } catch (Exception e) { throw new RuntimeException(e); }
            });
        assertThat(decisions).hasSize(1);
        return decisions.get(0).path("evidence").path("row");
    }

    private static JsonNode value(JsonNode evidence, String column) {
        for (JsonNode v : evidence.path("values")) if (column.equals(v.path("column").asText())) return v;
        throw new AssertionError("no value of " + column + " in " + evidence);
    }

    @Test
    void onAnEntityEachValueCarriesItsDeclaredUnitAndInstantAndTheOldestSourceDatesIt() {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply").then().statusCode(200);
        JsonNode evidence = decidedAt830("re-entity", "connector.v_rebasin");

        assertThat(evidence.path("values").findValuesAsText("column"))
            .as("the line's columns, then the message's, then the fields'")
            .containsExactly("seen", "valid_hours", "basin", "free_chlorine", "free_chlorine_min");
        JsonNode chlorine = value(evidence, "free_chlorine");
        assertThat(chlorine.path("value").decimalValue()).isEqualByComparingTo("0.9");
        assertThat(chlorine.path("unit").asText()).isEqualTo("mg/L");
        assertThat(chlorine.path("observed_at").asText()).isEqualTo("2026-12-08T20:00:00Z");
        assertThat(value(evidence, "free_chlorine_min").path("unit").asText()).as("a fixed unit").isEqualTo("mg/L");
        assertThat(value(evidence, "valid_hours").path("unit").isNull()).as("a column that declares none").isTrue();
        assertThat(evidence.path("as_of").asText()).as("the configuration's, the oldest")
            .isEqualTo("2026-12-02T09:00:00Z");
        assertThat(evidence.path("as_of_held_by").path("connector").asText()).isNotBlank();

        // the inbox door serves it as stored, and names the source holding the date
        long id = Jdbc.queryOne(adminDs, "RowEvidenceIT.id", "SELECT max(id) FROM core.event_outbox WHERE tenant_id = 1 "
            + "AND event_type = 'decision.re-entity'", ps -> {}, rs -> rs.getLong(1)).orElseThrow();
        given().header("X-Tenant-Id", "1").get("/api/inbox/" + id).then().statusCode(200)
            .body("evidence.row.as_of", is("2026-12-02T09:00:00Z"))
            .body("evidence.row.values.column", hasItem("free_chlorine"))
            .body("dataAsOfHeldBy.connector", is("re-config"));
    }

    @Test
    void onATableEachValueIsCitedWithNoUnitAndItsConnectorDatesIt() {
        JsonNode evidence = decidedAt830("re-table", "connector.t_re_reading");

        JsonNode chlorine = value(evidence, "free_chlorine");
        assertThat(chlorine.path("unit").isNull()).isTrue();
        assertThat(chlorine.path("observed_at").isNull()).isTrue();
        assertThat(evidence.path("as_of").asText()).isEqualTo("2026-12-09T07:00:00Z");
        assertThat(evidence.path("values")).isNotEmpty();
    }
}
