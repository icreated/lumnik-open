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
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2409: a reading older than its declared validity enters a condition that reads the clock — with no source run at
 * all, time passing. One decision when it goes stale, silence while it stays so, re-armed by a fresh reading. Basins on
 * a dynamic table, each with its own validity in hours; then the scenario's shape, an Entity whose readings come from
 * one source and whose validity comes from the operator's configuration, joined. The clock is moved, never waited for.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ProcessClockIT {

    private static final long T = 1L;
    private static final String TABLE = "connector.t_ck_basin";
    private static final String TYPE = "decision.ck-stale";

    private static final String STALE = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: ck-stale }
        spec:
          scope: ck
          on: { event: data.row.changed, table: connector.t_ck_basin }
          when: [ "observed_at<now-{valid_hours}h" ]
          emit: { type: decision.ck-stale, key: basin, message: "{basin}: not attested since {observed_at}" }
        """;

    private static final String NO_CLOCK = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: ck-low }
        spec:
          scope: ck
          on: { event: data.row.changed, table: connector.t_ck_basin }
          when: [ "valid_hours<6" ]
          emit: { type: decision.ck-low, key: basin, message: "{basin}" }
        """;

    /** The scenario's table: a reading too old to be attested ranks above an unsafe one, never judged by its value. */
    private static final String BANDS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: ck-bands }
        spec:
          scope: ck
          on: { event: data.row.changed, table: connector.t_ck_basin }
          bands:
            - name: not-attested
              when: [ "observed_at<now-{valid_hours}h" ]
              message: "{basin}: not attested since {observed_at}"
            - name: unsafe
              when: [ "ph>{ph_max}" ]
              message: "{basin}: pH {ph} above {ph_max}"
          default: { name: ok }
          emit: { type: decision.ck-bands, key: basin }
        """;

    /** The pool scenario's shape: the readings from the platform, each basin's validity from the operator's configuration. */
    private static final String ENTITY = """
        kind: Entity
        name: CkBasin
        match: [basin]
        scopes: [ck]
        sources:
          - table: t_ck_reading
            map: { basin: basin, observed_at: observed_at }
        joins:
          - table: t_ck_config
            from: basin
            to: basin
            map: { valid_hours: valid_hours }
        """;

    private static final String ON_ENTITY = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: ck-entity }
        spec:
          scope: ck
          on: { event: data.row.changed, table: connector.v_ckbasin }
          when: [ "observed_at<now-{valid_hours}h" ]
          emit: { type: decision.ck-entity, key: basin, message: "{basin}: not attested since {observed_at}" }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RowBaseline baseline;
    @Inject ProcessConsumer consumer;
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
        exec("CREATE TABLE " + TABLE + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
           + "basin text, observed_at timestamptz, valid_hours integer, ph numeric, ph_max numeric DEFAULT 7.6)");
        exec("ALTER TABLE " + TABLE + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON " + TABLE
           + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON " + TABLE + " TO lumnik_app, lumnik_readonly");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
           + "VALUES (1, 'ck-basin', 'connector', 't_ck_basin', '{}'::jsonb)");
        // A fresh; D fresh until 2026-12-09T08:00Z; E stale before the Process exists
        row("BAS-A", "2026-12-09T06:40:00Z", 12);
        row("BAS-D", "2026-12-08T20:00:00Z", 12);
        row("BAS-E", "2026-12-07T00:00:00Z", 12);
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name IN ('ck-stale', 'ck-low', 'ck-bands', 'ck-entity')");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-ck' OR event_type IN ('" + TYPE + "', 'decision.ck-low', "
           + "'decision.ck-bands', 'decision.ck-entity')");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id IN ('ck-reading', 'ck-config')");
        exec("DELETE FROM connector.entity_manifest WHERE name = 'ckbasin'");   // shared: never left over dropped relations
        exec("DROP VIEW IF EXISTS connector.v_ckbasin");
        TestTables.dropHeld(adminDs, "connector", "t_ck_reading", "t_ck_config");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id = 'ck-basin'");
        TestTables.dropHeld(adminDs, "connector", "t_ck_basin");
    }

    private void row(String basin, String observedAt, int validHours) {
        exec("INSERT INTO " + TABLE + " (tenant_id, _row_hash, basin, observed_at, valid_hours) VALUES (1, 'h-" + basin
           + "', '" + basin + "', '" + observedAt + "', " + validHours + ")");
    }

    /** A dynamic table as a connector makes it: its id, its hash, RLS, registered. */
    private void dynamicTable(String table, String mapping, String columns) {
        exec("CREATE TABLE connector." + table + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
           + columns + ")");
        exec("ALTER TABLE connector." + table + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON connector." + table
           + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON connector." + table + " TO lumnik_app, lumnik_readonly");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
           + "VALUES (1, '" + mapping + "', 'connector', '" + table + "', '{}'::jsonb)");
    }

    /** The Process stored as an apply stores it, then its silent starting point read at the clock's instant. */
    private UUID applied(String name, String yaml) {
        return applied(name, yaml, TABLE);
    }

    private UUID applied(String name, String yaml, String on) {
        exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, '"
           + name + "', '" + yaml.replace("'", "''") + "', 'ck', '" + on + "', 'decision." + name + "')");
        RowWatchFixture.baselining(adminDs, T, name);
        UUID id = process(name);
        baseline.runFor(id);
        assertThat(phase(id)).isEqualTo("OBSERVING");
        return id;
    }

    /** A fresh reading of {@code basin} lands: what an ingestion run does. */
    private void reading(String basin, String observedAt) {
        String hash = "h-" + basin + "-" + observedAt;
        exec("UPDATE " + TABLE + " SET observed_at = '" + observedAt + "', _row_hash = '" + hash + "' WHERE basin = '"
           + basin + "'");
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, "
           + "created_at) VALUES (1, 'data.row.changed', 'it-ck', '" + TABLE + "', '" + hash + "', "
           + "'{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
        sweptByHand(adminDs, "process", consumer::tick);
    }

    /** Time passes to {@code at}: the sweep starts its run, the run reads every row. */
    private void passes(String at, UUID id) {
        now = Instant.parse(at);
        sweep.sweepFor(id);
        baseline.runFor(id);
    }

    private UUID process(String name) {
        return Jdbc.queryOne(adminDs, "ProcessClockIT.process", "SELECT id FROM core.process_manifest WHERE tenant_id = 1 "
            + "AND name = ?", ps -> ps.setString(1, name), rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private String phase(UUID id) {
        return Jdbc.transaction(adminDs, "ProcessClockIT.phase", c -> {
            return RowWatchStore.phases(c, T).get(id).phase().name();
        });
    }

    private List<String> decided(String type) {
        return Jdbc.query(adminDs, "ProcessClockIT.decided", "SELECT payload::text FROM core.event_outbox WHERE "
            + "tenant_id = 1 AND event_type = ? ORDER BY id", ps -> ps.setString(1, type), rs -> {
                try {
                    JsonNode d = json.readTree(rs.getString(1));
                    return d.path("entity_key").asText();
                } catch (Exception e) { throw new RuntimeException(e); }
            });
    }

    @Test
    void aReadingThatGoesStaleDecidesOnceWithNoSourceRun() {
        UUID id = applied("ck-stale", STALE);
        assertThat(decided(TYPE)).as("E, already stale, is the starting point").isEmpty();

        passes("2026-12-09T08:30:00Z", id);
        assertThat(decided(TYPE)).containsExactly("BAS-D");

        passes("2026-12-09T08:31:00Z", id);
        assertThat(decided(TYPE)).as("D stays stale: silent").containsExactly("BAS-D");
    }

    @Test
    void aFreshReadingReArmsAndTwoRowsGoingStaleInOneRunDecideEach() {
        UUID id = applied("ck-stale", STALE);
        passes("2026-12-09T08:30:00Z", id);
        assertThat(decided(TYPE)).containsExactly("BAS-D");

        reading("BAS-D", "2026-12-09T08:20:00Z");
        assertThat(decided(TYPE)).as("fresh again: outside, re-armed, nothing decided").containsExactly("BAS-D");

        // 21:00: A (06:40) and D (08:20) are both older than 12 hours; E never left
        passes("2026-12-09T21:00:00Z", id);
        assertThat(decided(TYPE)).containsExactly("BAS-D", "BAS-A", "BAS-D");
    }

    @Test
    void aStaleBandAboveAnUnsafeOneTakesTheSubjectWhateverItsLastValue() {
        exec("UPDATE " + TABLE + " SET ph = 7.8 WHERE basin = 'BAS-D'");   // unsafe while fresh: its starting point
        UUID id = applied("ck-bands", BANDS);

        passes("2026-12-09T08:30:00Z", id);
        List<JsonNode> decisions = Jdbc.query(adminDs, "ProcessClockIT.bands", "SELECT payload::text FROM "
            + "core.event_outbox WHERE tenant_id = 1 AND event_type = 'decision.ck-bands' ORDER BY id", ps -> {}, rs -> {
                try {
                    return json.readTree(rs.getString(1));
                } catch (Exception e) { throw new RuntimeException(e); }
            });
        assertThat(decisions).hasSize(1);
        JsonNode band = decisions.get(0).path("band");
        assertThat(decisions.get(0).path("entity_key").asText()).isEqualTo("BAS-D");
        assertThat(band.path("name").asText()).isEqualTo("not-attested");
        assertThat(band.path("from").asText()).isEqualTo("unsafe");
        assertThat(band.path("lines").findValuesAsText("line")).containsExactly("observed_at<now-{valid_hours}h");
        assertThat(band.path("lines").findValues("holds")).allMatch(JsonNode::booleanValue);
    }

    @Test
    void onAnEntityTheValidityJoinedFromTheConfigurationJudgesTheReading() {
        dynamicTable("t_ck_reading", "ck-reading", "basin text, observed_at timestamptz");
        dynamicTable("t_ck_config", "ck-config", "basin text, valid_hours integer");
        exec("INSERT INTO connector.t_ck_reading (tenant_id, _row_hash, basin, observed_at) VALUES "
           + "(1, 'r-a', 'BAS-A', '2026-12-09T06:40:00Z'), (1, 'r-d', 'BAS-D', '2026-12-08T20:00:00Z'), "
           + "(1, 'r-e', 'BAS-E', '2026-12-07T00:00:00Z')");
        // D's operator allows 12 hours; A's only 1
        exec("INSERT INTO connector.t_ck_config (tenant_id, _row_hash, basin, valid_hours) VALUES "
           + "(1, 'c-a', 'BAS-A', 1), (1, 'c-d', 'BAS-D', 12), (1, 'c-e', 'BAS-E', 12)");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply").then().statusCode(200);
        UUID id = applied("ck-entity", ON_ENTITY, "connector.v_ckbasin");
        assertThat(decided("decision.ck-entity")).as("E, already stale, is the starting point").isEmpty();

        // 07:50: A's reading (06:40) is past its own hour; D's 12 hours still hold
        passes("2026-12-09T07:50:00Z", id);
        assertThat(decided("decision.ck-entity")).containsExactly("BAS-A");

        passes("2026-12-09T08:30:00Z", id);
        assertThat(decided("decision.ck-entity")).containsExactly("BAS-A", "BAS-D");

        passes("2026-12-09T08:31:00Z", id);
        assertThat(decided("decision.ck-entity")).as("both stay stale: silent").containsExactly("BAS-A", "BAS-D");

        clean();
        assertThat(Jdbc.queryOne(adminDs, "ProcessClockIT.leftover", "SELECT count(*) FROM connector.entity_manifest "
            + "WHERE name = 'ckbasin'", ps -> {}, rs -> rs.getLong(1)).orElseThrow()).as("no manifest left behind").isZero();
    }

    @Test
    void aRunOfTheClockIsShownObservingAndAProcessWithoutTheClockIsNotSwept() {
        UUID stale = applied("ck-stale", STALE);
        UUID low = applied("ck-low", NO_CLOCK);
        now = Instant.parse("2026-12-09T08:30:00Z");
        sweep.sweepFor(stale);
        sweep.sweepFor(low);
        assertThat(phase(stale)).as("deciding as time passes, never a new starting point").isEqualTo("OBSERVING");
        Long runEvent = Jdbc.queryOne(adminDs, "ProcessClockIT.runEvent", "SELECT run_event FROM core.process_row_watch "
            + "WHERE process_id = ?", ps -> ps.setObject(1, stale), rs -> rs.getObject(1, Long.class)).orElse(null);
        assertThat(runEvent).isEqualTo(-Instant.parse("2026-12-09T08:30:00Z").getEpochSecond());
        Long none = Jdbc.queryOne(adminDs, "ProcessClockIT.runEvent", "SELECT run_event FROM core.process_row_watch "
            + "WHERE process_id = ?", ps -> ps.setObject(1, low), rs -> rs.getObject(1, Long.class)).orElse(null);
        assertThat(none).isNull();
        baseline.runFor(stale);
        assertThat(decided(TYPE)).containsExactly("BAS-D");
    }
}
