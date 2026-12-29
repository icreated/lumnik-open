package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2812: V159 gives the rows of a shared hybrid table to the connector and the endpoint of the run that last changed
 * them. Flyway ran it before the test boots, so the test makes the rows an older writer left and replays the
 * migration's own SQL, twice. Each case runs in one transaction rolled back after it.
 */
@QuarkusTest
class HybridRowOwnerMigrationIT {

  private static final String V159 = "db/migration/connector/V159__hybrid_row_owner.sql";
  private static final String TABLE = "ext.owner2812";

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  private Connection tx;

  @BeforeEach
  void begin() throws Exception {
    tx = adminDs.getConnection();
    tx.setAutoCommit(false);
    exec(HybridJsonbWriter.createTableSql(TABLE, List.of()),
        "INSERT INTO connector.hybrid_table (table_schema, table_name) VALUES ('ext', 'owner2812')");
  }

  @AfterEach
  void rollback() throws Exception {
    tx.rollback();
    tx.setAutoCommit(true);
    tx.close();
  }

  @Test
  void a_row_goes_to_the_connector_that_last_changed_it() throws Exception {
    Writer a = writer(1, connector(1), TABLE);
    Writer b = writer(1, connector(1), TABLE);
    row("kept", 1, a, run(1, a));
    row("moved", 1, a, run(1, b));

    replay();

    assertThat(owner("kept")).isEqualTo(a);
    assertThat(owner("moved")).isEqualTo(b);
  }

  @Test
  void a_row_goes_to_the_endpoint_of_its_connector_that_last_changed_it() throws Exception {
    UUID one = connector(1);
    Writer first = writer(1, one, TABLE);
    Writer second = writer(1, one, TABLE);
    row("moved", 1, first, run(1, second));

    replay();

    assertThat(owner("moved")).isEqualTo(second);
  }

  /** An endpoint may declare another target today: what it has written says it wrote this one. */
  @Test
  void a_table_is_shared_with_an_endpoint_that_wrote_it_and_names_another_since() throws Exception {
    Writer a = writer(1, connector(1), TABLE);
    Writer b = writer(1, connector(1), "ext.elsewhere2812");
    exec("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) VALUES (1, '"
        + b.endpoint() + "', 'ext', 'owner2812')");
    row("moved", 1, a, run(1, b));

    replay();

    assertThat(owner("moved")).isEqualTo(b);
  }

  /**
   * A one-shot load writes without a run, so nothing but the registry says it wrote the table once its endpoint names
   * another: one endpoint is left to count, and the table is shared all the same.
   */
  @Test
  void a_table_is_shared_with_a_one_shot_whose_endpoint_names_another_since() throws Exception {
    Writer oneShot = writer(1, connector(1), "ext.elsewhere2812");
    Writer rest = writer(1, connector(1), TABLE);
    registered(1, oneShot);
    registered(1, rest);
    row("moved", 1, oneShot, run(1, rest));

    replay();

    assertThat(owner("moved")).isEqualTo(rest);
  }

  /** V138 left an endpoint older than it a line with no table when it could not tell which ones it had written. */
  @Test
  void a_table_is_shared_with_an_endpoint_of_its_connector_whose_tables_are_not_known() throws Exception {
    UUID one = connector(1);
    Writer old = writer(1, one, "ext.elsewhere2812");
    Writer second = writer(1, one, TABLE);
    registered(1, second);
    exec("INSERT INTO connector.endpoint_table (tenant_id, endpoint_id) VALUES (1, '" + old.endpoint() + "')");
    row("moved", 1, old, run(1, second));

    replay();

    assertThat(owner("moved")).isEqualTo(second);
  }

  @Test
  void a_row_whose_run_is_unknown_keeps_its_owner() throws Exception {
    Writer a = writer(1, connector(1), TABLE);
    writer(1, connector(1), TABLE);
    row("no-run", 1, a, null);
    row("gone-run", 1, a, UUID.randomUUID());

    replay();

    assertThat(owner("no-run")).isEqualTo(a);
    assertThat(owner("gone-run")).isEqualTo(a);
  }

  /** Two tenants under one name share the table, never a row: it is not read for them. */
  @Test
  void a_table_two_tenants_write_apart_is_left_alone() throws Exception {
    Writer a = writer(1, connector(1), TABLE);
    Writer other = writer(2, connector(2), TABLE);
    registered(1, a);
    registered(2, other);
    row("mine", 1, a, run(1, a));
    row("theirs", 2, other, run(2, other));
    String version = version();

    replay();

    assertThat(version()).isEqualTo(version);
  }

  @Test
  void a_table_older_than_the_run_column_does_not_stop_the_upgrade() throws Exception {
    Writer a = writer(1, connector(1), TABLE);
    writer(1, connector(1), TABLE);
    row("old", 1, a, null);
    exec("ALTER TABLE " + TABLE + " DROP COLUMN " + HybridJsonbSpec.RUN_COLUMN);

    replay();

    assertThat(owner("old")).isEqualTo(a);
  }

  private record Writer(UUID connector, UUID endpoint) {}

  private UUID connector(long tenant) throws Exception {
    UUID id = UUID.randomUUID();
    exec("INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + id + "', " + tenant + ", 'c-" + id
        + "', 'rest-generic')");
    return id;
  }

  private Writer writer(long tenant, UUID connector, String target) throws Exception {
    UUID id = UUID.randomUUID();
    exec("INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('" + id
        + "', '" + connector + "', " + tenant + ", 'e-" + id + "', '/', '{\"target\":{\"table\":\"" + target + "\"}}')");
    return new Writer(connector, id);
  }

  /** The registry's line for the connector on the table, as the writer leaves it. */
  private void registered(long tenant, Writer w) throws Exception {
    exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred, connector_id) "
        + "VALUES (" + tenant + ", 'hybrid:" + TABLE + "', 'ext', 'owner2812', '{}', '" + w.connector() + "')");
  }

  private UUID run(long tenant, Writer w) throws Exception {
    UUID id = UUID.randomUUID();
    exec("INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, sync_mode, triggered_by, "
        + "started_at) VALUES ('" + id + "', " + tenant + ", '" + w.connector() + "', '" + w.endpoint()
        + "', 'Completed', 'full', 'manual', now())");
    return id;
  }

  private void row(String key, long tenant, Writer owner, UUID run) throws Exception {
    exec("INSERT INTO " + TABLE + " (tenant_id, external_id, data, connector_id, endpoint_id, " + HybridJsonbSpec.RUN_COLUMN
        + ") VALUES (" + tenant + ", '" + key + "', '{}', '" + owner.connector() + "', '" + owner.endpoint() + "', "
        + (run == null ? "NULL" : "'" + run + "'") + ")");
  }

  private Writer owner(String key) {
    return Jdbc.queryOne(tx, "owner", "SELECT connector_id, endpoint_id FROM " + TABLE + " WHERE external_id = ?",
        ps -> ps.setString(1, key), rs -> new Writer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).orElseThrow();
  }

  /** Where each row stands on disk: an UPDATE, even one that changes nothing, moves it. */
  private String version() {
    return Jdbc.queryOne(tx, "version", "SELECT string_agg(ctid::text, ' ' ORDER BY id) FROM " + TABLE, ps -> {},
        rs -> rs.getString(1)).orElseThrow();
  }

  private void replay() throws Exception {
    try (InputStream in = Objects.requireNonNull(getClass().getClassLoader().getResourceAsStream(V159),
        V159 + " is not on the test classpath")) {
      String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      exec(sql, sql);
    }
  }

  private void exec(String... sql) throws Exception {
    try (Statement st = tx.createStatement()) {
      for (String s : sql) st.execute(s);
    }
  }
}
