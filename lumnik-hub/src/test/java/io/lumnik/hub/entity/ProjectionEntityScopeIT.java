package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.ask.DiscoveryService;
import io.lumnik.hub.ask.LeakGuard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

/**
 * #2142: a column kept from one audience by a projection entity. The connector carries {@code rh} only, so its table,
 * every column, is on the {@code rh} card alone; {@code annu2142} publishes the same table under {@code tous} without
 * the salary, applied by a tenant-wide integrator (#2048). A caller bound to {@code tous} reads the rest of the record
 * and reaches the salary through no read door: entity, view render, view detail, and the card the Ask writes SQL from.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class ProjectionEntityScopeIT {

  private static final String TABLE = "t_proj2142";
  private static final String RAW = "connector." + TABLE;
  private static final String PROJECTION = "connector.v_annu2142";
  private static final UUID HR = UUID.fromString("21420000-0000-0000-0000-0000000000a1");
  private static final UUID WIDE = UUID.fromString("21420000-0000-0000-0000-0000000000a2");

  @Inject DynamicTableWriter writer;
  @Inject EntityViewCompiler compiler;
  @Inject EntityRegistry registry;
  @Inject DiscoveryService discovery;
  @Inject SchemaCardStore cards;
  @Inject LeakGuard leakGuard;
  @Inject UserTransaction utx;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  @BeforeEach
  void hrWritesTheTableAndTwoEntitiesReadIt() {
    registry.all(1L);   // reproduces a suite where an earlier class already built the registry
    clean();
    sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
        + "VALUES ('" + HR + "', 1, 'proj-hr', 'jdbc-generic', '{}'::jsonb, true, ARRAY['rh'], "
        + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":100}'::jsonb)");
    write(List.<Map<String, Object>>of(
        Map.of("code", "E1", "nom", "Alice", "salaire", "4200"),
        Map.of("code", "E2", "nom", "Bruno", "salaire", "3900")));
    apply("emp2142", "[rh]", "{ code: code, nom: nom, salaire: salaire }");
    apply("annu2142", "[tous]", "{ code: code, nom: nom }");
    discovery.rediscover(1L, "rh");
    discovery.rediscover(1L, "tous");
  }

  @AfterEach
  void clean() {
    cards.delete(1L, "rh");
    cards.delete(1L, "tous");
    sql("DELETE FROM connector.entity_manifest WHERE name IN ('emp2142', 'annu2142')");
    sql("DROP VIEW IF EXISTS connector.\"v_emp2142\"");
    sql("DROP VIEW IF EXISTS connector.\"v_annu2142\"");
    sql("DELETE FROM connector.dynamic_table WHERE table_name = '" + TABLE + "'");
    sql("DROP TABLE IF EXISTS " + RAW);
    sql("DELETE FROM connector.connector_run WHERE connector_id IN ('" + HR + "', '" + WIDE + "')");
    sql("DELETE FROM connector.connector WHERE id IN ('" + HR + "', '" + WIDE + "')");
  }

  @Test
  void the_wide_audience_reads_the_projection_without_the_column() {
    as("tous").get("/api/entities/annu2142").then().statusCode(200)
        .body("code", containsInAnyOrder("E1", "E2"))
        .body("nom", containsInAnyOrder("Alice", "Bruno"))
        .body("$", everyItem(not(hasKey("salaire"))));
  }

  @Test
  void the_full_entity_is_refused_to_the_wide_audience() {
    as("tous").get("/api/entities/emp2142").then().statusCode(403).body("error", is("scope not granted"));
    as("rh").get("/api/entities/emp2142").then().statusCode(200)
        .body("salaire", containsInAnyOrder("4200", "3900"));
  }

  /** A view's manifest comes from the request body: the boundary is the card it resolves against, not `columns:`. */
  @Test
  void a_view_naming_the_column_is_refused_to_the_wide_audience() {
    viewAs("tous", PROJECTION, "[code, nom]").post("/api/views/render").then().statusCode(200);

    viewAs("tous", PROJECTION, "[code, salaire]").post("/api/views/render").then().statusCode(400)
        .body("error", containsString("column 'salaire' is not in the 'tous' schema"));
    viewAs("tous", PROJECTION, "[code, salaire]").queryParam("key", "E1")
        .post("/api/views/detail").then().statusCode(400)
        .body("error", containsString("column 'salaire' is not in the 'tous' schema"));
    viewAs("tous", RAW, "[code, salaire]").post("/api/views/render").then().statusCode(400)
        .body("error", containsString("is not in the 'tous' scope"));
  }

  /**
   * #2146: the projection is dated by the run of `rh`'s connector, which wrote its rows — not left undated because no
   * connector carries `tous`, nor dated by a newer connector of `tous` that wrote something else.
   */
  @Test
  void the_projection_is_dated_by_the_writer_of_its_rows() {
    run(HR, "2026-08-01T10:00:00Z");
    viewAs("tous", PROJECTION, "[code, nom]").post("/api/views/render").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"));

    sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
        + "VALUES ('" + WIDE + "', 1, 'proj-wide', 'jdbc-generic', '{}'::jsonb, true, ARRAY['tous'], "
        + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":100}'::jsonb)");
    run(WIDE, "2026-08-08T10:00:00Z");
    viewAs("tous", PROJECTION, "[code, nom]").post("/api/views/render").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"));
  }

  /**
   * #2400: the view's date names the connector holding it only to a caller who may read that connector through its
   * doors — an integrator holding `rh`, its tag. A plain `rh` user and a `tous` integrator read the same date with no
   * name, never the scope they would need.
   */
  @Test
  void the_source_holding_the_date_is_named_to_its_own_audience_only() {
    run(HR, "2026-08-01T10:00:00Z");
    viewAs(integrator("rh"), "rh", RAW, "[code, nom]").post("/api/views/render").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("dataAsOfHeldBy.connector", is("proj-hr"));
    viewAs("rh", RAW, "[code, nom]").post("/api/views/render").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("$", not(hasKey("dataAsOfHeldBy")));
    viewAs(integrator("tous"), "tous", PROJECTION, "[code, nom]").post("/api/views/render").then().statusCode(200)
        .body("dataAsOf", is("2026-08-01T10:00:00Z"))
        .body("$", not(hasKey("dataAsOfHeldBy")));
  }

  @Test
  void the_column_is_real_for_the_audience_that_holds_it() {
    viewAs("rh", RAW, "[code, salaire]").post("/api/views/render").then().statusCode(200)
        .body("rows.salaire", containsInAnyOrder("4200", "3900"));
  }

  /** What the Ask writes SQL from, and the guard that keeps the SQL on it. */
  @Test
  void the_wide_card_carries_no_table_holding_the_column() {
    SchemaCard tous = cards.load(1L, "tous").orElseThrow();
    assertThat(tous.tables()).extracting(SchemaCard.Table::name).containsExactly(PROJECTION);
    assertThat(tous.tables()).flatExtracting(SchemaCard.Table::columns).extracting(SchemaCard.Column::name)
        .doesNotContain("salaire");
    assertThat(cards.load(1L, "rh").orElseThrow().tables()).extracting(SchemaCard.Table::name).contains(RAW);

    assertThat(leakGuard.check("SELECT salaire FROM " + RAW, tous)).isPresent();
    assertThat(leakGuard.check("SELECT * FROM " + RAW, tous)).isPresent();
    assertThat(leakGuard.check("SELECT p.code FROM " + PROJECTION + " p JOIN " + RAW + " r USING (code)", tous))
        .isPresent();
    assertThat(leakGuard.check("SELECT code, nom FROM " + PROJECTION, tous)).isEmpty();

    // #2146: what the Ask dates its answer by — the projection, read as the hub rewrites it, quoted.
    assertThat(LeakGuard.declaredReads(
        "SELECT nom FROM (SELECT \"code\", \"nom\" FROM connector.\"v_annu2142\") AS \"v_annu2142\" LIMIT 500", tous))
        .containsExactly(PROJECTION);
  }

  private static RequestSpecification as(String scope) {
    return given().header("Authorization",
        "Bearer " + NoBypassOidcProfile.token(Set.of("lm_user", "scope:" + scope), null));
  }

  private static RequestSpecification integrator(String scope) {
    return given().header("Authorization",
        "Bearer " + NoBypassOidcProfile.token(Set.of("lm_integrator", "lm_user", "scope:" + scope), null));
  }

  /** A caller bound to {@code scope}, posting a view of that scope over {@code table}. */
  private static RequestSpecification viewAs(String scope, String table, String columns) {
    return viewAs(as(scope), scope, table, columns);
  }

  /** {@code caller} posting a view of {@code scope} over {@code table}. */
  private static RequestSpecification viewAs(RequestSpecification caller, String scope, String table, String columns) {
    String view = """
        apiVersion: apps.lumnik.io/v1
        kind: View
        metadata: { name: proj2142 }
        spec:
          scope: %s
          table: %s
          columns: %s
        """.formatted(scope, table, columns);
    return caller.config(YamlBody.CONFIG).contentType("application/yaml").body(view);
  }

  private void apply(String name, String scopes, String map) {
    String yaml = """
        kind: Entity
        name: %s
        scopes: %s
        match: [code]
        sources:
          - table: %s
            map: %s
        """.formatted(name, scopes, TABLE, map);
    EntityManifest manifest = new EntityManifestParser().parse(yaml);
    assertThat(compiler.apply(manifest, yaml, null, 1L)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
    registry.put(manifest, ManifestOwner.of(1L));   // as the apply door does: the read door asks the registry only
  }

  /** The rows committed as a run of the {@code rh} connector writes them. */
  private void write(List<Map<String, Object>> rows) {
    MappingTarget.Table spec = new MappingTarget.Table("connector", TABLE, true, MappingTarget.OnConflict.SKIP, List.of());
    List<Map<String, Object>> sys = rows.stream().map(r -> Map.<String, Object>of("_row_hash", r.get("code"),
        "_tenant", 1L, "_mapping", TABLE, "_run_id", UUID.randomUUID(), "_mapping_version", 1, "_source", "test"))
        .toList();
    runInTxAsSystem(utx, () -> writer.write(spec, rows, sys, 1L, HR));
  }

  /** A completed run that read a file written at {@code at}, ended a minute later: it attests {@code at} (#2343). */
  private void run(UUID connector, String at) {
    sql("INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, started_at, ended_at, "
        + "source_coverage_at) VALUES (1, '" + connector + "', 'Completed', 'Incremental', 'test', '" + at + "', '" + at
        + "'::timestamptz + interval '1 minute', '" + at + "')");
  }

  private void sql(String s) {
    execSql(adminDs, s);
  }
}
