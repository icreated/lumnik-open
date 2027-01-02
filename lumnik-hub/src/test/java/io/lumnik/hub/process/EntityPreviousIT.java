package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TenantReads;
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

import java.util.ArrayList;
import java.util.List;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * #2436: a rate of change. A compressor's telemetry, one packet every five minutes, keeps beside its latest reading the
 * one taken its register's {@code window_minutes} before it; the Entity's formulas compute how the pressure rose and
 * the flow fell, and a Process decides when both moved past the register's limits — when it happens, not once the
 * levels have drifted out of their bounds.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityPreviousIT {

    private static final String ENTITY = """
        kind: Entity
        name: PvPump
        match: [asset]
        scopes: [pv]
        sources:
          - table: t_pv_register
            map: { asset: asset, window_minutes: window_minutes, rise_bar: rise_bar, flow_drop: flow_drop }
          - table: t_pv_telemetry
            latest_by: observed_at
            previous: "{window_minutes}m"
            map: { asset: asset, pressure_bar: pressure_bar, flow_m3h: flow_m3h, observed_at: reading_observed_at }
        columns:
          pressure_bar: { unit: bar, observed_at: reading_observed_at }
          flow_m3h: { unit: "m3/h", observed_at: reading_observed_at }
          rise_bar: { unit: bar }
          flow_drop: { unit: "m3/h" }
        formulas:
          pressure_rise: { formula: "pressure_bar - pressure_bar_before", unit: bar }
          flow_fall: { formula: "flow_m3h_before - flow_m3h", unit: "m3/h" }
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: pv-clogging }
        spec:
          scope: pv
          on: { event: data.row.changed, table: connector.v_pvpump }
          when: [ "pressure_rise>={rise_bar}", "flow_fall>={flow_drop}" ]
          emit:
            type: decision.pv-clogging
            key: asset
            message: "{asset}: +{pressure_rise} bar, -{flow_fall} m3/h since {reading_observed_at_before}"
            fields: [pressure_bar, pressure_bar_before]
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
        table("t_pv_register", "asset text, window_minutes numeric, rise_bar numeric, flow_drop numeric, note text");
        table("t_pv_telemetry", "asset text, pressure_bar numeric, flow_m3h numeric, observed_at timestamptz, seq bigint");
        exec("INSERT INTO connector.t_pv_register (tenant_id, _row_hash, asset, window_minutes, rise_bar, flow_drop) VALUES "
            + "(1, 'r-1', 'C-2', 10, 0.5, 20), (1, 'r-2', 'C-3', 10, 0.5, 20), (1, 'r-3', 'C-4', NULL, 0.5, 20), (1, 'r-4', 'C-5', 0, 0.5, 20), "
            + "(1, 'r-5', 'C-6', 1e10, 0.5, 20), (1, 'r-6', 'C-7', 'NaN', 0.5, 20)");
        reading("C-2", "5.5", "152", "14:18");
        reading("C-2", "5.5", "151", "14:23");
        reading("C-2", "5.6", "150", "14:28");
        reading("C-3", "4.0", "90", "14:30");   // one reading: nothing before it
        reading("C-4", "4.0", "90", "14:20");
        reading("C-4", "4.4", "70", "14:30");   // no window: nothing before can be counted
        reading("C-5", "4.0", "90", "14:20");
        reading("C-5", "4.4", "70", "14:30");   // a window of zero: none either
        reading("C-6", "4.0", "90", "14:20");
        reading("C-6", "4.4", "70", "14:30");   // a window past any instant: none, and the view still reads
        reading("C-7", "4.4", "70", "14:30");
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name = 'pv-clogging'");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-pv' OR event_type = 'decision.pv-clogging'");
        exec("DELETE FROM connector.entity_manifest WHERE name IN ('pvpump', 'pvpumptext', 'pvpumpseq', 'pvpumplit', 'pvmixed', "
            + "'pvkpa')");   // shared
        for (String v : List.of("pvpump", "pvpumptext", "pvpumpseq", "pvpumplit", "pvmixed", "pvkpa"))
            exec("DROP VIEW IF EXISTS connector.v_" + v);
        exec("DELETE FROM connector.dynamic_table WHERE table_name IN ('t_pv_register', 't_pv_telemetry', 't_pv_plates', "
            + "'t_pv_gauges')");
        TestTables.dropHeld(adminDs, "connector", "t_pv_register", "t_pv_telemetry", "t_pv_plates", "t_pv_gauges");
    }

    /** A dynamic table as a connector makes it: its id, its hash, RLS, registered. */
    private void table(String table, String columns) {
        exec("CREATE TABLE connector." + table + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
            + columns + ")");
        exec("ALTER TABLE connector." + table + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON connector." + table
            + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON connector." + table + " TO lumnik_app, lumnik_readonly");
        RegisteredTables.register(adminDs, 1L, table);
    }

    /** A telemetry packet lands, observed at {@code hhmm}; its hash, the event's key. */
    private String reading(String asset, String bar, String flow, String hhmm) {
        String hash = "t-" + ++hashes;
        exec("INSERT INTO connector.t_pv_telemetry (tenant_id, _row_hash, asset, pressure_bar, flow_m3h, observed_at, seq) "
            + "VALUES (1, '" + hash + "', '" + asset + "', " + bar + ", " + flow + ", '2026-12-09T" + hhmm + ":00Z', "
            + hashes + ")");
        return hash;
    }

    private void apply(String yaml, int status) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then().log().ifValidationFails()
            .statusCode(status);
    }

    /** What the view shows of {@code asset}: the latest, the reading before it, and the change. */
    private List<String> pump(String asset) {
        return TenantReads.query(adminDs, 1, "EntityPreviousIT.view", "SELECT pressure_bar::text, pressure_bar_before::text, "
            + "flow_m3h_before::text, (reading_observed_at_before AT TIME ZONE 'UTC')::text, pressure_rise::text, flow_fall::text "
            + "FROM connector.v_pvpump WHERE asset = ?", ps -> ps.setString(1, asset), rs -> {
                List<String> read = new ArrayList<>();
                for (int i = 1; i <= 6; i++) read.add(rs.getString(i));
                return read;
            }).getFirst();
    }

    @Test
    void theViewShowsTheReadingAWindowBeforeTheLatestAndTheFormulasItsChange() {
        apply(ENTITY, 200);
        assertThat(pump("C-2")).as("14:28 against the latest at or before 14:18")
            .containsExactly("5.6", "5.5", "152", "2026-12-09 14:18:00", "0.1", "2");
        assertThat(pump("C-3")).as("one reading: unknown, not zero").containsExactly("4", null, null, null, null, null);
        assertThat(pump("C-4")).as("no window in the register: unknown").containsExactly("4.4", null, null, null, null, null);
        assertThat(pump("C-5")).as("a window of zero: unknown").containsExactly("4.4", null, null, null, null, null);
        assertThat(pump("C-6")).as("a window past any instant: unknown").containsExactly("4.4", null, null, null, null, null);
        assertThat(pump("C-7")).as("NaN: unknown").containsExactly("4.4", null, null, null, null, null);
        assertThat(TenantReads.query(adminDs, 1, "EntityPreviousIT.all", "SELECT count(*) FROM connector.v_pvpump", ps -> {},
            rs -> rs.getLong(1)).getFirst()).as("the whole view reads").isEqualTo(6);

        reading("C-2", "5.9", "140", "14:33");
        reading("C-2", "6.2", "128", "14:38");
        assertThat(pump("C-2")).containsExactly("6.2", "5.6", "150", "2026-12-09 14:28:00", "0.6", "22");
        reading("C-2", "5.0", "160", "14:26");   // late: before 14:28, landed after it — the 14:28 reading still stands
        assertThat(pump("C-2")).containsExactly("6.2", "5.6", "150", "2026-12-09 14:28:00", "0.6", "22");
    }

    @Test
    void aProcessDecidesWhenThePressureRoseWhileTheFlowFell() throws Exception {
        apply(ENTITY, 200);
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
            + "'pv-clogging', '" + PROCESS.replace("'", "''") + "', 'pv', 'connector.v_pvpump', 'decision.pv-clogging')");
        RowWatchFixture.observing(adminDs, 1L, "pv-clogging");

        event(reading("C-2", "5.9", "140", "14:33"));
        assertThat(decided()).as("+0.4 bar, -11 m3/h in 10 minutes: not yet").isEmpty();
        event(reading("C-2", "6.2", "128", "14:38"));
        assertThat(decided()).containsExactly("C-2: +0.6 bar, -22 m3/h since 2026-12-09T14:28:00Z");
        assertThat(cited()).as("both readings, each with its unit and the instant it was taken").containsSubsequence(
            "pressure_bar=6.2 bar at 2026-12-09T14:38:00Z", "pressure_bar_before=5.6 bar at 2026-12-09T14:28:00Z");
    }

    /** The decision's row values, each as {@code column=value unit at observed_at}. */
    private List<String> cited() throws Exception {
        String evidence = Jdbc.queryOne(adminDs, "EntityPreviousIT.evidence", "SELECT payload->'evidence'->'row' FROM "
            + "core.event_outbox WHERE tenant_id = 1 AND event_type = 'decision.pv-clogging'", ps -> {},
            rs -> rs.getString(1)).orElseThrow();
        List<String> cited = new ArrayList<>();
        for (var v : json.readTree(evidence).path("values"))
            cited.add(v.path("column").asText() + "=" + v.path("value").asText() + " " + v.path("unit").asText() + " at "
                + v.path("observed_at").asText());
        return cited;
    }

    /** The review of #2436: a key one source holds as text and another as a number is text in the view. */
    @Test
    void aKeyEachSourceTypesItsOwnWayIsComparedAsTheViewHoldsIt() {
        table("t_pv_plates", "plate text, window_minutes numeric");
        table("t_pv_gauges", "plate integer, pressure_bar numeric, observed_at timestamptz");
        exec("INSERT INTO connector.t_pv_plates (tenant_id, _row_hash, plate, window_minutes) VALUES (1, 'p-1', '7', 10)");
        exec("INSERT INTO connector.t_pv_gauges (tenant_id, _row_hash, plate, pressure_bar, observed_at) VALUES "
            + "(1, 'g-1', 7, 3.0, '2026-12-09T14:20:00Z'), (1, 'g-2', 7, 3.4, '2026-12-09T14:30:00Z')");
        apply("""
            kind: Entity
            name: PvMixed
            match: [plate]
            sources:
              - table: t_pv_plates
                map: { plate: plate, window_minutes: window_minutes }
              - table: t_pv_gauges
                latest_by: observed_at
                previous: "{window_minutes}m"
                map: { plate: plate, pressure_bar: pressure_bar, observed_at: gauge_observed_at }
            """, 200);
        assertThat(TenantReads.query(adminDs, 1, "EntityPreviousIT.mixed", "SELECT pressure_bar_before::text FROM "
            + "connector.v_pvmixed WHERE plate = '7'", ps -> {}, rs -> rs.getString(1))).containsExactly("3");
    }

    /** #2480: a reading before is read in the column's unit, as the latest is: the source writes kPa, the view holds bar. */
    @Test
    void aReadingBeforeIsConvertedAsTheLatestIs() {
        table("t_pv_plates", "plate text, window_minutes numeric");
        table("t_pv_gauges", "plate text, pressure_kpa numeric, observed_at timestamptz");
        exec("INSERT INTO connector.t_pv_plates (tenant_id, _row_hash, plate, window_minutes) VALUES (1, 'p-1', '7', 10)");
        exec("INSERT INTO connector.t_pv_gauges (tenant_id, _row_hash, plate, pressure_kpa, observed_at) VALUES "
            + "(1, 'g-1', '7', 300, '2026-12-09T14:20:00Z'), (1, 'g-2', '7', 340, '2026-12-09T14:30:00Z')");
        apply("""
            kind: Entity
            name: PvKpa
            match: [plate]
            columns:
              pressure_bar: { unit: bar }
            sources:
              - table: t_pv_plates
                map: { plate: plate, window_minutes: window_minutes }
              - table: t_pv_gauges
                latest_by: observed_at
                previous: "{window_minutes}m"
                map: { plate: plate, pressure_kpa: pressure_bar, observed_at: gauge_observed_at }
                units: { pressure_bar: kPa }
            """, 200);
        assertThat(TenantReads.query(adminDs, 1, "EntityPreviousIT.kpa", "SELECT pressure_bar::text || ' / ' || "
            + "pressure_bar_before::text FROM connector.v_pvkpa WHERE plate = '7'", ps -> {}, rs -> rs.getString(1))
            .getFirst()).as("340 kPa now, 300 kPa ten minutes before").isEqualTo("3.4 / 3");
    }

    @Test
    void aWrittenWindowIsEveryRowsOwn() {
        apply(ENTITY.replace("PvPump", "PvPumpLit").replace("\"{window_minutes}m\"", "10m"), 200);
        assertThat(TenantReads.query(adminDs, 1, "EntityPreviousIT.lit", "SELECT flow_m3h_before::text FROM connector.v_pvpumplit "
            + "WHERE asset = 'C-4'", ps -> {}, rs -> rs.getString(1)).getFirst()).as("14:30 against 14:20").isEqualTo("90");
    }

    @Test
    void theWindowCountsBackFromATimeAndIsReadFromANumber() {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY.replace("PvPump", "PvPumpText")
                .replace("flow_drop: flow_drop }", "flow_drop: flow_drop, note: note }")
                .replace("\"{window_minutes}m\"", "\"{note}m\""))
            .post("/api/entities/apply").then().statusCode(400)
            .body(containsString("source 't_pv_telemetry' keeps the reading '{note}m' before its latest: note is a text "
                + "column — name a number column"));
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY.replace("PvPump", "PvPumpSeq")
                .replace("latest_by: observed_at", "latest_by: seq")
                .replace("observed_at: reading_observed_at }", "observed_at: reading_observed_at, seq: seq }"))
            .post("/api/entities/apply").then().statusCode(400)
            .body(containsString("source 't_pv_telemetry' keeps the reading '{window_minutes}m' before its latest by "
                + "'seq', a number: a duration counts back from a date or a timestamp"));
    }

    private void event(String hash) throws Exception {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
            + "created_at) VALUES (1, 'data.row.changed', 'it-pv', 'connector.t_pv_telemetry', '" + hash + "', "
            + "'{\"op\":\"insert\"}'::jsonb, NOW(), NOW())");
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private List<String> decided() {
        return Jdbc.query(adminDs, "EntityPreviousIT.decided", "SELECT payload::text FROM core.event_outbox WHERE "
            + "tenant_id = 1 AND event_type = 'decision.pv-clogging' ORDER BY id", ps -> {}, rs -> {
                try {
                    return json.readTree(rs.getString(1)).path("message").asText();
                } catch (Exception e) { throw new RuntimeException(e); }
            });
    }
}
