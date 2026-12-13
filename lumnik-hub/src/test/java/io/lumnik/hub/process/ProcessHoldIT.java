package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.RowWatchFixture;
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
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2435: a Process with {@code spec.hold} decides once its {@code when} has held continuously for the duration — here
 * the room occupied and its CO₂ above its maximum for its own {@code hold_minutes}. A room entering decides only once
 * the minutes are spent, when its row changes or when the clock passes; a short excursion owes nothing; an unknown
 * value starts the count again. The clock is the test's.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ProcessHoldIT {

    private static final long T = 1L;
    private static final String TABLE = "connector.t_hd_room";
    private static final String TYPE = "decision.hd-degraded";

    private static final String HELD = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: hd-degraded }
        spec:
          scope: hd
          on: { event: data.row.changed, table: connector.t_hd_room }
          hold: "{hold_minutes}m"
          when: [ occupied=true, "co2_ppm>{co2_max}" ]
          emit: { type: decision.hd-degraded, key: room, message: "{room}: above {co2_max} since {held_since}" }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RowBaseline baseline;
    @Inject ProcessConsumer consumer;
    @Inject ProcessClockSweep sweep;

    private final ObjectMapper json = new ObjectMapper();
    private Instant now = Instant.parse("2026-12-09T09:00:00Z");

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
        exec("CREATE TABLE " + TABLE + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
           + "room text, occupied text, co2_ppm numeric, co2_max numeric DEFAULT 1000, hold_minutes integer DEFAULT 30)");
        exec("ALTER TABLE " + TABLE + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON " + TABLE
           + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON " + TABLE + " TO lumnik_app, lumnik_readonly");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
           + "VALUES (1, 'hd-room', 'connector', 't_hd_room', '{}'::jsonb)");
        // R-3 is already above its maximum when the Process is applied: the starting point, never decided
        for (String[] r : new String[][] {{"R-1", "800"}, {"R-2", "800"}, {"R-3", "1200"}, {"R-4", "800"}})
            exec("INSERT INTO " + TABLE + " (tenant_id, _row_hash, room, occupied, co2_ppm) VALUES (1, 'h-" + r[0] + "', '"
               + r[0] + "', 'true', " + r[1] + ")");
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name = 'hd-degraded'");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-hd' OR event_type = '" + TYPE + "'");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id = 'hd-room'");
        exec("DROP TABLE IF EXISTS " + TABLE);
    }

    /** The Process stored as an apply stores it, then its silent starting point read at the clock's instant. */
    private UUID applied() {
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
           + "'hd-degraded', '" + HELD.replace("'", "''") + "', 'hd', '" + TABLE + "', '" + TYPE + "')");
        RowWatchFixture.baselining(adminDs, T, "hd-degraded");
        UUID id = Jdbc.queryOne(adminDs, "ProcessHoldIT.process", "SELECT id FROM core.process_manifest WHERE tenant_id = 1 "
            + "AND name = 'hd-degraded'", ps -> {}, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        baseline.runFor(id);
        return id;
    }

    /** At {@code at}, a new reading of {@code room} lands: what an ingestion run does. */
    private void reading(String at, String room, String co2) {
        now = Instant.parse("2026-12-09T" + at + ":00Z");
        String hash = "h-" + room + "-" + at;
        exec("UPDATE " + TABLE + " SET co2_ppm = " + co2 + ", _row_hash = '" + hash + "' WHERE room = '" + room + "'");
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
           + "created_at) VALUES (1, 'data.row.changed', 'it-hd', '" + TABLE + "', '" + hash + "', "
           + "'{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
        sweptByHand(adminDs, "process", consumer::tick);
    }

    /** Time passes to {@code at}: the sweep starts its run, the run reads every row. */
    private void passes(String at, UUID id) {
        now = Instant.parse("2026-12-09T" + at + ":00Z");
        sweep.sweepFor(id);
        baseline.runFor(id);
    }

    private List<JsonNode> decided() {
        return Jdbc.query(adminDs, "ProcessHoldIT.decided", "SELECT payload::text FROM core.event_outbox WHERE "
            + "tenant_id = 1 AND event_type = ? ORDER BY id", ps -> ps.setString(1, TYPE), rs -> {
                try {
                    return json.readTree(rs.getString(1));
                } catch (Exception e) { throw new RuntimeException(e); }
            });
    }

    private List<String> decidedRooms() {
        return decided().stream().map(d -> d.path("entity_key").asText()).toList();
    }

    @Test
    void aRoomDecidesOnceItsMinutesAreSpentAndSaysSinceWhen() {
        UUID id = applied();
        reading("09:10", "R-1", "1020");
        assertThat(decidedRooms()).as("entering starts the count").isEmpty();

        passes("09:39", id);
        assertThat(decidedRooms()).as("29 minutes: not yet").isEmpty();

        passes("09:41", id);
        assertThat(decidedRooms()).containsExactly("R-1");
        assertThat(decided().get(0).path("message").asText()).isEqualTo("R-1: above 1000 since 2026-12-09T09:10:00Z");

        reading("09:50", "R-1", "1100");
        passes("10:30", id);
        assertThat(decidedRooms()).as("inside after the decision: silence; R-3, the starting point, never").containsExactly("R-1");
    }

    @Test
    void aShortExcursionOwesNothing() {
        UUID id = applied();
        reading("09:30", "R-2", "1040");
        reading("09:45", "R-2", "900");
        passes("10:05", id);
        reading("10:10", "R-2", "1010");
        passes("10:35", id);

        assertThat(decidedRooms()).as("15 minutes, then 25 minutes from zero").isEmpty();
    }

    @Test
    void anUnknownValueStartsTheCountAgain() {
        UUID id = applied();
        reading("09:10", "R-4", "1100");
        reading("09:20", "R-4", "NULL");
        reading("09:25", "R-4", "1100");
        passes("09:50", id);
        assertThat(decidedRooms()).as("25 minutes since the value came back").isEmpty();

        passes("09:56", id);
        assertThat(decidedRooms()).containsExactly("R-4");
    }

    @Test
    void aRowChangeDecidesTooOnceTheMinutesAreSpent() {
        applied();
        reading("09:10", "R-1", "1020");
        reading("09:45", "R-1", "1030");

        assertThat(decidedRooms()).as("no clock pass: the reading of 09:45 finds 35 minutes held").containsExactly("R-1");
    }

    /**
     * The review of #2445: a duration of zero or less in its column cannot be counted, as {@code hold: 0m} is refused —
     * it breaks the hold as an empty column does, never decides at once; a valid duration counts again from the next
     * reading.
     */
    @Test
    void aDurationOfZeroOrLessNeverDecidesAndAValidOneCountsAgain() {
        exec("UPDATE " + TABLE + " SET hold_minutes = 0 WHERE room = 'R-1'");
        exec("UPDATE " + TABLE + " SET hold_minutes = -1 WHERE room = 'R-2'");
        UUID id = applied();
        reading("09:10", "R-1", "1020");
        reading("09:10", "R-2", "1020");
        passes("09:11", id);
        reading("09:12", "R-1", "1030");
        reading("09:12", "R-2", "1030");
        passes("10:30", id);
        assertThat(decidedRooms()).as("0 and -1 minutes: never held").isEmpty();

        exec("UPDATE " + TABLE + " SET hold_minutes = 30 WHERE room IN ('R-1', 'R-2')");
        reading("10:40", "R-1", "1040");
        passes("11:11", id);
        assertThat(decidedRooms()).as("R-2 read again only by the clock, at 11:11: holding since then").containsExactly("R-1");
        assertThat(decided().get(0).path("message").asText()).isEqualTo("R-1: above 1000 since 2026-12-09T10:40:00Z");
    }

    /** The review of #2435: a Process that only holds gives the clock nothing to move while no subject holds. */
    @Test
    void theClockStartsNoRunWhileNoSubjectHolds() {
        UUID id = applied();
        now = Instant.parse("2026-12-09T09:30:00Z");
        sweep.sweepFor(id);
        assertThat(cause(id)).as("nothing holding: no run").isNotEqualTo(ProcessClockSweep.CAUSE);

        reading("09:31", "R-1", "1020");
        now = Instant.parse("2026-12-09T09:32:00Z");
        sweep.sweepFor(id);
        assertThat(cause(id)).as("R-1 holds: the clock reads the rows").isEqualTo(ProcessClockSweep.CAUSE);
        baseline.runFor(id);
    }

    /** What the watch's latest run was started for: only a new run writes it (a run may end before it is read). */
    private String cause(UUID id) {
        return Jdbc.queryOne(adminDs, "ProcessHoldIT.cause", "SELECT baseline_cause FROM core.process_row_watch WHERE "
            + "tenant_id = 1 AND process_id = ?", ps -> ps.setObject(1, id), rs -> rs.getString(1)).orElseThrow();
    }
}
