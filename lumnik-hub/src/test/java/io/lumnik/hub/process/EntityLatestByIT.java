package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * #2410: a stream of observations fused into one row per subject — per match key, the source's row of the greatest
 * {@code latest_by}, whatever order the rows landed in. A room's CO₂ readings and its occupancy events, each its own
 * table; a late, older reading never replaces a newer one, in the view nor for a Process on it.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityLatestByIT {

    private static final String ENTITY = """
        kind: Entity
        name: LbRoom
        match: [room]
        scopes: [lb]
        sources:
          - table: t_lb_co2
            latest_by: observed_at
            map: { room: room, co2_ppm: co2_ppm, observed_at: co2_observed_at }
          - table: t_lb_occupancy
            latest_by: observed_at
            map: { room: room, occupied: occupied, observed_at: occupancy_observed_at }
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: lb-high }
        spec:
          scope: lb
          on: { event: data.row.changed, table: connector.v_lbroom }
          when: [ "co2_ppm>900" ]
          emit: { type: decision.lb-high, key: room, message: "{room}: {co2_ppm} ppm at {co2_observed_at}" }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessConsumer consumer;

    private final ObjectMapper json = new ObjectMapper();
    private int hashes;

    private void exec(String sql) {
        execSql(adminDs, sql);
    }

    @BeforeEach
    void seed() {
        clean();
        // insert-only under the run that brought each row, as DynamicTableWriter keeps a table's history (#1185)
        table("t_lb_co2", "room text, co2_ppm numeric, observed_at timestamptz, _run_id uuid");
        table("t_lb_occupancy", "room text, occupied boolean, observed_at timestamptz, note text");
        co2("R-1", 800, "2026-12-09T09:00:00Z");
        co2("R-1", 950, "2026-12-09T09:05:00Z");
        co2("R-2", 600, "2026-12-09T09:04:00Z");
        exec("INSERT INTO connector.t_lb_occupancy (tenant_id, _row_hash, room, occupied, observed_at) VALUES "
            + "(1, 'o-1', 'R-1', true, '2026-12-09T08:58:00Z'), (1, 'o-2', 'R-1', false, '2026-12-09T08:30:00Z')");
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name = 'lb-high'");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-lb' OR event_type = 'decision.lb-high'");
        exec("DELETE FROM connector.entity_manifest WHERE name IN ('lbroom', 'lbroomtext')");   // shared
        exec("DROP VIEW IF EXISTS connector.v_lbroom");
        exec("DROP VIEW IF EXISTS connector.v_lbroomtext");
        exec("DELETE FROM connector.dynamic_table WHERE table_name IN ('t_lb_co2', 't_lb_occupancy')");
        TestTables.dropHeld(adminDs, "connector", "t_lb_co2", "t_lb_occupancy");
    }

    /** A dynamic table as a connector makes it: its id, its hash, RLS, registered. */
    private void table(String table, String columns) {
        exec("CREATE TABLE connector." + table + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
            + columns + ")");
        exec("ALTER TABLE connector." + table + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON connector." + table
            + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON connector." + table + " TO lumnik_app, lumnik_readonly");
        RegisteredTables.register(adminDs, 1L, table);   // its columns, typed, as a writer records them
    }

    /** The run bringing the next readings: a re-run brings only the lines it had not seen. */
    private String run = "00000000-0000-0000-0000-000000000001";

    /** A CO₂ reading lands, under the current run; its hash, the event's key. */
    private String co2(String room, int ppm, String observedAt) {
        String hash = "c-" + ++hashes;
        exec("INSERT INTO connector.t_lb_co2 (tenant_id, _row_hash, room, co2_ppm, observed_at, _run_id) VALUES (1, '"
            + hash + "', '" + room + "', " + ppm + ", '" + observedAt + "', '" + run + "')");
        return hash;
    }

    private void apply(String yaml, int status) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then().statusCode(status);
    }

    private Map<String, Object> room(String room) {
        // the admin role reads past RLS: tenant 1 holds every row here
        return Jdbc.queryOne(adminDs, "EntityLatestByIT.view", "SELECT co2_ppm::text, co2_observed_at::text, "
            + "occupied::text, _conflicts::text FROM connector.v_lbroom WHERE room = ?",
            ps -> ps.setString(1, room), rs -> {
                Map<String, Object> read = new HashMap<>();
                read.put("co2", rs.getString(1));
                read.put("seen", rs.getString(2));
                read.put("occupied", rs.getString(3));
                read.put("conflicts", rs.getString(4));
                return read;
            }).orElseThrow();
    }

    @Test
    void eachSourceGivesItsLatestRowByEventTimeAndALateOlderOneNeverReplacesIt() {
        apply(ENTITY, 200);
        assertThat(room("R-1")).containsEntry("co2", "950").containsEntry("occupied", "true")
            .as("one row of each source: nothing to disagree about").containsEntry("conflicts", "{}");
        assertThat(room("R-2")).containsEntry("co2", "600");

        run = "00000000-0000-0000-0000-000000000002";   // a re-run: the newest run of R-1 brings only the late line
        co2("R-1", 700, "2026-12-09T09:02:00Z");   // late: observed before the 09:05 reading, landed after it
        assertThat(room("R-1")).as("every run's readings are observations: the latest by event time wins")
            .containsEntry("co2", "950");
        co2("R-1", 1010, "2026-12-09T09:10:00Z");
        assertThat(room("R-1")).containsEntry("co2", "1010");
    }

    @Test
    void aProcessOnTheEntityIsNotMovedByALateReading() throws Exception {
        apply(ENTITY, 200);
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
            + "'lb-high', '" + PROCESS.replace("'", "''") + "', 'lb', 'connector.v_lbroom', 'decision.lb-high')");
        RowWatchFixture.observing(adminDs, 1L, "lb-high");

        event(co2("R-1", 700, "2026-12-09T09:02:00Z"));   // late and low: R-1's latest is still 950
        assertThat(decided()).containsExactly("R-1: 950 ppm at 2026-12-09T09:05:00Z");

        event(co2("R-1", 600, "2026-12-09T09:03:00Z"));   // later still, older still: R-1 stays inside, silent
        assertThat(decided()).hasSize(1);
    }

    /** #2789: readings of no room are no room's: they were one room of spaces, and a decision on it. */
    @Test
    void aReadingWhoseKeyIsOnlySpacesDecidesNothing() throws Exception {
        apply(ENTITY, 200);
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
            + "'lb-high', '" + PROCESS.replace("'", "''") + "', 'lb', 'connector.v_lbroom', 'decision.lb-high')");
        RowWatchFixture.observing(adminDs, 1L, "lb-high");

        event(co2("   ", 2000, "2026-12-09T09:10:00Z"));
        event(co2("", 2000, "2026-12-09T09:10:00Z"));
        assertThat(decided()).isEmpty();
        event(co2(" R-9 ", 2000, "2026-12-09T09:10:00Z"));
        assertThat(decided()).as("a room with spaces around it is one").hasSize(1);
    }

    @Test
    void aTextColumnIsRefusedAsAnEventTime() {
        String text = ENTITY.replace("LbRoom", "LbRoomText").replace("t_lb_occupancy\n    latest_by: observed_at",
            "t_lb_occupancy\n    latest_by: note").replace("observed_at: occupancy_observed_at }",
            "observed_at: occupancy_observed_at, note: note }");
        assertThat(text).contains("latest_by: note");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(text).post("/api/entities/apply").then().statusCode(400)
            .body(containsString("source 't_lb_occupancy' keeps its latest row by 'note', which is neither a date, a "
                + "timestamp nor a number"));
    }

    private void event(String hash) throws Exception {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
            + "created_at) VALUES (1, 'data.row.changed', 'it-lb', 'connector.t_lb_co2', '" + hash + "', "
            + "'{\"op\":\"insert\"}'::jsonb, NOW(), NOW())");
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private List<String> decided() {
        return Jdbc.query(adminDs, "EntityLatestByIT.decided", "SELECT payload::text FROM core.event_outbox WHERE "
            + "tenant_id = 1 AND event_type = 'decision.lb-high' ORDER BY id", ps -> {}, rs -> {
                try {
                    return json.readTree(rs.getString(1)).path("message").asText();
                } catch (Exception e) { throw new RuntimeException(e); }
            });
    }
}
