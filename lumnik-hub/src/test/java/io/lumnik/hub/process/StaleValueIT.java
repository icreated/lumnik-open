package io.lumnik.hub.process;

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
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2419: a reading past its declared validity is read as unknown, never by its last value. A basin keeps its band while
 * its free chlorine is too old to attest it; when a fresh reading comes back, the move is judged from that band — so a
 * basin that drifted into the unsafe condition while its probe was silent decides on its return, and one that was
 * already inside does not decide again. The Process reads no clock: only rows changing evaluate it, at the hub's time.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class StaleValueIT {

    private static final long T = 1L;
    private static final String TYPE = "decision.sv-low";

    private static final String ENTITY = """
        kind: Entity
        name: SvBasin
        match: [basin]
        scopes: [sv]
        columns:
          free_chlorine: { unit: mg/L, observed_at: seen, valid_for: "{valid_hours}h" }
        sources:
          - table: t_sv_reading
            map: { basin: basin, free_chlorine: free_chlorine, seen: seen, valid_hours: valid_hours,
                   chlorine_min: chlorine_min }
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: sv-low }
        spec:
          scope: sv
          on: { event: data.row.changed, table: connector.v_svbasin }
          when: [ "free_chlorine<{chlorine_min}" ]
          emit: { type: decision.sv-low, key: basin, message: "{basin}: {free_chlorine} mg/L since {seen}" }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RowBaseline baseline;
    @Inject ProcessConsumer consumer;

    private final ObjectMapper json = new ObjectMapper();
    private Instant now = Instant.parse("2026-12-09T07:00:00Z");
    private int version;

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
        exec("CREATE TABLE connector.t_sv_reading (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
            + "basin text, free_chlorine numeric, seen timestamptz, valid_hours integer, chlorine_min numeric)");
        exec("ALTER TABLE connector.t_sv_reading ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON connector.t_sv_reading"
            + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON connector.t_sv_reading TO lumnik_app, lumnik_readonly");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
            + "VALUES (1, 'sv-reading', 'connector', 't_sv_reading', '{}'::jsonb)");
        // both fresh at 07:00: A outside (0.9 above 0.6), D inside (0.4 below 0.6)
        exec("INSERT INTO connector.t_sv_reading (tenant_id, _row_hash, basin, free_chlorine, seen, valid_hours, "
            + "chlorine_min) VALUES (1, 'h-a-0', 'BAS-A', 0.9, '2026-12-09T06:40:00Z', 12, 0.6), "
            + "(1, 'h-d-0', 'BAS-D', 0.4, '2026-12-09T06:40:00Z', 12, 0.6)");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply").then().statusCode(200);
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
            + "'sv-low', '" + PROCESS.replace("'", "''") + "', 'sv', 'connector.v_svbasin', '" + TYPE + "')");
        RowWatchFixture.baselining(adminDs, T, "sv-low");
        baseline.runFor(Jdbc.queryOne(adminDs, "StaleValueIT.process", "SELECT id FROM core.process_manifest WHERE "
            + "tenant_id = 1 AND name = 'sv-low'", ps -> {}, rs -> rs.getObject(1, UUID.class)).orElseThrow());
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name = 'sv-low'");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-sv' OR event_type = '" + TYPE + "'");
        exec("DELETE FROM connector.entity_manifest WHERE name = 'svbasin'");   // shared: never left over dropped relations
        exec("DROP VIEW IF EXISTS connector.v_svbasin");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id = 'sv-reading'");
        TestTables.dropHeld(adminDs, "connector", "t_sv_reading");
    }

    /** The platform serves {@code basin}'s reading anew, at the hub's {@code at}: the row changes, its event is read. */
    private void reading(String basin, String at, String value, String seen) {
        now = Instant.parse(at);
        String hash = "h-" + basin + "-" + ++version;
        exec("UPDATE connector.t_sv_reading SET free_chlorine = " + value + ", seen = '" + seen + "', _row_hash = '" + hash
            + "' WHERE basin = '" + basin + "'");
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
            + "created_at) VALUES (1, 'data.row.changed', 'it-sv', 'connector.t_sv_reading', '" + hash + "', "
            + "'{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private List<String> decided() {
        return Jdbc.query(adminDs, "StaleValueIT.decided", "SELECT payload::text FROM core.event_outbox WHERE "
            + "tenant_id = 1 AND event_type = ? ORDER BY id", ps -> ps.setString(1, TYPE), rs -> {
                try {
                    return json.readTree(rs.getString(1)).path("message").asText();
                } catch (Exception e) { throw new RuntimeException(e); }
            });
    }

    @Test
    void aBasinThatDriftedInWhileItsProbeWasSilentDecidesWhenAFreshReadingComesBack() {
        // 20:00: the platform still serves A's 06:40 reading, now 0.3 — past its 12 hours: not judged by it
        reading("BAS-A", "2026-12-09T20:00:00Z", "0.3", "2026-12-09T06:40:00Z");
        assertThat(decided()).as("a stale value decides nothing: A keeps outside").isEmpty();

        // 21:00: a fresh reading, still 0.3: A enters from outside
        reading("BAS-A", "2026-12-09T21:00:00Z", "0.3", "2026-12-09T20:55:00Z");
        assertThat(decided()).containsExactly("BAS-A: 0.3 mg/L since 2026-12-09T20:55:00Z");
    }

    @Test
    void aBasinAlreadyInsideStaysSilentThroughItsSilenceAndItsReturn() {
        reading("BAS-D", "2026-12-09T20:00:00Z", "0.9", "2026-12-09T06:40:00Z");
        assertThat(decided()).as("a stale 0.9 is not « back above »: D keeps inside").isEmpty();

        reading("BAS-D", "2026-12-09T21:00:00Z", "0.4", "2026-12-09T20:55:00Z");
        assertThat(decided()).as("fresh and still inside: nothing new").isEmpty();

        // leaving on a fresh reading re-arms; entering again decides
        reading("BAS-D", "2026-12-09T22:00:00Z", "0.9", "2026-12-09T21:55:00Z");
        reading("BAS-D", "2026-12-09T23:00:00Z", "0.4", "2026-12-09T22:55:00Z");
        assertThat(decided()).containsExactly("BAS-D: 0.4 mg/L since 2026-12-09T22:55:00Z");
    }
}
