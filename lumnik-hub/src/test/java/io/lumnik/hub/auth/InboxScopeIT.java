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

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * #1209: a decision belongs to the scope of the Process or Workflow that raised it. A user bound
 * to one scope sees, and acknowledges, only that scope's decisions — another's dormant documents
 * and process messages answer as if they did not exist. An unbound user keeps the whole pile.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class InboxScopeIT {

  @Inject @DataSource("admin") AgroalDataSource adminDs;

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
      ventes = decision(st, "decision.order-on-hold", "process:p-ventes-" + n);
      achats = decision(st, "decision.dormant.w-achats-" + n, "workflow:w-achats-" + n);
      orphan = decision(st, "decision.order-on-hold", "process:gone-" + n);
    }
  }

  private static long decision(Statement st, String type, String source) throws Exception {
    try (ResultSet rs = st.executeQuery("INSERT INTO core.event_outbox "
        + "(tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) VALUES "
        + "(1, '" + type + "', '" + source + "', 'connector.t_x', 'K-1', '{\"message\":\"m\"}'::jsonb, NOW(), NOW()) "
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
      watched = decision(st, "decision.metric-watch", "process:p-metric-" + n);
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
      return decision(st, "decision.freshness." + name, "connector:" + name);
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
    as("lm_user", "scope:ventes").get("/api/inbox/" + ventes).then().statusCode(200).body("id", equalTo((int) ventes));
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
}
