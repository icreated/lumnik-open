package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * #2439: exposure over an interval. Cold room CR-1's door stays open: the room climbs above 6 °C from 10:16 to 10:41.
 * Each lot is judged on the readings taken while it was inside, against its own product's maximum: a lot already
 * gone is owed a review, one put in after the excursion is not. A reading holds until the next one, at most 15
 * minutes; the latest until what its stream is known to cover (#2455), nothing while no run dates the readings.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntitySpanIT {

    private static final String ENTITY = """
        kind: Entity
        name: SpLot
        match: [lot]
        scopes: [sp]
        sources:
          - table: t_sp_lots
            map: { lot: lot, asset: asset, loaded_at: loaded_at, unloaded_at: unloaded_at, max_c: max_c,
                   tolerance_minutes: tolerance_minutes }
        joins:   # #2453: an Entity with joins is rebuilt at parse — its spans stay
          - table: t_sp_rooms
            from: asset
            to: room
            map: { label: room_label }
        spans:
          exposed:
            readings: t_sp_readings
            on: { asset: room }
            at: measured_at
            at_most: 15m
            from: loaded_at
            to: unloaded_at
            when: "temperature_c>{max_c}"
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: sp-exposed }
        spec:
          scope: sp
          on: { event: data.row.changed, table: connector.v_splot }
          when: [ "exposed_minutes>{tolerance_minutes}" ]
          emit:
            type: decision.sp-exposed
            key: lot
            message: "{lot}: {exposed_minutes} min above {max_c} C, {exposed_from} to {exposed_to}"
        """;

    /** CR-1's readings: above 6 °C from 10:16 until the 10:41 one; CR-2 stays cold. */
    private static final String[][] READINGS = {
        {"CR-1", "10:00", "3.6"}, {"CR-1", "10:05", "3.6"}, {"CR-1", "10:10", "3.8"}, {"CR-1", "10:16", "6.5"},
        {"CR-1", "10:21", "8.0"}, {"CR-1", "10:26", "9.5"}, {"CR-1", "10:31", "10.2"}, {"CR-1", "10:36", "9.0"},
        {"CR-1", "10:41", "5.0"}, {"CR-1", "10:46", "3.9"}, {"CR-1", "10:51", "3.6"}, {"CR-1", "10:56", "3.6"},
        {"CR-2", "10:20", "9.9"}};

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessConsumer consumer;
    @Inject LookupFanOut fanOut;
    @Inject MatchIndexes matchIndexes;
    @Inject SchemaCardStore cards;
    @Inject RowBaseline baseline;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject ProcessClockSweep sweep;

    private final ObjectMapper json = new ObjectMapper();
    private int hashes;

    private void exec(String sql) {
        execSql(adminDs, sql);
    }

    @BeforeEach
    void seed() {
        clean();
        table("t_sp_lots", "lot text, asset text, loaded_at timestamptz, unloaded_at timestamptz, max_c numeric, "
            + "tolerance_minutes numeric, note text, loaded_on date");
        table("t_sp_readings", "room text, measured_at timestamptz, temperature_c numeric, label text");
        table("t_sp_rooms", "room text, label text");
        exec("INSERT INTO connector.t_sp_rooms (tenant_id, _row_hash, room, label) VALUES (1, 'cr-1', 'CR-1', 'Chambre 1')");
        lot("L-101", "09:00", null, "6", "15");    // yoghurts, all along
        lot("L-102", "09:58", "10:18", "4", "0");  // minced meat, gone during the excursion
        lot("L-103", "09:00", null, "12", "120");  // apples
        lot("L-104", "10:48", null, "4", "0");     // minced meat, put in after it
        lot("L-105", "09:40", "10:05", "4", "0");  // minced meat, gone before it
        lot("L-106", "09:00", null, "NULL", "0");  // no maximum known: no span, not a gap
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name = 'sp-exposed'");
        exec("DELETE FROM connector.connector_run WHERE connector_id = '" + PLATFORM + "'");
        exec("DELETE FROM connector.connector WHERE id = '" + PLATFORM + "'");   // its endpoint and what it wrote with it
        exec("DELETE FROM core.process_fanout WHERE tenant_id = 1");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-sp' OR event_type = 'decision.sp-exposed'");
        exec("DELETE FROM connector.entity_manifest WHERE name IN ('splot', 'splottext')");   // shared
        for (String v : List.of("splot", "splottext")) exec("DROP VIEW IF EXISTS connector.v_" + v);
        exec("DELETE FROM connector.dynamic_table WHERE table_name IN ('t_sp_lots', 't_sp_readings', 't_sp_rooms')");
        TestTables.dropHeld(adminDs, "connector", "t_sp_lots", "t_sp_readings", "t_sp_rooms");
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

    private void lot(String lot, String in, String out, String max, String tolerance) {
        exec("INSERT INTO connector.t_sp_lots (tenant_id, _row_hash, lot, asset, loaded_at, unloaded_at, max_c, "
            + "tolerance_minutes) VALUES (1, 'l-" + lot + "', '" + lot + "', 'CR-1', " + at(in) + ", " + at(out) + ", " + max
            + ", " + tolerance + ")");
    }

    private static String at(String hhmm) {
        return hhmm == null ? "NULL" : "'2026-12-09T" + hhmm + ":00Z'";
    }

    /** A reading lands; its hash, the event's key. */
    private String reading(String room, String hhmm, String celsius) {
        String hash = "r-" + ++hashes;
        exec("INSERT INTO connector.t_sp_readings (tenant_id, _row_hash, room, measured_at, temperature_c) VALUES (1, '"
            + hash + "', '" + room + "', " + at(hhmm) + ", " + celsius + ")");
        return hash;
    }

    /** The connector that writes the readings (#2455), and its one endpoint. */
    private static final String PLATFORM = "0b2455aa-0000-4000-8000-000000000001";
    private static final String PLATFORM_READINGS = "0b2455aa-0000-4000-8000-000000000002";
    private static final String PLATFORM_LATE = "0b2455aa-0000-4000-8000-000000000003";

    /**
     * A run of the readings' connector ends at {@code hhmm}, having read the platform to then: what « data as of » dates
     * the readings by. It wrote no row: nothing raises an event.
     */
    private void attests(String hhmm) {
        exec("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
            + "VALUES ('" + PLATFORM + "', 1, 'sp-platform', 'rest-generic', '{}'::jsonb, true, ARRAY['sp'], 'Incremental', "
            + "'{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb) ON CONFLICT (id) DO NOTHING");
        exec("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('"
            + PLATFORM_READINGS + "', '" + PLATFORM + "', 1, 'readings', '/readings', '{}'::jsonb) ON CONFLICT (id) DO NOTHING");
        exec("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) VALUES (1, '"
            + PLATFORM_READINGS + "', 'connector', 't_sp_readings') ON CONFLICT DO NOTHING");
        exec("UPDATE connector.dynamic_table SET connector_id = '" + PLATFORM + "' WHERE tenant_id = 1 "
            + "AND table_name = 't_sp_readings'");
        exec("INSERT INTO connector.connector_run (tenant_id, connector_id, endpoint_id, status, sync_mode, triggered_by, "
            + "started_at, ended_at, source_coverage_at) VALUES (1, '" + PLATFORM + "', '" + PLATFORM_READINGS
            + "', 'Completed', 'Incremental', 'test', " + at(hhmm) + ", " + at(hhmm) + ", " + at(hhmm) + ")");
    }

    /** A second endpoint of the readings' connector writes them, and no run of it attests anything yet. */
    private void aSecondStreamNoRunDates() {
        exec("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('"
            + PLATFORM_LATE + "', '" + PLATFORM + "', 1, 'late', '/late', '{}'::jsonb)");
        exec("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) VALUES (1, '"
            + PLATFORM_LATE + "', 'connector', 't_sp_readings')");
    }

    /** {@link #lotRow} as a reader of tenant 1 reads it: the read-only role, the tenant on the connection. */
    private List<String> lotRowOfTheTenant(String lot) throws SQLException {
        try (Connection c = readonlyDs.getConnection()) {
            c.setAutoCommit(false);
            try {
                TenantRlsScope.applyToOwnTransaction(c, 1L);
                return Jdbc.queryOne(c, "EntitySpanIT.tenantView", LOT_ROW, ps -> ps.setString(1, lot), EntitySpanIT::row)
                    .orElseThrow();
            } finally {
                c.rollback();
            }
        }
    }

    private void apply(String yaml, int status) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then().log().ifValidationFails()
            .statusCode(status);
    }

    /** What the view shows of {@code lot}: the minutes in the condition, the first and last reading, the gap. */
    private List<String> lotRow(String lot) {
        return Jdbc.queryOne(adminDs, "EntitySpanIT.view", LOT_ROW, ps -> ps.setString(1, lot), EntitySpanIT::row)
            .orElseThrow();
    }

    private static final String LOT_ROW = "SELECT exposed_minutes::text, "
        + "to_char(exposed_from AT TIME ZONE 'UTC', 'HH24:MI'), to_char(exposed_to AT TIME ZONE 'UTC', 'HH24:MI'), "
        + "exposed_gap_minutes::text FROM connector.v_splot WHERE lot = ?";

    private static List<String> row(ResultSet rs) throws SQLException {
        List<String> read = new ArrayList<>();
        for (int i = 1; i <= 4; i++) read.add(rs.getString(i));
        return read;
    }

    /**
     * #2455: the latest reading holds as far as its stream is known to cover — the readings' « data as of » for the
     * reader's tenant, at most its at_most — and no further. A read with no tenant (a background one) dates nothing: it
     * holds nothing, as before.
     */
    @Test
    void theLatestReadingHoldsAsFarAsItsStreamAttests() throws SQLException {
        for (int i = 0; i < 4; i++) reading(READINGS[i][0], READINGS[i][1], READINGS[i][2]);   // up to 10:16, 6.5 °C
        apply(ENTITY, 200);
        assertThat(lotRowOfTheTenant("L-102")).as("no run dates the readings: the 10:16 one holds nothing yet")
            .containsExactly("0", null, null, "4");

        attests("10:20");
        assertThat(lotRowOfTheTenant("L-102")).as("read to 10:20: the 10:16 reading held until the lot left, 10:18")
            .containsExactly("2", "10:16", "10:16", "2");
        assertThat(lotRowOfTheTenant("L-101")).as("still inside: 10:16 to 10:20, what the stream covers")
            .containsExactly("4", "10:16", "10:16", "60");
        assertThat(lotRowOfTheTenant("L-104")).as("put in at 10:48: nothing observed while inside yet")
            .containsExactly(null, null, null, null);
        assertThat(lotRow("L-102")).as("a read naming no tenant dates nothing").containsExactly("0", null, null, "4");

        attests("10:40");
        assertThat(lotRowOfTheTenant("L-101")).as("read to 10:40: the 10:16 reading holds its 15 minutes, no more")
            .containsExactly("15", "10:16", "10:16", "60");
    }

    /**
     * #2455: no reading holds past its stream's date — not even one a newer reading follows, and a reading newer than
     * the date holds nothing: nobody attests what came after it. A stream that attests nothing leaves the readings
     * undated: the oldest stream holds the date, as « data as of » does.
     */
    @Test
    void aReadingNewerThanTheDateHoldsNothingAndAnUndatedStreamDatesNothing() throws SQLException {
        for (int i = 0; i < 5; i++) reading(READINGS[i][0], READINGS[i][1], READINGS[i][2]);   // up to 10:21, 8.0 °C
        apply(ENTITY, 200);
        attests("10:20");
        assertThat(lotRowOfTheTenant("L-101")).as("dated 10:20: 10:16 holds until 10:20, not until the 10:21 reading; "
            + "10:21 holds nothing, and the interval is read to 10:20").containsExactly("4", "10:16", "10:16", "60");

        exec("DELETE FROM connector.t_sp_readings WHERE measured_at > '2026-12-09T10:16:00Z'");
        assertThat(lotRowOfTheTenant("L-102")).as("dated 10:20: the 10:16 reading held until 10:18")
            .containsExactly("2", "10:16", "10:16", "2");
        aSecondStreamNoRunDates();
        assertThat(lotRowOfTheTenant("L-102")).as("a stream attests nothing: no date, the 10:16 reading holds nothing")
            .containsExactly("0", null, null, "4");
    }

    /**
     * #2455's acceptance: a run that ends with no new row moves the readings' date, and the lots on them are judged
     * again at the next pass — L-102 decided when the poll that read past its exit ends, not one reading later.
     */
    @Test
    void aRunWithNoNewRowDecidesAtTheNextPass() throws Exception {
        apply(ENTITY, 200);
        List<SchemaCard.Column> cols = new ArrayList<>();
        for (String c : List.of("lot", "max_c", "tolerance_minutes"))
            cols.add(new SchemaCard.Column(c, c.equals("lot") ? "text" : "numeric", c));
        cards.save(1L, "registry", new SchemaCard("sp", List.of(new SchemaCard.Table("connector.v_splot", "SpLot", cols))));
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(PROCESS)
            .post("/api/processes/apply").then().log().ifValidationFails().statusCode(200);
        RowWatchSettling.ensureReverse(matchIndexes, "connector.v_splot");
        UUID process = Jdbc.queryOne(adminDs, "EntitySpanIT.process", "SELECT id FROM core.process_manifest WHERE "
            + "tenant_id = 1 AND name = 'sp-exposed'", ps -> {}, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        baseline.runAll();

        for (int i = 0; i < 4; i++) event(reading(READINGS[i][0], READINGS[i][1], READINGS[i][2]));
        sweep.sweepFor(process);
        baseline.runFor(process);
        assertThat(decided()).as("up to 10:16, which holds nothing yet: nothing").isEmpty();

        attests("10:20");   // the poll ends: no new row, no event
        sweptByHand(adminDs, "process", consumer::tick);
        assertThat(decided()).as("no event: the consumer has nothing to judge").isEmpty();
        sweep.sweepFor(process);
        baseline.runFor(process);
        assertThat(decided()).as("the next pass judges the lots again").containsExactly(
            "L-102: 2 min above 4 C, 2026-12-09T10:16:00Z to 2026-12-09T10:16:00Z");
    }

    @Test
    void eachLotIsJudgedOnTheReadingsWhileItWasInside() {
        for (String[] r : READINGS) reading(r[0], r[1], r[2]);
        apply(ENTITY, 200);
        assertThat(lotRow("L-101")).as("10:16 to 10:41 above 6 °C; nothing before 10:00 read")
            .containsExactly("25", "10:16", "10:36", "60");
        assertThat(lotRow("L-102")).as("gone at 10:18: two minutes of the 10:16 reading")
            .containsExactly("2", "10:16", "10:16", "2");
        assertThat(lotRow("L-103")).as("never above 12 °C").containsExactly("0", null, null, "60");
        assertThat(lotRow("L-104")).as("put in after it").containsExactly("0", null, null, "0");
        assertThat(lotRow("L-105")).as("gone before it").containsExactly("0", null, null, "20");
        assertThat(lotRow("L-106")).as("no maximum: unknown, not a gap").containsExactly(null, null, null, null);
    }

    /**
     * The review of #2450: a lot still inside that no reading has seen yet is unknown, not innocent. L-104 came in at
     * 10:48; until a reading after 10:48 lands, nothing was observed while it was inside.
     */
    @Test
    void aLotNoReadingHasSeenYetIsUnknown() {
        for (int i = 0; i < 9; i++) reading(READINGS[i][0], READINGS[i][1], READINGS[i][2]);   // up to 10:41
        apply(ENTITY, 200);
        assertThat(lotRow("L-104")).as("the latest reading, 10:41, is before 10:48").containsExactly(null, null, null, null);
        reading("CR-1", "10:46", "3.9");
        assertThat(lotRow("L-104")).as("10:46 still is").containsExactly(null, null, null, null);
        reading("CR-1", "10:51", "3.6");
        assertThat(lotRow("L-104")).as("10:46 held 10:48 to 10:51, below 4 °C").containsExactly("0", null, null, "0");
        exec("DELETE FROM connector.t_sp_readings");
        assertThat(lotRow("L-104")).as("no reading at all").containsExactly(null, null, null, null);
        assertThat(lotRow("L-102")).as("a closed interval no reading covers: sure of nothing, all a gap")
            .containsExactly("0", null, null, "20");
    }

    @Test
    void aGapIsNeverInTheCondition() {
        reading("CR-1", "10:00", "9.0");
        reading("CR-1", "10:40", "9.0");   // 40 minutes later: the first holds 15 of them
        reading("CR-1", "10:45", "NULL");  // a reading without a value: known to be taken, not what it read
        reading("CR-1", "10:50", "9.0");
        apply(ENTITY, 200);
        assertThat(lotRow("L-101")).as("10:00-10:15, 10:40-10:45: the gap and the empty reading count apart")
            .containsExactly("20", "10:00", "10:40", "90");
    }

    @Test
    void aProcessDecidesForExactlyTheLotsExposedBeyondTheirTolerance() throws Exception {
        apply(ENTITY, 200);
        List<SchemaCard.Column> cols = new ArrayList<>();
        // the card as discovery writes it: the row's columns; the span's, computed, the apply door adds (#2453)
        for (String c : List.of("lot", "max_c", "tolerance_minutes"))
            cols.add(new SchemaCard.Column(c, c.equals("lot") ? "text" : "numeric", c));
        cards.save(1L, "registry", new SchemaCard("sp", List.of(new SchemaCard.Table("connector.v_splot", "SpLot", cols))));
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(PROCESS)
            .post("/api/processes/apply").then().log().ifValidationFails().statusCode(200);
        RowWatchSettling.ensureReverse(matchIndexes, "connector.v_splot");
        baseline.runAll();   // no reading yet: every lot starts at zero
        assertThat(readingsIndexUsed()).as("the readings of a lot are read by the index the hub keeps for it").isTrue();

        for (String[] r : READINGS) event(reading(r[0], r[1], r[2]));
        assertThat(decided()).containsExactlyInAnyOrder(
            "L-102: 2 min above 4 C, 2026-12-09T10:16:00Z to 2026-12-09T10:16:00Z",
            "L-101: 20 min above 6 C, 2026-12-09T10:16:00Z to 2026-12-09T10:31:00Z");
    }

    /** A Process on the lots is refused when a new reading could never reach it: its table is no connector's. */
    @Test
    void aProcessIsRefusedWhenItsReadingsCannotFire() {
        apply(ENTITY, 200);
        cards.save(1L, "registry", new SchemaCard("sp", List.of(new SchemaCard.Table("connector.v_splot", "SpLot",
            List.of(new SchemaCard.Column("lot", "text", "lot"), new SchemaCard.Column("exposed_minutes", "numeric", "m"),
                new SchemaCard.Column("tolerance_minutes", "numeric", "t"))))));
        exec("DELETE FROM connector.dynamic_table WHERE table_name = 't_sp_readings'");
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(PROCESS.replace("message: \"{lot}: {exposed_minutes} min above {max_c} C, {exposed_from} to {exposed_to}\"",
                "message: \"{lot}\""))
            .post("/api/processes/apply").then().statusCode(400)
            .body("error", containsString("spans exposed over connector.t_sp_readings, which cannot fire"));
    }

    /** Whether reading one lot of the view finds its room's readings by the index, by their room (the plan says). */
    private boolean readingsIndexUsed() {
        return Jdbc.transaction(adminDs, "EntitySpanIT.plan", c -> {
            Jdbc.update(c, "EntitySpanIT.noseq", "SET LOCAL enable_seqscan = off", ps -> {});
            return String.join("\n", Jdbc.query(c, "EntitySpanIT.explain", "EXPLAIN SELECT exposed_minutes FROM "
                + "connector.v_splot WHERE lot = 'L-101'", ps -> {}, rs -> rs.getString(1)));
        }).matches("(?s).*Index[^\n]*t_sp_readings_mx.*\n\\s*Index Cond: [^\n]*room.*");   // the key reaches it
    }

    /** The review of #2439: a span counts minutes between two instants; a date is a day. */
    @Test
    void aDateIsRefusedAsAnInstant() {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY.replace("SpLot", "SpLotText")
                .replace("tolerance_minutes: tolerance_minutes }", "tolerance_minutes: tolerance_minutes, loaded_on: loaded_on }")
                .replace("from: loaded_at", "from: loaded_on"))
            .post("/api/entities/apply").then().statusCode(400)
            .body(containsString("spans.exposed: loaded_on is a date, not an instant of the row — a span counts minutes "
                + "between two timestamps"));
    }

    @Test
    void aReadingIsComparedAsANumber() {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY.replace("SpLot", "SpLotText").replace("temperature_c>", "label>"))
            .post("/api/entities/apply").then().statusCode(400)
            .body(containsString("spans.exposed.when: label is a text column of t_sp_readings — a reading is compared "
                + "as a number"));
    }

    private void event(String hash) throws Exception {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
            + "created_at) VALUES (1, 'data.row.changed', 'it-sp', 'connector.t_sp_readings', '" + hash + "', "
            + "'{\"op\":\"insert\"}'::jsonb, NOW(), NOW())");
        sweptByHand(adminDs, "process", consumer::tick);
        fanOut.drain(500);   // a reading reaches the lots of its room through the fan-out
    }

    private List<String> decided() {
        return Jdbc.query(adminDs, "EntitySpanIT.decided", "SELECT payload::text FROM core.event_outbox WHERE "
            + "tenant_id = 1 AND event_type = 'decision.sp-exposed' ORDER BY id", ps -> {}, rs -> {
                try {
                    return json.readTree(rs.getString(1)).path("message").asText();
                } catch (Exception e) { throw new RuntimeException(e); }
            });
    }
}
