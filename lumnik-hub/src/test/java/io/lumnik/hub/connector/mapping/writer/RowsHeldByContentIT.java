package io.lumnik.hub.connector.mapping.writer;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.purgeWebhookEndpoints;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.lumnik.hub.testsupport.EventItSupport.seedWebhookEndpoint;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2891: a table filled when messages were known by their content, read again when each has a name. Three equal messages had
 * made one row. The first read again takes that row and the others land, in one transaction: whatever stops in between, and
 * however often it is read again, there are three rows. Each {@code write} is one chunk, committed with its rows.
 */
@QuarkusTest
class RowsHeldByContentIT {

  private static final long TENANT = 99_289;
  private static final long OTHER_TENANT = 99_290;
  private static final String SUBSCRIPTION = "held-by-content-sub";

  @Inject DynamicTableWriter writer;
  @Inject UserTransaction utx;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  private final String mapping = "held2891_" + System.nanoTime();
  private final MappingTarget.Table table =
      new MappingTarget.Table("connector", "t_" + mapping, true, MappingTarget.OnConflict.SKIP, List.of());

  @AfterEach
  void cleanup() {
    purgeWebhookEndpoints(adminDs, SUBSCRIPTION);
    execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT);
    execSql(adminDs, "DROP TABLE IF EXISTS connector.t_" + mapping);
    execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE mapping_id = '" + mapping + "'");
  }

  /** A message: its name, and what it holds. {@code old}: below the bound of the earlier reading. */
  private record Message(String name, String holds, boolean old) {}

  private static Message old(String name, String holds) {
    return new Message(name, holds, true);
  }

  private void write(long tenant, String source, Message... messages) {
    List<Map<String, Object>> rows = new ArrayList<>();
    List<Map<String, Object>> system = new ArrayList<>();
    for (Message m : messages) {
      rows.add(Map.of("article", m.holds()));
      Map<String, Object> sys = new HashMap<>(Map.of("_row_hash", m.name(), "_tenant", tenant, "_mapping", mapping,
          "_mapping_version", 1, "_source", source));
      if (m.old()) sys.put(DynamicTableWriter.CONTENT_HASH, "content of " + m.holds());
      system.add(sys);
    }
    runInTxAsSystem(utx, () -> writer.write(table, rows, system, tenant));
  }

  private void read(Message... chunk) {
    write(TENANT, "kafka:orders", chunk);
  }

  /** What the earlier version left: one row a content. */
  private void writtenByContent(long tenant, String source, String... contents) {
    for (String holds : contents) write(tenant, source, new Message("content of " + holds, holds, false));
  }

  private List<String> rows(long tenant) {
    return Jdbc.query(adminDs, "RowsHeldByContentIT.rows", "SELECT article || ' ' || _row_hash FROM connector.t_" + mapping
        + " WHERE tenant_id = ? ORDER BY 1", ps -> ps.setLong(1, tenant), rs -> rs.getString(1));
  }

  @ParameterizedTest(name = "a listener: {0}")
  @ValueSource(booleans = {false, true})
  void three_merged_messages_read_again_are_three_rows_however_often(boolean listened) {
    if (listened) seedWebhookEndpoint(adminDs, utx, TENANT, SUBSCRIPTION, "data.row.changed");
    writtenByContent(TENANT, "kafka:orders", "A", "B");
    long rowOfA = scalar(adminDs, "SELECT id FROM connector.t_" + mapping + " WHERE article = 'A'");
    execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id = " + TENANT);

    for (int replay = 0; replay < 3; replay++) {
      read(old("m0", "A"), old("m1", "A"), old("m2", "A"), old("m3", "B"));
      assertThat(rows(TENANT)).as("replay %d", replay).containsExactly("A m0", "A m1", "A m2", "B m3");
    }
    assertThat(scalar(adminDs, "SELECT id FROM connector.t_" + mapping + " WHERE _row_hash = 'm0'"))
        .as("the first one is the row that was there").isEqualTo(rowOfA);
    assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE tenant_id = " + TENANT
        + " AND event_type = 'data.row.changed'")).as("the two rows that landed are told, never the one that stayed")
        .isEqualTo(listened ? 2L : 0L);
  }

  /** The chunk's rows are committed, its position is not: the next run reads the same messages, cut otherwise. */
  @Test
  void a_replay_that_stops_after_any_chunk_still_ends_with_three_rows() {
    writtenByContent(TENANT, "kafka:orders", "A");

    read(old("m0", "A"));                       // stopped here
    assertThat(rows(TENANT)).containsExactly("A m0");
    read(old("m0", "A"), old("m1", "A"));       // read again from the start, stopped here
    assertThat(rows(TENANT)).containsExactly("A m0", "A m1");
    read(old("m1", "A"), old("m2", "A"));
    read(old("m0", "A"), old("m1", "A"), old("m2", "A"));   // another reset

    assertThat(rows(TENANT)).containsExactly("A m0", "A m1", "A m2");
  }

  @Test
  void a_chunk_that_fails_gives_no_row_away() {
    writtenByContent(TENANT, "kafka:orders", "A");
    execSql(adminDs, "ALTER TABLE connector.t_" + mapping + " ADD CONSTRAINT refuses_m1 CHECK (_row_hash <> 'm1')");

    assertThatThrownBy(() -> read(old("m0", "A"), old("m1", "A"))).isNotNull();
    assertThat(rows(TENANT)).as("taken in the transaction that failed").containsExactly("A content of A");

    execSql(adminDs, "ALTER TABLE connector.t_" + mapping + " DROP CONSTRAINT refuses_m1");
    read(old("m0", "A"), old("m1", "A"));
    assertThat(rows(TENANT)).containsExactly("A m0", "A m1");
  }

  /** Only a message below the bound: a new one that holds the same is a row of its own. */
  @Test
  void a_message_above_the_bound_takes_no_row() {
    writtenByContent(TENANT, "kafka:orders", "A");

    read(new Message("m9", "A", false));

    assertThat(rows(TENANT)).containsExactly("A content of A", "A m9");
  }

  /** The table is shared: another tenant's row, or another writer's, is not this topic's. */
  @Test
  void a_row_of_another_tenant_or_of_another_writer_is_left() {
    writtenByContent(OTHER_TENANT, "kafka:orders", "A");
    writtenByContent(TENANT, "csv:orders", "A");

    read(old("m0", "A"));

    assertThat(rows(OTHER_TENANT)).containsExactly("A content of A");
    assertThat(rows(TENANT)).containsExactly("A content of A", "A m0");
  }
}
