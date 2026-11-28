package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.ask.DiscoveryService;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.restassured.RestAssured.given;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2150: the stored cards follow every metric change. A card is stored BEFORE each change (one {@code rediscover} in
 * the setup), the change is made, and the stored card is read without another {@code rediscover}. The entity is
 * shared (applied from the hub's own tenant), so an entity event rebuilds tenant 1's card after the request: those
 * cases poll the card with a bounded deadline.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class MetricCardsIT {

  private static final String TABLE = "t_cards2150";
  private static final String ENTITY = "acmecards2150";
  private static final String METRIC = "cards2150_open";
  private static final String CARD_ENTRY = "connector.metric_" + METRIC;
  private static final Duration WAIT = Duration.ofSeconds(30);

  private static final String ENTITY_YAML = """
      kind: Entity
      name: AcmeCards2150
      scopes: [%s]
      match: [order_no]
      sources:
        - table: t_cards2150
          map: { order_no: order_no, status: status, %s segment: segment }
      """;
  private static final String BOTH = "desk, other";
  private static final Set<String> SUPERADMIN = Set.of("lm_admin", "lm_integrator", "lm_user", "lm_superadmin");
  private static final Set<String> INTEGRATOR = Set.of("lm_integrator", "lm_user");

  @Inject MetricViewCompiler compiler;
  @Inject EntityViewCompiler entities;
  @Inject DiscoveryService discovery;
  @Inject SchemaCardStore cards;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  private final MetricManifestParser parser = new MetricManifestParser();

  @BeforeEach
  void aSharedEntityAndACardPerScope() throws Exception {
    clean();
    EntitySourceTableFixture.create(adminDs, TABLE, "v_" + ENTITY, "order_no", "status", "amount numeric", "segment");
    applyEntity("amount: amount,");
    rediscover("desk");
    rediscover("other");
    assertThat(cardHas("desk", CARD_ENTRY)).isFalse();
  }

  @AfterEach
  void clean() {
    sql("DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
    sql("DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
    sql("DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
    sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_" + ENTITY));
    sql("DELETE FROM connector.entity_manifest WHERE name = '" + ENTITY + "'");
    sql("DROP TABLE IF EXISTS connector." + TABLE);
    sql("DELETE FROM connector.schema_card WHERE scope IN ('desk', 'other')");
  }

  private static final long STRANGER = 9L;

  @Test
  void applyAddsTheEntry() {
    apply("desk");

    assertThat(cardHas("desk", CARD_ENTRY)).isTrue();
    assertThat(cardHas("other", CARD_ENTRY)).isFalse();
  }

  @Test
  void reapplyToAnotherScopeRemovesItFromTheOldCardAtOnce() {
    apply("desk");
    assertThat(cardHas("desk", CARD_ENTRY)).isTrue();

    apply("other");

    assertThat(cardHas("desk", CARD_ENTRY)).isFalse();
    assertThat(cardHas("other", CARD_ENTRY)).isTrue();
  }

  @Test
  void deleteRemovesIt() {
    apply("desk");
    assertThat(cardHas("desk", CARD_ENTRY)).isTrue();

    metricDoorDelete().then().statusCode(204);

    assertThat(cardHas("desk", CARD_ENTRY)).isFalse();
  }

  /** The door refreshes the cards, after its commit: the compiler alone changes the metric and leaves every card. */
  @Test
  void theCompilerAloneLeavesTheCards() {
    assertThat(compiler.apply(parser.parse(yaml("desk")), yaml("desk"), null, 1L))
        .isInstanceOf(MetricApplyResult.Applied.class);
    assertThat(cardHas("desk", CARD_ENTRY)).as("compiled, no card refreshed").isFalse();

    assertThat(compiler.delete(1L, METRIC, null)).isInstanceOf(MetricViewCompiler.MetricDelete.Deleted.class);
    apply("desk");
    assertThat(cardHas("desk", CARD_ENTRY)).as("through the door").isTrue();
  }

  @Test
  void invalidationRemovesIt() throws Exception {
    apply("desk");
    assertThat(cardHas("desk", CARD_ENTRY)).isTrue();

    entityDoor(BOTH, "").then().statusCode(200);   // the measured column is gone

    awaitCard("desk", CARD_ENTRY, false);
  }

  @Test
  void validAgainPutsItBack() throws Exception {
    apply("desk");
    entityDoor(BOTH, "").then().statusCode(200);
    awaitCard("desk", CARD_ENTRY, false);

    entityDoor(BOTH, "amount: amount,").then().statusCode(200);

    awaitCard("desk", CARD_ENTRY, true);
  }

  /**
   * The hard case of one refresh per entity event: a re-apply drops a scope, which invalidates the metric of that
   * scope; the old scope's card, which the entity left too, stops offering the metric view.
   */
  @Test
  void anEntityLeavingAScopeTakesItsMetricOffThatCard() throws Exception {
    apply("other");
    assertThat(cardHas("other", CARD_ENTRY)).isTrue();

    entityDoor("desk", "amount: amount,").then().statusCode(200);

    assertThat(status()).isEqualTo("invalid");
    awaitCard("other", CARD_ENTRY, false);
    awaitCard("other", "connector.v_" + ENTITY, false);
  }

  /**
   * The metric's scope is its owner's: another tenant's card of that scope, which lists nothing of the entity nor of
   * the metric, is neither listed for the rebuild nor rebuilt.
   */
  @Test
  void anotherTenantsCardOfTheMetricsScopeIsNotRebuilt() throws Exception {
    apply("other");
    strangersCard("other");

    assertThat(cards.cardsListingAnyOrIn(List.of("connector.v_" + ENTITY, CARD_ENTRY), List.of("desk"),
        List.of(new SchemaCardStore.Held(1L, "other"))))
        .contains(new SchemaCardStore.Held(1L, "other"))
        .doesNotContain(new SchemaCardStore.Held(STRANGER, "other"));

    entityDoor("desk", "amount: amount,").then().statusCode(200);
    awaitCard("other", CARD_ENTRY, false);
    Thread.sleep(1_000);   // the same asynchronous rebuild as tenant 1's: it would have run by now

    assertThat(strangersCardUntouched("other")).as("still there, never rebuilt").isTrue();
  }

  /**
   * The metric door too: a metric tenant 1 owns is read by tenant 1 only, so its apply and its delete rebuild tenant
   * 1's card of its scope and leave another tenant's card of that scope, which lists nothing of it.
   */
  @Test
  void theMetricDoorLeavesAnotherTenantsCardOfItsScope() throws Exception {
    strangersCard("desk");

    apply("desk");
    assertThat(cardHas("desk", CARD_ENTRY)).isTrue();
    metricDoorDelete().then().statusCode(204);
    assertThat(cardHas("desk", CARD_ENTRY)).isFalse();
    Thread.sleep(1_000);   // another tenant's rebuild is asynchronous: it would have run by now

    assertThat(strangersCardUntouched("desk")).as("still there, never rebuilt").isTrue();
  }

  /** Tenant 9's card of the scope, listing nothing of the entity nor of the metric, dated 2000-01-01. */
  private void strangersCard(String scope) {
    sql("INSERT INTO connector.schema_card (tenant_id, scope, source_type, card, discovered, updated_at) VALUES ("
        + STRANGER + ", '" + scope + "', 'jdbc', '{\"scope\":\"" + scope + "\",\"tables\":[{\"name\":"
        + "\"connector.v_elsewhere\",\"label\":\"Elsewhere\",\"columns\":[]}]}'::jsonb, true, '2000-01-01T00:00:00Z')");
  }

  /** Tenant 9's card of the scope is still there, and still dated 2000-01-01: never rebuilt. */
  private boolean strangersCardUntouched(String scope) {
    return Jdbc.queryOne(adminDs, "MetricCardsIT.stranger", "SELECT updated_at = '2000-01-01T00:00:00Z'::timestamptz "
        + "FROM connector.schema_card WHERE tenant_id = ? AND scope = ?", ps -> {
          ps.setLong(1, STRANGER);
          ps.setString(2, scope);
        }, rs -> rs.getBoolean(1)).orElse(false);
  }

  @Test
  void rediscoverKeepsIt() {
    apply("desk");

    rediscover("desk");

    assertThat(cardHas("desk", CARD_ENTRY)).isTrue();
  }

  /** Through the metric door, as tenant 1: what refreshes the cards, once the apply has committed. */
  private void apply(String scope) {
    given().config(YamlBody.CONFIG).header("Authorization", "Bearer " + NoBypassOidcProfile.token(INTEGRATOR, null, 1L))
        .contentType("application/yaml").body(yaml(scope)).post("/api/metrics/apply").then().statusCode(200);
  }

  private static String yaml(String scope) {
    return """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: %s
        spec:
          scope: %s
          title: Open orders
          source:
            entity: AcmeCards2150
          by: [segment]
          measures:
            total:  { sum: amount, unit: EUR }
        """.formatted(METRIC, scope);
  }

  /** The metric door's delete, as tenant 1. */
  private static Response metricDoorDelete() {
    return given().header("Authorization", "Bearer " + NoBypassOidcProfile.token(INTEGRATOR, null, 1L))
        .delete("/api/metrics/" + METRIC);
  }

  /** Through the door, as the hub's own tenant (the entity is shared): what refreshes the cards after the event. */
  private static Response entityDoor(String scopes, String amountMapping) {
    return given().config(YamlBody.CONFIG)
        .header("Authorization", "Bearer " + NoBypassOidcProfile.token(SUPERADMIN, null, DeploymentTenancy.HUBADMIN_TENANT))
        .contentType("application/yaml").body(ENTITY_YAML.formatted(scopes, amountMapping))
        .post("/api/entities/apply");
  }

  private String status() {
    return Jdbc.queryOne(adminDs, "MetricCardsIT.status", "SELECT status FROM core.metric_manifest WHERE name = ?",
        ps -> ps.setString(1, METRIC), rs -> rs.getString(1)).orElseThrow();
  }

  private void applyEntity(String amountMapping) {
    String yaml = ENTITY_YAML.formatted(BOTH, amountMapping);
    assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
        .isInstanceOf(ScopeGuardedUpsert.Applied.class);
  }

  private void rediscover(String scope) {
    TenantScope.get(1L, () -> discovery.rediscover(1L, scope));
  }

  /** Whether tenant 1's stored card of the scope lists the table; false when there is no card. */
  private boolean cardHas(String scope, String table) {
    return Jdbc.exists(adminDs, "MetricCardsIT.cardHas", "SELECT 1 FROM connector.schema_card WHERE tenant_id = 1 "
        + "AND scope = ? AND card -> 'tables' @> jsonb_build_array(jsonb_build_object('name', ?::text))",
        ps -> { ps.setString(1, scope); ps.setString(2, table); });
  }

  /** The card follows after the request (another tenant's rebuild is asynchronous): poll, bounded. */
  private void awaitCard(String scope, String table, boolean listed) throws InterruptedException {
    BooleanSupplier done = () -> cardHas(scope, table) == listed;
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (!done.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(50);
    assertThat(cardHas(scope, table)).as("card of %s lists %s", scope, table).isEqualTo(listed);
  }

  private void sql(String s) {
    execSql(adminDs, s);
  }
}
