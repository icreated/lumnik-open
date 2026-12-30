package io.lumnik.hub.auth;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasToString;

/**
 * #1209: a decision belongs to the scope of the Process or Workflow that raised it. A user bound
 * to one scope sees, and acknowledges, only that scope's decisions — another's dormant documents
 * and process messages answer as if they did not exist. An unbound user keeps the whole pile.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class InboxScopeIT {

  @Inject @DataSource("admin") AgroalDataSource adminDs;

  /** The connector holding a metric decision's date (#2400). */
  private static final String HELD = "24000000-0000-0000-0000-0000000000b1";
  private static final String HELD_ENDPOINT = "24000000-0000-0000-0000-0000000000b2";

  private long ventes, achats, orphan;
  private String n;

  /** One decision of a ventes Process, one of an achats Workflow, one whose Process is gone. */
  @BeforeEach
  void seed() throws Exception {
    n = String.valueOf(System.nanoTime());
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) "
          + "VALUES (1, 'p-ventes-" + n + "', '-', 'ventes', 'connector.t_x', 'decision.order-on-hold')");
      st.execute("INSERT INTO core.workflow_manifest (tenant_id, name, yaml_text, scope, on_table, on_column) "
          + "VALUES (1, 'w-achats-" + n + "', '-', 'achats', 'connector.t_po_" + n + "', 'status')");
      ventes = decision(st, "decision.order-on-hold", "process:p-ventes-" + n, "{ventes}");
      achats = decision(st, "decision.dormant.w-achats-" + n, "workflow:w-achats-" + n, "{achats}");
      orphan = decision(st, "decision.order-on-hold", "process:gone-" + n, "{}");
    }
  }

  /** A decision as its emitter writes it, born with {@code scopes} (#2294). */
  private static long decision(Statement st, String type, String source, String scopes) throws Exception {
    try (ResultSet rs = st.executeQuery("INSERT INTO core.event_outbox "
        + "(tenant_id, event_type, source, entity, entity_key, payload, visible_scopes, occurred_at, created_at) VALUES "
        + "(1, '" + type + "', '" + source + "', 'connector.t_x', 'K-1', '{\"message\":\"m\"}'::jsonb, '" + scopes
        + "', NOW(), NOW()) "
        + "RETURNING id")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static RequestSpecification as(String... roles) {
    return given().header("Authorization", "Bearer " + NoBypassOidcProfile.token(Set.of(roles), null));
  }

  private static List<Long> inbox(RequestSpecification caller) {
    return caller.get("/api/inbox?limit=200&all=true").then().statusCode(200)
        .extract().jsonPath().getList("id", Long.class);
  }

  @Test
  void a_bound_user_sees_only_their_metiers_decisions() {
    assertThat(inbox(as("lm_user", "scope:ventes"))).contains(ventes).doesNotContain(achats, orphan);
    assertThat(inbox(as("lm_user", "scope:achats"))).contains(achats).doesNotContain(ventes, orphan);
  }

  /** #2213: a Process that watches a metric names no table; its decision is still its scope's, and only that. */
  @Test
  void a_metric_process_decision_is_its_scope() throws Exception {
    String n = String.valueOf(System.nanoTime());
    long watched;
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_metric, emit_type) "
          + "VALUES (1, 'p-metric-" + n + "', '-', 'ventes', 'm_" + n + "', 'decision.metric-watch')");
      watched = decision(st, "decision.metric-watch", "process:p-metric-" + n, "{ventes}");
    }
    assertThat(inbox(as("lm_user", "scope:ventes"))).contains(watched);
    assertThat(inbox(as("lm_user", "scope:achats"))).doesNotContain(watched);
  }

  /** A connector's decision, raised by a connector tagged {@code tags} (none when empty). */
  private long connectorDecision(String tags) throws Exception {
    String name = "erp-" + System.nanoTime();
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("INSERT INTO connector.connector (tenant_id, name, type_id, tags) VALUES (1, '" + name
          + "', 'csv-file', '{" + tags + "}')");
      return decision(st, "decision.freshness." + name, "connector:" + name, "{" + tags + "}");
    }
  }

  /**
   * #2274: a connector's decision is its scopes' — {@code ConnectorScope}'s rule, {@code ScopeGrants.allowsAll}: a
   * bound caller holds every tag, and an untagged connector is out of their reach.
   */
  @Test
  void a_connector_decision_needs_every_tag_of_the_connector() throws Exception {
    long finance = connectorDecision("finance");
    long both = connectorDecision("finance,ventes");
    long untagged = connectorDecision("");

    assertThat(inbox(as("lm_user"))).contains(finance, both, untagged);
    assertThat(inbox(as("lm_user", "scope:finance"))).contains(finance).doesNotContain(both, untagged);
    assertThat(inbox(as("lm_user", "scope:finance", "scope:ventes"))).contains(finance, both).doesNotContain(untagged);
    assertThat(inbox(as("lm_user", "scope:ventes"))).doesNotContain(finance, both, untagged);
  }

  /** #2274: an app's scope keeps the connectors that carry it — and a bound caller still needs every tag. */
  @Test
  void an_app_scope_keeps_the_connectors_carrying_it() throws Exception {
    long finance = connectorDecision("finance");
    long both = connectorDecision("finance,ventes");

    assertThat(inbox(as("lm_user").queryParam("scope", "finance"))).contains(finance, both);
    assertThat(inbox(as("lm_user").queryParam("scope", "ventes"))).contains(both).doesNotContain(finance);
    assertThat(inbox(as("lm_user", "scope:finance").queryParam("scope", "finance")))
        .contains(finance).doesNotContain(both);
  }

  /** The PROCESS column shows a connector's decision as connector:<name>, and the filter takes what it shows. */
  @Test
  void a_connector_decision_is_filtered_by_what_the_process_column_shows() throws Exception {
    long finance = connectorDecision("finance");
    String source = given().header("Authorization", "Bearer " + NoBypassOidcProfile.token(Set.of("lm_user"), null))
        .get("/api/inbox/" + finance).then().statusCode(200).extract().path("process");

    assertThat(inbox(as("lm_user").queryParam("process", source))).containsExactly(finance);
  }

  @Test
  void an_unbound_user_keeps_the_whole_pile() {
    assertThat(inbox(as("lm_user"))).contains(ventes, achats, orphan);
  }

  /** #2220: an app sends its scope, and its pile is that scope's — for an unbound user as for one holding several. */
  @Test
  void an_app_scope_narrows_the_pile_to_that_scope() {
    assertThat(inbox(as("lm_user").queryParam("scope", "ventes"))).contains(ventes).doesNotContain(achats, orphan);
    assertThat(inbox(as("lm_user").queryParam("scope", "achats"))).contains(achats).doesNotContain(ventes, orphan);
    assertThat(inbox(as("lm_user", "scope:ventes", "scope:achats").queryParam("scope", "ventes")))
        .contains(ventes).doesNotContain(achats, orphan);
  }

  /** process= narrows inside the app's scope: naming another scope's process never widens the pile. */
  @Test
  void a_process_filter_stays_inside_the_app_scope() {
    assertThat(inbox(as("lm_user").queryParam("scope", "achats").queryParam("process", "p-ventes-" + n))).isEmpty();
    assertThat(inbox(as("lm_user").queryParam("scope", "ventes").queryParam("process", "p-ventes-" + n)))
        .containsExactly(ventes);
  }

  @Test
  void an_app_scope_the_caller_does_not_hold_is_the_uniform_refusal() {
    as("lm_user", "scope:ventes").queryParam("scope", "achats").get("/api/inbox")
        .then().statusCode(403).body("error", equalTo("scope not granted"));
  }

  /** Refused, never read as "no scope": a blank or padded one would otherwise widen the pile in silence. */
  @ParameterizedTest
  @ValueSource(strings = {"", "   ", " ventes ", "Ventes"})
  void a_malformed_app_scope_is_refused(String scope) {
    as("lm_user").queryParam("scope", scope).get("/api/inbox").then().statusCode(400);
  }

  @Test
  void an_app_scope_is_given_once() {
    as("lm_user").queryParam("scope", "ventes", "achats").get("/api/inbox").then().statusCode(400);
  }

  /** #2222: one decision by id answers within the caller's scopes, as the ack does. */
  @Test
  void the_detail_keeps_to_the_callers_scopes() {
    as("lm_user", "scope:ventes").get("/api/inbox/" + achats).then().statusCode(404);
    as("lm_user", "scope:ventes").get("/api/inbox/" + ventes).then().statusCode(200).body("id", hasToString(String.valueOf(ventes)));
  }

  /** #2222: from an app, knowing an id never opens another scope's decision — nor an orphan. */
  @Test
  void the_detail_keeps_to_the_apps_scope() {
    as("lm_user").queryParam("scope", "ventes").get("/api/inbox/" + achats).then().statusCode(404);
    as("lm_user").queryParam("scope", "ventes").get("/api/inbox/" + ventes).then().statusCode(200);
    as("lm_user").get("/api/inbox/" + orphan).then().statusCode(200);
    as("lm_user").queryParam("scope", "ventes").get("/api/inbox/" + orphan).then().statusCode(404);
  }

  @Test
  void the_details_scope_not_held_is_the_uniform_refusal() {
    as("lm_user", "scope:ventes").queryParam("scope", "achats").get("/api/inbox/" + ventes)
        .then().statusCode(403).body("error", equalTo("scope not granted"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   ", " ventes ", "Ventes"})
  void the_details_malformed_scope_is_refused(String scope) {
    as("lm_user").queryParam("scope", scope).get("/api/inbox/" + ventes).then().statusCode(400);
  }

  @Test
  void the_details_scope_is_given_once() {
    as("lm_user").queryParam("scope", "ventes", "achats").get("/api/inbox/" + ventes).then().statusCode(400);
  }

  /** #2223: the explanation door answers every scope and id case exactly as the detail door does. */
  @Test
  void the_explanation_keeps_to_the_details_answers() {
    sameAnswer(as("lm_user", "scope:ventes"), achats, 404);
    sameAnswer(as("lm_user", "scope:ventes"), ventes, 200);
    sameAnswer(as("lm_user").queryParam("scope", "ventes"), achats, 404);
    sameAnswer(as("lm_user").queryParam("scope", "ventes"), orphan, 404);
    sameAnswer(as("lm_user"), orphan, 200);
    sameAnswer(as("lm_user", "scope:ventes").queryParam("scope", "achats"), ventes, 403);
    for (String malformed : new String[]{"", "   ", " ventes ", "Ventes"})
      sameAnswer(as("lm_user").queryParam("scope", malformed), ventes, 400);
    sameAnswer(as("lm_user").queryParam("scope", "ventes", "achats"), ventes, 400);
  }

  private static void sameAnswer(RequestSpecification caller, long id, int status) {
    Response detail = caller.get("/api/inbox/" + id);
    Response explanation = caller.post("/api/inbox/" + id + "/explanation");
    assertThat(detail.statusCode()).isEqualTo(status);
    assertThat(explanation.statusCode()).isEqualTo(status);
    if (status != 200) assertThat(explanation.asString()).isEqualTo(detail.asString());
  }

  @Test
  void another_metiers_decision_cannot_be_acknowledged() {
    as("lm_user", "scope:ventes").post("/api/inbox/" + achats + "/ack").then().statusCode(404);
    as("lm_user", "scope:ventes").post("/api/inbox/" + ventes + "/ack").then().statusCode(200);
  }

  /** A ventes Process's decision, born in ventes before anything happens to its Process (#2294). */
  private long bornInVentes(String process) throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) "
          + "VALUES (1, '" + process + "', '-', 'ventes', 'connector.t_x', 'decision.order-on-hold')");
      return decision(st, "decision.order-on-hold", "process:" + process, "{ventes}");
    }
  }

  /** #2294: a decision stays in the scope it was born in. The Process moving to achats takes none of it along. */
  @Test
  void aReScopedProcessLeavesItsOpenDecisionWhereItWasBorn() throws Exception {
    String process = "p-moved-" + n;
    long born = bornInVentes(process);
    execSql(adminDs, "UPDATE core.process_manifest SET scope = 'achats' WHERE tenant_id = 1 AND name = '" + process + "'");

    assertThat(inbox(as("lm_user", "scope:achats"))).doesNotContain(born);
    as("lm_user", "scope:achats").get("/api/inbox/" + born).then().statusCode(404);
    as("lm_user", "scope:achats").post("/api/inbox/" + born + "/ack").then().statusCode(404);

    assertThat(inbox(as("lm_user", "scope:ventes"))).contains(born);
    as("lm_user", "scope:ventes").get("/api/inbox/" + born).then().statusCode(200);
    as("lm_user", "scope:ventes").post("/api/inbox/" + born + "/ack").then().statusCode(200);
  }

  /** #2294: a deleted Process's open decision is still its scope's: listed there, and acked there. */
  @Test
  void aDeletedProcessesOpenDecisionStaysInItsScope() throws Exception {
    String process = "p-deleted-" + n;
    long born = bornInVentes(process);
    execSql(adminDs, "DELETE FROM core.process_manifest WHERE tenant_id = 1 AND name = '" + process + "'");

    RequestSpecification ventesUser = as("lm_user", "scope:ventes");
    assertThat(ventesUser.get("/api/inbox?limit=200").then().statusCode(200)
        .extract().jsonPath().getList("id", Long.class)).contains(born);
    as("lm_user", "scope:ventes").post("/api/inbox/" + born + "/ack").then().statusCode(200);
    as("lm_user", "scope:ventes").get("/api/inbox/" + born).then().statusCode(200).body("acked", equalTo(true));
    assertThat(inbox(as("lm_user", "scope:achats"))).doesNotContain(born);
  }

  /** #2294: a missed delivery stays under the tags its connector had; retagging the connector moves nothing. */
  @Test
  void aConnectorsRetaggingMovesNoOpenDecision() throws Exception {
    long finance = connectorDecision("finance");
    execSql(adminDs, "UPDATE connector.connector SET tags = '{ventes}' WHERE tenant_id = 1 AND name = "
        + "(SELECT substring(source FROM 'connector:(.*)') FROM core.event_outbox WHERE id = " + finance + ")");

    assertThat(inbox(as("lm_user", "scope:finance"))).contains(finance);
    assertThat(inbox(as("lm_user", "scope:ventes"))).doesNotContain(finance);
    as("lm_user", "scope:ventes").get("/api/inbox/" + finance).then().statusCode(404);
  }

  /**
   * #2294: a decision stored before V132 whose source was gone when V133 ran gets {}. It is scopeless: an unbound
   * caller sees it, a bound one or an app does not — as before the column existed.
   */
  @Test
  void aBackfilledDecisionWhoseSourceIsGoneIsSeenUnscopedOnly() throws Exception {
    long stored;
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      // what V133 writes for a decision it cannot place
      stored = decision(st, "decision.order-on-hold", "process:gone-before-" + n, "{}");
    }

    assertThat(inbox(as("lm_user"))).contains(stored);
    as("lm_user").get("/api/inbox/" + stored).then().statusCode(200);
    assertThat(inbox(as("lm_user", "scope:ventes"))).doesNotContain(stored);
    as("lm_user", "scope:ventes").get("/api/inbox/" + stored).then().statusCode(404);
    as("lm_user", "scope:ventes").post("/api/inbox/" + stored + "/ack").then().statusCode(404);
    assertThat(inbox(as("lm_user").queryParam("scope", "ventes"))).doesNotContain(stored);
  }

  /** #2294: an app's pile is the decisions born in its scope, wherever their Process has gone since. */
  @Test
  void theAppScopeKeepsTheDecisionsBornInIt() throws Exception {
    String process = "p-app-" + n;
    long born = bornInVentes(process);
    execSql(adminDs, "UPDATE core.process_manifest SET scope = 'achats' WHERE tenant_id = 1 AND name = '" + process + "'");

    assertThat(inbox(as("lm_user").queryParam("scope", "ventes"))).contains(born);
    as("lm_user").queryParam("scope", "ventes").get("/api/inbox/" + born).then().statusCode(200);
    assertThat(inbox(as("lm_user").queryParam("scope", "achats"))).doesNotContain(born);
    as("lm_user").queryParam("scope", "achats").get("/api/inbox/" + born).then().statusCode(404);
  }

  /**
   * #2400: a decision on a metric froze the ids of the source holding its date in its evidence when it was emitted;
   * the detail names them now, under the source's own doors' rule: a connector to an integrator holding its tags, a
   * joined metric to whoever reads that metric. Anyone else, a deleted endpoint, a decision from before: no name. A
   * metric is frozen by its id: deleted, then applied again under its name by another owner in another scope, the
   * decision names no one — never the metric holding the name now.
   */
  @Test
  void aDecisionOnAMetricNamesTheSourceOfItsDateToWhoMayReadIt() throws Exception {
    String n = String.valueOf(System.nanoTime());
    String metric = "m_held_" + n;
    String joined = "m_joined_" + n;
    long decision;
    long before;
    long row;
    String joinedId;
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("INSERT INTO connector.connector (id, tenant_id, name, type_id, tags) VALUES ('" + HELD + "', 1, "
          + "'erp-held-" + n + "', 'csv-file', '{achats}')");
      st.execute("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('"
          + HELD_ENDPOINT + "', '" + HELD + "', 1, 'list', '/list', '{}'::jsonb)");
      try (ResultSet rs = st.executeQuery("INSERT INTO core.metric_manifest (name, yaml_text, entity, scope) VALUES ('"
          + joined + "', '-', 'e', 'achats') RETURNING id")) {
        rs.next();
        joinedId = rs.getString(1);
      }
      decision = metricDecision(st, metric, n, "{\"connector\": \"" + HELD + "\", \"endpoint\": \"" + HELD_ENDPOINT
          + "\"}");
      before = metricDecision(st, metric, n, null);
      row = rowDecision(st, n, "{\"connector\": \"" + HELD + "\", \"endpoint\": \"" + HELD_ENDPOINT + "\"}");
    }
    try {
      String path = "/api/inbox/" + decision;
      String body = as("lm_integrator", "lm_user").get(path).then().statusCode(200)
          .body("dataAsOfHeldBy.connector", equalTo("erp-held-" + n))
          .body("dataAsOfHeldBy.endpoint", equalTo("list"))
          .extract().asString();
      assertThat(body).contains("\"dataAsOfHeldBy\":{\"connector\":\"erp-held-" + n + "\",\"endpoint\":\"list\"}");
      as("lm_integrator", "lm_user", "scope:ventes", "scope:achats").get(path).then().statusCode(200)
          .body("dataAsOfHeldBy.connector", equalTo("erp-held-" + n));
      for (RequestSpecification noName : List.of(as("lm_user"), as("lm_user", "scope:ventes", "scope:achats"),
          as("lm_integrator", "lm_user", "scope:ventes")))
        assertThat(noName.get(path).then().statusCode(200).extract().jsonPath().getMap("$"))
            .as("not one who may read the connector: no name, no hint").doesNotContainKey("dataAsOfHeldBy");
      assertThat(as("lm_integrator", "lm_user").get("/api/inbox/" + before).then().statusCode(200).extract()
          .jsonPath().getMap("$")).as("a decision from before").doesNotContainKey("dataAsOfHeldBy");
      // #2411: a decision on a row dates its data under evidence.row, by the same rule
      as("lm_integrator", "lm_user").get("/api/inbox/" + row).then().statusCode(200)
          .body("dataAsOfHeldBy.connector", equalTo("erp-held-" + n))
          .body("dataAsOfHeldBy.endpoint", equalTo("list"));
      assertThat(as("lm_user").get("/api/inbox/" + row).then().statusCode(200).extract().jsonPath().getMap("$"))
          .doesNotContainKey("dataAsOfHeldBy");

      // an endpoint deleted since: named to no one
      execSql(adminDs, "UPDATE connector.connector_endpoint SET deleted_at = now() WHERE id = '" + HELD_ENDPOINT + "'");
      assertThat(as("lm_integrator", "lm_user").get(path).then().statusCode(200).extract().jsonPath().getMap("$"))
          .doesNotContainKey("dataAsOfHeldBy");

      // a joined metric holding the date: named to whoever reads that metric, a plain user included
      execSql(adminDs, "UPDATE core.event_outbox SET payload = jsonb_set(payload, '{evidence,metric,as_of_held_by}', "
          + "'{\"metric\": \"" + joinedId + "\"}') WHERE id = " + decision);
      as("lm_user", "scope:ventes", "scope:achats").get(path).then().statusCode(200)
          .body("dataAsOfHeldBy.metric", equalTo(joined));
      assertThat(as("lm_user", "scope:ventes").get(path).then().statusCode(200).extract().jsonPath()
          .getMap("$")).doesNotContainKey("dataAsOfHeldBy");

      // deleted, then applied again under its name by another owner, in a scope the reader holds: not the same metric
      execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + joined + "'");
      execSql(adminDs, "INSERT INTO core.metric_manifest (name, yaml_text, entity, scope, owner_tenant_id) VALUES ('"
          + joined + "', '-', 'e', 'ventes', 1)");
      for (RequestSpecification reader : List.of(as("lm_user", "scope:ventes", "scope:achats"),
          as("lm_user", "scope:ventes"), as("lm_user")))
        assertThat(reader.get(path).then().statusCode(200).extract().jsonPath().getMap("$"))
            .as("the metric that held the date is gone: named to no one").doesNotContainKey("dataAsOfHeldBy");
    } finally {
      execSql(adminDs, "DELETE FROM core.event_outbox WHERE id IN (" + decision + ", " + before + ", " + row + ")");
      execSql(adminDs, "DELETE FROM core.metric_manifest WHERE name = '" + joined + "'");
      execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + HELD + "'");
    }
  }

  /** #2411: a ventes decision on a row, its evidence's row dated, held by {@code heldBy}. */
  private static long rowDecision(Statement st, String n, String heldBy) throws Exception {
    try (ResultSet rs = st.executeQuery("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, "
        + "entity_key, payload, visible_scopes, occurred_at, created_at) VALUES (1, 'decision.row-held', "
        + "'process:p-row-" + n + "', 'connector.v_basin', 'BAS-D', jsonb_build_object('message', 'm', 'evidence', "
        + "jsonb_build_object('row', jsonb_build_object('values', '[]'::jsonb, 'as_of', '2026-02-27T07:00:00Z', "
        + "'as_of_held_by', '" + heldBy + "'::jsonb))), '{ventes}', NOW(), NOW()) RETURNING id")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /** A ventes decision on {@code metric}, its evidence's head holding {@code heldBy} (none when null). */
  private static long metricDecision(Statement st, String metric, String n, String heldBy) throws Exception {
    String head = "jsonb_build_object('name', '" + metric + "', 'generation', 4, 'as_of', '2026-02-27T07:00:00Z')"
        + (heldBy == null ? "" : " || jsonb_build_object('as_of_held_by', '" + heldBy + "'::jsonb)");
    try (ResultSet rs = st.executeQuery("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, "
        + "entity_key, payload, visible_scopes, occurred_at, created_at) VALUES (1, 'decision.metric-watch', "
        + "'process:p-held-" + n + "', 'metric:" + metric + "', 'K-1', jsonb_build_object('message', 'm', 'evidence', "
        + "jsonb_build_object('metric', " + head + ")), '{ventes}', NOW(), NOW()) RETURNING id")) {
      rs.next();
      return rs.getLong(1);
    }
  }
}
