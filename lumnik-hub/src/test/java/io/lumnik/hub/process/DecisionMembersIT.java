package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.TestTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

/**
 * #2426: a decision about a group names the members that put it there. Zone Z-14's coverage is no longer attested when
 * one of its detectors was not heard within its period; the decision lists each silent detector with its last
 * heartbeat, oldest first — read when it decides, as the tenant reads its detectors, and frozen in the decision.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class DecisionMembersIT {

    private static final String ZONE = """
        kind: Entity
        name: MbZone
        match: [zone]
        scopes: [mb]
        sources:
          - table: t_mb_zones
            map: { zone: zone, label: label, oldest_heartbeat: oldest_heartbeat, heartbeat_minutes: heartbeat_minutes,
                   commissioned_at: commissioned_at }
        """;

    private static final String DETECTOR = """
        kind: Entity
        name: MbDetector
        match: [detector]
        scopes: [mb]
        sources:
          - table: t_mb_detectors
            map: { detector: detector, zone: zone, last_heartbeat_at: last_heartbeat_at,
                   heartbeat_minutes: heartbeat_minutes, commissioned_at: commissioned_at }
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: mb-zone }
        spec:
          scope: mb
          on: { event: data.row.changed, table: connector.v_mbzone }
          when: [ "oldest_heartbeat<now-{heartbeat_minutes}m" ]
          emit:
            type: decision.mb-zone
            key: zone
            message: "Zone {zone} ({label}): coverage not attested"
            members:
              entity: MbDetector
              on: { zone: zone }
              when: [ "last_heartbeat_at<now-{heartbeat_minutes}m" ]
              fields: [detector, last_heartbeat_at]
              order: last_heartbeat_at
              limit: 5
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject SchemaCardStore cards;
    @Inject RowBaseline baseline;
    @Inject ProcessClockSweep sweep;

    private final ObjectMapper json = new ObjectMapper();
    private Instant now = Instant.parse("2026-12-12T06:00:00Z");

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
        table("t_mb_zones", "zone text, label text, oldest_heartbeat timestamptz, heartbeat_minutes numeric, "
            + "commissioned_at timestamptz");
        table("t_mb_detectors", "detector text, zone text, last_heartbeat_at timestamptz, heartbeat_minutes numeric, "
            + "commissioned_at timestamptz");
        exec("INSERT INTO connector.t_mb_zones (tenant_id, _row_hash, zone, label, oldest_heartbeat, heartbeat_minutes) "
            + "VALUES (1, 'z1', 'Z-14', 'Quai de chargement', '2026-12-12T05:50:00Z', 60)");
        exec("UPDATE connector.t_mb_zones SET commissioned_at = '2026-01-05T08:00:00Z'");
        detector(1, "D-141", "Z-14", "'2026-12-12T05:50:00Z'");   // silent at 07:30
        detector(1, "D-142", "Z-14", "'2026-12-12T07:20:00Z'");   // heard
        detector(1, "D-143", "Z-14", "'2026-12-12T06:10:00Z'");   // silent
        detector(1, "D-144", "Z-14", "NULL");                     // never heard: unknown, not listed
        detector(1, "D-151", "Z-15", "'2026-12-12T05:00:00Z'");   // another zone
        detector(2, "X-901", "Z-14", "'2026-12-12T05:00:00Z'");   // another tenant's Z-14
        // the batch commissioned with the zone: a key that is an instant (the review of #2426)
        exec("UPDATE connector.t_mb_detectors SET commissioned_at = '2026-01-05T08:00:00Z' WHERE detector IN ('D-141', "
            + "'D-142')");
        apply("/api/entities/apply", ZONE);
        apply("/api/entities/apply", DETECTOR);
        cards.save(1L, "registry", new SchemaCard("mb", List.of(
            new SchemaCard.Table("connector.v_mbzone", "MbZone", columns("zone", "label", "oldest_heartbeat",
                "heartbeat_minutes", "commissioned_at")),
            new SchemaCard.Table("connector.v_mbdetector", "MbDetector", columns("detector", "zone",
                "last_heartbeat_at", "heartbeat_minutes", "commissioned_at")))));
    }

    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name LIKE 'mb-%'");
        exec("DELETE FROM core.event_outbox WHERE event_type LIKE 'decision.mb-%'");
        exec("DELETE FROM connector.entity_manifest WHERE name IN ('mbzone', 'mbdetector')");   // shared
        for (String v : List.of("mbzone", "mbdetector")) exec("DROP VIEW IF EXISTS connector.v_" + v);
        exec("DELETE FROM connector.dynamic_table WHERE table_name IN ('t_mb_zones', 't_mb_detectors')");
        TestTables.dropHeld(adminDs, "connector", "t_mb_zones", "t_mb_detectors");
    }

    private static List<SchemaCard.Column> columns(String... names) {
        List<SchemaCard.Column> out = new ArrayList<>();
        for (String n : names)
            out.add(new SchemaCard.Column(n, n.endsWith("_at") || n.startsWith("oldest") ? "timestamptz"
                : n.endsWith("minutes") ? "numeric" : "text", n));
        return out;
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

    private void detector(int tenant, String detector, String zone, String last) {
        exec("INSERT INTO connector.t_mb_detectors (tenant_id, _row_hash, detector, zone, last_heartbeat_at, "
            + "heartbeat_minutes) VALUES (" + tenant + ", 'd-" + detector + "', '" + detector + "', '" + zone + "', " + last
            + ", 60)");
    }

    private void apply(String door, String yaml) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post(door).then().log().ifValidationFails().statusCode(200);
    }

    private ValidatableResponse applyProcess(String yaml) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(yaml)
            .post("/api/processes/apply").then().log().ifValidationFails();
    }

    private UUID processId() {
        return Jdbc.queryOne(adminDs, "DecisionMembersIT.id", "SELECT id FROM core.process_manifest WHERE tenant_id = 1 "
            + "AND name = 'mb-zone'", ps -> {}, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    private JsonNode members() throws Exception {
        String payload = Jdbc.queryOne(adminDs, "DecisionMembersIT.payload", "SELECT payload::text FROM core.event_outbox "
            + "WHERE tenant_id = 1 AND event_type = 'decision.mb-zone'", ps -> {}, rs -> rs.getString(1)).orElseThrow();
        return json.readTree(payload).path("evidence").path("members");
    }

    @Test
    void theDecisionNamesTheSilentDetectorsOfItsZoneOldestFirst() throws Exception {
        applyProcess(PROCESS).statusCode(200);
        UUID id = processId();
        baseline.runFor(id);   // 06:00: Z-14 attested

        now = Instant.parse("2026-12-12T07:30:00Z");
        sweep.sweepFor(id);
        baseline.runFor(id);

        JsonNode members = members();
        assertThat(members.path("entity").asText()).isEqualTo("MbDetector");
        assertThat(members.path("read").asInt()).as("Z-14's four detectors, this tenant's only").isEqualTo(4);
        assertThat(members.path("matched").asInt()).as("D-144 never heard: unknown, not silent").isEqualTo(2);
        assertThat(members.path("unknown").asInt()).as("D-144, said apart").isEqualTo(1);
        List<String> listed = new ArrayList<>();
        for (JsonNode member : members.path("listed")) {
            assertThat(member.get(0).path("column").asText()).isEqualTo("detector");
            assertThat(member.get(1).path("column").asText()).isEqualTo("last_heartbeat_at");
            listed.add(member.get(0).path("value").asText() + " " + member.get(1).path("value").asText());
        }
        assertThat(listed).containsExactly(
            "D-141 2026-12-12T05:50:00Z", "D-143 2026-12-12T06:10:00Z");
        assertThat(members.has("capped")).isFalse();
    }

    /** The review of #2426: a key that is an instant is compared as an instant, never as two texts. */
    @Test
    void anInstantKeyFindsItsMembers() throws Exception {
        applyProcess(PROCESS.replace("on: { zone: zone }", "on: { commissioned_at: commissioned_at }")).statusCode(200);
        UUID id = processId();
        baseline.runFor(id);
        now = Instant.parse("2026-12-12T07:30:00Z");
        sweep.sweepFor(id);
        baseline.runFor(id);
        JsonNode members = members();
        assertThat(members.path("read").asInt()).as("D-141 and D-142, commissioned with the zone").isEqualTo(2);
        assertThat(members.path("matched").asInt()).isEqualTo(1);
    }

    /** #2729: the zones stayed in the scope, their detectors left it: decided, and nothing of them is said there. */
    @Test
    void membersThatLeftTheScopeAreNotReadIntoItsDecision() throws Exception {
        applyProcess(PROCESS).statusCode(200);
        UUID id = processId();
        baseline.runFor(id);
        exec("UPDATE connector.entity_manifest SET scopes = '{finance}' WHERE lower(name) = 'mbdetector'");
        now = Instant.parse("2026-12-12T07:30:00Z");
        sweep.sweepFor(id);
        baseline.runFor(id);

        assertThat(members().has("unread")).isTrue();
        assertThat(members().toString()).doesNotContain("D-14");
    }

    /** The review of #2426: members that cannot be read never hold the decision back; it says they were not read. */
    @Test
    void aDecisionWhoseMembersCannotBeReadStillDecides() throws Exception {
        applyProcess(PROCESS).statusCode(200);
        UUID id = processId();
        baseline.runFor(id);
        exec("DROP VIEW connector.v_mbdetector");   // the members' Entity gone since the apply
        now = Instant.parse("2026-12-12T07:30:00Z");
        sweep.sweepFor(id);
        baseline.runFor(id);
        JsonNode members = members();
        assertThat(members.path("entity").asText()).isEqualTo("MbDetector");
        assertThat(members.path("unread").asText()).isEqualTo("the members' view could not be read when it decided");
        assertThat(members.has("listed")).isFalse();
    }

    @Test
    void membersAreRefusedByNameOfWhatTheyMiss() {
        applyProcess(PROCESS.replace("entity: MbDetector", "entity: MbSensor")).statusCode(400)
            .body("error", equalTo("spec.emit.members.entity: MbSensor has no view in the 'mb' scope "
                + "(connector.v_mbsensor) — apply it in that scope, or run discovery"));
        applyProcess(PROCESS.replace("fields: [detector, last_heartbeat_at]", "fields: [detector, battery]")).statusCode(400)
            .body("error", equalTo("spec.emit.members.fields names battery — not a column of connector.v_mbdetector"));
        applyProcess(PROCESS.replace("on: { zone: zone }", "on: { zone: site }")).statusCode(400)
            .body("error", equalTo("spec.emit.members.on pairs it with site — not a column of connector.v_mbzone"));
        applyProcess(PROCESS.replace("last_heartbeat_at<now", "last_seen<now")).statusCode(400)
            .body("error", startsWith("spec.emit.members: "));
    }
}
