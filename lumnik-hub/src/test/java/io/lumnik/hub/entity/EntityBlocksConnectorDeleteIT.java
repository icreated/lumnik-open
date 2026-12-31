package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.extraction.spi.search.ProjectionSink;
import io.lumnik.hub.search.ProjectionSinkGate;
import io.lumnik.hub.search.mark.SearchProjectionRunHook;
import io.lumnik.hub.search.projection.ProjectionTickPaused;
import io.lumnik.hub.sql.TableLock;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.SharedEntities;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.searchIndex;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * The WOW take-down: a connector whose dynamic table feeds a fused entity cannot be deleted
 * out from under the view — that would be the anonymous 500 the audit found (Postgres refuses
 * {@code DROP TABLE} while {@code v_<entity>} depends on it). The delete is refused with a NAMED
 * 409 that points at the resolution, and {@code lm entity delete} is that resolution: remove the
 * entity, then the connector deletes cleanly.
 *
 * <p>A bare {@code @QuarkusTest}, deliberately (not {@code RlsEnforcedProfile}): the refusal query
 * ({@code viewedTables}), purge and the compiler all run on the admin (BYPASSRLS) datasource, so
 * the RLS posture is not what is under test here — the drop-ordering and the message are.
 */
@QuarkusTest
@ExtendWith(ProjectionTickPaused.class)
class EntityBlocksConnectorDeleteIT {

  private static final long OTHER = 2L;

  @Inject ConnectorEngine engine;
  @Inject ConnectorRepository connectors;
  @Inject ConnectorEndpointRepository endpoints;
  @Inject EntityRegistry registry;
  @Inject UserTransaction utx;
  @InjectSpy SearchProjectionRunHook searchMarks;

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  String suffix;
  String csvName;     // endpoint target name -> physical table connector.t_<csvName>
  String csvTable;    // connector.t_<csvName>
  String entityName;  // -> view connector.v_<entityName>
  Path csvFile;

  @BeforeEach
  void setup() throws Exception {
    suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    csvName = "bcd_" + suffix;
    csvTable = "t_" + csvName;
    entityName = "cust_" + suffix;

    csvFile = Files.createTempFile("bcd_", ".csv");
    csvFile.toFile().deleteOnExit();
    Files.writeString(csvFile, "code,cname\nC-1,Alice\nC-2,Bob\n");

    execSql(adminDs, "DROP VIEW IF EXISTS connector.\"v_" + entityName + "\"");
    execSql(adminDs, "DROP TABLE IF EXISTS connector.\"" + csvTable + "\"");
  }

  @AfterEach
  void cleanup() {
    execSql(adminDs, "DROP VIEW IF EXISTS connector.\"v_" + entityName + "\"");
    execSql(adminDs, "DROP TABLE IF EXISTS connector.\"" + csvTable + "\"");
    execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + entityName + "'");
    execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = '" + csvTable + "'");
  }

  @Test
  void connector_delete_is_refused_while_an_entity_reads_its_table_then_succeeds_after_entity_delete() {
    UUID csvConn = seedCsvConnector();
    RunStatus run = TenantContext.callAsSystem(() -> engine.runSync(csvConn, new RunTrigger.Manual(1L)));
    assertThat(run).as("CSV run: %s", run).isInstanceOf(RunStatus.Completed.class);
    assertThat(scalar(adminDs, "SELECT count(*) FROM information_schema.tables "
        + "WHERE table_schema='connector' AND table_name='" + csvTable + "'")).isEqualTo(1L);

    applyEntity();

    // The take-down, blocked: deleting the connector would drop the table the view depends on.
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + csvConn)
        .then().statusCode(409)
        .body("error", containsString(entityName))
        .body("error", containsString("lm entity delete"));

    // The connector and its table survive the refusal.
    assertThat(scalar(adminDs, "SELECT count(*) FROM connector.connector WHERE id='" + csvConn + "'"))
        .as("refused delete must leave the connector").isEqualTo(1L);
    assertThat(scalar(adminDs, "SELECT count(*) FROM information_schema.tables "
        + "WHERE table_schema='connector' AND table_name='" + csvTable + "'"))
        .as("refused delete must leave the table").isEqualTo(1L);

    // The resolution: remove the entity.
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/entities/" + entityName)
        .then().statusCode(204);
    assertThat(scalar(adminDs, "SELECT count(*) FROM connector.entity_manifest WHERE name='" + entityName + "'"))
        .as("entity delete must remove the manifest row").isEqualTo(0L);
    assertThat(scalar(adminDs, "SELECT count(*) FROM information_schema.views "
        + "WHERE table_schema='connector' AND table_name='v_" + entityName + "'"))
        .as("entity delete must drop the view").isEqualTo(0L);

    // Now the connector deletes cleanly.
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + csvConn)
        .then().statusCode(204);
    assertThat(scalar(adminDs, "SELECT count(*) FROM information_schema.tables "
        + "WHERE table_schema='connector' AND table_name='" + csvTable + "'"))
        .as("connector delete now drops the table").isEqualTo(0L);
  }

  @Test
  void a_foreign_view_over_the_table_is_refused_as_a_view_to_drop_not_a_dead_end_entity_gesture() {
    UUID csvConn = seedCsvConnector();
    TenantContext.callAsSystem(() -> engine.runSync(csvConn, new RunTrigger.Manual(1L)));
    // A DBA's own view over the connector's table — NOT an entity view, so no lm entity delete fixes it.
    String foreignView = "reporting_" + suffix;
    execSql(adminDs, "CREATE VIEW connector.\"" + foreignView + "\" AS SELECT * FROM connector.\"" + csvTable + "\"");
    try {
      given().headers(TestIdentity.tenantAndUser(1))
          .when().delete("/api/platform/connectors/" + csvConn)
          .then().statusCode(409)
          .body("error", containsString(foreignView))
          .body("error", containsString("drop it first"))
          .body("error", not(containsString("lm entity delete")));
    } finally {
      execSql(adminDs, "DROP VIEW IF EXISTS connector.\"" + foreignView + "\"");
    }
  }

  @Test
  void entity_delete_on_an_unknown_name_is_a_named_404() {
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/entities/no_such_entity_" + suffix)
        .then().statusCode(404)
        .body("error", containsString("no_such_entity_" + suffix));
  }

  @Test
  void a_materialized_view_over_the_table_also_blocks_the_delete() {
    UUID csvConn = seedCsvConnector();
    TenantContext.callAsSystem(() -> engine.runSync(csvConn, new RunTrigger.Manual(1L)));
    // A materialized view depends on the table just as a plain one does, and a DROP TABLE fails on
    // it too — the preflight must see relkind 'm', not only 'v'.
    String mv = "mv_" + suffix;
    execSql(adminDs, "CREATE MATERIALIZED VIEW connector.\"" + mv + "\" AS SELECT * FROM connector.\"" + csvTable + "\"");
    try {
      given().headers(TestIdentity.tenantAndUser(1))
          .when().delete("/api/platform/connectors/" + csvConn)
          .then().statusCode(409)
          .body("error", containsString(mv))
          .body("error", containsString("drop it first"));
    } finally {
      execSql(adminDs, "DROP MATERIALIZED VIEW IF EXISTS connector.\"" + mv + "\"");
    }
  }

  @Test
  void entity_delete_reloads_a_stale_registry_before_returning_404() {
    UUID csvConn = seedCsvConnector();
    TenantContext.callAsSystem(() -> engine.runSync(csvConn, new RunTrigger.Manual(1L)));
    applyEntity();
    // Simulate a second hub instance whose in-memory map never loaded this entity: the row + view
    // are in the DB, but the cache is cold. A naive delete would 404; the reload-on-miss must not.
    registry.remove(entityName);
    assertThat(registry.findHubwide(entityName)).as("cache is cold for this entity").isNull();

    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/entities/" + entityName)
        .then().statusCode(204);
    assertThat(scalar(adminDs, "SELECT count(*) FROM connector.entity_manifest WHERE name='" + entityName + "'"))
        .as("the stale cache reloaded and the real row was deleted").isEqualTo(0L);
  }

  @Test
  void connector_delete_names_the_entity_even_when_the_registry_cache_is_cold() {
    UUID csvConn = seedCsvConnector();
    TenantContext.callAsSystem(() -> engine.runSync(csvConn, new RunTrigger.Manual(1L)));
    applyEntity();
    // Cold cache on this "instance": the classification must still recognise connector.v_<name> as
    // ours (reload on miss), not fall back to the foreign-view "drop it first".
    registry.remove(entityName);
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + csvConn)
        .then().statusCode(409)
        .body("error", containsString("lm entity delete " + entityName))
        .body("error", not(containsString("drop it first")));
  }

  /**
   * #2050: the entity reading the table is another tenant's, or shared. The refusal names the gesture that works, and
   * never another tenant's entity.
   */
  @Test
  void connector_delete_names_who_removes_an_entity_this_tenant_does_not_own() {
    UUID csvConn = seedCsvConnector();
    TenantContext.callAsSystem(() -> engine.runSync(csvConn, new RunTrigger.Manual(1L)));
    applyEntity();

    execSql(adminDs, "UPDATE connector.entity_manifest SET owner_tenant_id = 20502 WHERE name = '" + entityName + "'");
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + csvConn)
        .then().statusCode(409)
        .body("error", containsString("an entity of another tenant — the hub's operator removes it first, acting as"))
        .body("error", not(containsString(entityName)));

    execSql(adminDs, "UPDATE connector.entity_manifest SET owner_tenant_id = NULL WHERE name = '" + entityName + "'");
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + csvConn)
        .then().statusCode(409)
        .body("error", containsString("the shared entity " + entityName + " — the hub's operator removes it first"));
  }

  /**
   * #2855: two tenants ingest the same source name, one table holds both. The table stays while the other tenant writes
   * it, so the other tenant's entity blocks nothing: this tenant's rows go, the entity keeps reading its own.
   */
  @Test
  void a_tenant_deletes_its_connector_while_another_tenants_entity_reads_the_shared_table() throws Exception {
    UUID mine = ingested(1L);
    Files.writeString(csvFile, "code,cname\nD-9,Carol\n");
    UUID theirs = ingested(OTHER);
    applyEntity(OTHER);

    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + mine + "?dryRun=true")
        .then().statusCode(200).body("tables[0].rows", equalTo(2));
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + mine)
        .then().statusCode(204);
    assertThat(rowsOf(1L)).as("this tenant's rows go").isZero();
    assertThat(rowsOf(OTHER)).as("the other tenant's row stays").isEqualTo(1L);
    assertThat(scalar(adminDs, "SELECT count(*) FROM information_schema.views "
        + "WHERE table_schema='connector' AND table_name='v_" + entityName + "'"))
        .as("and its entity's view").isEqualTo(1L);

    // The last writer: the table would go, so its own entity blocks it again.
    given().headers(TestIdentity.tenantAndUser(OTHER))
        .when().delete("/api/platform/connectors/" + theirs)
        .then().statusCode(409).body("error", containsString("lm entity delete " + entityName));
  }

  /** #2855: the shared entity over a table another tenant writes: the table stays, the shared entity keeps its other rows. */
  @Test
  void a_shared_entity_does_not_block_a_delete_that_leaves_the_table() {
    UUID mine = ingested(1L);
    ingested(OTHER);
    applyEntity(OTHER);
    SharedEntities.share(entityName);

    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + mine)
        .then().statusCode(204);
    assertThat(rowsOf(1L)).isZero();
    assertThat(rowsOf(OTHER)).isEqualTo(2L);
  }

  /**
   * #2855: this tenant's own entity still blocks the delete of the only connector that feeds it, whether or not another
   * tenant keeps the table: the answer never tells one tenant that another writes the same name. It is found behind a
   * view that comes first by name.
   */
  @Test
  void a_tenants_own_entity_blocks_the_delete_though_another_tenant_keeps_the_table() {
    UUID mine = ingested(1L);
    ingested(OTHER);
    applyEntity(1L);
    String first = "a_reporting_" + suffix;
    execSql(adminDs, "CREATE VIEW connector.\"" + first + "\" AS SELECT * FROM connector.\"" + csvTable + "\"");
    try {
      given().headers(TestIdentity.tenantAndUser(1))
          .when().delete("/api/platform/connectors/" + mine)
          .then().statusCode(409).body("error", containsString("lm entity delete " + entityName));
      assertThat(rowsOf(1L)).as("refused: nothing goes").isEqualTo(2L);
    } finally {
      execSql(adminDs, "DROP VIEW IF EXISTS connector.\"" + first + "\"");
    }
  }

  /** #2855: another connector of the tenant still writes the table: it stays, and still feeds the entity. */
  @Test
  void a_tenants_own_entity_does_not_block_while_another_of_its_connectors_writes_the_table() {
    UUID mine = ingested(1L);
    applyEntity(1L);
    UUID second = alsoWrites(mine);

    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + mine)
        .then().statusCode(204);
    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + second)
        .then().statusCode(409).body("error", containsString("lm entity delete " + entityName));
  }

  /**
   * #2855: the other writer goes between the check, which found the table kept, and the purge, which now drops it: the
   * drop meets the view. The same 409 as if it had gone before, and nothing changed.
   */
  @Test
  void a_table_that_loses_its_other_writer_during_the_delete_is_refused_by_name() throws Exception {
    UUID mine = ingested(1L);
    UUID theirs = ingested(OTHER);
    String view = "reporting_" + suffix;
    execSql(adminDs, "CREATE VIEW connector.\"" + view + "\" AS SELECT * FROM connector.\"" + csvTable + "\"");
    try (Connection rival = adminDs.getConnection(); Statement st = rival.createStatement()) {
      rival.setAutoCommit(false);
      st.execute("SELECT 1 FROM connector.dynamic_table WHERE connector_id = '" + mine + "' FOR UPDATE");
      CompletableFuture<Response> delete = CompletableFuture.supplyAsync(() ->
          given().headers(TestIdentity.tenantAndUser(1)).when().delete("/api/platform/connectors/" + mine), TestThreads.OWN);
      LockWaits.awaitBlockedBy(adminDs, rival);
      st.execute("DELETE FROM connector.dynamic_table WHERE connector_id = '" + theirs + "'");
      st.execute("DELETE FROM connector.\"" + csvTable + "\" WHERE tenant_id = " + OTHER);
      rival.commit();

      delete.get(30, TimeUnit.SECONDS).then().statusCode(409)
          .body("error", containsString(view)).body("error", containsString("drop it first"));
      assertThat(rowsOf(1L)).as("nothing changed").isEqualTo(2L);
      assertThat(scalar(adminDs, "SELECT count(*) FROM connector.dynamic_table WHERE connector_id = '" + mine + "'"))
          .isEqualTo(1L);
    } finally {
      execSql(adminDs, "DROP VIEW IF EXISTS connector.\"" + view + "\"");
    }
  }

  /**
   * #2855: the tenant's two connectors feed its entity and another tenant writes the table too. Deleted together, each check
   * sees the other connector. The second asks again once it holds the table: it is the last that feeds the entity now, and
   * no drop would say so, since the other tenant keeps the table.
   */
  @Test
  void of_two_connectors_deleted_together_the_last_that_feeds_the_entity_is_refused() throws Exception {
    UUID last = ingested(1L);
    UUID first = alsoWrites(last);
    ingested(OTHER);
    applyEntity(1L);
    try (Connection rival = adminDs.getConnection(); Statement st = rival.createStatement()) {
      rival.setAutoCommit(false);   // the first delete's purge, holding the table, its registration gone and not committed
      TableLock.exclusive(rival, "connector", csvTable);
      st.execute("DELETE FROM connector.dynamic_table WHERE connector_id = '" + first + "'");
      CompletableFuture<Response> delete = CompletableFuture.supplyAsync(() ->
          given().headers(TestIdentity.tenantAndUser(1)).when().delete("/api/platform/connectors/" + last), TestThreads.OWN);
      LockWaits.awaitBlockedBy(adminDs, rival);
      rival.commit();

      delete.get(30, TimeUnit.SECONDS).then().statusCode(409).body("error", containsString("lm entity delete " + entityName));
    }
    assertThat(rowsOf(1L)).as("nothing changed").isEqualTo(2L);
    assertThat(registrations(last)).isEqualTo(1L);
    assertThat(scalar(adminDs, "SELECT count(*) FROM connector.connector WHERE id = '" + last + "'")).isEqualTo(1L);
  }

  /** #2855: the rows leave a table that stays, so an index over it is marked whole, a {@code resolution:} entity's too. */
  @ParameterizedTest
  @ValueSource(strings = {"match: [customer_code]", "resolution: { identity: { %s: customer_code }, cascade: [{ id: name, exact: { fields: [name] } }] }"})
  void a_delete_that_leaves_the_table_marks_the_indexes_over_it(String keyed) {
    aSearchProvider();
    UUID mine = ingested(1L);
    alsoWrites(mine);
    apply("entities", 1L, "kind: Entity\nname: " + entityName + "\nscopes: [bcd]\n" + keyed.formatted(csvTable) + "\nsources:\n  - table: "
        + csvTable + "\n    map: { code: customer_code, cname: name }\n");
    apply("search-indexes", 1L, searchIndex("bcd-" + suffix, entityName, "name"));
    execSql(adminDs, "DELETE FROM core.search_projection_mark WHERE search_index = 'bcd-" + suffix + "'");   // the apply's own

    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + mine)
        .then().statusCode(204);

    assertThat(rowsOf(1L)).isZero();
    assertThat(scalar(adminDs, "SELECT count(*) FROM core.search_projection_mark WHERE tenant_id = 1 AND search_index = 'bcd-" + suffix
        + "' AND mark_kind = 'ALL' AND reason = 'source-rows-removed'")).isEqualTo(1L);
  }

  /** The mark is the purge's own: one that cannot be written leaves the rows where they are, with the index that shows them. */
  @Test
  void a_mark_that_cannot_be_written_undoes_the_purge() throws Exception {
    UUID mine = ingested(1L);
    ingested(OTHER);
    doThrow(new IllegalStateException("no mark")).when(searchMarks).tableLosesRows(any(), eq(1L), eq(csvTable));

    given().headers(TestIdentity.tenantAndUser(1))
        .when().delete("/api/platform/connectors/" + mine)
        .then().statusCode(500);

    assertThat(rowsOf(1L)).isEqualTo(2L);
    assertThat(registrations(mine)).isEqualTo(1L);
  }

  /** The standard build carries no Search provider, and without one nothing is marked. */
  private static void aSearchProvider() {
    ProjectionSink sink = mock(ProjectionSink.class);
    QuarkusMock.installMockForType(new ProjectionSinkGate() {
      @Override public Optional<ProjectionSink> resolve() { return Optional.of(sink); }
    }, ProjectionSinkGate.class);
  }

  private static void apply(String door, long tenant, String manifest) {
    given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(tenant)).contentType("application/yaml").body(manifest)
        .post("/api/" + door + "/apply").then().log().ifValidationFails().statusCode(200);
  }

  private long registrations(UUID connector) {
    return scalar(adminDs, "SELECT count(*) FROM connector.dynamic_table WHERE connector_id = '" + connector + "'");
  }

  /** A second connector of tenant 1 that writes the same table, without a row of its own there. */
  private UUID alsoWrites(UUID connector) {
    UUID second = UUID.randomUUID();
    execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + second + "', 1, 'bcd2-"
        + suffix + "', 'csv-file')");
    execSql(adminDs, "INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, "
        + "connector_id) SELECT tenant_id, mapping_id, table_schema, table_name, schema_inferred, '" + second
        + "' FROM connector.dynamic_table WHERE connector_id = '" + connector + "'");
    return second;
  }

  /** A CSV connector of the tenant, run once: its rows are in the table. */
  private UUID ingested(long tenant) {
    UUID connector = seedCsvConnector(tenant);
    RunStatus run = TenantContext.callAsSystem(() -> engine.runSync(connector, new RunTrigger.Manual(1L)));
    assertThat(run).as("CSV run: %s", run).isInstanceOf(RunStatus.Completed.class);
    return connector;
  }

  private long rowsOf(long tenant) {
    return scalar(adminDs, "SELECT count(*) FROM connector.\"" + csvTable + "\" WHERE tenant_id = " + tenant);
  }

  private void applyEntity() {
    applyEntity(1L);
  }

  private void applyEntity(long tenant) {
    apply("entities", tenant, """
        kind: Entity
        name: %s
        match: [customer_code]
        sources:
          - table: %s
            map:
              code: customer_code
              cname: name
        """.formatted(entityName, csvTable));
  }

  private UUID seedCsvConnector() {
    return seedCsvConnector(1L);
  }

  private UUID seedCsvConnector(long tenant) {
    String filePath = csvFile.toAbsolutePath().toString();
    return runInTxAsSystem(utx, () -> {
      Connector c = new Connector();
      c.setTenantId(tenant);
      c.setName("bcd-" + suffix);
      c.setTypeId("csv-file");
      c.setConfig(Map.of(
          "kind", "csv-file",
          "transport", Map.of("kind", "local", "path", filePath),
          "parser", Map.of("has_header", true)));
      connectors.persist(c);
      connectors.flush();

      ConnectorEndpoint ep = new ConnectorEndpoint();
      ep.setTenantId(tenant);
      ep.setConnectorId(c.getId());
      ep.setName("default");
      ep.setMethod("GET");
      ep.setPath(filePath);
      ep.setEnabled(true);
      ep.setConfig(Map.of("name", csvName));
      endpoints.persist(ep);
      endpoints.flush();
      return c.getId();
    });
  }
}
