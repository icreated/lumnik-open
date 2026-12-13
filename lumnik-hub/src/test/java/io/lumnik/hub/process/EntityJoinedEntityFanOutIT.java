package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2438: a Process may watch an Entity that joins ANOTHER Entity's view. A lot joins its cold room's view (the room's
 * latest temperature); a reading of the room, a row of a table the room's Entity fuses, re-evaluates the lots in that
 * room — through the same durable fan-out as a change in a lookup table (#1834), driven here page by page.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityJoinedEntityFanOutIT {

    private static final String TYPE = "decision.jv-hot";
    private static final String LOT_VIEW = "connector.v_jvlot";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject LookupFanOut fanOut;
    @Inject ProcessConsumer consumer;
    @Inject MatchIndexes matchIndexes;
    @Inject SchemaCardStore cards;
    @Inject RowBaseline baseline;

    private static final String ASSET = """
        kind: Entity
        name: JvAsset
        match: [asset]
        scopes: [jv]
        sources:
          - table: t_jv_assets
            map: { asset: asset, label: label, temperature: temperature }
        """;

    private static final String LOT = """
        kind: Entity
        name: JvLot
        match: [lot]
        scopes: [jv]
        sources:
          - table: t_jv_lots
            map: { lot: lot, asset: asset }
        joins:
          - table: v_jvasset
            from: asset
            to: asset
            map: { temperature: temperature }
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: jv-hot }
        spec:
          scope: jv
          on: { event: data.row.changed, table: connector.v_jvlot }
          when: [ "temperature>6" ]
          emit: { type: decision.jv-hot, message: "{lot} is in a room at {temperature}", key: lot }
        """;

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private long scalar(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static void applyEntity(String yaml) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(yaml).post("/api/entities/apply").then().statusCode(200);
    }

    /** Nothing of this class is left listening: another class counts its tenant's work rows and decisions. */
    @AfterEach
    void clean() {
        exec("DELETE FROM core.process_manifest WHERE name IN ('jv-hot', 'jv-label', 'jv-pair')");   // and their work
        exec("DELETE FROM core.event_outbox WHERE source = 'it-jv' OR event_type LIKE 'decision.jv-%'");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id IN ('jv-assets', 'jv-lots', 'jv-links')");
        exec("DROP VIEW IF EXISTS connector.\"v_jvpairlot\"");
        exec("DROP VIEW IF EXISTS connector.\"v_jvpair\"");
        exec("DROP VIEW IF EXISTS connector.\"v_jvlabellot\"");
        exec("DROP VIEW IF EXISTS connector.\"v_jvlot\"");
        exec("DROP VIEW IF EXISTS connector.\"v_jvasset\"");
        exec("DROP TABLE IF EXISTS connector.t_jv_lots");
        exec("DROP TABLE IF EXISTS connector.t_jv_assets");
        exec("DROP TABLE IF EXISTS connector.t_jv_links");
        cards.delete(1L, "jv");
        exec("DELETE FROM connector.entity_manifest WHERE lower(name) IN ('jvasset', 'jvlot', 'jvlabellot', 'jvpair', "
           + "'jvpairlot')");
    }

    @BeforeEach
    void seed() {
        clean();
        exec("CREATE TABLE connector.t_jv_assets (tenant_id bigint NOT NULL, _row_hash text, asset text, label text, temperature numeric)");
        exec("CREATE TABLE connector.t_jv_lots (tenant_id bigint NOT NULL, _row_hash text, lot text, asset text)");
        exec("CREATE TABLE connector.t_jv_links (tenant_id bigint NOT NULL, _row_hash text, room_a text, room_b text, state text)");
        // tenant 1: two rooms, three lots in CR-1, one in TR-7; tenant 2 has a CR-1 of its own, with a lot in it
        exec("INSERT INTO connector.t_jv_assets VALUES (1, 'a1', 'CR-1', 'Room 1', 3.5), (1, 'a2', 'TR-7', 'Truck 7', 4.0),"
           + "(2, 'b1', 'CR-1', 'Room 1', 3.5)");
        exec("INSERT INTO connector.t_jv_lots VALUES (1, 'l1', 'L-1', 'CR-1'), (1, 'l2', 'L-2', 'CR-1'),"
           + "(1, 'l3', 'L-3', 'CR-1'), (1, 'l4', 'L-4', 'TR-7'), (2, 'm1', 'M-1', 'CR-1')");
        // one link row names two rooms: the pair Entity lists the table twice, once per room
        exec("INSERT INTO connector.t_jv_links VALUES (1, 'k1', 'CR-1', 'TR-7', 'closed')");
        for (String t : new String[] {"t_jv_assets", "t_jv_lots", "t_jv_links"}) {
            exec("ALTER TABLE connector." + t + " ENABLE ROW LEVEL SECURITY");
            exec("CREATE POLICY tenant_isolation ON connector." + t
                + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
            exec("GRANT SELECT ON connector." + t + " TO lumnik_app, lumnik_readonly");
            for (int tenant : new int[] {1, 2}) {
                exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
                   + "VALUES (" + tenant + ", '" + t.replace("t_", "").replace('_', '-') + "', 'connector', '" + t + "', '{}'::jsonb)");
            }
        }
        applyEntity(ASSET);
        applyEntity(LOT);
        // the scope's card, as discovery writes it: the lot views a Process may be declared on
        List<SchemaCard.Column> cols = List.of(new SchemaCard.Column("lot", "text", "Lot"),
            new SchemaCard.Column("temperature", "numeric", "Temperature"));
        cards.save(1L, "registry", new SchemaCard("jv", List.of(new SchemaCard.Table(LOT_VIEW, "JvLot", cols),
            new SchemaCard.Table("connector.v_jvlabellot", "JvLabelLot", cols),
            new SchemaCard.Table("connector.v_jvpairlot", "JvPairLot", List.of(new SchemaCard.Column("lot", "text", "Lot"),
                new SchemaCard.Column("state", "text", "State"))))));
    }

    /** The Process as tenant 1 applies it, through the door. */
    private void applyProcess() {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(PROCESS)
            .post("/api/processes/apply").then().statusCode(200);
        RowWatchSettling.ensureReverse(matchIndexes, LOT_VIEW);
        baseline.runAll();   // every lot starts outside: the rooms are cold
    }

    /** A new reading of {@code asset}'s room, as its connector would land it. */
    private void reading(int tenant, String asset, String temperature, String newHash) {
        exec("UPDATE connector.t_jv_assets SET temperature = " + temperature + ", _row_hash = '" + newHash
           + "' WHERE tenant_id = " + tenant + " AND asset = '" + asset + "'");
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) "
           + "VALUES (" + tenant + ", 'data.row.changed', 'it-jv', 'connector.t_jv_assets', '" + newHash + "', "
           + "'{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
    }

    private List<String> decidedKeys(int tenant) {
        List<String> out = new ArrayList<>();
        try (Connection c = adminDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT entity_key FROM core.event_outbox WHERE tenant_id = ? AND event_type = ? ORDER BY entity_key, id")) {
            ps.setInt(1, tenant);
            ps.setString(2, TYPE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (Exception e) { throw new RuntimeException(e); }
        return out;
    }

    /** The scenario of #2438: the room warms up; every lot in it is re-evaluated, none in the truck, none of tenant 2. */
    @Test
    void aReadingOfTheRoomReEvaluatesTheLotsInIt() {
        applyProcess();
        reading(1, "CR-1", "9.5", "a1-v2");
        sweptByHand(adminDs, "process", consumer::tick);

        assertThat(scalar("SELECT count(*) FROM core.process_fanout WHERE tenant_id = 1"))
            .as("the consumer queues the fan-out and moves on").isEqualTo(1);
        fanOut.drain(500);

        assertThat(decidedKeys(1)).containsExactly("L-1", "L-2", "L-3");
        assertThat(decidedKeys(2)).as("tenant 2's CR-1 never moved").isEmpty();
    }

    /** A reading that keeps the room inside decides nothing more: one decision when a lot enters. */
    @Test
    void aSecondWarmReadingDecidesNothingMore() {
        applyProcess();
        reading(1, "CR-1", "9.5", "a1-v2");
        sweptByHand(adminDs, "process", consumer::tick);
        fanOut.drain(500);
        reading(1, "CR-1", "10.2", "a1-v3");
        sweptByHand(adminDs, "process", consumer::tick);
        fanOut.drain(500);

        assertThat(decidedKeys(1)).containsExactly("L-1", "L-2", "L-3");
    }

    /** A join of another Entity's view by a column that is not that Entity's match key reaches no row it could name. */
    @Test
    void aJoinOnAnotherColumnThanTheJoinedMatchKeyIsRefused() {
        applyEntity("""
            kind: Entity
            name: JvLabelLot
            match: [lot]
            scopes: [jv]
            sources:
              - table: t_jv_lots
                map: { lot: lot, asset: room_label }
            joins:
              - table: v_jvasset
                from: room_label
                to: label
                map: { temperature: temperature }
            """);
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(PROCESS.replace("jv-hot", "jv-label").replace("v_jvlot", "v_jvlabellot"))
            .post("/api/processes/apply").then().statusCode(400)
            .body("error", equalTo("spec.on.table 'connector.v_jvlabellot' joins connector.v_jvasset by label, which is not "
                + "the match key of Entity JvAsset (asset): a change of JvAsset would not name the rows it reaches — "
                + "join it by asset"));
    }

    /**
     * Tenant 1's card of the scope, once it lists {@code view}. An Entity applied from the hub's tenant rebuilds another
     * tenant's card after the request, from what the hub serves: that rebuild replaces the card {@link #seed} wrote, and
     * one still running when the next Entity is applied may land after the next one's. Waited for after each apply, the
     * card the Process apply reads is the last one.
     */
    private void cardLists(String view) {
        await().atMost(30, SECONDS).until(() -> cards.load(1L, "jv")
            .map(card -> card.tables().stream().anyMatch(t -> t.name().equals(view))).orElse(false));
    }

    /** A Process as tenant 1 applies it, settled: its reverse index built, its baseline taken. */
    private void applyProcess(String yaml, String view) {
        given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml").body(yaml)
            .post("/api/processes/apply").then().statusCode(200);
        RowWatchSettling.ensureReverse(matchIndexes, view);
        baseline.runAll();
    }

    private void event(String table, String hash) {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) "
           + "VALUES (1, 'data.row.changed', 'it-jv', 'connector." + table + "', '" + hash + "', "
           + "'{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
    }

    private List<String> decided(String type) {
        List<String> out = new ArrayList<>();
        try (Connection c = adminDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT entity_key FROM core.event_outbox WHERE tenant_id = 1 AND event_type = ? ORDER BY entity_key, id")) {
            ps.setString(1, type);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (Exception e) { throw new RuntimeException(e); }
        return out;
    }

    /**
     * The review of #2438: the joined Entity lists one table twice, one room per listing. One row of it reaches the
     * rooms of both listings: two work rows, one per listing, never one dropped as the other's duplicate.
     */
    @Test
    void aTableTheJoinedEntityListsTwiceReachesTheRoomsOfBothListings() {
        applyEntity("""
            kind: Entity
            name: JvPair
            match: [room]
            scopes: [jv]
            sources:
              - table: t_jv_links
                map: { room_a: room, state: state }
              - table: t_jv_links
                map: { room_b: room, state: state }
            """);
        cardLists("connector.v_jvpair");
        applyEntity("""
            kind: Entity
            name: JvPairLot
            match: [lot]
            scopes: [jv]
            sources:
              - table: t_jv_lots
                map: { lot: lot, asset: room }
            joins:
              - table: v_jvpair
                from: room
                to: room
                map: { state: state }
            """);
        cardLists("connector.v_jvpairlot");
        applyProcess(PROCESS.replace("jv-hot", "jv-pair").replace("v_jvlot", "v_jvpairlot")
            .replace("temperature>6", "state=open").replace("{temperature}", "{state}"), "connector.v_jvpairlot");
        exec("UPDATE connector.t_jv_links SET state = 'open', _row_hash = 'k1-v2' WHERE tenant_id = 1");
        event("t_jv_links", "k1-v2");
        sweptByHand(adminDs, "process", consumer::tick);
        fanOut.drain(500);

        assertThat(decided("decision.jv-pair")).containsExactly("L-1", "L-2", "L-3", "L-4");
    }
}
