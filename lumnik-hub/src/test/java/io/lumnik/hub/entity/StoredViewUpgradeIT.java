package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TenantReads;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2789: an Entity stored before a key of spaces stopped being one gives the new rows after the upgrade, with no new
 * apply; and only the tenants that had such a row see anything of it.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class StoredViewUpgradeIT {

  private static final long WITH_BLANKS = 1L;
  private static final long WITHOUT = 2789L;

  @Inject @DataSource("admin") AgroalDataSource adminDs;
  @Inject StoredViewUpgrade upgrade;
  @Inject EntityViewCompiler entities;
  @Inject MetricViewCompiler metrics;
  @Inject MetricMaterializer materializer;
  @Inject MetricRefreshStore refreshes;

  @BeforeEach
  void anEarlierHub() throws Exception {
    clean();
    execSql(adminDs, "INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (2789, 'bk2789', 'No blanks', NOW(), NOW())");
    EntitySourceTableFixture.create(adminDs, "t_bk_lines", "v_bk_line", "no", "label", "amount numeric");
    RegisteredTables.register(adminDs, "t_bk_lines", List.of(WITH_BLANKS, WITHOUT));
    execSql(adminDs, "INSERT INTO connector.t_bk_lines (tenant_id, no, amount) VALUES (1, 'A', 5), (1, '  ', 10), "
        + "(1, '  ', 20), (1, '', 40), (2789, 'A', 5)");
    entity("bk_line", "t_bk_lines", "no: no, label: label, amount: amount");
    entity("bk_over", "v_bk_line", "no: no, amount: amount");
    metric("bk_m", "bk_line");
    metric("bk_m_over", "bk_over");
    asCompiledBefore("bk_line");
    for (String m : List.of("bk_m", "bk_m_over"))
      for (long tenant : List.of(WITH_BLANKS, WITHOUT)) MetricBuilds.publish(adminDs, refreshes, materializer, tenant, m);
    assertThat(served("bk_m", WITH_BLANKS)).as("the lines of spaces fused, as before").isNotEqualTo("5");
  }

  @AfterEach
  void clean() {
    upgrade.forgetFailures();
    execSql(adminDs, "DELETE FROM core.entity_identity WHERE entity_type = 'bk_res'");
    entities.upgradeLockWait("2s");
    entities.afterUpgradeScan(() -> {});
    execSql(adminDs, "DROP VIEW IF EXISTS connector.v_bk_join");
    execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'bk_join'");
    execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = 'bk_m_by'");
    MetricBuilds.drop(adminDs, "bk_m_by");
    execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'bk-watch'");
    for (String m : List.of("bk_m", "bk_m_over", "bk_m_res")) MetricBuilds.drop(adminDs, m);
    for (String e : List.of("bk_over", "bk_line", "bk_gone", "bk_res")) {
      execSql(adminDs, "DROP VIEW IF EXISTS connector.v_" + e);
      execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
    }
    execSql(adminDs, "DROP TABLE IF EXISTS connector.t_bk_lines");
    execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = 't_bk_lines'");
    execSql(adminDs, "DELETE FROM identity.tenant WHERE id = 2789");
  }

  @Test
  void aStoredEntityGivesTheNewRowsWithNoNewApply() {
    assertThat(upgraded()).containsExactly("bk_line");

    assertThat(keys("bk_line")).containsExactly("A", "A");
    assertThat(keys("bk_over")).as("the view over it stays, and reads the new rows").containsExactly("A", "A");
    for (String m : List.of("bk_m", "bk_m_over")) {
      assertThat(served(m, WITH_BLANKS)).as(m + ": the old figure is not served again").isNull();
      assertThat(owed(m, WITH_BLANKS)).as(m).isTrue();
      assertThat(served(m, WITHOUT)).as(m + ": nothing changed for this tenant").isEqualTo("5");
      assertThat(owed(m, WITHOUT)).as(m).isFalse();
      MetricBuilds.publish(adminDs, refreshes, materializer, WITH_BLANKS, m);
      assertThat(served(m, WITH_BLANKS)).as(m).isEqualTo("5");
    }

    assertThat(upgraded()).as("once").isEmpty();
    assertThat(owed("bk_m", WITH_BLANKS)).isFalse();
  }

  /**
   * Review of #2791: a build before the view is compiled again reads the rows of spaces, so its counter does not say they
   * are left out, accepted or not; the figure and its counter change rule together. As long as it takes: a view that cannot
   * be compiled again keeps both.
   */
  @Test
  void theCounterFollowsTheRuleOfTheViewTheFigureIsReadFrom() {
    apply("bk_line", "t_bk_lines", "no: no, label: label, amount: amount", "    rows_without_key: accepted\n");
    asCompiledBefore("bk_line");
    execSql(adminDs, "INSERT INTO connector.t_bk_lines (tenant_id, no, amount) VALUES (1, NULL, 1000)");
    MetricBuilds.publish(adminDs, refreshes, materializer, WITH_BLANKS, "bk_m");
    assertThat(served("bk_m", WITH_BLANKS)).as("the lines of spaces are in it").isNotEqualTo("5");
    assertThat(leftOut("bk_m")).as("the one with no number at all").isEqualTo("connector.t_bk_lines 1 true");

    assertThat(upgraded()).containsExactly("bk_line");
    MetricBuilds.publish(adminDs, refreshes, materializer, WITH_BLANKS, "bk_m");
    assertThat(served("bk_m", WITH_BLANKS)).isEqualTo("5");
    assertThat(leftOut("bk_m")).isEqualTo("connector.t_bk_lines 4 true");
  }

  /** The mark beside the Entity may be wrong, when a hub from before rebuilt the view since: the counter reads the view. */
  @Test
  void theCounterReadsTheViewAndNotTheMarkBesideIt() {
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = 3 WHERE name = 'bk_line'");
    MetricBuilds.publish(adminDs, refreshes, materializer, WITH_BLANKS, "bk_m");

    assertThat(served("bk_m", WITH_BLANKS)).isNotEqualTo("5");
    assertThat(leftOut("bk_m")).isNull();
  }

  /** The one above is compiled again, the one beneath not yet: what the first leaves out are rows of the second's view. */
  @Test
  void anEntityOverOneOfAnEarlierFormCountsWhatItLeavesOutItself() {
    MetricBuilds.publish(adminDs, refreshes, materializer, WITH_BLANKS, "bk_m_over");

    assertThat(served("bk_m_over", WITH_BLANKS)).isEqualTo("5");
    assertThat(leftOut("bk_m_over")).as("the lines of spaces, fused beneath, and those of nothing")
        .isEqualTo("connector.v_bk_line 2 false");
  }

  /** What the current result of {@code metric} says it leaves out for tenant 1: table, rows, accepted. */
  private String leftOut(String metric) {
    return Jdbc.queryOne(adminDs, "leftOut", "SELECT (SELECT string_agg(concat_ws(' ', l ->> 'table', l ->> 'rows', l ->> "
        + "'accepted'), ', ') FROM jsonb_array_elements(left_out) l) FROM core.metric_generation WHERE current AND metric = ? "
        + "AND tenant_id = 1", ps -> ps.setString(1, metric), rs -> rs.getString(1)).orElse(null);
  }

  /** An apply compiles the form of this hub: there is nothing left to do for it. */
  @Test
  void anEntityAppliedAgainIsNotCompiledTwice() {
    entity("bk_line", "t_bk_lines", "no: no, label: label, amount: amount");

    assertThat(upgraded()).isEmpty();
    assertThat(keys("bk_line")).containsExactly("A", "A");
  }

  /**
   * Keyed by a column the Entity beneath does not key by: the blank is looked for where that one reads it. And one that
   * resolves its rows is looked at by its identity.
   */
  @Test
  void otherKeysAreLookedAtToo() {
    execSql(adminDs, "UPDATE connector.t_bk_lines SET label = CASE tenant_id WHEN 1 THEN 'x' ELSE ' ' END");
    entity("bk_over", "v_bk_line", "no: line, label: no, amount: amount");
    asCompiledBefore("bk_over");
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = 3 WHERE name = 'bk_line'");   // done already
    for (long tenant : List.of(WITH_BLANKS, WITHOUT)) MetricBuilds.publish(adminDs, refreshes, materializer, tenant, "bk_m_over");
    resolved("bk_res");
    metric("bk_m_res", "bk_res");
    asCompiledBefore("bk_res");
    for (long tenant : List.of(WITH_BLANKS, WITHOUT)) MetricBuilds.publish(adminDs, refreshes, materializer, tenant, "bk_m_res");

    assertThat(upgraded()).containsExactly("bk_over", "bk_res");

    assertThat(owed("bk_m_over", WITHOUT)).as("its label is blank").isTrue();
    assertThat(owed("bk_m_over", WITH_BLANKS)).as("its labels are not").isFalse();
    assertThat(owed("bk_m_res", WITH_BLANKS)).isTrue();
    assertThat(owed("bk_m_res", WITHOUT)).isFalse();
  }

  private void resolved(String name) {
    resolved(name, DeploymentTenancy.HUBADMIN_TENANT);
  }

  private void resolved(String name, long tenant) {
    String yaml = "kind: Entity\nname: " + name + "\nscopes: [desk]\nsources:\n  - table: t_bk_lines\n    map: { no: no, amount: amount }\n"
        + "resolution:\n  identity: { t_bk_lines: no }\n  cascade:\n    - id: no\n      exact: { fields: [no] }\n";
    entities.apply(new EntityManifestParser().parse(yaml), yaml, null, tenant);
  }

  /**
   * A sweep of a Process's subjects holds its watch, then reads the view on another connection: the upgrade waits for the
   * watch with the view still free, or the two would wait for each other and PostgreSQL would see no cycle.
   */
  @Test
  void theViewStaysReadableWhileTheUpgradeWaitsForAProcess() throws Exception {
    entities.upgradeLockWait("30s");
    execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
        + "'bk-watch', 'kind: Process', 'desk', 'connector.v_bk_line', 'decision.bk')");
    RowWatchFixture.observing(adminDs, WITH_BLANKS, "bk-watch");
    try (Connection sweep = adminDs.getConnection(); Statement st = sweep.createStatement()) {
      sweep.setAutoCommit(false);
      st.execute("SELECT 1 FROM core.process_row_watch w JOIN core.process_manifest m ON m.id = w.process_id "
          + "WHERE m.name = 'bk-watch' FOR KEY SHARE OF w");
      CompletableFuture<List<String>> upgraded = CompletableFuture.supplyAsync(this::upgraded, TestThreads.OWN);
      try {
        LockWaits.awaitBlockedBy(adminDs, sweep);
        try (Connection reader = adminDs.getConnection(); Statement read = reader.createStatement()) {
          read.execute("SET statement_timeout = '3s'");
          try {
            read.execute("SELECT count(*) FROM connector.v_bk_line");
          } finally {
            read.execute("RESET statement_timeout");
          }
        }
      } finally {
        sweep.rollback();
      }
      assertThat(upgraded.get(30, TimeUnit.SECONDS)).containsExactly("bk_line");
    }
  }

  /** Whoever reads the view for long holds it: the Entity is not given up, and not said to be done. */
  @Test
  void aBusyViewIsTriedAgainAtTheNextTurn() throws Exception {
    entities.upgradeLockWait("200ms");
    try (Connection export = adminDs.getConnection(); Statement st = export.createStatement()) {
      export.setAutoCommit(false);
      st.execute("SELECT count(*) FROM connector.v_bk_line");

      assertThat(upgraded()).isEmpty();
      assertThat(served("bk_m", WITH_BLANKS)).as("nothing is told of a view that did not change").isNotNull();
      export.rollback();
    }
    assertThat(upgraded()).containsExactly("bk_line");
  }

  /** The tenants are looked for, then the locks waited for: a run may land the first blank key of another in between. */
  @Test
  void aBlankKeyLandingMeanwhileIsToldToo() {
    entities.afterUpgradeScan(() -> {
      execSql(adminDs, "INSERT INTO connector.t_bk_lines (tenant_id, no, amount) VALUES (2789, '  ', 100)");
      MetricBuilds.publish(adminDs, refreshes, materializer, WITHOUT, "bk_m");
      assertThat(served("bk_m", WITHOUT)).as("computed on the view of before").isEqualTo("105");
    });

    assertThat(upgraded()).containsExactly("bk_line");

    assertThat(served("bk_m", WITHOUT)).isNull();
    assertThat(owed("bk_m", WITHOUT)).isTrue();
  }

  /** The Entity beneath could not be compiled again: what is told of the one above is not left to it. */
  @Test
  void anEntityOverOneThatFailsTellsForItself() {
    asCompiledBefore("bk_over");
    execSql(adminDs, "CREATE OR REPLACE VIEW connector.v_bk_line WITH (security_invoker = true) AS "
        + Jdbc.queryOne(adminDs, "def", "SELECT rtrim(pg_get_viewdef('connector.v_bk_line'::regclass), ';')", ps -> {},
            rs -> "SELECT d.*, 1 AS stranger FROM (" + rs.getString(1) + ") d").orElseThrow());

    assertThat(upgraded()).containsExactly("bk_over");

    assertThat(served("bk_m_over", WITH_BLANKS)).isNull();
    assertThat(owed("bk_m_over", WITHOUT)).isFalse();
  }

  /** A definition this hub does not read serves nothing, and holds no other. */
  @Test
  void anUnreadableEntityHoldsNoOther() {
    execSql(adminDs, "INSERT INTO connector.entity_manifest (name, yaml_text, scopes, view_form) VALUES ('bk_gone', "
        + "'kind: Entity', '{desk}', 2)");

    assertThat(upgraded()).containsExactly("bk_line");
    assertThat(owed("bk_m", WITH_BLANKS)).isTrue();
  }

  /** Its definition cannot be read, its view answers still, and over this one for all the hub knows: it is told. */
  @Test
  void whatIsBuiltOnAnUnreadableEntityIsTold() {
    execSql(adminDs, "UPDATE connector.entity_manifest SET yaml_text = 'kind: Entity' WHERE name = 'bk_over'");

    assertThat(upgraded()).containsExactly("bk_line");
    assertThat(served("bk_m_over", WITH_BLANKS)).isNull();
  }

  /** A joined metric that is invalid has no view to take its types from: the Entity's own has them still. */
  @Test
  void anEntityJoiningAnInvalidMetricIsCompiledAgain() {
    metric("bk_m_by", "bk_line", "  by: [no]\n");
    apply("bk_join", "t_bk_lines", "no: no, amount: amount",
        "joins:\n  - metric: bk_m_by\n    on: { no: no }\n    map: { total: all_lines }\n");
    asCompiledBefore("bk_join");
    execSql(adminDs, "DROP VIEW connector.metric_bk_m_by, core.metric_compute_bk_m_by");
    execSql(adminDs, "UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'test' WHERE name = 'bk_m_by'");

    assertThat(upgraded()).containsExactly("bk_join", "bk_line");
  }

  /** A hub from before V158 names no form: what it writes while this one starts is not taken for done. */
  @Test
  void aRowThatNamesNoFormIsOfAnEarlierOne() {
    execSql(adminDs, "INSERT INTO connector.entity_manifest (name, yaml_text) VALUES ('bk_gone', 'kind: Entity')");

    assertThat(entities.ofAnEarlierForm()).contains("bk_gone");
  }

  /** A hub from before still serves while this one starts: it applies the Entity again, and names no form. */
  @Test
  void anEntityAnEarlierHubAppliedSinceIsCompiledAgain() {
    assertThat(upgraded()).containsExactly("bk_line");
    asCompiledBefore("bk_line");
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = 3, view_form_at = updated_at, updated_at = now() "
        + "WHERE name = 'bk_line'");

    assertThat(upgraded()).containsExactly("bk_line");
    assertThat(keys("bk_line")).containsExactly("A", "A");
    assertThat(upgraded()).isEmpty();
  }

  /** The stored view is of any earlier hub, not of the last one: what else it lacks moves rows of tenants with no blank. */
  @Test
  void aViewThatDiffersByMoreThanTheKeyTellsEveryTenant() {
    String now = Jdbc.queryOne(adminDs, "def", "SELECT rtrim(pg_get_viewdef('connector.v_bk_line'::regclass), ';')", ps -> {},
        rs -> rs.getString(1)).orElseThrow();
    assertThat(now).contains("IS NOT NULL");
    execSql(adminDs, "CREATE OR REPLACE VIEW connector.v_bk_line WITH (security_invoker = true) AS "
        + now.replaceFirst("IS NOT NULL", "<> 'Z'"));

    assertThat(upgraded()).containsExactly("bk_line");
    assertThat(owed("bk_m", WITHOUT)).isTrue();
  }

  /**
   * #2890: a view of the last hub did not say its tenant. It is compiled again and nobody is told, blank keys or not: the rows
   * a reader of the hub sees are the same, and a metric applied again unchanged is the same definition. Its published view
   * says its tenant too.
   */
  @Test
  void aViewThatDidNotSayItsTenantIsCompiledAgainAndTellsNobody() {
    entity("bk_line", "t_bk_lines", "no: no, label: label, amount: amount");
    String line = definition("connector.v_bk_line");
    String published = definition("connector.metric_bk_m");
    execSql(adminDs, "CREATE OR REPLACE VIEW connector.v_bk_line WITH (security_invoker = true) AS " + unsaid(line));
    metric("bk_m", "bk_line");   // as the last hub did, over a view that does not say it
    execSql(adminDs, "CREATE OR REPLACE VIEW connector.metric_bk_m WITH (security_invoker = true) AS "
        + unsaid(definition("connector.metric_bk_m")));
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = 2 WHERE name = 'bk_line'");
    for (long tenant : List.of(WITH_BLANKS, WITHOUT)) MetricBuilds.publish(adminDs, refreshes, materializer, tenant, "bk_m");
    int version = version("bk_m");

    assertThat(upgraded()).containsExactly("bk_line");

    for (long tenant : List.of(WITH_BLANKS, WITHOUT)) assertThat(owed("bk_m", tenant)).isFalse();
    assertThat(definition("connector.v_bk_line")).isEqualTo(line);
    assertThat(published).contains("app.current_tenant");
    assertThat(definition("connector.metric_bk_m")).contains("app.current_tenant");
    metric("bk_m", "bk_line");
    assertThat(version("bk_m")).isGreaterThan(version);
    int again = version("bk_m");
    boolean same = Jdbc.transaction(adminDs, "same", c -> {
      return MetricViewCompiler.sameDefinition(c, "bk_m", version, again);
    });
    assertThat(same).as("applied again unchanged").isTrue();
    assertThat(upgraded()).isEmpty();
  }

  /** Its Entity cannot be compiled again, and the metric is invalid: its stored result keeps to a tenant all the same. */
  @Test
  void aPublishedViewSaysItsTenantWhateverBecomesOfItsEntity() {
    execSql(adminDs, "CREATE OR REPLACE VIEW connector.metric_bk_m WITH (security_invoker = true) AS "
        + unsaid(definition("connector.metric_bk_m")));
    execSql(adminDs, "UPDATE core.metric_manifest SET status = 'invalid', invalid_reason = 'test' WHERE name = 'bk_m'");
    execSql(adminDs, "ALTER TABLE connector.t_bk_lines RENAME COLUMN amount TO amount_moving");

    assertThat(upgraded()).as("the Entity waits").isEmpty();

    assertThat(definition("connector.metric_bk_m")).contains("app.current_tenant");
  }

  /** What is left is asked of the hub before a dump: an Entity given up after its tries is still counted. */
  @Test
  void theHealthSaysHowManyViewsAreLeft() {
    int others = upgrade.left() - 1;
    execSql(adminDs, "ALTER TABLE connector.t_bk_lines RENAME COLUMN amount TO amount_moving");
    for (int turn = 1; turn <= 4; turn++) upgraded();

    given().headers(TestIdentity.tenantAndUser(1)).get("/api/platform/health").then().statusCode(200)
        .body("views.status", equalTo("pending")).body("views.left", equalTo(others + 1));

    execSql(adminDs, "ALTER TABLE connector.t_bk_lines RENAME COLUMN amount_moving TO amount");
    upgrade.forgetFailures();
    assertThat(upgraded()).containsExactly("bk_line");
    assertThat(upgrade.left()).isEqualTo(others);
  }

  private String definition(String view) {
    return Jdbc.queryOne(adminDs, "definition", "SELECT rtrim(pg_get_viewdef(?::regclass), ';')", ps -> ps.setString(1, view),
        rs -> rs.getString(1)).orElseThrow();
  }

  private int version(String metric) {
    return Jdbc.queryOne(adminDs, "version", "SELECT definition_version FROM core.metric_manifest WHERE name = ?",
        ps -> ps.setString(1, metric), rs -> rs.getInt(1)).orElseThrow();
  }

  /** {@code definition}, as PostgreSQL prints it, without the tenant it says. */
  private static String unsaid(String definition) {
    String tenant = "\\([a-z_.]*tenant_id = \\(NULLIF\\(current_setting\\('app.current_tenant'::text, true\\), ''::text\\)\\)::bigint\\)";
    String without = definition.replaceAll(" AND " + tenant, "").replaceAll("WHERE " + tenant, "");
    assertThat(without).as(definition).isNotEqualTo(definition).doesNotContain("current_tenant");
    return without;
  }

  /** Stopped after the view was replaced: the next turn goes on from there, and tells once. */
  @Test
  void oneStoppedInBetweenGoesOnFromThere() {
    assertThat(upgraded()).containsExactly("bk_line");
    MetricBuilds.publish(adminDs, refreshes, materializer, WITH_BLANKS, "bk_m");
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = -3 WHERE name = 'bk_line'");
    AtomicInteger firstSteps = new AtomicInteger();
    entities.afterUpgradeScan(firstSteps::incrementAndGet);

    assertThat(upgraded()).containsExactly("bk_line");

    assertThat(firstSteps).as("the view is this hub's already").hasValue(0);
    assertThat(owed("bk_m", WITH_BLANKS)).isTrue();
    assertThat(upgraded()).isEmpty();
  }

  /** #2890: the last hub stopped in between, its view in its own form: nothing is skipped of this one's. */
  @Test
  void oneTheLastHubStoppedInBetweenIsCompiledAgain() {
    entity("bk_line", "t_bk_lines", "no: no, label: label, amount: amount");
    String line = definition("connector.v_bk_line");
    execSql(adminDs, "CREATE OR REPLACE VIEW connector.v_bk_line WITH (security_invoker = true) AS " + unsaid(line));
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = 0 WHERE name = 'bk_line'");

    assertThat(upgraded()).containsExactly("bk_line");

    assertThat(definition("connector.v_bk_line")).isEqualTo(line);
  }

  /** A shared Entity joining a shared metric: its Processes judge without the metric until its next result, which reaches all. */
  @Test
  void theRowsAJoinedMetricReachesAreJudgedAgainOnceItIsBack() {
    metric("bk_m_by", "bk_line", "  by: [no]\n");
    apply("bk_join", "t_bk_lines", "no: no, amount: amount",
        "joins:\n  - metric: bk_m_by\n    on: { no: no }\n    map: { total: all_lines }\n");
    execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = 'bk_m_by'");
    execSql(adminDs, "INSERT INTO core.metric_join_memory VALUES (1, 'bk_join', 'bk_m_by', 1, 1)");
    execSql(adminDs, "INSERT INTO core.metric_join_group VALUES (1, 'bk_join', 'bk_m_by', '\\x01', '{}', '\\x02')");

    assertThat(upgraded()).containsExactly("bk_line");

    assertThat(Jdbc.exists(adminDs, "reached", "SELECT 1 FROM core.metric_join_group WHERE metric = 'bk_m_by' AND tenant_id = 1 "
        + "AND values_digest = ''::bytea", ps -> {})).isTrue();
  }

  /** An apply cleans them too, of the tenant the Entity belongs to: another's rows under that name are not its to touch. */
  @Test
  void anApplyForgetsTheIdentitiesOfSpacesOfItsOwnerOnly() {
    for (long tenant : List.of(WITH_BLANKS, WITHOUT))
      execSql(adminDs, "INSERT INTO core.entity_identity (tenant_id, entity_type, source, source_id, state, decided_by, decided_at) "
          + "VALUES (" + tenant + ", 'bk_res', 't_bk_lines', '  ', 'unresolved_no_rule', 'automatic', now())");

    resolved("bk_res", WITH_BLANKS);

    assertThat(Jdbc.query(adminDs, "left", "SELECT tenant_id FROM core.entity_identity WHERE entity_type = 'bk_res'", ps -> {},
        rs -> rs.getLong(1))).containsExactly(WITHOUT);
  }

  /** One failure proves nothing: a run may have been changing the table. Once it passes, so does the Entity. */
  @Test
  void aFailureThatPassesIsNotHeldAgainstTheEntity() {
    execSql(adminDs, "ALTER TABLE connector.t_bk_lines RENAME COLUMN amount TO amount_moving");
    assertThat(upgraded()).isEmpty();
    execSql(adminDs, "ALTER TABLE connector.t_bk_lines RENAME COLUMN amount_moving TO amount");

    assertThat(upgraded()).containsExactly("bk_line");
  }

  /** An identity of spaces a hub from before wrote since the migration goes with the view. */
  @Test
  void anIdentityOfSpacesWrittenSinceGoes() {
    resolved("bk_res");
    asCompiledBefore("bk_res");
    for (String id : List.of("  ", "A"))
      execSql(adminDs, "INSERT INTO core.entity_identity (tenant_id, entity_type, source, source_id, state, decided_by, decided_at) "
          + "VALUES (1, 'bk_res', 't_bk_lines', '" + id + "', 'unresolved_no_rule', 'automatic', now())");

    assertThat(upgraded()).containsExactly("bk_line", "bk_res");

    assertThat(Jdbc.query(adminDs, "left", "SELECT source_id FROM core.entity_identity WHERE entity_type = 'bk_res'", ps -> {},
        rs -> rs.getString(1))).containsExactly("A");
  }

  /** What a turn compiled of this test's own: the database may hold what another wrote by hand. */
  private List<String> upgraded() {
    return upgrade.run().stream().filter(name -> name.startsWith("bk_")).toList();
  }

  /** One that cannot be compiled keeps its place for the next start, and never holds the others. */
  @Test
  void anEntityThatCannotBeCompiledDoesNotHoldTheOthers() {
    entity("bk_gone", "t_bk_lines", "no: no, amount: amount");
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = 1 WHERE name = 'bk_gone'");
    execSql(adminDs, "DROP VIEW connector.v_bk_gone");

    assertThat(upgraded()).containsExactly("bk_line");
    assertThat(entities.ofAnEarlierForm()).contains("bk_gone");
    entity("bk_gone", "t_bk_lines", "no: no, amount: amount");
    assertThat(entities.ofAnEarlierForm()).as("applied again").doesNotContain("bk_gone");
  }

  @Test
  void aMissingViewIsNotMade() {
    entity("bk_gone", "t_bk_lines", "no: no, amount: amount");
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = 1 WHERE name = 'bk_gone'");
    execSql(adminDs, "DROP VIEW connector.v_bk_gone");

    for (int turn = 1; turn <= 4; turn++) upgraded();
    assertThat(entities.ofAnEarlierForm()).as("not said to be done").contains("bk_gone");
    assertThat(Jdbc.exists(adminDs, "gone", "SELECT 1 WHERE to_regclass('connector.v_bk_gone') IS NOT NULL", ps -> {}))
        .as("never made behind its owner's back").isFalse();
  }

  /**
   * {@code entity}'s view as a hub before V158 left it: the statement its compiler wrote, which is this one's without the
   * rule (the golden files of both show nothing else between them).
   */
  private void asCompiledBefore(String entity) {
    String yaml = Jdbc.queryOne(adminDs, "yaml", "SELECT yaml_text FROM connector.entity_manifest WHERE name = ?",
        ps -> ps.setString(1, entity), rs -> rs.getString(1)).orElseThrow();
    EntityManifest m = new EntityManifestParser().parse(yaml);
    String create = Jdbc.transaction(adminDs, "compiled", c -> {
      return entities.buildStatements(m, EntityViewCompiler.compileSources(c, m, EntityViewCompiler.viewColumnTypes(c, entity),
          Map.of()));
    }).get(1);
    String before = create.replaceAll(" AND btrim\\(\\([^()]*\\)::text\\) <> ''", "");
    assertThat(before).isNotEqualTo(create).doesNotContain("btrim").startsWith("CREATE VIEW");
    execSql(adminDs, before.replaceFirst("CREATE VIEW", "CREATE OR REPLACE VIEW"));
    execSql(adminDs, "UPDATE connector.entity_manifest SET view_form = 1 WHERE name = '" + entity + "'");
  }

  /** Shared: applied from the hub's own tenant, read by both. */
  private void entity(String name, String table, String map) {
    apply(name, table, map, "");
  }

  private void apply(String name, String table, String map, String more) {
    String yaml = "kind: Entity\nname: " + name + "\nscopes: [desk]\nmatch: [no]\nsources:\n  - table: " + table
        + "\n    map: { " + map + " }\n" + more;
    entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
  }

  private void metric(String name, String entity) {
    metric(name, entity, "");
  }

  private void metric(String name, String entity, String by) {
    String yaml = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata: { name: %s }
        spec:
          scope: desk
          title: Lines
          source: { entity: %s }
          materialize: true
        %s  measures:
            total: { sum: amount, unit: EUR }
        """.formatted(name, entity, by);
    metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
  }

  /** Every tenant's: the admin role reads past row-level security. */
  /** What each tenant reads of the view, one after the other. */
  private List<String> keys(String entity) {
    return Jdbc.transaction(adminDs, "keys", c -> {
      List<String> keys = new ArrayList<>();
      for (long tenant : List.of(WITH_BLANKS, WITHOUT)) {
        TenantReads.name(c, tenant);
        keys.addAll(Jdbc.query(c, "keys", "SELECT no FROM connector.v_" + entity + " ORDER BY no", ps -> {}, rs -> rs.getString(1)));
      }
      return keys;
    });
  }

  private String served(String metric, long tenant) {
    return Jdbc.queryOne(adminDs, "served", "SELECT trim_scale((p.measures ->> 'total')::numeric)::text FROM "
        + "core.metric_point p JOIN core.metric_generation g ON g.id = p.generation_id WHERE g.current AND g.metric = ? "
        + "AND g.tenant_id = ?", ps -> {
          ps.setString(1, metric);
          ps.setLong(2, tenant);
        }, rs -> rs.getString(1)).orElse(null);
  }

  private boolean owed(String metric, long tenant) {
    return Jdbc.exists(adminDs, "owed", "SELECT 1 FROM core.metric_refresh WHERE metric = ? AND tenant_id = ?", ps -> {
      ps.setString(1, metric);
      ps.setLong(2, tenant);
    });
  }
}
