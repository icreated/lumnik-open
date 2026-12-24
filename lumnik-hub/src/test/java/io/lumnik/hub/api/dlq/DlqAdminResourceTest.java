package io.lumnik.hub.api.dlq;

import io.lumnik.testkit.auth.TestIdentity;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.SkipReason;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorDeadLetter;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.repository.ConnectorDeadLetterRepository;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.runtime.DeadLetterCapture;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;

import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class DlqAdminResourceTest {

  @Inject ConnectorRepository connectors;
  @Inject ConnectorEndpointRepository endpoints;
  @Inject ConnectorRunRepository runs;
  @Inject ConnectorDeadLetterRepository dlq;
  @Inject DeadLetterCapture capture;
  @Inject UserTransaction utx;
  @Inject @DataSource("admin") AgroalDataSource admin;

  @Test
  void list_returns_empty_or_existing_entries() {
    given()
      .headers(TestIdentity.tenantAndUser(1))
      .when().get("/api/platform/dlq")
      .then().statusCode(200);
  }

  @Test
  void list_run_filter_returns_seeded_entry_with_skipDetail() throws Exception {
    UUID runId = seedRunWithDeadLetter();

    given()
      .headers(TestIdentity.tenantAndUser(1))
      .queryParam("run", runId.toString())
      .when().get("/api/platform/dlq")
      .then().statusCode(200)
        .body("size()", greaterThanOrEqualTo(1))
        .body("runId", hasItem(equalTo(runId.toString())))
        .body("skipDetail", hasItem(notNullValue()));
  }

  @Test
  void list_and_get_carry_the_connector_name_like_the_run_ledger() throws Exception {
    // Like /runs, the queue names the connector for humans next to the id it keeps for scripts.
    UUID runId = seedRunWithDeadLetter();   // seeds a connector named dlq-admin-test-<nanos>

    String dlqId = given()
      .headers(TestIdentity.tenantAndUser(1))
      .queryParam("run", runId.toString())
      .when().get("/api/platform/dlq")
      .then().statusCode(200)
        .body("connectorName", hasItem(startsWith("dlq-admin-test-")))
      .extract().path("[0].id");

    given()
      .headers(TestIdentity.tenantAndUser(1))
      .when().get("/api/platform/dlq/" + dlqId)
      .then().statusCode(200)
        .body("connectorName", startsWith("dlq-admin-test-"));
  }

  @Test
  void get_unknown_id_is_404() {
    given()
      .headers(TestIdentity.tenantAndUser(1))
      .when().get("/api/platform/dlq/" + UUID.randomUUID())
      .then().statusCode(404);
  }

  @Test
  void get_known_id_returns_200_with_skipDetail() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();

    given()
      .headers(TestIdentity.tenantAndUser(1))
      .when().get("/api/platform/dlq/" + dlqId)
      .then().statusCode(200)
        .body("skipReason", notNullValue())
        .body("skipDetail", notNullValue());
  }

  // Fix A — GDPR soft-delete: detail route must treat soft-deleted row as absent (404)
  @Test
  void get_soft_deleted_id_returns_404() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();

    // Soft-delete the row inside a system transaction
    TenantContext.callAsSystem(() -> {
      try {
        utx.begin();
        ConnectorDeadLetter letter = dlq.findById(dlqId);
        letter.softDelete();
        dlq.persist(letter);
        utx.commit();
        return null;
      } catch (Exception e) {
        try { utx.rollback(); } catch (Exception rb) { e.addSuppressed(rb); }
        throw new RuntimeException(e);
      }
    });

    given()
      .headers(TestIdentity.tenantAndUser(1))
      .when().get("/api/platform/dlq/" + dlqId)
      .then().statusCode(404);
  }

  @Test
  void list_excludes_soft_deleted() throws Exception {
    // The no-filter list must not leak a soft-deleted (GDPR-erased) row's payload — consistent with
    // GET /{id} and the by-run/by-connector branches.
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    TenantContext.callAsSystem(() -> {
      try {
        utx.begin();
        ConnectorDeadLetter letter = dlq.findById(dlqId);
        letter.softDelete();
        dlq.persist(letter);
        utx.commit();
        return null;
      } catch (Exception e) {
        try { utx.rollback(); } catch (Exception rb) { e.addSuppressed(rb); }
        throw new RuntimeException(e);
      }
    });

    given()
      .headers(TestIdentity.tenantAndUser(1))
      .when().get("/api/platform/dlq")
      .then().statusCode(200)
        .body("findAll { it.id == '" + dlqId + "' }.size()", equalTo(0));
  }

  // Fix C — cross-tenant: detail route must not leak another tenant's payload via RLS
  @Test
  void get_other_tenant_id_returns_404() throws Exception {
    UUID dlqId = seedRunWithDeadLetterForTenant(2L);

    given()
      .headers(TestIdentity.tenantAndUser(1))
      .when().get("/api/platform/dlq/" + dlqId)
      .then().statusCode(404);
  }

  @Test
  void list_malformed_run_uuid_returns_400() {
    given()
      .headers(TestIdentity.tenantAndUser(1))
      .queryParam("run", "not-a-uuid")
      .when().get("/api/platform/dlq")
      .then().statusCode(400);
  }

  /** The same refusal as the list's: a malformed id is a 400 with its reason, not a "not found" (#1294). */
  @Test
  void replayed_malformed_new_run_uuid_returns_400() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();

    given()
      .headers(TestIdentity.tenantAndUser(1))
      .queryParam("newRunId", "not-a-uuid")
      .when().post("/api/platform/dlq/" + dlqId + "/replayed")
      .then().statusCode(400)
        .body("error", equalTo("invalid UUID: not-a-uuid"));
  }

  // #1375: a resolution is a claim the hub keeps — it takes a run that can back it, and only once.

  @Test
  void replayed_on_a_later_completed_run_of_its_connector_closes_it() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    UUID proof = seedRun(connectorOf(dlqId), "Completed");

    replayed(dlqId, proof).then().statusCode(204);
    given().headers(TestIdentity.tenantAndUser(1))
      .when().get("/api/platform/dlq/" + dlqId)
      .then().statusCode(200)
        .body("resolution", equalTo("REPLAYED"))
        .body("resolvedRunId", equalTo(proof.toString()))
        .body("resolvedAt", notNullValue());
    // The conditional write bypasses @PreUpdate: it must stamp updatedAt itself.
    try (var c = admin.getConnection(); var st = c.createStatement();
         var rs = st.executeQuery("SELECT updated_at = resolved_at FROM connector.connector_dead_letter WHERE id = '"
             + dlqId + "'")) {
      assertThat(rs.next() && rs.getBoolean(1)).as("updated_at stamped with the resolution").isTrue();
    }
  }

  /** #1377: a replay with no run is a claim nothing backs — that is what discard is for. */
  @Test
  void replayed_without_a_run_is_refused_and_leaves_the_letter_open() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();

    given().headers(TestIdentity.tenantAndUser(1))
      .when().post("/api/platform/dlq/" + dlqId + "/replayed")
      .then().statusCode(400)
        .body("error", equalTo("a replay names the run that carried the row (newRunId);"
            + " an entry no run carried is closed with discard"));
    discard(dlqId).then().statusCode(204);
  }

  /** #1377 review: a blank newRunId is no run either — the same refusal, not "invalid UUID: ". */
  @Test
  void replayed_with_a_blank_run_is_refused_like_no_run() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();

    given().headers(TestIdentity.tenantAndUser(1))
      .queryParam("newRunId", " ")
      .when().post("/api/platform/dlq/" + dlqId + "/replayed")
      .then().statusCode(400)
        .body("error", startsWith("a replay names the run that carried the row"));
  }

  /** #1377, V78: the table itself refuses a REPLAYED with no run, whoever writes it. */
  @Test
  void the_table_refuses_a_replay_without_a_run() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    try (var c = admin.getConnection(); var st = c.createStatement()) {
      assertThatThrownBy(() -> st.executeUpdate("UPDATE connector.connector_dead_letter"
          + " SET resolution = 'REPLAYED', resolved_run_id = NULL WHERE id = '" + dlqId + "'"))
        .hasMessageContaining("connector_dead_letter_replayed_names_a_run");
    }
  }

  @Test
  void replayed_on_an_unknown_run_is_404_not_500() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    UUID unknown = UUID.randomUUID();

    replayed(dlqId, unknown).then().statusCode(404)
        .body("error", equalTo("run " + unknown + " not found"));
  }

  @Test
  void replayed_on_a_failed_run_is_refused() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    UUID failed = seedRun(connectorOf(dlqId), "Failed");

    replayed(dlqId, failed).then().statusCode(400)
        .body("error", containsString("ended Failed"));
  }

  @Test
  void replayed_on_another_connectors_run_is_refused() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    UUID otherConnector = connectorOf(seedRunWithDeadLetterReturnDlqId());
    UUID foreign = seedRun(otherConnector, "Completed");

    replayed(dlqId, foreign).then().statusCode(400)
        .body("error", containsString("another connector"));
  }

  /**
   * #2441: a dead letter is its endpoint's debt, and Lux lifts it on the replay: a run of another endpoint of its
   * connector never read its row again; a run of its own endpoint may have.
   */
  @Test
  void replayed_on_another_endpoints_run_is_refused() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    UUID connector = connectorOf(dlqId);
    UUID mine;
    UUID other = UUID.randomUUID();
    UUID theirs = seedRun(connector, "Completed");
    UUID ours = seedRun(connector, "Completed");
    try (var c = admin.getConnection(); var st = c.createStatement()) {
      try (var rs = st.executeQuery("SELECT id FROM connector.connector_endpoint WHERE connector_id = '"
          + connector + "'")) {
        rs.next();
        mine = rs.getObject(1, UUID.class);
      }
      st.executeUpdate("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
          + "VALUES ('" + other + "', '" + connector + "', 1, 'other', '/other', '{}'::jsonb)");
      st.executeUpdate("UPDATE connector.connector_dead_letter SET endpoint_id = '" + mine + "' WHERE id = '"
          + dlqId + "'");
      st.executeUpdate("UPDATE connector.connector_run SET endpoint_id = '" + other + "' WHERE id = '" + theirs + "'");
      st.executeUpdate("UPDATE connector.connector_run SET endpoint_id = '" + mine + "' WHERE id = '" + ours + "'");
    }

    replayed(dlqId, theirs).then().statusCode(400)
        .body("error", equalTo("run " + theirs + " read another endpoint than this dead letter's"));
    replayed(dlqId, ours).then().statusCode(204);
  }

  @Test
  void replayed_on_the_run_that_captured_it_is_refused() throws Exception {
    // The capturing run started before the letter existed: it cannot have re-sent the row.
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    UUID capturing = TenantContext.callAsSystem(() -> dlq.findById(dlqId).getRunId());

    replayed(dlqId, capturing).then().statusCode(400)
        .body("error", containsString("started before"));
  }

  @Test
  void a_closed_letter_refuses_a_second_resolution() throws Exception {
    UUID dlqId = seedRunWithDeadLetterReturnDlqId();
    discard(dlqId).then().statusCode(204);

    discard(dlqId).then().statusCode(409).body("error", equalTo("DLQ entry " + dlqId + " is already DISCARDED"));
    replayed(dlqId, seedRun(connectorOf(dlqId), "Completed")).then().statusCode(409);
  }

  /** #2570: a closed letter says who closed it, as a run's accepted loss does; an open one names no one. */
  @Test
  void a_closed_letter_says_who_closed_it() throws Exception {
    UUID discarded = seedRunWithDeadLetterReturnDlqId();
    UUID replayed = seedRunWithDeadLetterReturnDlqId();
    given().headers(TestIdentity.tenantAndUser(1)).when().get("/api/platform/dlq/" + discarded)
      .then().statusCode(200).body("resolvedBy", nullValue());

    discard(discarded, 7).then().statusCode(204);
    replayed(replayed, seedRun(connectorOf(replayed), "Completed"), 8).then().statusCode(204);

    given().headers(TestIdentity.tenantAndUser(1)).when().get("/api/platform/dlq/" + discarded)
      .then().statusCode(200).body("resolvedBy", equalTo(7));
    given().headers(TestIdentity.tenantAndUser(1)).when().get("/api/platform/dlq/" + replayed)
      .then().statusCode(200).body("resolvedBy", equalTo(8));
  }

  /** #2570: a letter closed with the others of its run names the person who closed them all. */
  @Test
  void a_letter_closed_in_one_gesture_says_who_closed_it() throws Exception {
    Stream s = seedStream();
    bulk("discard", Map.of("run", s.runA()), 9).then().statusCode(200).body("discarded", equalTo(3));

    given().headers(TestIdentity.tenantAndUser(1)).queryParam("run", s.runA().toString())
      .when().get("/api/platform/dlq")
      .then().statusCode(200)
        .body("size()", equalTo(3))
        .body("resolvedBy", everyItem(equalTo(9)));
  }

  // ── #2441: every waiting letter of a run, or of a stream, closed in one gesture ──────────────

  @Test
  void a_discard_of_a_run_closes_every_waiting_letter_of_it() throws Exception {
    Stream s = seedStream();

    bulk("discard", Map.of("run", s.runA())).then().statusCode(200).body("discarded", equalTo(3));

    assertThat(waiting(s.connector(), null)).isEqualTo(2);
    bulk("discard", Map.of("run", s.runA())).then().statusCode(200).body("discarded", equalTo(0));
  }

  @Test
  void a_discard_of_an_endpoint_closes_its_waiting_letters_only() throws Exception {
    Stream s = seedStream();

    bulk("discard", Map.of("connector", s.connector(), "endpoint", s.a())).then().statusCode(200)
        .body("discarded", equalTo(3));

    assertThat(waiting(s.connector(), s.a())).isZero();
    assertThat(waiting(s.connector(), s.b())).isEqualTo(2);
  }

  @Test
  void a_replay_of_a_run_closes_the_letters_a_later_run_of_their_endpoint_carried() throws Exception {
    Stream s = seedStream();
    UUID again = seedRun(s.connector(), "Completed", s.a());

    bulk("replayed", Map.of("run", s.runA(), "newRunId", again)).then().statusCode(200)
        .body("replayed", equalTo(3));

    assertThat(waiting(s.connector(), s.a())).isZero();
    given().headers(TestIdentity.tenantAndUser(1)).queryParam("run", s.runA().toString())
      .when().get("/api/platform/dlq")
      .then().statusCode(200)
        .body("resolution", everyItem(equalTo("REPLAYED")))
        .body("resolvedRunId", everyItem(equalTo(again.toString())));
  }

  /** A run carried again the rows of its own endpoint only: another endpoint's are never its to close. */
  @Test
  void a_replay_closes_only_what_the_runs_endpoint_owes() throws Exception {
    Stream s = seedStream();
    UUID theirs = seedRun(s.connector(), "Completed", s.b());

    bulk("replayed", Map.of("run", s.runA(), "newRunId", theirs)).then().statusCode(400)
        .body("error", equalTo("run " + theirs + " read another endpoint than these dead letters'"));
    bulk("replayed", Map.of("connector", s.connector(), "endpoint", s.a(), "newRunId", theirs)).then()
        .statusCode(400).body("error", equalTo("run " + theirs + " read another endpoint than these dead letters'"));
    assertThat(waiting(s.connector(), null)).as("nothing closed").isEqualTo(5);

    bulk("replayed", Map.of("connector", s.connector(), "newRunId", theirs)).then().statusCode(200)
        .body("replayed", equalTo(2));
    assertThat(waiting(s.connector(), s.a())).as("the other endpoint's stay").isEqualTo(3);
    assertThat(waiting(s.connector(), s.b())).isZero();
  }

  @Test
  void a_close_of_all_names_what_it_closes() throws Exception {
    Stream s = seedStream();

    bulk("discard", Map.of()).then().statusCode(400)
        .body("error", equalTo("name the run (run) or the connector (connector) whose waiting dead letters to close"));
    bulk("discard", Map.of("endpoint", s.a())).then().statusCode(400)
        .body("error", equalTo("an endpoint is named with its connector (connector)"));
    bulk("replayed", Map.of("run", s.runA())).then().statusCode(400)
        .body("error", startsWith("a replay names the run that carried the rows (newRunId)"));
    // a close never guesses between a run and a stream
    bulk("discard", Map.of("run", s.runA(), "connector", s.connector())).then().statusCode(400)
        .body("error", startsWith("name the run (run) or the connector (connector), not both"));
    UUID unknown = UUID.randomUUID();
    bulk("discard", Map.of("connector", unknown)).then().statusCode(404)
        .body("error", equalTo("connector " + unknown + " not found"));
    // the run that set the rows aside did not carry them again
    bulk("replayed", Map.of("run", s.runA(), "newRunId", s.runA())).then().statusCode(400)
        .body("error", equalTo("run " + s.runA() + " started before run " + s.runA() + " set these rows aside"));

    assertThat(waiting(s.connector(), null)).isEqualTo(5);
  }

  /**
   * #2441 review: an entry that names no endpoint is the debt of the writer whose runs carry none — a stream of its
   * own. A run of an endpoint never carried it again, one by one or all at once; a run that carries no endpoint may.
   */
  @Test
  void an_entry_of_no_endpoint_is_replayed_by_a_run_of_no_endpoint_only() throws Exception {
    Stream s = seedStream();
    UUID lostBy = seedRun(s.connector(), "Completed", null);
    UUID none = TenantContext.callAsSystem(() -> capture.capture(s.connector(), null, lostBy,
        JsonNodeFactory.instance.objectNode(), new SkipReason.MappingFailed("x", "none")));
    UUID ofA = seedRun(s.connector(), "Completed", s.a());

    replayed(none, ofA).then().statusCode(400)
        .body("error", equalTo("run " + ofA + " read another endpoint than this dead letter's"));
    bulk("replayed", Map.of("connector", s.connector(), "newRunId", ofA)).then().statusCode(200)
        .body("replayed", equalTo(3));
    assertThat(waiting(s.connector(), null)).as("b's two and the entry of no endpoint stay").isEqualTo(3);

    UUID ofNone = seedRun(s.connector(), "Completed", null);
    bulk("replayed", Map.of("connector", s.connector(), "newRunId", ofNone)).then().statusCode(200)
        .body("replayed", equalTo(1));
    assertThat(waiting(s.connector(), s.b())).isEqualTo(2);
  }

  @Test
  void the_list_names_each_letters_endpoint_and_narrows_to_one() throws Exception {
    Stream s = seedStream();

    given().headers(TestIdentity.tenantAndUser(1))
      .queryParam("connector", s.connector().toString()).queryParam("endpoint", s.b().toString())
      .when().get("/api/platform/dlq")
      .then().statusCode(200)
        .body("size()", equalTo(2))
        .body("endpointId", everyItem(equalTo(s.b().toString())))
        .body("endpointName", everyItem(equalTo("b")));
  }

  /** A connector of tenant 1, endpoints {@code a} and {@code b}: a run of each, three letters lost by a's, two by b's. */
  private record Stream(UUID connector, UUID a, UUID b, UUID runA, UUID runB) {}

  private Stream seedStream() throws Exception {
    var empty = JsonNodeFactory.instance.objectNode();
    UUID connector = connectorOf(seedRunWithDeadLetterReturnDlqId());
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    try (var c = admin.getConnection(); var st = c.createStatement()) {
      insertEndpoint(st, connector, a, "a");
      insertEndpoint(st, connector, b, "b");
      // the seed's own letter is not this test's: closed
      st.executeUpdate("UPDATE connector.connector_dead_letter SET resolution = 'DISCARDED', resolved_at = now() "
          + "WHERE connector_id = '" + connector + "'");
    }
    UUID runA = seedRun(connector, "Completed", a);
    UUID runB = seedRun(connector, "Completed", b);
    TenantContext.callAsSystem(() -> {
      for (int i = 0; i < 3; i++) capture.capture(connector, a, runA, empty, new SkipReason.MappingFailed("x", "" + i));
      for (int i = 0; i < 2; i++) capture.capture(connector, b, runB, empty, new SkipReason.MappingFailed("x", "" + i));
      return null;
    });
    return new Stream(connector, a, b, runA, runB);
  }

  private static void insertEndpoint(Statement st, UUID connector, UUID id, String name) throws Exception {
    st.executeUpdate("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
        + "VALUES ('" + id + "', '" + connector + "', 1, '" + name + "', '/" + name + "', '{}'::jsonb)");
  }

  /** The waiting letters of {@code connector}, of {@code endpoint} when not null. */
  private long waiting(UUID connector, UUID endpoint) throws Exception {
    try (var c = admin.getConnection(); var st = c.createStatement();
         var rs = st.executeQuery("SELECT count(*) FROM connector.connector_dead_letter WHERE connector_id = '"
             + connector + "' AND resolution IS NULL AND deleted_at IS NULL"
             + (endpoint == null ? "" : " AND endpoint_id = '" + endpoint + "'"))) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private Response bulk(String verb, Map<String, UUID> query) {
    return bulk(verb, query, 1);
  }

  private Response bulk(String verb, Map<String, UUID> query, long user) {
    var r = given().headers(TestIdentity.tenantAndUser(1, user));
    for (var e : query.entrySet()) r = r.queryParam(e.getKey(), e.getValue().toString());
    return r.when().post("/api/platform/dlq/" + verb);
  }

  // ── helpers ──────────────────────────────────────────────────────────────────

  private Response replayed(UUID dlqId, UUID newRunId) {
    return replayed(dlqId, newRunId, 1);
  }

  private Response replayed(UUID dlqId, UUID newRunId, long user) {
    return given().headers(TestIdentity.tenantAndUser(1, user))
      .queryParam("newRunId", newRunId.toString())
      .when().post("/api/platform/dlq/" + dlqId + "/replayed");
  }

  private Response discard(UUID dlqId) {
    return discard(dlqId, 1);
  }

  private Response discard(UUID dlqId, long user) {
    return given().headers(TestIdentity.tenantAndUser(1, user))
      .when().post("/api/platform/dlq/" + dlqId + "/discard");
  }

  private UUID connectorOf(UUID dlqId) throws Exception {
    return TenantContext.callAsSystem(() -> dlq.findById(dlqId).getConnectorId());
  }

  /** A run of {@code connectorId} (tenant 1) started now — after any letter already captured. */
  private UUID seedRun(UUID connectorId, String status) throws Exception {
    return seedRun(connectorId, status, null);
  }

  /** As above, a run of {@code endpointId} (null: of the connector itself). */
  private UUID seedRun(UUID connectorId, String status, UUID endpointId) throws Exception {
    return TenantContext.callAsSystem(() -> {
      try {
        utx.begin();
        ConnectorRun run = new ConnectorRun();
        run.setTenantId(1L);
        run.setConnectorId(connectorId);
        run.setEndpointId(endpointId);
        run.setStatus(status);
        run.setSyncMode("full");
        run.setTriggeredBy("Manual");
        runs.persist(run);
        utx.commit();
        return run.getId();
      } catch (Exception e) {
        try { utx.rollback(); } catch (Exception rb) { e.addSuppressed(rb); }
        throw new RuntimeException(e);
      }
    });
  }

  private UUID seedRunWithDeadLetter() throws Exception {
    var empty = JsonNodeFactory.instance.objectNode();

    return TenantContext.callAsSystem(() -> {
      try {
        utx.begin();

        Connector c = new Connector();
        c.setTenantId(1L);
        c.setName("dlq-admin-test-" + System.nanoTime());
        c.setTypeId("csv-file");
        c.setConfig(Map.of("kind", "csv-file"));
        connectors.persist(c);
        connectors.flush();

        ConnectorEndpoint ep = new ConnectorEndpoint();
        ep.setTenantId(1L);
        ep.setConnectorId(c.getId());
        ep.setName("default");
        ep.setMethod("GET");
        ep.setPath("/test");
        ep.setEnabled(true);
        ep.setConfig(Map.of("name", "test_table"));
        endpoints.persist(ep);
        endpoints.flush();

        ConnectorRun run = new ConnectorRun();
        run.setTenantId(1L);
        run.setConnectorId(c.getId());
        run.setStatus("Completed");
        run.setSyncMode("full");
        run.setTriggeredBy("Manual");
        runs.persist(run);
        runs.flush();

        utx.commit();

        UUID runId = run.getId();
        UUID connectorId = c.getId();

        capture.capture(connectorId, null, runId, empty, new SkipReason.ValidationFailed(List.of("field X invalid")));

        return runId;
      } catch (Exception e) {
        try { utx.rollback(); } catch (Exception rb) { e.addSuppressed(rb); }
        throw new RuntimeException(e);
      }
    });
  }

  private UUID seedRunWithDeadLetterReturnDlqId() throws Exception {
    return seedRunWithDeadLetterForTenant(1L);
  }

  private UUID seedRunWithDeadLetterForTenant(long tenantId) throws Exception {
    var empty = JsonNodeFactory.instance.objectNode();

    return TenantContext.callAsSystem(() -> {
      try {
        utx.begin();

        Connector c = new Connector();
        c.setTenantId(tenantId);
        c.setName("dlq-detail-test-" + System.nanoTime());
        c.setTypeId("csv-file");
        c.setConfig(Map.of("kind", "csv-file"));
        connectors.persist(c);
        connectors.flush();

        ConnectorEndpoint ep = new ConnectorEndpoint();
        ep.setTenantId(tenantId);
        ep.setConnectorId(c.getId());
        ep.setName("default");
        ep.setMethod("GET");
        ep.setPath("/test");
        ep.setEnabled(true);
        ep.setConfig(Map.of("name", "test_table"));
        endpoints.persist(ep);
        endpoints.flush();

        ConnectorRun run = new ConnectorRun();
        run.setTenantId(tenantId);
        run.setConnectorId(c.getId());
        run.setStatus("Completed");
        run.setSyncMode("full");
        run.setTriggeredBy("Manual");
        runs.persist(run);
        runs.flush();

        utx.commit();

        return capture.capture(c.getId(), null, run.getId(), empty,
            new SkipReason.ValidationFailed(List.of("detail test")));
      } catch (Exception e) {
        try { utx.rollback(); } catch (Exception rb) { e.addSuppressed(rb); }
        throw new RuntimeException(e);
      }
    });
  }
}
