package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.ask.ScopeFreshness;
import io.lumnik.hub.ask.ScopeFreshness.Shown;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Collection;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * #2150: the metric doors, through HTTP with real tokens (NoBypassOidcProfile, the profile of the other scope ITs).
 * The entity is shared (applied from the hub's own tenant) and carries two scopes, so a metric of either is possible,
 * and another tenant can declare one over it too: what it holds stays its own.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class MetricsResourceIT {

  private static final String TABLE = "t_door2150";
  private static final String ENTITY = "acmedoor2150";
  /** An entity over the same table that only {@code other} reads. */
  private static final String ELSEWHERE = "acmeelse2150";
  private static final UUID CONNECTOR = UUID.fromString("21500000-0000-0000-0000-0000000000d1");
  private static final String REFUSAL = "scope not granted";

  @Inject MetricViewCompiler compiler;
  @Inject MetricStore store;
  @Inject MetricReader reader;
  @Inject MetricMaterializer materializer;
  @Inject MetricRefreshStore refreshes;
  @Inject EntityViewCompiler entities;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  private final MetricManifestParser parser = new MetricManifestParser();

  @BeforeEach
  void aSharedEntityOfTwoScopes() throws Exception {
    clean();
    EntitySourceTableFixture.create(adminDs, TABLE, "v_" + ENTITY, "order_no", "status", "amount numeric", "segment",
        "ordered_on date", "shipped_on date", "placed_at timestamptz");
    String yaml = """
        kind: Entity
        name: AcmeDoor2150
        scopes: [desk, other]
        match: [order_no]
        sources:
          - table: t_door2150
            map: { order_no: order_no, status: status, amount: amount, segment: segment, ordered_on: ordered_on,
                   shipped_on: shipped_on, placed_at: placed_at }
        """;
    assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
        .isInstanceOf(ScopeGuardedUpsert.Applied.class);
  }

  @AfterEach
  void clean() {
    // every metric over this test's entities, whatever it is named: a refused name must not outlive its test
    List<String> metrics = Jdbc.query(adminDs, "MetricsResourceIT.metrics", "SELECT name FROM core.metric_manifest "
        + "WHERE name LIKE 'door2150%' OR lower(entity) IN ('" + ENTITY + "', '" + ELSEWHERE + "')", ps -> {},
        rs -> rs.getString(1));
    for (String m : metrics) {
      sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(m));
      sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(m));
      sql("DELETE FROM core.metric_manifest WHERE name = '" + m + "'");
      sql("DELETE FROM core.metric_definition WHERE name = '" + m + "'");
    }
    sql("DELETE FROM core.metric_definition WHERE name LIKE 'door2150%'");
    for (String e : List.of(ENTITY, ELSEWHERE)) {
      sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_" + e));
      sql("DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
    }
    sql("DROP TABLE IF EXISTS connector." + TABLE);
    sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + TABLE + "'");
    sql("DELETE FROM connector.connector_run WHERE connector_id = '" + CONNECTOR + "'");
    sql("DELETE FROM connector.connector WHERE id = '" + CONNECTOR + "'");
  }

  // ── apply, then get ───────────────────────────────────────────────────────────────────────────

  @Test
  void applyThenGetCarriesRowsUnitsDataAsOf() {
    rows(1, "('O1', 'open', 10, 'retail')", "('O2', 'open', 20, 'retail')", "('O3', 'open', 5, 'b2b')");
    datedBy("2026-08-01T10:00:00Z");

    apply(integrator("desk"), metric("door2150_open", "desk")).then().statusCode(200)
        .body("name", is("door2150_open"))
        .body("definitionVersion", is(1));

    user("desk").get("/api/metrics/door2150_open").then().statusCode(200)
        .body("name", is("door2150_open"))
        .body("title", is("Open orders"))
        .body("definition.measures.column", contains("total", "orders"))
        .body("definition.measures.unit", contains("EUR", null))
        .body("definition.measures[0].definition", containsString("sum(amount)"))
        .body("definition", not(hasKey("across")))
        .body("definition", not(hasKey("durations")))
        .body("columns", contains("segment", "total", "orders", "_disputed"))
        .body("rows.segment", contains("b2b", "retail"))
        .body("rows.total", contains(5, 30))
        .body("rows._disputed", contains(0, 0))
        .body("truncated", is(false))
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("definitionVersion", is(1));

    // a re-apply is the next version, and the get says so
    apply(integrator("desk"), metric("door2150_open", "desk")).then().statusCode(200).body("definitionVersion", is(2));
    user("desk").get("/api/metrics/door2150_open").then().statusCode(200).body("definitionVersion", is(2));
  }

  /**
   * #2556: a date and an instant read the way a view serves them (TemporalText.wire), whatever the JSON library writes:
   * the date as its calendar day, the instant in UTC to the microsecond.
   */
  @Test
  void getWritesADateAndAnInstantAsAViewDoes() {
    sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, ordered_on, placed_at) "
        + "VALUES (1, 'O1', 'open', 10, 'retail', DATE '2026-08-01', TIMESTAMPTZ '2026-08-01 10:00:00.123456+00')");
    apply(integrator("desk"), """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: door2150_days
        spec:
          scope: desk
          title: Orders by day
          source:
            entity: AcmeDoor2150
          by: [ordered_on]
          measures:
            last_placed: { max: placed_at }
        """).then().statusCode(200);

    String body = user("desk").get("/api/metrics/door2150_days").then().statusCode(200).extract().asString();

    assertThat(body).contains("\"ordered_on\":\"2026-08-01\"")
        .contains("\"last_placed\":\"2026-08-01T10:00:00.123456Z\"");
  }

  @Test
  void getCarriesEachDurationWithItsRule() {
    rows(1, "('O1', 'open', 10, 'retail')");
    String yaml = metric("door2330_days", "desk").replace("  measures:\n",
        "  durations:\n    delai: { from: ordered_on, to: shipped_on, open: empty }\n"
            + "  measures:\n    jours: { sum: delai, unit: days }\n");
    apply(integrator("desk"), yaml).then().statusCode(200);

    user("desk").get("/api/metrics/door2330_days").then().statusCode(200)
        .body("definition.durations.name", contains("delai"))
        .body("definition.durations[0].from", is("ordered_on"))
        .body("definition.durations[0].to", is("shipped_on"))
        .body("definition.durations[0].open", is("empty"))
        .body("definition.durations[0].definition",
            is("days from ordered_on to shipped_on (UTC), an open line left empty"));
  }

  @Test
  void getCarriesEachAcrossEntryAsStored() {
    rows(1, "('O1', 'open', 10, 'retail')", "('O2', 'open', 20, 'b2b')");
    String yaml = metric("door2150_abc", "desk") + """
          across:
            weight:    { share: total }
            position:  { rank: total }
            abc_class: { preset: abc, of: total }
        """;
    apply(integrator("desk"), yaml).then().statusCode(200);

    user("desk").get("/api/metrics/door2150_abc").then().statusCode(200)
        .body("definition.measures.column", contains("total", "orders"))
        .body("definition.across.entry", contains("weight", "position", "abc_class"))
        .body("definition.across[2].entry", is("abc_class"))
        .body("definition.across[2].columns[0].column", is("abc_class"))
        .body("definition.across[2].definition", containsString("pareto(total"));

    // b2b heads the cut, nothing before it: a plain 0 on the wire, never the zero's scale (0E-24)
    String body = user("desk").get("/api/metrics/door2150_abc").then().statusCode(200).extract().asString();
    assertThat(body).contains("\"abc_class_before\":0,").doesNotContain("0E-");
  }

  @Test
  void applyOverNoSuchEntityIs404() {
    apply(integrator("desk"), metric("door2150_ghost", "desk").replace("AcmeDoor2150", "NoSuch2150"))
        .then().statusCode(404).body("error", containsString("NoSuch2150"));
    assertThat(store.find(1L, "door2150_ghost")).isEmpty();
  }

  @Test
  void applyRefusesUnknownKey() {
    apply(integrator("desk"), metric("door2150_typo", "desk").replace("title:", "titel: x\n  title:"))
        .then().statusCode(400)
        .body("error", containsString("spec.titel"));
    assertThat(store.find(1L, "door2150_typo")).isEmpty();
  }

  /** {@code materialize} is an honored key (#2156): the door takes a boolean, and says by its field what else is wrong. */
  @Test
  void applyAcceptsMaterializeAsABooleanAndRefusesAnythingElseByItsField() {
    apply(integrator("desk"), metric("door2150_mat", "desk").replace("title:", "materialize: true\n  title:"))
        .then().statusCode(200);
    assertThat(store.find(1L, "door2150_mat").orElseThrow().materialize()).isTrue();
    for (String value : List.of("\"yes\"", "3", "\"\"", "[true]")) {
      apply(integrator("desk"), metric("door2150_matbad", "desk").replace("title:", "materialize: " + value + "\n  title:"))
          .then().statusCode(400)
          .body("error", containsString("spec.materialize must be true or false"));
    }
    assertThat(store.find(1L, "door2150_matbad")).isEmpty();
  }

  /** The list says which metrics are materialised, from the manifest; a live metric says false. */
  @Test
  void listSaysWhichMetricsAreMaterialised() {
    applied(metric("door2150_lm", "desk"), 1L);
    applied(materialised("door2150_lmat"), 1L);
    user("desk").get("/api/metrics").then().statusCode(200)
        .body("find { it.name == 'door2150_lm' }.materialized", is(false))
        .body("find { it.name == 'door2150_lmat' }.materialized", is(true));
  }

  @Test
  void applyRefusesAColumnTheEntityDoesNotHave() {
    apply(integrator("desk"), metric("door2150_col", "desk").replace("sum: amount", "sum: weight")).then()
        .statusCode(400).body("error", containsString("weight"));
  }

  // ── get: 404, then 403, then 409 ──────────────────────────────────────────────────────────────

  @Test
  void getRefusalOrder() {
    // another owner's: a 404, whatever the caller holds, even marked invalid
    applied(metric("door2150_theirs", "desk"), 2L);
    invalid("door2150_theirs");
    user("desk").get("/api/metrics/door2150_theirs").then().statusCode(404)
        .body("error", containsString("door2150_theirs"));
    user("other").get("/api/metrics/door2150_theirs").then().statusCode(404);
    user("desk", 2L).get("/api/metrics/door2150_theirs").then().statusCode(409);

    // the caller's, its scope not held: the uniform 403, before the 409 of an invalid one
    applied(metric("door2150_mine", "desk"), 1L);
    user("other").get("/api/metrics/door2150_mine").then().statusCode(403).body("error", is(REFUSAL));
    invalid("door2150_mine");
    user("other").get("/api/metrics/door2150_mine").then().statusCode(403).body("error", is(REFUSAL));

    // held, but invalid: a 409 with its reason
    user("desk").get("/api/metrics/door2150_mine").then().statusCode(409)
        .body("error", containsString("column amount is gone"));
    user("desk").get("/api/metrics/door2150_nosuch").then().statusCode(404);
  }

  @Test
  void getSaysWhenItCut() {
    sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) "
        + "SELECT 1, 'O' || g, 'open', 1, 's' || lpad(g::text, 4, '0') FROM generate_series(1, 1001) g");
    applied(metric("door2150_many", "desk"), 1L);

    user("desk").get("/api/metrics/door2150_many").then().statusCode(200)
        .body("rows", hasSize(1000))
        .body("rows[0].segment", is("s0001"))
        .body("rows[999].segment", is("s1000"))
        .body("truncated", is(true));
  }

  /** The read is bounded: a view it cannot read in 5 s answers 503, never a hung request or a 500. */
  @Test
  void getThatTimesOutIs503() throws Exception {
    applied(metric("door2150_slow", "desk"), 1L);
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      c.setAutoCommit(false);
      st.execute("LOCK TABLE " + MetricCompiler.viewName("door2150_slow") + " IN ACCESS EXCLUSIVE MODE");
      user("desk").get("/api/metrics/door2150_slow").then().statusCode(503)
          .body("error", containsString("5 s"));
      c.rollback();
    }
  }

  // ── list ──────────────────────────────────────────────────────────────────────────────────────

  /** #2897: the figure overflows, the door says so instead of a mute 500. */
  @Test
  void getOfAFigureTooLargeToComputeSaysSo() {
    rows(1, "('O1', 'open', 1e90000, 'retail')");
    apply(integrator("desk"), metric("door2897_big", "desk").replace("sum: amount", "sum: \"amount * amount\"")).then().statusCode(200);

    user("desk").get("/api/metrics/door2897_big").then().statusCode(422)
        .body("error", allOf(containsString("too large"), containsString("22003"), not(containsString("90000"))));
  }

  @Test
  void listShowsOnlyHeldScopes() {
    applied(metric("door2150_a", "desk"), 1L);
    applied(metric("door2150_b", "other"), 1L);
    invalid("door2150_b");
    applied(metric("door2150_c", "desk"), 2L);

    user("desk").get("/api/metrics").then().statusCode(200)
        .body("name", hasItem("door2150_a"))
        .body("name", not(hasItem("door2150_b")))
        .body("name", not(hasItem("door2150_c")))
        .body("find { it.name == 'door2150_a' }.title", is("Open orders"))
        .body("find { it.name == 'door2150_a' }.entity", is("AcmeDoor2150"))
        .body("find { it.name == 'door2150_a' }.scope", is("desk"))
        .body("find { it.name == 'door2150_a' }.status", is("valid"))
        .body("find { it.name == 'door2150_a' }.invalidReason", nullValue());
    given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_user"), null)).get("/api/metrics").then()
        .statusCode(200)
        .body("findAll { it.name.startsWith('door2150') }.name", containsInAnyOrder("door2150_a", "door2150_b"))
        .body("find { it.name == 'door2150_b' }.status", is("invalid"))
        .body("find { it.name == 'door2150_b' }.invalidReason", containsString("column amount is gone"));
  }

  /**
   * #2191: the list names each metric's cuts (pareto, quantile, a preset), in manifest order, from the definition its
   * row compiled, as its title: a metric without a cut says none, an invalid one keeps those of its last compilation.
   */
  @Test
  void theListNamesEachMetricsCuts() {
    applied(metric("door2150_cuts", "desk") + """
          across:
            weight:    { share: total }
            abc_class: { preset: abc, of: total }
            quarter:   { quantile: total, bounds: [50], labels: [TOP, LOW] }
        """, 1L);
    applied(metric("door2150_nocut", "desk") + """
          across:
            weight: { share: total }
        """, 1L);
    applied(metric("door2150_plain", "desk"), 1L);
    invalid("door2150_cuts");

    user("desk").get("/api/metrics").then().statusCode(200)
        .body("find { it.name == 'door2150_cuts' }.cuts", contains("abc_class", "quarter"))
        .body("find { it.name == 'door2150_cuts' }.status", is("invalid"))
        .body("find { it.name == 'door2150_nocut' }.cuts", hasSize(0))
        .body("find { it.name == 'door2150_plain' }.cuts", hasSize(0));
  }

  /** A citation the hub cannot read never fails the list: that metric names no cut, the others are listed. */
  @Test
  void aCitationThatDoesNotParseListsWithoutCuts() {
    applied(metric("door2150_broken", "desk") + """
          across:
            abc_class: { preset: abc, of: total }
        """, 1L);
    sql("UPDATE core.metric_definition SET citation = '{\"title\": \"Open orders\"}'::jsonb WHERE name = 'door2150_broken'");

    user("desk").get("/api/metrics").then().statusCode(200)
        .body("find { it.name == 'door2150_broken' }.cuts", hasSize(0));
  }

  /** The list reads each title from the definition its row compiled, never its YAML: one the parser now refuses lists. */
  @Test
  void aStoredYamlThatNoLongerParsesStillLists() {
    applied(metric("door2150_old", "desk"), 1L);
    sql("UPDATE core.metric_manifest SET yaml_text = 'kind: NoLongerAMetric' WHERE name = 'door2150_old'");

    user("desk").get("/api/metrics").then().statusCode(200)
        .body("find { it.name == 'door2150_old' }.title", is("Open orders"))
        .body("find { it.name == 'door2150_old' }.status", is("valid"));
  }

  // ── the scope and the owner of an apply ───────────────────────────────────────────────────────

  @Test
  void bindIntegratorCannotApplyOutsideItsScope() {
    apply(integrator("other"), metric("door2150_out", "desk")).then().statusCode(403).body("error", is(REFUSAL));
    assertThat(store.find(1L, "door2150_out")).isEmpty();

    // nor take over a stored metric of a scope it does not hold, by declaring its own scope
    applied(metric("door2150_held", "desk"), 1L);
    apply(integrator("other"), metric("door2150_held", "other")).then().statusCode(403).body("error", is(REFUSAL));
    assertThat(store.find(1L, "door2150_held")).hasValueSatisfying(s -> {
      assertThat(s.scope()).isEqualTo("desk");
      assertThat(s.definitionVersion()).isEqualTo(1);
    });
  }

  @Test
  void aMetricOverASharedEntityStaysItsOwners() {
    apply(integrator("desk"), metric("door2150_own", "desk")).then().statusCode(200);

    user("desk", 2L).get("/api/metrics/door2150_own").then().statusCode(404);
    user("desk", 2L).get("/api/metrics").then().statusCode(200).body("name", not(hasItem("door2150_own")));
    apply(integrator("desk", 2L), metric("door2150_own", "desk")).then().statusCode(409)
        .body("error", is(ScopeGuardedUpsert.NAME_TAKEN));
    given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_integrator", "lm_user"), null, 2L))
        .delete("/api/metrics/door2150_own").then().statusCode(404);

    assertThat(store.find(1L, "door2150_own")).hasValueSatisfying(s -> {
      assertThat(s.owner()).isEqualTo(1L);
      assertThat(s.definitionVersion()).isEqualTo(1);
    });
  }

  // ── delete ────────────────────────────────────────────────────────────────────────────────────

  @Test
  void deleteNeedsIntegrator() {
    applied(metric("door2150_del", "desk"), 1L);

    // the role gate's refusal, not the scope's
    assertThat(user("desk").delete("/api/metrics/door2150_del").then().statusCode(403).extract().asString())
        .doesNotContain(REFUSAL);
    assertThat(store.find(1L, "door2150_del")).isPresent();

    integrator("desk").delete("/api/metrics/door2150_del").then().statusCode(204);
    assertThat(store.find(1L, "door2150_del")).isEmpty();
    user("desk").get("/api/metrics/door2150_del").then().statusCode(404);
    integrator("desk").delete("/api/metrics/door2150_del").then().statusCode(404)
        .body("error", containsString("door2150_del"));
  }

  @Test
  void deleteByTheOwnerBoundToAnotherScopeIs403() {
    applied(metric("door2150_kept", "desk"), 1L);

    integrator("other").delete("/api/metrics/door2150_kept").then().statusCode(403).body("error", is(REFUSAL));
    assertThat(store.find(1L, "door2150_kept")).isPresent();
  }

  // ── malformed names ───────────────────────────────────────────────────────────────────────────

  @Test
  void blankOrPaddedNamesInPaths() {
    applied(metric("door2150_x", "desk"), 1L);
    for (String raw : List.of("%20door2150_x", "door2150_x%20", "%20")) {
      user("desk").urlEncodingEnabled(false).get("/api/metrics/" + raw).then().statusCode(400)
          .body("error", containsString("name"));
      integrator("desk").urlEncodingEnabled(false).delete("/api/metrics/" + raw).then().statusCode(400)
          .body("error", containsString("name"));
    }
    // with no name, a get is the list; a delete names nothing to delete
    user("desk").get("/api/metrics/").then().statusCode(200).body("name", hasItem("door2150_x"));
    integrator("desk").delete("/api/metrics/").then().statusCode(400).body("error", containsString("name"));
    assertThat(store.find(1L, "door2150_x")).isPresent();

    for (String body : List.of("", "   "))
      apply(integrator("desk"), body).then().statusCode(400).body("error", is("kind must be 'Metric'"));
    apply(integrator("desk"), metric("door2150_x", "desk").replace("name: door2150_x", "name: ' door2150_x '"))
        .then().statusCode(400).body("error", containsString("metadata.name"));
  }

  /**
   * A path name is held to the store's rule, not only to blank or padded: what could never be stored is a 400 naming
   * the field. {@code apply} never reaches this door: the apply door's literal path wins the routing, and answers a
   * get or a delete 405; the parser refuses it on an apply.
   */
  @Test
  void namesNoMetricCanHaveAre400InPaths() {
    for (String raw : List.of("Revenue", "r".repeat(41))) {
      user("desk").get("/api/metrics/" + raw).then().statusCode(400)
          .body("error", startsWith("name must be lower-case letters"));
      integrator("desk").delete("/api/metrics/" + raw).then().statusCode(400)
          .body("error", startsWith("name must be lower-case letters"));
    }
    user("desk").get("/api/metrics/apply").then().statusCode(405);
    integrator("desk").delete("/api/metrics/apply").then().statusCode(405);
  }

  @Test
  void applyRefusesTheReservedNameApply() {
    apply(integrator("desk"), metric("apply", "desk")).then().statusCode(400)
        .body("error", equalTo("metadata.name: 'apply' is reserved (it is the apply door's own path)"));
    assertThat(store.find(1L, "apply")).isEmpty();
  }

  /** A bound integrator holding none of an entity's scopes reads the same 404 as for an entity that does not exist. */
  @Test
  void aBoundIntegratorLearnsNothingOfAnEntityOutsideItsScopes() {
    String yaml = """
        kind: Entity
        name: AcmeElse2150
        scopes: [other]
        match: [order_no]
        sources:
          - table: t_door2150
            map: { order_no: order_no, amount: amount, segment: segment }
        """;
    assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
        .isInstanceOf(ScopeGuardedUpsert.Applied.class);

    for (String entity : List.of("AcmeElse2150", "NoSuch2150"))
      apply(integrator("desk"), metric("door2150_probe", "desk").replace("AcmeDoor2150", entity)).then()
          .statusCode(404).body("error", is("spec.source.entity: no entity '" + entity + "' on this hub"));
    assertThat(store.find(1L, "door2150_probe")).isEmpty();
  }

  /** A metric applied from the hub's own tenant is shared: every tenant reads it, none deletes it. */
  @Test
  void aSharedMetricIsReadByATenantThatCannotDeleteIt() {
    applied(metric("door2150_shared", "desk"), DeploymentTenancy.HUBADMIN_TENANT);

    user("desk").get("/api/metrics/door2150_shared").then().statusCode(200).body("name", is("door2150_shared"));
    integrator("desk").delete("/api/metrics/door2150_shared").then().statusCode(404);
    assertThat(store.find(1L, "door2150_shared")).isPresent();
  }

  /**
   * The delete decides on the row as it stands under the metric's lock: a re-apply that moves the metric to a scope the
   * caller does not hold while the delete waits leaves it standing, and the caller reads the uniform 403.
   */
  @Test
  void aDeleteRacingAScopeMoveDecidesOnTheMovedRow() throws Exception {
    applied(metric("door2150_moved", "desk"), 1L);
    CompletableFuture<Response> delete;
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      c.setAutoCommit(false);
      MetricDefinitionLock.exclusive(c, "door2150_moved");
      st.execute("UPDATE core.metric_manifest SET scope = 'other' WHERE name = 'door2150_moved'");
      delete = CompletableFuture.supplyAsync(() -> integrator("desk").delete("/api/metrics/door2150_moved"),
          TestThreads.OWN);
      LockWaits.awaitAdvisoryWaiters(adminDs, MetricDefinitionLock.key("door2150_moved"), 1);
      c.commit();
    }
    Response answered = delete.get(30, TimeUnit.SECONDS);
    assertThat(answered.statusCode()).isEqualTo(403);
    assertThat(answered.jsonPath().getString("error")).isEqualTo(REFUSAL);
    assertThat(store.find(1L, "door2150_moved")).hasValueSatisfying(s -> assertThat(s.scope()).isEqualTo("other"));
  }

  /** A get whose view goes while it waits answers as the next get would: 409 when invalid, 404 when deleted. */
  @Test
  void aGetRacingAnInvalidationOrADeleteAnswersAsTheNextGetWould() throws Exception {
    applied(metric("door2150_inv", "desk"), 1L);
    assertThat(racedGet("door2150_inv", st -> st.execute("UPDATE core.metric_manifest SET status = 'invalid', "
        + "invalid_reason = 'spec.measures.total: column amount is gone' WHERE name = 'door2150_inv'"))).satisfies(r -> {
          assertThat(r.statusCode()).isEqualTo(409);
          assertThat(r.jsonPath().getString("error")).contains("column amount is gone");
        });

    applied(metric("door2150_gone", "desk"), 1L);
    assertThat(racedGet("door2150_gone", st -> st.execute("DELETE FROM core.metric_manifest WHERE name = 'door2150_gone'"))
        .statusCode()).isEqualTo(404);
  }

  /** A get whose metric is compiled again while it waits never serves the new rows under the old version's words. */
  @Test
  void aGetRacingARecompileAsksToRetry() throws Exception {
    String yaml = metric("door2150_again", "desk");
    applied(yaml, 1L);
    Response r = racedGet("door2150_again", st -> {
      Connection c = st.getConnection();
      compiler.compileOn(c, MetricValidator.validate(parser.parse(yaml), compiler.columnsOf(c, 1L, "AcmeDoor2150")), 2);
      store.markValid(c, "door2150_again", 2);
    });
    assertThat(r.statusCode()).isEqualTo(409);
    assertThat(r.jsonPath().getString("error")).contains("changed").contains("retry");
  }

  /**
   * #2150 review: a re-apply that cuts the dimensions while a get waits on the view. The get's lock resolves the name
   * again once granted, so it reads the new view, ordered by every column the catalogue gives it under that lock,
   * never by an order taken before: its version (2) is not the row's it read (1), a 409 asking to retry, never a 500
   * (42P10, an ORDER BY position past the new columns). Deterministic: the re-apply queues for the view first, the get
   * behind it.
   */
  @Test
  void aGetRacingAReapplyThatCutsTheDimensionsAsksToRetry() throws Exception {
    String wide = metric("door2150_cut", "desk").replace("by: [segment]", "by: [segment, status, order_no]");
    applied(wide, 1L);
    String narrow = metric("door2150_cut", "desk").replace("  by: [segment]\n", "")
        .replace("    total:  { sum: amount, unit: EUR }\n", "");
    CompletableFuture<MetricApplyResult> reapply;
    CompletableFuture<Response> get;
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      c.setAutoCommit(false);
      st.execute("LOCK TABLE " + MetricCompiler.viewName("door2150_cut") + " IN ACCESS EXCLUSIVE MODE");
      reapply = CompletableFuture.supplyAsync(() -> compiler.apply(parser.parse(narrow), narrow, null, 1L),
          TestThreads.OWN);
      awaitWaiters(c, 1);
      get = CompletableFuture.supplyAsync(() -> user("desk").get("/api/metrics/door2150_cut"), TestThreads.OWN);
      awaitWaiters(c, 2);
      c.rollback();
    }
    assertThat(reapply.get(30, TimeUnit.SECONDS)).isEqualTo(new MetricApplyResult.Applied(2, Optional.of("desk")));
    Response r = get.get(30, TimeUnit.SECONDS);
    assertThat(r.statusCode()).as(r.asString()).isEqualTo(409);
    assertThat(r.jsonPath().getString("error")).isEqualTo("metric door2150_cut changed while reading; retry");
    user("desk").get("/api/metrics/door2150_cut").then().statusCode(200)
        .body("columns", contains("orders", "_disputed")).body("definitionVersion", is(2));
  }

  /**
   * #2150 review: under the read's lock the view cannot change, so a view without its version, or a version without its
   * definition, is a fault: a 500, never a 409 asking for a retry that would never clear.
   */
  @Test
  void aViewWithoutItsVersionOrAVersionWithoutItsDefinitionIsAFault() {
    applied(metric("door2150_bare", "desk"), 1L);
    sql("COMMENT ON VIEW " + MetricCompiler.viewName("door2150_bare") + " IS NULL");
    user("desk").get("/api/metrics/door2150_bare").then().statusCode(500);

    applied(metric("door2150_lost", "desk"), 1L);
    sql("DELETE FROM core.metric_definition WHERE name = 'door2150_lost'");
    user("desk").get("/api/metrics/door2150_lost").then().statusCode(500);
  }

  /**
   * #2150 review: the data-as-of belongs to the version served. A re-apply landing after the read's commit and before
   * the freshness re-check is a 409 asking to retry, never v1's rows dated by what v2's view reads. Deterministic: the
   * freshness walk itself is where the re-apply lands.
   */
  @Test
  void aReapplyBetweenTheReadAndItsFreshnessCheckAsksToRetry() throws Exception {
    String yaml = metric("door2150_dated", "desk");
    applied(yaml, 1L);
    QuarkusMock.installMockForType(new ScopeFreshness() {
      @Override
      public Optional<Shown> shown(long tenantId, Collection<String> relations, SortedMap<String, Dated> metrics) {
        MetricApplyResult r = compiler.apply(parser.parse(yaml), yaml, null, 1L);
        assertThat(r).isEqualTo(new MetricApplyResult.Applied(2, Optional.of("desk")));
        return Optional.empty();
      }
    }, ScopeFreshness.class);
    Response r = user("desk").get("/api/metrics/door2150_dated");
    assertThat(r.statusCode()).as(r.asString()).isEqualTo(409);
    assertThat(r.jsonPath().getString("error")).isEqualTo("metric door2150_dated changed while reading; retry");
  }

  /**
   * #2150 review: the tenant deletes its metric, then hubadmin applies the name as shared, between the get's row and its
   * read: the owned version is filtered out by owner, a 409 asking to retry, never a 500.
   */
  @Test
  void aDeleteThenASharedReapplyDuringAGetAsksToRetry() throws Exception {
    String yaml = metric("door2150_taken", "desk");
    applied(yaml, 1L);
    MetricReader real = ClientProxy.unwrap(reader);
    QuarkusMock.installMockForType(new MetricReader() {
      @Override
      public MetricRows read(long tenant, String name, int cap, Optional<MetricDistributions.Plan> plan) {
        assertThat(compiler.delete(tenant, name, null)).isInstanceOf(MetricViewCompiler.MetricDelete.Deleted.class);
        assertThat(compiler.apply(parser.parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(MetricApplyResult.Applied.class);
        return real.read(tenant, name, cap, plan);
      }
    }, MetricReader.class);
    Response r = user("desk").get("/api/metrics/door2150_taken");
    assertThat(r.statusCode()).as(r.asString()).isEqualTo(409);
    assertThat(r.jsonPath().getString("error")).isEqualTo("metric door2150_taken changed while reading; retry");
  }

  /**
   * #2156: the read is one snapshot. A row committed on another connection between the catalogue read and the
   * {@code SELECT} is not in the rows, and the transaction says it is {@code repeatable read}.
   */
  @Test
  void the_metric_read_runs_in_one_repeatable_read_snapshot() throws Exception {
    rows(1, "('O1', 'open', 10, 'retail')");
    applied(metric("door2150_snap", "desk"), 1L);
    MetricReader real = ClientProxy.unwrap(reader);
    String[] isolation = new String[1];
    real.betweenReads = c -> {
      isolation[0] = Jdbc.queryOne(c, "isolation", "SELECT current_setting('transaction_isolation')", ps -> {},
          rs -> rs.getString(1)).orElseThrow();
      rows(1, "('O2', 'open', 20, 'retail')");   // committed on the admin pool, another connection
    };
    try {
      MetricReader.MetricRows read = real.read(1L, "door2150_snap", 100);
      assertThat(read.rows()).hasSize(1);
      assertThat(read.rows().get(0).get("total")).isEqualTo(new BigDecimal("10"));
    } finally {
      real.betweenReads = c -> {};
    }
    assertThat(isolation[0]).as("betweenReads ran").isEqualTo("repeatable read");
    // the row is there for the next read
    assertThat(reader.read(1L, "door2150_snap", 100).rows().get(0).get("total"))
        .isEqualTo(new BigDecimal("30"));
  }

  // ── a materialised metric's state (#2156) ─────────────────────────────────────────────────────

  /** A current generation: its rows, dated by its own {@code as_of}, never by a run that landed after the build. */
  @Test
  void current_answers_200_with_the_generation_date() {
    rows(1, "('O1', 'open', 10, 'retail')", "('O2', 'open', 20, 'retail')", "('O3', 'open', 5, 'b2b')");
    datedBy("2026-08-01T10:00:00Z");
    applied(materialised("door2150_mcur"), 1L);
    built("door2150_mcur");
    landed("2026-08-02T10:00:00Z");   // after the build: the generation does not hold its rows

    user("desk").get("/api/metrics/door2150_mcur").then().statusCode(200)
        .body("rows.segment", contains("b2b", "retail"))
        .body("rows.total", contains(5, 30))
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("materialization.state", is("current"))
        .body("materialization.computedAt", is(computedAt("door2150_mcur").toString()))
        .body("materialization", not(hasKey("since")))
        .body("materialization", not(hasKey("lastError")));
  }

  // ── spec.over_time (#2248) ────────────────────────────────────────────────────────────────────

  private static String series(String name) {
    return materialised(name) + """
          over_time:
            demande: { of: total, period: { week: ordered_on }, horizon: 4 }
        """;
  }

  /** The definition carries each over_time entry as stored: its rule, then its columns, each with its role. */
  @Test
  void definitionCarriesOverTimeWithRoles() {
    sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, ordered_on) VALUES "
        + "(1, 'O1', 'open', 10, 'retail', '2026-11-17')");
    datedBy("2026-11-25T10:00:00Z");
    applied(series("door2150_series"), 1L);
    built("door2150_series");

    user("desk").get("/api/metrics/door2150_series").then().statusCode(200)
        .body("definition.overTime.entry", contains("demande"))
        .body("definition.overTime[0].of", is("total"))
        .body("definition.overTime[0].horizon", is(4))
        .body("definition.overTime[0].definition", containsString("series of total by week of ordered_on"))
        .body("definition.overTime[0].columns.column", contains("demande_mean", "demande_stddev",
            "demande_period_start", "demande_period_end", "demande_period_count", "demande_coverage_as_of"))
        .body("definition.overTime[0].columns.role", contains("statistic", "statistic", "proof", "proof", "proof",
            "proof"))
        .body("definition", not(hasKey("across")));
  }

  /** #2249: the definition carries a preset's labels and its class column's role, as stored. */
  @Test
  void definitionCarriesTheXyzClass() {
    datedBy("2026-11-25T10:00:00Z");
    applied(materialised("door2150_xyz") + """
          over_time:
            xyz: { preset: xyz, of: total, period: { week: ordered_on }, horizon: 8 }
        """, 1L);
    built("door2150_xyz");

    user("desk").get("/api/metrics/door2150_xyz").then().statusCode(200)
        .body("definition.overTime[0].labels", contains("X", "Y", "Z"))
        .body("definition.overTime[0].columns.column", hasItems("xyz", "xyz_cv", "xyz_negative_periods"))
        .body("definition.overTime[0].columns[0].role", is("class"))
        .body("definition.overTime[0].definition", containsString("; class X when its cv"));
  }

  /**
   * #2249: an XYZ class alone is a classification the app can open: listed among the metric's classes, distributed
   * X, Y, Z and unclassified, and a class opened to its groups. By segment, weekly, 8 weeks before the coverage of
   * Wednesday 11-25 (09-28 … 11-16): steady, 10 a week (cv 0, X); bursty, 80 in its first week (cv √7, Z); recent,
   * three weeks only (no class). In the window, steady and bursty each hold 80 of the 160 classified: 50 % each,
   * though steady's 1 000 of August, before the window, makes its total 1 080 — the share is the window's.
   */
  @Test
  void anXyzClassAloneIsDistributedAndOpened() {
    List<String> rows = new ArrayList<>();
    rows.add("(1, 'S_old', 'open', 1000, 'steady', DATE '2026-08-05')");
    for (int w = 0; w < 8; w++)
      rows.add("(1, 'S" + w + "', 'open', 10, 'steady', DATE '2026-09-30' + " + (7 * w) + ")");
    rows.add("(1, 'B0', 'open', 80, 'bursty', DATE '2026-09-30')");
    for (int w = 0; w < 3; w++)
      rows.add("(1, 'R" + w + "', 'open', 5, 'recent', DATE '2026-11-04' + " + (7 * w) + ")");
    sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, ordered_on) VALUES "
        + String.join(", ", rows));
    datedBy("2026-11-25T10:00:00Z");
    applied(materialised("door2150_xyzd") + """
          over_time:
            xyz: { preset: xyz, of: total, period: { week: ordered_on }, horizon: 8 }
        """, 1L);
    built("door2150_xyzd");

    user("desk").get("/api/metrics").then().statusCode(200)
        .body("find { it.name == 'door2150_xyzd' }.cuts", contains("xyz"));
    user("desk").get("/api/metrics/door2150_xyzd").then().statusCode(200)
        .body("distributions", hasSize(1))
        .body("distributions[0].cuts[0].entry", is("xyz"))
        .body("distributions[0].cuts[0].measure", is("total"))
        .body("distributions[0].cuts[0].population", is(2))
        .body("distributions[0].cuts[0].unclassified", is(1))
        .body("distributions[0].cuts[0].classes.label", contains("X", "Y", "Z"))
        .body("distributions[0].cuts[0].classes.count", contains(1, 0, 1))
        .body("distributions[0].cuts[0].classes[0].countShare", equalTo(50.0f))
        .body("distributions[0].cuts[0].classes[2].share", equalTo(50.0f));
    user("desk").queryParam("class", "xyz:Z").get("/api/metrics/door2150_xyzd").then().statusCode(200)
        .body("rows.segment", contains("bursty"));
    // the unclassified open too, each with the proof of why: three periods, under the 8 a class needs
    user("desk").queryParam("unclassified", "xyz").get("/api/metrics/door2150_xyzd").then().statusCode(200)
        .body("rows.segment", contains("recent"))
        .body("rows[0].xyz", nullValue())
        .body("rows[0].xyz_period_count", is(3))
        .body("rows[0].xyz_cv", notNullValue());
  }

  /**
   * #2304: the definition carries each periods entry as stored: as written, its rule, its formulas with what they read,
   * then its columns, each with its role. Cut at 11-25 (UTC): the quarter's 55 complete days, against Q3's first 55.
   */
  @Test
  void definitionCarriesPeriodsWithRoles() {
    sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, ordered_on) VALUES "
        + "(1, 'O1', 'open', 10, 'retail', '2026-11-17')");
    datedBy("2026-11-25T10:00:00Z");
    applied(materialised("door2150_periods") + """
          periods:
            trimestre:
              on: ordered_on
              period: quarter
              compare: to_date
              measures: [total, orders]
              formulas:
                ecart: { formula: "total_current - total_previous", unit: EUR }
        """, 1L);
    built("door2150_periods");

    user("desk").get("/api/metrics/door2150_periods").then().statusCode(200)
        .body("definition.periods.entry", contains("trimestre"))
        .body("definition.periods[0].on", is("ordered_on"))
        .body("definition.periods[0].period", is("quarter"))
        .body("definition.periods[0].compare", is("to_date"))
        .body("definition.periods[0].span", is(1))
        .body("definition.periods[0].zone", is("UTC"))
        .body("definition.periods[0].definition",
            is("over ordered_on, the quarter to date against the previous quarter to the same day (UTC)"))
        .body("definition.periods[0].formulas.column", contains("trimestre_ecart"))
        .body("definition.periods[0].formulas[0].unit", is("EUR"))
        .body("definition.periods[0].formulas[0].reads", contains("trimestre_total_current", "trimestre_total_previous"))
        .body("definition.periods[0].formulas[0].definition", startsWith("formula(trimestre_total_current - "))
        .body("definition.periods[0].columns.column", contains("trimestre_total_current", "trimestre_total_previous",
            "trimestre_orders_current", "trimestre_orders_previous", "trimestre_ecart", "trimestre_current_start",
            "trimestre_current_end", "trimestre_previous_start", "trimestre_previous_end", "trimestre_days",
            "trimestre_coverage_as_of"))
        .body("definition.periods[0].columns.role", contains("current", "previous", "current", "previous", "formula",
            "bound", "bound", "bound", "bound", "days", "coverage"))
        .body("definition.periods[0].columns[0].unit", is("EUR"))
        .body("definition.periods[0].columns[0].meaning", is("total over the current window"))
        .body("rows[0].trimestre_days", is(55))
        .body("definition", not(hasKey("overTime")))
        .body("definition", not(hasKey("across")));
  }

  /** The coverage a result was cut at is the materialization's, even when no group has a row to carry it. */
  @Test
  void materializationCarriesTheCoverageEvenWithNoGroup() {
    datedBy("2026-11-25T10:00:00Z");
    applied(series("door2150_empty"), 1L);
    built("door2150_empty");

    user("desk").get("/api/metrics/door2150_empty").then().statusCode(200)
        .body("rows", hasSize(0))
        .body("materialization.coverageAsOf", is("2026-11-25T10:00:00Z"));
  }

  /** A metric without over_time says no coverage. */
  @Test
  void aMaterialisedMetricWithoutOverTimeSaysNoCoverage() {
    datedBy("2026-11-25T10:00:00Z");
    applied(materialised("door2150_plain"), 1L);
    built("door2150_plain");
    user("desk").get("/api/metrics/door2150_plain").then().statusCode(200)
        .body("materialization", not(hasKey("coverageAsOf")))
        .body("definition", not(hasKey("overTime")));
  }

  /**
   * #2400: beside {@code dataAsOf}, the source that holds it — named only to a caller who may read that connector through
   * its doors: an integrator holding its tags. A plain user, unscoped or not, and an integrator bound elsewhere read the
   * date with no name, as before. The JSON is the connector alone, no null beside it.
   */
  @Test
  void aLiveMetricNamesTheSourceHoldingItsDateToWhoMayReadTheConnector() {
    rows(1, "('O1', 'open', 10, 'retail')");
    datedBy("2026-08-01T10:00:00Z");
    applied(metric("door2150_held", "desk"), 1L);
    applied(metric("door2150_heldo", "other"), 1L);

    String body = integrator("desk").get("/api/metrics/door2150_held").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("dataAsOfHeldBy.connector", is("door2150"))
        .extract().asString();
    assertThat(body).contains("\"dataAsOfHeldBy\":{\"connector\":\"door2150\"}");
    given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_integrator", "lm_user"), null))
        .get("/api/metrics/door2150_heldo").then().statusCode(200).body("dataAsOfHeldBy.connector", is("door2150"));
    for (RequestSpecification noName : List.of(user("desk"),
        given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_user"), null))))
      noName.get("/api/metrics/door2150_held").then().statusCode(200)
          .body("dataAsOf", is("2026-08-01T10:00:00Z"))
          .body("$", not(hasKey("dataAsOfHeldBy")));
    integrator("other").get("/api/metrics/door2150_heldo").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("$", not(hasKey("dataAsOfHeldBy")));
  }

  /**
   * #2400: a materialised metric names the source its generation stored with its date; a generation from before the
   * holder was kept names none, and its date stays.
   */
  @Test
  void aMaterialisedMetricNamesTheSourceItsGenerationStored() {
    rows(1, "('O1', 'open', 10, 'retail')");
    datedBy("2026-08-01T10:00:00Z");
    applied(materialised("door2150_mheld"), 1L);
    built("door2150_mheld");

    integrator("desk").get("/api/metrics/door2150_mheld").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("dataAsOfHeldBy.connector", is("door2150"));
    user("desk").get("/api/metrics/door2150_mheld").then().statusCode(200).body("$", not(hasKey("dataAsOfHeldBy")));

    sql("UPDATE core.metric_generation SET as_of_held_by = NULL WHERE metric = 'door2150_mheld'");
    integrator("desk").get("/api/metrics/door2150_mheld").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("$", not(hasKey("dataAsOfHeldBy")));
  }

  /** A connector deleted since names nothing: the date stays as its generation holds it. */
  @Test
  void aConnectorDeletedSinceIsNamedNoMore() {
    rows(1, "('O1', 'open', 10, 'retail')");
    datedBy("2026-08-01T10:00:00Z");
    applied(materialised("door2150_mgone"), 1L);
    built("door2150_mgone");
    sql("UPDATE connector.connector SET deleted_at = now() WHERE id = '" + CONNECTOR + "'");

    integrator("desk").get("/api/metrics/door2150_mgone").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("$", not(hasKey("dataAsOfHeldBy")));
  }

  /** A live metric says no state: it has none. */
  @Test
  void a_live_metric_carries_no_materialization() {
    applied(metric("door2150_live", "desk"), 1L);
    user("desk").get("/api/metrics/door2150_live").then().statusCode(200).body("$", not(hasKey("materialization")));
  }

  /** An obligation pending over a current generation: that generation is served, said refreshing since its request. */
  @Test
  void refreshing_answers_200_with_since_and_last_error() {
    rows(1, "('O1', 'open', 10, 'retail')");
    applied(materialised("door2150_mref"), 1L);
    built("door2150_mref");
    Instant computed = computedAt("door2150_mref");
    request("door2150_mref");
    refreshes.ended(1L, "door2150_mref", due("door2150_mref").requestSeq(), 1, MaterializeOutcome.ERROR,
        "MetricMaterializer.build: statement timeout");

    user("desk").get("/api/metrics/door2150_mref").then().statusCode(200)
        .body("rows.total", contains(10))
        .body("materialization.state", is("refreshing"))
        .body("materialization.computedAt", is(computed.toString()))
        .body("materialization.since", is(requestedAt("door2150_mref").toString()))
        .body("materialization.lastError", is("MetricMaterializer.build: statement timeout"));
  }

  /**
   * No current generation at the version: a 503 saying since when it is owed, never a 200 with no rows. A tenant owed
   * one with no obligation yet (created after the apply, before the sweep) has no date to give: none is invented.
   */
  @Test
  void computing_answers_503_with_since_and_retry_after_60() {
    rows(1, "('O1', 'open', 10, 'retail')");
    applied(materialised("door2150_mcomp"), 1L);

    user("desk").get("/api/metrics/door2150_mcomp").then().statusCode(503)
        .header("Retry-After", "60")
        .body("error", is("metric not computed yet"))
        .body("since", is(requestedAt("door2150_mcomp").toString()));

    sql("DELETE FROM core.metric_refresh WHERE metric = 'door2150_mcomp'");
    user("desk").get("/api/metrics/door2150_mcomp").then().statusCode(503)
        .header("Retry-After", "60")
        .body("error", is("metric not computed yet"))
        .body("$", not(hasKey("since")));
  }

  /**
   * The Task 3 hook: a withdrawal committed between the read's catalogue (where the state is decided) and its
   * {@code SELECT}. One snapshot: the rows are the generation the state said current, never an empty 200; the next get
   * reads the withdrawal, a 503.
   */
  @Test
  void a_withdrawal_between_snapshot_start_and_read_never_yields_an_empty_200() {
    rows(1, "('O1', 'open', 10, 'retail')", "('O2', 'open', 5, 'b2b')");
    applied(materialised("door2150_mwd"), 1L);
    built("door2150_mwd");
    MetricReader real = ClientProxy.unwrap(reader);
    real.betweenReads = c -> Jdbc.transaction(adminDs, "MetricsResourceIT.withdraw",
        tx -> { refreshes.withdraw(tx, 1L, "door2150_mwd", 1, "purge"); });
    try {
      user("desk").get("/api/metrics/door2150_mwd").then().statusCode(200)
          .body("rows.segment", contains("b2b", "retail"))
          // read after the commit: it informs, the snapshot decided
          .body("materialization.state", is("refreshing"));
    } finally {
      real.betweenReads = c -> {};
    }
    user("desk").get("/api/metrics/door2150_mwd").then().statusCode(503)
        .body("since", is(requestedAt("door2150_mwd").toString()));
  }

  /** Until {@code n} sessions wait on {@code holder}'s locks; 30 seconds at most. */
  private void awaitWaiters(Connection holder, int n) throws InterruptedException {
    int pid = Jdbc.queryOne(holder, "pid", "SELECT pg_backend_pid()", ps -> {}, rs -> rs.getInt(1)).orElseThrow();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (Jdbc.queryOne(adminDs, "waiters", "SELECT count(DISTINCT pid) FROM pg_locks "
        + "WHERE NOT granted AND ? = ANY(pg_blocking_pids(pid))", ps -> ps.setInt(1, pid), rs -> rs.getLong(1))
        .orElseThrow() < n) {
      if (System.nanoTime() > deadline) throw new AssertionError(n + " session(s) never waited on the holder");
      Thread.sleep(20);
    }
  }

  // ── helpers ───────────────────────────────────────────────────────────────────────────────────

  private static String metric(String name, String scope) {
    return """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: %s
        spec:
          scope: %s
          title: Open orders
          source:
            entity: AcmeDoor2150
          by: [segment]
          measures:
            total:  { sum: amount, unit: EUR }
            orders: { count: rows }
        """.formatted(name, scope);
  }

  private static RequestSpecification user(String scope) {
    return user(scope, 1L);
  }

  private static RequestSpecification user(String scope, long tenant) {
    return given().auth().oauth2(NoBypassOidcProfile.token(Set.of("lm_user", "scope:" + scope), null, tenant));
  }

  private static RequestSpecification integrator(String scope) {
    return integrator(scope, 1L);
  }

  private static RequestSpecification integrator(String scope, long tenant) {
    return given().auth().oauth2(
        NoBypassOidcProfile.token(Set.of("lm_integrator", "lm_user", "scope:" + scope), null, tenant));
  }

  private static Response apply(RequestSpecification as, String yaml) {
    return as.config(YamlBody.CONFIG).contentType("application/yaml").body(yaml).post("/api/metrics/apply");
  }

  private void applied(String yaml, long tenant) {
    assertThat(compiler.apply(parser.parse(yaml), yaml, null, tenant)).isInstanceOf(MetricApplyResult.Applied.class);
  }

  private void invalid(String metric) {
    sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(metric));
    sql("UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'spec.measures.total: column amount "
        + "is gone' WHERE name = '" + metric + "'");
  }

  private void rows(long tenant, String... values) {
    for (String v : values)
      sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment) VALUES ("
          + tenant + ", " + v.substring(1));
  }

  /** The table written by a connector of tenant 1 whose last run landed at {@code endedAt}. */
  private void datedBy(String endedAt) {
    sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
        + "VALUES ('" + CONNECTOR + "', 1, 'door2150', 'jdbc-generic', '{}'::jsonb, true, ARRAY['desk'], "
        + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":100}'::jsonb)");
    sql("UPDATE connector.dynamic_table SET connector_id = '" + CONNECTOR + "' WHERE tenant_id = 1 "
        + "AND table_schema = 'connector' AND table_name = '" + TABLE + "'");
    landed(endedAt);
  }

  /** Another run of {@link #datedBy}'s connector, landed at {@code endedAt}, attesting its source then. */
  private void landed(String endedAt) {
    sql("INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, started_at, "
        + "ended_at, source_coverage_at) VALUES (1, '" + CONNECTOR + "', 'Completed', 'Incremental', 'test', '"
        + endedAt + "', '" + endedAt + "', '" + endedAt + "')");
  }

  /** {@link #metric} of scope {@code desk}, materialised: applied straight to the store. */
  private static String materialised(String name) {
    return metric(name, "desk").replace("  by: [segment]\n", "  materialize: true\n  by: [segment]\n");
  }

  /** Tenant 1's generation of {@code metric}, built and published from its pending obligation. */
  private void built(String metric) {
    assertThat(materializer.materialize(due(metric))).isEqualTo(MaterializeOutcome.PUBLISHED);
  }

  /** A run's event for tenant 1: an obligation pending at the metric's version. */
  private void request(String metric) {
    try (Connection c = adminDs.getConnection()) {
      refreshes.request(c, 1L, metric, store.find(1L, metric).orElseThrow().definitionVersion(), "run", null);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private MetricRefreshStore.Due due(String metric) {
    return Jdbc.queryOne(adminDs, "MetricsResourceIT.due", "SELECT tenant_id, metric, request_seq, definition_version, "
        + "attempts FROM core.metric_refresh WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, metric),
        rs -> new MetricRefreshStore.Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5)))
        .orElseThrow();
  }

  private Instant requestedAt(String metric) {
    return Jdbc.queryOne(adminDs, "MetricsResourceIT.requestedAt", "SELECT requested_at FROM core.metric_refresh "
        + "WHERE tenant_id = 1 AND metric = ?", ps -> ps.setString(1, metric), rs -> Jdbc.instant(rs, 1)).orElseThrow();
  }

  private Instant computedAt(String metric) {
    return Jdbc.queryOne(adminDs, "MetricsResourceIT.computedAt", "SELECT computed_at FROM core.metric_generation "
        + "WHERE tenant_id = 1 AND metric = ? AND current", ps -> ps.setString(1, metric), rs -> Jdbc.instant(rs, 1))
        .orElseThrow();
  }

  /** What a statement does on the holder's transaction. */
  private interface Change {
    void on(Statement st) throws Exception;
  }

  /**
   * A get of {@code metric} sent while another transaction holds its view exclusively; once the get waits on it, that
   * transaction drops the view, applies {@code change} and commits. The get's answer.
   */
  private Response racedGet(String metric, Change change) throws Exception {
    CompletableFuture<Response> get;
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      c.setAutoCommit(false);
      st.execute("LOCK TABLE " + MetricCompiler.viewName(metric) + " IN ACCESS EXCLUSIVE MODE");
      get = CompletableFuture.supplyAsync(() -> user("desk").get("/api/metrics/" + metric), TestThreads.OWN);
      LockWaits.awaitBlockedBy(adminDs, c);
      st.execute("DROP VIEW " + MetricCompiler.viewName(metric));
      change.on(st);
      c.commit();
    }
    return get.get(30, TimeUnit.SECONDS);
  }

  private void sql(String s) {
    execSql(adminDs, s);
  }
}
