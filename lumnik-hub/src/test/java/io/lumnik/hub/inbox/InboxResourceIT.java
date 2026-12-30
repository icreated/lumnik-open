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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, visible_scopes, "
           + "occurred_at, created_at) "
           + "VALUES (" + tenant + ", '" + type + "', '" + source + "', 'connector.t_inbox_demo', 'hash-" + type + "', "
           + "'" + payloadJson.replace("'", "''") + "'::jsonb, " + (type.startsWith("decision.") ? "'{}'" : "NULL")
           + ", NOW(), NOW())");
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

    /** #2301: a band-table decision carries the band it entered, in the list and in the detail. */
    @Test
    void aBandDecisionCarriesItsBand() {
        insertEvent(5100, "decision.banded", "process:banded", "{\"message\": \"m\", \"band\": {\"name\": \"gold\", "
            + "\"from\": \"silver\", \"move\": \"rise\", \"lines\": [{\"line\": \"spend >= 1000\", \"holds\": true, "
            + "\"values\": [{\"column\": \"spend\", \"value\": 1200.50}]}]}}");
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0].type", is("decision.banded"))
            .body("[0].band.name", is("gold"))
            .body("[0].band.from", is("silver"))
            .body("[0].band.lines[0].line", is("spend >= 1000"));
        long id = newestDecisionId();
        String raw = given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox/" + id)
        .then().statusCode(200)
            .body("band.name", is("gold"))
            .body("band.from", is("silver"))
            .body("band.lines[0].holds", is(true))
            .extract().asString();
        Assertions.assertThat(raw).as("a number as the decision wrote it").contains("1200.50");
    }

    /** #2301: a decision with no band key, or a band that is no object, shows no band. */
    @Test
    void aWhenDecisionHasNoBandKey() {
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0]", not(hasKey("band")));
        insertEvent(5100, "decision.oddband", "process:oddband", "{\"message\": \"m\", \"band\": \"x\"}");
        given().header("X-Tenant-Id", "5100")
        .when().get("/api/inbox?limit=1")
        .then().statusCode(200)
            .body("[0].type", is("decision.oddband"))
            .body("[0]", not(hasKey("band")));
    }

    /**
     * #2213: a decision recorded with no evidence — a row's, from a hub before #2411 — lists without it, not even a
     * null. A row decision now carries its own (RowEvidenceIT).
     */
    @Test
    void aDecisionRecordedWithoutEvidenceListsWithoutIt() {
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
            .body("id", hasToString(String.valueOf(id)))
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

    /** A decision recorded with no evidence (a row's, from a hub before #2411): no reading, no evidence key. */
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
            .body("[0].id", hasToString(String.valueOf(id)));   // an int or a long, as the number is long (#2845)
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
            .body("id", not(hasItem(hasToString(String.valueOf(id)))));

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
        // bound: a caller held to their scopes (#1209) walks the same index, one test of the scopes each
        // decision was born with a row (#2294)
        List<JsonNode> plan = plan(all, bound);
        // Only the walk's predicate implies the partial indexes' (a bitmap scan names them on an alias-less node). An
        // unbound walk reads its tenant's decisions; a bound one may instead read its scopes' (#2294, V132).
        Set<String> decisionsOnly = bound
            ? Set.of("idx_event_outbox_decisions", "idx_event_outbox_decision_scopes")
            : Set.of("idx_event_outbox_decisions");
        Assertions.assertThat(plan).as("the walk reads no row event: %s", plan.get(0))
            .anyMatch(n -> decisionsOnly.contains(n.path("Index Name").asText()));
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
        InboxResource.Visibility seen = new InboxResource.Visibility(bound ? Set.of("ventes", "achats") : null, null);
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement();
                 PreparedStatement ps = c.prepareStatement("EXPLAIN (FORMAT JSON) " + InboxResource.listSql(all, seen))) {
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, visible_scopes, "
                    + "occurred_at, created_at) "
                    + "SELECT 5100, CASE WHEN g % 10 = 0 THEN 'decision.history' ELSE 'data.row.changed' END, "
                    + "CASE WHEN g % 20 = 0 THEN 'process:p-1' ELSE 'ingest' END, "
                    // half the decisions are born in a scope the bound reader holds, so its plan
                    // is planned over rows its filter keeps, not over none (#1211 review, #2294)
                    + "'{}'::jsonb, CASE WHEN g % 20 = 0 THEN '{ventes}'::text[] WHEN g % 10 = 0 THEN '{}'::text[] END, "
                    + "NOW(), NOW() FROM generate_series(1, 20000) g");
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
                bind(ps, seen);
                return explain(ps);
            } finally {
                c.rollback();
            }
        }
    }

    /**
     * #2294: an open decision stays until acked, so a large scope's decisions only grow. A caller bound to a small
     * scope, and an app open on it, find that scope's few decisions through idx_event_outbox_decision_scopes: they
     * never walk the large scope's. Planned as the planner chooses, over a seeded history rolled back with it. The
     * history is kept as small as the other plan test's: rows rolled back still leave dead entries in
     * idx_event_outbox_decisions, and a bloated index costs more to the planner of the next plan test.
     */
    @ParameterizedTest(name = "all={0}, app={1}")
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void aSmallScopeIsReadWithoutWalkingALargeOne(boolean all, boolean app) throws Exception {
        // bound to the small scope, or unbound in an app open on it
        InboxResource.Visibility seen = new InboxResource.Visibility(app ? null : Set.of("ventes"), app ? "ventes" : null);
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement();
                 PreparedStatement ps = c.prepareStatement("EXPLAIN (FORMAT JSON) " + InboxResource.listSql(all, seen))) {
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, visible_scopes, "
                    + "occurred_at, created_at) "
                    + "SELECT 5100, 'decision.history', 'process:p-1', '{}'::jsonb, "
                    + "CASE WHEN g <= 5 THEN '{ventes}'::text[] ELSE '{achats}'::text[] END, "
                    + "NOW(), NOW() FROM generate_series(1, 2005) g");
                st.execute("ANALYZE core.event_outbox");   // samples this transaction's own rows
                bind(ps, seen);
                List<JsonNode> plan = explain(ps);
                Assertions.assertThat(plan).as("the small scope is found by its scopes: %s", plan.get(0))
                    .anyMatch(n -> "idx_event_outbox_decision_scopes".equals(n.path("Index Name").asText()));
            } finally {
                c.rollback();
            }
        }
    }

    /**
     * #2294 review: a generic plan, which a statement prepared again and again ends up with, still finds a bound
     * caller's few decisions through idx_event_outbox_decision_scopes. A text that served the unbound caller too
     * ({@code ? IS NULL OR …}) could not: planned once for every value, it keeps the scan that holds for NULL. Planned
     * with {@code plan_cache_mode = force_generic_plan}, over a seeded history rolled back with it.
     */
    @ParameterizedTest(name = "all={0}")
    @ValueSource(booleans = {false, true})
    void aBoundReadKeepsTheScopeIndexUnderAGenericPlan(boolean all) throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, visible_scopes, "
                    + "occurred_at, created_at) "
                    + "SELECT 5100, 'decision.history', 'process:p-1', '{}'::jsonb, "
                    + "CASE WHEN g <= 5 THEN '{ventes}'::text[] ELSE '{achats}'::text[] END, "
                    + "NOW(), NOW() FROM generate_series(1, 2005) g");
                st.execute("ANALYZE core.event_outbox");   // samples this transaction's own rows
                st.execute("SET LOCAL plan_cache_mode = force_generic_plan");
                // a prepared statement outlives the transaction: deallocated before the connection goes back
                st.execute("PREPARE inbox_generic AS "
                    + numbered(InboxResource.listSql(all, new InboxResource.Visibility(Set.of("ventes"), null))));
                // tenant, the grants twice, no process, no type, the limit
                try (ResultSet rs = st.executeQuery("EXPLAIN (FORMAT JSON) EXECUTE inbox_generic("
                        + "5100, '{ventes}', '{ventes}', NULL, NULL, NULL, NULL, 50)")) {
                    rs.next();
                    List<JsonNode> plan = new ArrayList<>();
                    collect(MAPPER.readTree(rs.getString(1)).get(0).path("Plan"), plan);
                    Assertions.assertThat(plan).as("the generic plan finds the scope by its index: %s", plan.get(0))
                        .anyMatch(n -> "idx_event_outbox_decision_scopes".equals(n.path("Index Name").asText()));
                } finally {
                    st.execute("DEALLOCATE inbox_generic");
                }
            } finally {
                c.rollback();
            }
        }
    }

    /** {@code sql} with its {@code ?} numbered {@code $1}, {@code $2}…, as {@code PREPARE} takes them. */
    private static String numbered(String sql) {
        StringBuilder out = new StringBuilder();
        int n = 0;
        for (char ch : sql.toCharArray()) out.append(ch == '?' ? "$" + ++n : String.valueOf(ch));
        return out.toString();
    }

    /** Binds the inbox read for tenant 5100, as {@code seen} sees it. */
    private static void bind(PreparedStatement ps, InboxResource.Visibility seen) throws Exception {
        ps.setLong(1, 5100);
        int at = seen.bind(ps, 2);
        for (int i = at; i < at + 4; i++) ps.setNull(i, Types.VARCHAR);   // no process, no type filter
        ps.setInt(at + 4, 50);
    }

    /** Every node of the plan {@code ps}, an {@code EXPLAIN (FORMAT JSON)}, answers. */
    private static List<JsonNode> explain(PreparedStatement ps) throws Exception {
        try (ResultSet rs = ps.executeQuery()) {
            rs.next();
            List<JsonNode> nodes = new ArrayList<>();
            collect(MAPPER.readTree(rs.getString(1)).get(0).path("Plan"), nodes);
            return nodes;
        }
    }

    private static void collect(JsonNode node, List<JsonNode> out) {
        out.add(node);
        for (JsonNode child : node.path("Plans")) collect(child, out);
    }
}
