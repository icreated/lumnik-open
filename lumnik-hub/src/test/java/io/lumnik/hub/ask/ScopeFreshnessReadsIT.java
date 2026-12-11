package io.lumnik.hub.ask;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2146: "data as of" dates the rows read — what the connectors that wrote the relations an answer read attest, through
 * every entity view between them — never the connectors a scope's tag happens to name. An Entity may publish a table
 * under a scope its writer does not carry (#2048), and another connector of that scope writes something else. #2343:
 * over several writers, the oldest.
 */
@QuarkusTest
class ScopeFreshnessReadsIT {

  private static final UUID HR = UUID.fromString("21460000-0000-0000-0000-0000000000a1");
  private static final UUID ORDERS = UUID.fromString("21460000-0000-0000-0000-0000000000a2");
  private static final String EMPLOYEES = "t_fr2146emp";
  private static final String ORDERS_TABLE = "t_fr2146ord";
  private static final String MIXED = "t_Fr2146Mix";   // a JDBC target named Fr2146Mix: the hub keeps its case
  private static final String NOBODY = "t_fr2343nobody";   // a table of data no connector registered
  private static final String HUB_READ = "fr2343_hub_read";   // a view over a source and a hub table
  private static final String ORPHAN = "v_fr2349orphan";    // an Entity view no Entity holds any more

  @Inject ScopeFreshness freshness;
  @Inject DynamicTableWriter writer;
  @Inject EntityViewCompiler compiler;
  @Inject UserTransaction utx;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  @BeforeEach
  void hrWritesTheEmployeesAStaffConnectorWritesTheOrders() {
    clean();
    connector(HR, "fr2146-hr", "hr");
    connector(ORDERS, "fr2146-orders", "staff");
    write(HR, EMPLOYEES, Map.of("code", "E1", "name", "Alice"));
    write(ORDERS, ORDERS_TABLE, Map.of("order_no", "O1"));
    write(HR, MIXED, Map.of("code", "M1"));
    apply("fr2146dir", "[staff]", "table: " + EMPLOYEES + ", map: { code: code, name: name }");
    apply("fr2146dir2", "[staff]", "table: v_fr2146dir, map: { code: code, name: name }");
    run(HR, "2026-08-01T10:00:00Z");
    run(ORDERS, "2026-08-08T10:00:00Z");   // a week later, under the scope the directory is read in
  }

  @AfterEach
  void clean() {
    sql("DELETE FROM connector.entity_manifest WHERE name IN ('fr2146dir', 'fr2146dir2')");
    sql("DROP VIEW IF EXISTS connector.\"v_fr2146dir2\"");
    sql("DROP VIEW IF EXISTS connector.\"v_fr2146dir\"");
    sql("DROP VIEW IF EXISTS connector." + HUB_READ);
    sql("DROP VIEW IF EXISTS connector." + ORPHAN);
    sql("DROP TABLE IF EXISTS connector." + NOBODY);
    sql("DELETE FROM connector.dynamic_table WHERE table_name IN ('" + EMPLOYEES + "', '" + ORDERS_TABLE + "', '" + MIXED + "')");
    sql("DROP TABLE IF EXISTS connector.\"" + MIXED + "\"");
    sql("DROP TABLE IF EXISTS connector." + EMPLOYEES);
    sql("DROP TABLE IF EXISTS connector." + ORDERS_TABLE);
    sql("DELETE FROM connector.connector_run WHERE connector_id IN ('" + HR + "', '" + ORDERS + "')");
    sql("DELETE FROM connector.connector WHERE id IN ('" + HR + "', '" + ORDERS + "')");
  }

  @Test
  void an_entity_view_is_dated_by_the_writer_of_its_table_not_by_its_scope() {
    assertThat(freshness.asOf(1L, List.of("connector.v_fr2146dir")))
        .contains(Instant.parse("2026-08-01T10:00:00Z"));
  }

  @Test
  void an_entity_over_an_entity_view_reaches_the_table_beneath() {
    assertThat(freshness.asOf(1L, List.of("connector.v_fr2146dir2")))
        .contains(Instant.parse("2026-08-01T10:00:00Z"));
  }

  @Test
  void a_table_is_dated_by_its_own_writer() {
    assertThat(freshness.asOf(1L, List.of("connector." + EMPLOYEES)))
        .contains(Instant.parse("2026-08-01T10:00:00Z"));
  }

  /** #2343: an answer is as recent as its oldest source — one stuck feed holds the date. */
  @Test
  void several_relations_are_dated_by_their_oldest_writer() {
    assertThat(freshness.asOf(1L, List.of("connector.v_fr2146dir", "connector." + ORDERS_TABLE)))
        .contains(Instant.parse("2026-08-01T10:00:00Z"));
  }

  /** A table the hub created in mixed case is read, and dated, under the name its card gives it. */
  @Test
  void a_mixed_case_table_is_dated_under_its_own_name() {
    SchemaCard card = new SchemaCard("staff", List.of(new SchemaCard.Table("connector." + MIXED, "Mix",
        List.of(new SchemaCard.Column("code", "text", "Code")))));

    var reads = LeakGuard.declaredReads("SELECT code FROM connector.\"" + MIXED + "\"", card);

    assertThat(reads).containsExactly("connector." + MIXED);
    assertThat(freshness.asOf(1L, reads)).contains(Instant.parse("2026-08-01T10:00:00Z"));
  }

  /** #2343: a table of data no live connector writes has no date, so neither has what reads it with a dated one. */
  @Test
  void a_table_nobody_writes_leaves_no_date_beside_a_dated_one() {
    sql("CREATE TABLE connector." + NOBODY + " (code text)");

    assertThat(freshness.asOf(1L, List.of("connector." + EMPLOYEES, "connector." + NOBODY))).isEmpty();
  }

  /** A hub table beneath a view (an identity, a metric's points) is not a source: it holds no date back. */
  @Test
  void a_hub_table_beneath_a_view_is_no_source() {
    sql("CREATE VIEW connector." + HUB_READ + " AS SELECT e.code FROM connector." + EMPLOYEES + " e "
        + "WHERE NOT EXISTS (SELECT 1 FROM core.metric_generation g WHERE g.metric = e.code)");

    assertThat(freshness.asOf(1L, List.of("connector." + HUB_READ))).contains(Instant.parse("2026-08-01T10:00:00Z"));
  }

  /**
   * #2349: an Entity view whose Entity this tenant does not read may join a metric nobody can name: what it holds is
   * not dated, as a table nothing attests.
   */
  @Test
  void an_entity_view_no_entity_holds_leaves_no_date() {
    sql("CREATE VIEW connector." + ORPHAN + " AS SELECT code FROM connector." + EMPLOYEES);

    assertThat(freshness.asOf(1L, List.of("connector." + ORPHAN))).isEmpty();
  }

  @Test
  void another_tenants_runs_date_nothing_and_an_unknown_relation_dates_nothing() {
    assertThat(freshness.asOf(2L, List.of("connector.v_fr2146dir"))).isEmpty();
    assertThat(freshness.asOf(1L, List.of("connector.v_fr2146nowhere"))).isEmpty();
    assertThat(freshness.asOf(1L, List.of())).isEmpty();
  }

  private void connector(UUID id, String name, String tag) {
    sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
        + "VALUES ('" + id + "', 1, '" + name + "', 'csv-file', '{}'::jsonb, true, ARRAY['" + tag + "'], "
        + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
  }

  /** A completed run that read a file written at {@code at}, ended a minute later. */
  private void run(UUID connector, String at) {
    sql("INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, started_at, ended_at, "
        + "source_coverage_at) VALUES (1, '" + connector + "', 'Completed', 'Incremental', 'test', '" + at + "', '" + at
        + "'::timestamptz + interval '1 minute', '" + at + "')");
  }

  private void write(UUID connector, String table, Map<String, Object> row) {
    MappingTarget.Table spec = new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of());
    Map<String, Object> sys = Map.of("_row_hash", table, "_tenant", 1L, "_mapping", table,
        "_run_id", UUID.randomUUID(), "_mapping_version", 1, "_source", "test");
    runInTxAsSystem(utx, () -> writer.write(spec, List.of(row), List.of(sys), 1L, connector));
  }

  private void apply(String name, String scopes, String source) {
    String yaml = """
        kind: Entity
        name: %s
        scopes: %s
        match: [code]
        sources:
          - { %s }
        """.formatted(name, scopes, source);
    assertThat(compiler.apply(new EntityManifestParser().parse(yaml), yaml, null, 1L))
        .isInstanceOf(ScopeGuardedUpsert.Applied.class);
  }

  private void sql(String s) {
    execSql(adminDs, s);
  }
}
