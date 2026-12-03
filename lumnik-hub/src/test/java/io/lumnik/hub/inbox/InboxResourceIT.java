package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class InboxResourceIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private void insertEvent(long tenant, String type, String source, String payloadJson) {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) "
           + "VALUES (" + tenant + ", '" + type + "', '" + source + "', 'connector.t_inbox_demo', 'hash-" + type + "', "
           + "'" + payloadJson.replace("'", "''") + "'::jsonb, NOW(), NOW())");
    }

    @BeforeEach
    void seed() {
        exec("DELETE FROM core.event_outbox WHERE tenant_id IN (5100, 5101)");
        // caller tenant: two decisions (older then newer) + noise (a data event, a run event)
        insertEvent(5100, "decision.lyon-client-arrive", "process:lyon-client-arrive",
            "{\"message\": \"Nouveau client à Lyon\", \"process\": \"lyon-client-arrive\", "
          + "\"entity\": \"connector.t_inbox_demo\", \"entity_key\": \"hash-old\"}");
        insertEvent(5100, "decision.gold-client-arrive", "process:gold-client-arrive",
            "{\"message\": \"Nouveau client GOLD\", \"process\": \"gold-client-arrive\", "
          + "\"entity\": \"connector.t_inbox_demo\", \"entity_key\": \"hash-new\"}");
        insertEvent(5100, "data.row.changed", "ingest", "{\"op\": \"insert\"}");
        insertEvent(5100, "connector.run.completed", "system", "{}");
        // another tenant's decision must NEVER appear
        insertEvent(5101, "decision.other-tenant", "process:other", "{\"message\": \"secret\"}");
    }

    @Test
    void listsOnlyTheCallerTenantsDecisions_newestFirst() {
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox")
        .then().statusCode(200)
            .body("size()", is(2))
            .body("[0].type", is("decision.gold-client-arrive"))   // newest first (higher id)
            .body("[0].process", is("gold-client-arrive"))
            .body("[0].message", is("Nouveau client GOLD"))
            .body("[0].entityKey", is("hash-decision.gold-client-arrive"))
            .body("[1].type", is("decision.lyon-client-arrive"))
            .body("type", not(hasItem("data.row.changed")))
            .body("message", not(hasItem("secret")));
    }

    /** #1356: the filter narrows the query, not the page — limit=1 still finds an older decision. */
    @Test
    void processFiltersNarrowTheQueryNotThePage() {
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?process=lyon-client-arrive&limit=1")
        .then().statusCode(200)
            .body("size()", is(1))
            .body("[0].type", is("decision.lyon-client-arrive"));
    }

    @Test
    void typeFiltersTheDecisionType() {
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?type=decision.gold-client-arrive")
        .then().statusCode(200)
            .body("size()", is(1))
            .body("[0].process", is("gold-client-arrive"));
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?type=decision.gold-client-arrive&process=lyon-client-arrive")
        .then().statusCode(200).body("size()", is(0));
    }

    /** A workflow's decision shows its process as workflow:<name>; that is what filters it. */
    @Test
    void aWorkflowDecisionFiltersByTheProcessItShows() {
        insertEvent(5100, "decision.dormant.orders", "workflow:orders", "{\"message\": \"idle\"}");
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?process=workflow:orders")
        .then().statusCode(200)
            .body("size()", is(1))
            .body("[0].process", is("workflow:orders"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"process=", "process=%20", "type=", "process=a&process=b", "type=decision.a&type=decision.b"})
    void aBlankOrRepeatedFilterIs400(String query) {
        given().urlEncodingEnabled(false).header("X-Tenant-Id", "5100")   // %20 reaches the hub as a space
        .when().get("/api/inbox?" + query)
        .then().statusCode(400);
    }

    @Test
    void limitIsRespected() {
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("size()", is(1))
            .body("[0].type", is("decision.gold-client-arrive"));
    }

    @Test
    void aNonObjectPayloadDegradesGracefully() {
        insertEvent(5100, "decision.weird", "process:weird", "\"just-a-string\"");
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0].type", is("decision.weird"))
            .body("[0].process", is("weird"))       // fallback: source minus "process:"
            .body("[0].message", is(""));            // fallback: empty, never a 500
    }

    /** #2213: a decision opened by a metric shows what it cites, whole, numbers as written. */
    @Test
    void aMetricDecisionCarriesItsEvidence() {
        insertEvent(5100, "decision.watched", "process:watched", "{\"message\": \"m\", \"process\": \"watched\", "
            + "\"evidence\": {\"metric\": {\"generation\": 417}, \"margin\": {\"distance_inside\": 590.00}}}");
        String raw = given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0].type", is("decision.watched"))
            .body("[0].evidence.metric.generation", is(417))
            .extract().asString();
        Assertions.assertThat(raw).as("a number as the decision wrote it, never re-read as a double")
            .contains("590.00").doesNotContain("590.0,").doesNotContain("590.0}");
    }

    /** #2213: a decision about a row has no evidence, and its entry shows none — not even a null. */
    @Test
    void aRowDecisionHasNoEvidence() {
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0].type", is("decision.gold-client-arrive"))
            .body("[0]", not(hasKey("evidence")));
    }

    /** #2213: a hand-written decision whose evidence is no object lists without it, never a 500. */
    @Test
    void aNonObjectEvidenceIsLeftOut() {
        insertEvent(5100, "decision.odd", "process:odd", "{\"message\": \"m\", \"evidence\": \"x\"}");
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0].type", is("decision.odd"))
            .body("[0]", not(hasKey("evidence")));
    }

    @Test
    void objectValuedPayloadFieldsDoNotEraseTheFallback() {
        // process/message present but NON-scalar (object / array): must degrade to the
        // source-derived fallback, not be overwritten with empty strings.
        insertEvent(5100, "decision.weird2", "process:weird2",
            "{\"process\": {\"nested\": \"x\"}, \"message\": [\"a\", \"b\"]}");
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0].type", is("decision.weird2"))
            .body("[0].process", is("weird2"))   // fallback preserved, NOT ""
            .body("[0].message", is(""));          // stays empty, NOT some container stringification
    }

    @Test
    void withoutTenant_401() {
        given()
        .when().get("/api/inbox")
        .then().statusCode(401);
    }

    private long newestDecisionId() {
        return newestDecisionId(5100);
    }

    private long newestDecisionId(long tenant) {
        try (Connection c = adminDs.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT id FROM core.event_outbox WHERE tenant_id = " + tenant + " "
               + "AND event_type LIKE 'decision.%' ORDER BY id DESC LIMIT 1")) {
            rs.next();
            return rs.getLong(1);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private long countAcks(long decisionId) {
        try (Connection c = adminDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT count(*) FROM core.event_outbox WHERE tenant_id = 5100 "
               + "AND event_type = 'annotation.decision.acked' AND payload->>'decision_id' = ?")) {
            ps.setString(1, String.valueOf(decisionId));
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getLong(1); }
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** #2222: one decision by id, with the reading of its condition — both carrying the evidence's digits. */
    @Test
    void aDecisionIsReadWithItsReading() {
        insertEvent(5100, "decision.watched", "process:watched", "{\"message\": \"m\", \"evidence\": "
            + "{\"condition\": [\"order_value > 4500\"], \"values\": [{\"column\": \"order_value\", \"value\": 5090.00, "
            + "\"unit\": \"EUR\", \"definition\": \"sum(amount), by code\"}], \"margin\": {\"distance_inside\": 590.00}}}");
        long id = newestDecisionId();
        String raw = given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox/" + id)
        .then().statusCode(200)
            .body("id", is((int) id))
            .body("type", is("decision.watched"))
            .body("process", is("watched"))
            .body("acked", is(false))
            .body("reading.match", is("all"))
            .body("reading.conditions[0].endOperator", is("<="))
            .body("reading.conditions[0].operand.value", is("4500"))
            .extract().asString();
        Assertions.assertThat(raw).as("the reading and the evidence keep the digits the decision wrote")
            .contains("\"value\":5090.00").contains("590.00");
    }

    /**
     * #2225: the outbox's jsonb sorts an object's keys by length but keeps an array in order — so the group's order
     * travels as metric.by, and a client reorders the subject by it.
     */
    @Test
    void theGroupOrderSurvivesJsonb() {
        insertEvent(5100, "decision.watched", "process:watched", "{\"message\": \"m\", \"evidence\": "
            + "{\"metric\": {\"by\": [\"entrepot\", \"article\", \"libelle\"]}, "
            + "\"subject\": {\"entrepot\": \"Lyon\", \"article\": \"A-1002\", \"libelle\": \"x\"}}}");
        String raw = given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox/" + newestDecisionId())
        .then().statusCode(200)
            .extract().asString();
        Assertions.assertThat(raw).as("by kept in order")
            .containsPattern("\"by\":\\s*\\[\"entrepot\",\\s*\"article\",\\s*\"libelle\"\\]");
        Assertions.assertThat(raw).as("subject sorted by jsonb: the order the clients must not trust")
            .containsPattern("\"subject\":\\s*\\{\"article\"");
    }

    @Test
    void aDecisionWithoutEvidenceHasNoReading() {
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox/" + newestDecisionId())
        .then().statusCode(200)
            .body("message", is("Nouveau client GOLD"))
            .body("$", not(hasKey("reading")))
            .body("$", not(hasKey("evidence")));
    }

    @Test
    void aMalformedEvidenceIsServedWithoutReading() {
        insertEvent(5100, "decision.watched", "process:watched", "{\"message\": \"m\", \"evidence\": {\"condition\": [\"nope\"]}}");
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox/" + newestDecisionId())
        .then().statusCode(200)
            .body("evidence.condition[0]", is("nope"))
            .body("$", not(hasKey("reading")));
    }

    @Test
    void anotherTenantsDecisionIs404() {
        long foreign = newestDecisionId(5101);
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox/" + foreign)
        .then().statusCode(404).body("error", is("no decision " + foreign + " in your inbox"));
    }

    @Test
    void aNonNumericIdIs404() {
        given().header("X-Tenant-Id", "5100").when().get("/api/inbox/abc").then().statusCode(404);
    }

    @Test
    void anUnknownIdIs404() {
        long unknown = newestDecisionId() + 1_000_000;
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox/" + unknown)
        .then().statusCode(404).body("error", is("no decision " + unknown + " in your inbox"));
    }

    @Test
    void listCarriesTheDecisionId() {
        long id = newestDecisionId();
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0].id", is((int) id));   // RestAssured JSON numbers compare as int at this scale
    }

    @Test
    void ackIsIdempotent_andTheEventIsShapedRight() {
        long id = newestDecisionId();
        given().header("X-Tenant-Id", "5100")
        .when().post("/api/inbox/" + id + "/ack")
        .then().statusCode(200).body("acked", is(true));
        // re-ack: same 200, and STILL exactly one ack event (the dedup arm)
        given().header("X-Tenant-Id", "5100")
        .when().post("/api/inbox/" + id + "/ack")
        .then().statusCode(200).body("acked", is(true));
        Assertions.assertThat(countAcks(id)).isEqualTo(1L);
        // shape: entity/key inherited, source user:*, dedup ack:<id>
        try (Connection c = adminDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                 "SELECT source, entity, entity_key, dedup_key, payload->>'by' FROM core.event_outbox "
               + "WHERE tenant_id = 5100 AND event_type = 'annotation.decision.acked' "
               + "AND payload->>'decision_id' = ?")) {
            ps.setString(1, String.valueOf(id));
            try (ResultSet rs = ps.executeQuery()) {
                Assertions.assertThat(rs.next()).isTrue();
                Assertions.assertThat(rs.getString(1)).startsWith("user:");
                Assertions.assertThat(rs.getString(2)).isEqualTo("connector.t_inbox_demo");
                Assertions.assertThat(rs.getString(3)).isNotBlank();
                Assertions.assertThat(rs.getString(4)).isEqualTo("ack:" + id);
                Assertions.assertThat(rs.getString(5)).isNotBlank();
            }
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @Test
    void ackRefusesForeignNonexistentAndNonDecisionIds_404() {
        // another tenant's decision: indistinguishable from nonexistent (no existence leak)
        try (Connection c = adminDs.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT id FROM core.event_outbox WHERE tenant_id = 5101 "
               + "AND event_type LIKE 'decision.%' LIMIT 1")) {
            rs.next();
            long foreign = rs.getLong(1);
            given().header("X-Tenant-Id", "5100")
            .when().post("/api/inbox/" + foreign + "/ack")
            .then().statusCode(404);
        } catch (Exception e) { throw new RuntimeException(e); }
        // nonexistent
        given().header("X-Tenant-Id", "5100")
        .when().post("/api/inbox/999999999/ack")
        .then().statusCode(404);
        // a non-decision event (data.row.changed from the seed)
        try (Connection c = adminDs.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT id FROM core.event_outbox WHERE tenant_id = 5100 "
               + "AND event_type = 'data.row.changed' LIMIT 1")) {
            rs.next();
            long nonDecision = rs.getLong(1);
            given().header("X-Tenant-Id", "5100")
            .when().post("/api/inbox/" + nonDecision + "/ack")
            .then().statusCode(404);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @Test
    void ackWithoutTenant_401() {
        given()
        .when().post("/api/inbox/1/ack")
        .then().statusCode(401);
    }

    @Test
    void theFold_ackedDecisionsLeaveTheDefaultList_andAllShowsThem() {
        long id = newestDecisionId();
        // before: 2 decisions in the default fold
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox")
        .then().statusCode(200).body("size()", is(2));

        given().header("X-Tenant-Id", "5100")
        .when().post("/api/inbox/" + id + "/ack")
        .then().statusCode(200);

        // the fold: the acked one is gone
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox")
        .then().statusCode(200)
            .body("size()", is(1))
            .body("id", not(hasItem((int) id)));

        // --all: both, with the acked marker
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?all=true")
        .then().statusCode(200)
            .body("size()", is(2))
            .body("find { it.id == " + id + " }.acked", is(true))
            .body("findAll { it.acked == false }.size()", is(1));
    }

    /**
     * #901: the inbox read is two index paths, in both its forms — the walk reads the tenant's
     * decisions only, and the acked probe is one lookup on the key ack() writes. The plan is read
     * on the admin datasource, the one the resource runs on. It is costed from statistics, so
     * {@link #plan} first gives the tenant a history where row events dominate and each decision
     * is acked, and analyzes it; disabling sequential scans, hash joins and merge joins then
     * leaves the index paths only. This proves the paths EXIST: at test volume a scan or a hash
     * anti-join may be cheaper, and which one the planner picks varies with the machine — the
     * nightly picked the hash anti-join (which reads the acks by tenant, not by key) while a
     * laptop picked the per-row probe. Ordered index scans are off too: walking the primary key
     * backwards under the LIMIT, filtering the decisions, costs about twice the partial index, and
     * the release's -Psearch lane once picked it all the same. A bitmap scan needs a condition on
     * the index's columns, so the walk is left the indexes that lead with tenant_id, of which the
     * partial index is the smallest.
     */
    @ParameterizedTest(name = "all={0}, bound={1}")
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void theInboxReadIsTwoIndexPaths(boolean all, boolean bound) throws Exception {
        // bound: a caller held to their scopes' sources (#1209) walks the same index, one array test a row
        List<JsonNode> plan = plan(all, bound);
        // Only the walk's predicate implies the partial index's (a bitmap scan names it on an alias-less node).
        Assertions.assertThat(plan).as("the walk reads no row event: %s", plan.get(0))
            .anyMatch(n -> "idx_event_outbox_decisions".equals(n.path("Index Name").asText()));
        // a bitmap index node carries no alias: the probe is the lookup whose condition is the key ack() writes
        Assertions.assertThat(plan).as("the acked probe is one uq_event_outbox_dedup lookup: %s", plan.get(0))
            .anyMatch(n -> "uq_event_outbox_dedup".equals(n.path("Index Name").asText())
                && n.path("Index Cond").asText().contains("dedup_key"));
    }

    /**
     * Every node of {@code EXPLAIN (FORMAT JSON)} of the inbox read for tenant 5100, planned over
     * a seeded history that is rolled back with the plan's transaction.
     */
    private List<JsonNode> plan(boolean all, boolean bound) throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement();
                 PreparedStatement ps = c.prepareStatement("EXPLAIN (FORMAT JSON) " + InboxResource.listSql(all))) {
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, occurred_at, created_at) "
                    + "SELECT 5100, CASE WHEN g % 10 = 0 THEN 'decision.history' ELSE 'data.row.changed' END, "
                    // half the decisions come from a source the bound reader holds, so its plan
                    // is planned over rows its filter keeps, not over none (#1211 review)
                    + "CASE WHEN g % 20 = 0 THEN 'process:p-1' ELSE 'ingest' END, "
                    + "'{}'::jsonb, NOW(), NOW() FROM generate_series(1, 20000) g");
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, dedup_key, occurred_at, created_at) "
                    + "SELECT 5100, 'annotation.decision.acked', 'user:7', jsonb_build_object('decision_id', id), "
                    + "'ack:' || id, NOW(), NOW() FROM core.event_outbox WHERE tenant_id = 5100 AND event_type = 'decision.history'");
                st.execute("ANALYZE core.event_outbox");   // samples this transaction's own rows
                st.execute("SET LOCAL enable_seqscan = off");
                st.execute("SET LOCAL enable_hashjoin = off");    // a nested loop is the per-row probe on the key
                st.execute("SET LOCAL enable_mergejoin = off");
                // ?all=true's EXISTS may also run as a hashed subplan, one scan of the acks: PostgreSQL 18 chooses between
                // the two on cost, and a disabled scan inside it costs no more than another (#2237). Only a hash table
                // that does not fit in hash_mem rules it out: 64 kB, under the 2,000 acks of 20,000 rows.
                st.execute("SET LOCAL work_mem = '64kB'");
                st.execute("SET LOCAL hash_mem_multiplier = 1");
                st.execute("SET LOCAL enable_indexscan = off");   // no ordered walk of the primary key
                st.execute("SET LOCAL enable_indexonlyscan = off");
                ps.setLong(1, 5100);
                if (bound) {
                    Array sources = c.createArrayOf("text", new String[] {"process:p-1", "workflow:w-1"});
                    ps.setArray(2, sources);
                    ps.setArray(3, sources);
                } else {
                    ps.setNull(2, Types.ARRAY);   // an unbound caller: every source
                    ps.setNull(3, Types.ARRAY);
                }
                for (int i = 4; i <= 7; i++) ps.setNull(i, Types.VARCHAR);   // no process, no type filter
                ps.setInt(8, 50);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    List<JsonNode> nodes = new ArrayList<>();
                    collect(MAPPER.readTree(rs.getString(1)).get(0).path("Plan"), nodes);
                    return nodes;
                }
            } finally {
                c.rollback();
            }
        }
    }

    private static void collect(JsonNode node, List<JsonNode> out) {
        out.add(node);
        for (JsonNode child : node.path("Plans")) collect(child, out);
    }
}
