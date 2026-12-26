package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.ScopeMove;
import io.lumnik.hub.testsupport.TestTables;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.UUID;

/**
 * #1833: a Process on a {@code match:} Entity fires on a change in one of the Entity's source tables, and
 * is evaluated on the FUSED row — columns that no single source holds. The Entity view is
 * {@code security_invoker} and carries no {@code tenant_id}, so the fused row is read under the event's tenant
 * (RLS-enforced profile): another tenant's rows must never be fused into it.
 *
 * <p>Fixture: customers fused from an ERP table (the credit limit) and a CRM table (the segment). The rule
 * {@code credit_limit>100} AND {@code segment=GOLD} is true of no single table.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ProcessOnEntityIT {

    private static final String TYPE = "decision.poe-gold";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject ProcessConsumer consumer;
    @Inject RowBaseline baseline;

    private static final String ENTITY = """
        kind: Entity
        name: PoeCustomer
        match: [code]
        scopes: [poe]
        sources:
          - table: t_poe_erp
            map: { code: code, credit_limit: credit_limit }
          - table: t_poe_crm
            map: { customer: code, segment: segment }
        """;

    private static final String PROCESS = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata: { name: poe-gold }
        spec:
          scope: poe
          on: { event: data.row.changed, table: connector.v_poecustomer }
          when: [ "credit_limit>100", "segment=GOLD" ]
          emit: { type: decision.poe-gold, message: "{code} is GOLD over its limit", key: code }
        """;

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @BeforeEach
    void seed() throws Exception {
        exec("DELETE FROM core.process_manifest WHERE name = 'poe-gold'");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-poe' OR event_type = '" + TYPE + "'");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id IN ('poe-erp', 'poe-crm')");
        exec("DROP VIEW IF EXISTS connector.\"v_poecustomer\"");
        TestTables.dropHeld(adminDs, "connector", "t_poe_erp", "t_poe_crm");
        exec("CREATE TABLE connector.t_poe_erp (tenant_id bigint NOT NULL, _row_hash text, code text, credit_limit text)");
        exec("CREATE TABLE connector.t_poe_crm (tenant_id bigint NOT NULL, _row_hash text, customer text, segment text)");
        // No FORCE: the owner (admin, BYPASSRLS in production) reads every tenant's rows, as the consumer's own reads do;
        // lumnik_app and lumnik_readonly are not owners, so the policy binds them.
        exec("INSERT INTO connector.t_poe_erp VALUES "
           + "(1, 'e1-c1', 'C-1', '500'), (1, 'e1-c2', 'C-2', '500'), (1, 'e1-c3', 'C-3', '500'), (1, 'e1-null', NULL, '500'),"
           + "(1, 'e1-c9', 'C-9', '500'), (2, 'e2-c9', 'C-9', '500')");
        exec("INSERT INTO connector.t_poe_crm VALUES "
           + "(1, 'm1-c1', 'C-1', 'GOLD'), (1, 'm1-c2', 'C-2', 'SILVER'), (2, 'm2-c9', 'C-9', 'GOLD')");
        for (String t : new String[] {"t_poe_erp", "t_poe_crm"}) {
            exec("ALTER TABLE connector." + t + " ENABLE ROW LEVEL SECURITY");
            exec("CREATE POLICY tenant_isolation ON connector." + t
                + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
            exec("GRANT SELECT ON connector." + t + " TO lumnik_app, lumnik_readonly");
            for (int tenant : new int[] {1, 2}) {
                exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
                   + "VALUES (" + tenant + ", '" + t.replace("t_", "").replace('_', '-') + "', 'connector', '" + t + "', '{}'::jsonb)");
            }
        }
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply").then().statusCode(200);
        for (int tenant : new int[] {1, 2}) {
            exec("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES ("
               + tenant + ", 'poe-gold', '" + PROCESS.replace("'", "''") + "', 'poe', 'connector.v_poecustomer', '" + TYPE + "')");
            RowWatchFixture.observing(adminDs, tenant, "poe-gold");
        }
    }

    private void change(int tenant, String sourceTable, String hash) {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) "
           + "VALUES (" + tenant + ", 'data.row.changed', 'it-poe', 'connector." + sourceTable + "', '" + hash + "', "
           + "'{\"op\":\"insert\"}'::jsonb, NOW(), NOW())");
    }

    /** The consumer's cursor has swept every event inserted so far. */
    private void awaitSwept() {
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private record Decision(String entity, String entityKey, String message) {}

    private List<Decision> decisions(int tenant) {
        List<Decision> out = new ArrayList<>();
        try (Connection c = adminDs.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT entity, entity_key, payload::text FROM core.event_outbox "
                 + "WHERE tenant_id = ? AND event_type = ? ORDER BY id")) {
            ps.setInt(1, tenant);
            ps.setString(2, TYPE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonNode n = new ObjectMapper().readTree(rs.getString(3));
                    out.add(new Decision(rs.getString(1), rs.getString(2), n.get("message").asText()));
                }
            }
        } catch (Exception e) { throw new RuntimeException(e); }
        return out;
    }

    @Test
    void aSourceChangeIsEvaluatedOnTheFusedRow() {
        change(1, "t_poe_erp", "e1-c1");   // GOLD in the CRM, over the limit in the ERP: true of the fused row only
        change(1, "t_poe_erp", "e1-c2");   // SILVER
        change(1, "t_poe_erp", "e1-c3");   // no CRM row at all: no segment
        awaitSwept();

        assertThat(decisions(1)).containsExactly(
            new Decision("connector.v_poecustomer", "C-1", "C-1 is GOLD over its limit"));
    }

    @Test
    void aChangeInTheOtherSourceIsEvaluatedOnTheSameFusedRow() {
        change(1, "t_poe_crm", "m1-c1");
        awaitSwept();

        assertThat(decisions(1)).extracting(Decision::entityKey).containsExactly("C-1");
    }

    /** The view is security_invoker with no tenant_id: read as admin, tenant 2's CRM row would fuse in. */
    @Test
    void anotherTenantsRowWithTheSameKeyIsNeverFusedIn() {
        change(1, "t_poe_erp", "e1-c9");   // tenant 1 holds C-9 over its limit, with NO CRM row of its own
        change(2, "t_poe_erp", "e2-c9");   // control: tenant 2 holds the whole picture
        awaitSwept();

        assertThat(decisions(1)).as("tenant 1 must not see tenant 2's GOLD segment").isEmpty();
        assertThat(decisions(2)).extracting(Decision::entityKey).containsExactly("C-9");
    }

    @Test
    void aReplayDoesNotDuplicateTheDecision() {
        change(1, "t_poe_erp", "e1-c1");
        awaitSwept();
        assertThat(decisions(1)).hasSize(1);

        exec("UPDATE core.event_consumer SET last_xact_id = 0, last_event_id = 0 WHERE consumer_name = 'process'");
        awaitSwept();
        assertThat(decisions(1)).hasSize(1);
    }

    /** #2287: a decision is an entry — a new event for a fused row that stays inside decides nothing. */
    @Test
    void aNewEventThatKeepsTheRowInsideDecidesNothing() {
        change(1, "t_poe_erp", "e1-c1");
        awaitSwept();
        change(1, "t_poe_erp", "e1-c1");
        awaitSwept();

        assertThat(decisions(1)).extracting(Decision::entityKey).containsExactly("C-1");
    }

    @Test
    void aSourceRowWithoutAMatchKeyBelongsToNoFusedRow() {
        change(1, "t_poe_erp", "e1-null");
        change(1, "t_poe_erp", "e1-c1");   // the event after it is still served
        awaitSwept();

        assertThat(decisions(1)).extracting(Decision::entityKey).containsExactly("C-1");
    }

    /**
     * #2729: the Entity moved to another scope, its data with it. The Process stayed: a row landing after the move raised
     * a decision its first scope read. Back in the scope, the Process carries on, and what was not decided is met anew.
     */
    @Test
    void anEntityThatLeftTheProcesssScopeDecidesNothingThereUntilItIsBack() {
        String warned = given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY.replace("scopes: [poe]", "scopes: [finance]"))
            .post("/api/entities/apply").then().statusCode(200).extract().asString();
        assertThat(warned).as("the hub administrator's own tenant has no Process on it").doesNotContain("poe-gold");
        change(1, "t_poe_erp", "e1-c1");
        awaitSwept();
        assertThat(decisions(1)).isEmpty();

        String listed = given().headers(TestIdentity.tenantAndUser(1)).get("/api/processes")
            .then().statusCode(200).extract().asString();
        assertThat(listed).contains("suspended").contains("connector.v_poecustomer is not in the 'poe' scope");

        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY).post("/api/entities/apply").then().statusCode(200);
        baseline.runFor(Jdbc.queryOne(adminDs, "id", "SELECT id FROM core.process_manifest WHERE tenant_id = 1 "
            + "AND name = 'poe-gold'", _ -> {}, rs -> rs.getObject(1, UUID.class)).orElseThrow());
        exec("UPDATE connector.t_poe_crm SET segment = 'GOLD' WHERE _row_hash = 'm1-c2'");
        change(1, "t_poe_erp", "e1-c1");   // inside since the time away: its starting point
        change(1, "t_poe_crm", "m1-c2");   // enters now
        awaitSwept();
        assertThat(decisions(1)).extracting(Decision::entityKey).containsExactly("C-2");
    }

    /** #2729 review: a letter replayed while nothing can be decided stays open, or its event is lost for good. */
    @Test
    void aReplayWhileTheTableIsOutOfTheScopeIsAFailure() {
        exec("UPDATE connector.entity_manifest SET scopes = '{finance}' WHERE lower(name) = 'poecustomer'");
        change(1, "t_poe_erp", "e1-c1");
        EventOutboxRow event = Jdbc.queryOne(adminDs, "event", "SELECT to_jsonb(o)::text FROM core.event_outbox o "
            + "WHERE source = 'it-poe'", _ -> {}, rs -> EventOutboxRow.restored(rs.getString(1))).orElseThrow();

        assertThatThrownBy(() -> consumer.replay(event, "process:poe-gold")).hasMessageContaining("not in its scope");
    }

    /** #2761 review: the move waits for a decision that has asked for its scope, and is never committed under it. */
    @Test
    void anEntityMovedWhileADecisionIsWrittenWaitsForIt() throws Exception {
        change(1, "t_poe_erp", "e1-c1");

        assertThat(ScopeMove.waits(adminDs, "SELECT 1 FROM core.process_row_watch w JOIN core.process_manifest p "
                + "ON p.id = w.process_id WHERE p.name = 'poe-gold' FOR UPDATE OF w", this::awaitSwept, c -> Jdbc.update(c, "move",
                "UPDATE connector.entity_manifest SET scopes = '{finance}' WHERE name = 'poecustomer'", _ -> {})))
            .isTrue();

        assertThat(decisions(1)).as("decided before the move").extracting(Decision::entityKey).containsExactly("C-1");
    }

    /** #2729: the apply that takes an Entity out of a Process's scope says which one it suspends. */
    @Test
    void anApplyThatMovesTheEntitySaysWhatItSuspends() {
        exec("UPDATE connector.entity_manifest SET owner_tenant_id = 1 WHERE name = 'poecustomer'");
        exec("UPDATE connector.dynamic_table SET schema_inferred = '{\"code\":\"text\",\"credit_limit\":\"text\","
            + "\"customer\":\"text\",\"segment\":\"text\"}' WHERE tenant_id = 1 AND mapping_id IN ('poe-erp', 'poe-crm')");

        try {
            given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
                .body(ENTITY.replace("scopes: [poe]", "scopes: [finance]")).post("/api/entities/apply").then().statusCode(200)
                .body("warnings", hasItem(allOf(containsString("process poe-gold is suspended"), containsString("'poe' scope"))));
        } finally {
            exec("UPDATE connector.entity_manifest SET owner_tenant_id = NULL WHERE name = 'poecustomer'");
        }
    }
}
