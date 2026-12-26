package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.jdbc.HikariPoolRegistry;
import io.lumnik.hub.connector.jdbc.JdbcChunkReader;
import io.lumnik.hub.testsupport.TestOutbound;
import io.lumnik.jdbc.postgresql.PostgresDialect;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.testsupport.JvmZone.inZone;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2601 on a real PostgreSQL source: a {@code time} and a {@code timetz}, read by the jdbc reader, carry every digit
 * to the row hash and the stored text, and stay the driver's {@code java.sql.Time} for the rest. The stored text is
 * PostgreSQL's own reading of the value in UTC; on a UTC hub it is the text pgJDBC stored, except where the driver had
 * lost something: digits below the millisecond, a time at 24:00.
 */
@Testcontainers
class TimeOfDayIT {

  @Container
  static PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
      .withDatabaseName("source").withUsername("u").withPassword("p");

  private static final List<String> COLUMNS = List.of("t", "tz");

  @BeforeAll
  static void seed() throws Exception {
    try (Connection c = connect();
         var st = c.createStatement()) {
      st.execute("CREATE TABLE src (id BIGINT PRIMARY KEY, t TIME, tz TIMETZ)");
      st.execute("INSERT INTO src VALUES (1, '12:34:56', '12:34:56+00'), (2, '12:34:56.5', '12:34:56.5+05:30'),"
          + " (3, '12:34:56.123', '01:00:00+02'), (4, '12:34:56.123456', '12:34:56.123456+02'),"
          + " (5, '24:00:00', '24:00:00+02'), (6, '00:00:00.0001', '24:00:00+00'), (7, NULL, NULL)");
    }
  }

  /**
   * What the reader hands over, its text as the driver's, and the text it stores: PostgreSQL's, in UTC. In both of
   * pgJDBC's result formats: a pooled connection switches to binary after five executions of one statement
   * ({@code prepareThreshold}), where it cannot build a timetz at 24:00 as an OffsetTime at all.
   */
  @ParameterizedTest(name = "{0}, binary {1}")
  @CsvSource({"UTC, false", "Europe/Paris, false", "Asia/Tokyo, false", "UTC, true", "Asia/Tokyo, true"})
  void every_digit_reaches_the_stored_text_and_the_drivers_time_the_rest(String zone, boolean binary) throws Exception {
    inZone(zone, () -> {
      Map<Long, Map<String, Object>> read = readAll(binary ? "&prepareThreshold=-1" : "");
      assertThat(read.get(7L)).containsEntry("t", null).containsEntry("tz", null);
      try (Connection c = connect();
           ResultSet rs = c.createStatement().executeQuery("SELECT id, t, tz, t::text || '+00' AS t_stored,"
               + " (tz AT TIME ZONE 'UTC')::text AS tz_stored FROM src WHERE t IS NOT NULL")) {
        while (rs.next()) {
          for (String col : COLUMNS) {
            Object value = read.get(rs.getLong("id")).get(col);
            assertThat(value).as(col).isInstanceOf(TimeOfDay.class);
            assertThat(value.toString()).as("the driver's text").isEqualTo(rs.getObject(col).toString());
            assertThat(DynamicTableWriter.bindable(value, "TEXT")).as("the stored text").isEqualTo(rs.getString(col + "_stored"));
          }
        }
      }
    });
  }

  /** On a UTC hub, only what the driver lost stores another text: nothing else moves. */
  @Test
  void on_a_utc_hub_only_what_the_driver_lost_stores_another_text() throws Exception {
    inZone("UTC", () -> {
      Map<Long, Map<String, Object>> read = readAll("");
      List<String> changed = new ArrayList<>();
      try (Connection c = connect();
           ResultSet rs = c.createStatement().executeQuery("SELECT id, t, tz FROM src WHERE t IS NOT NULL")) {
        while (rs.next()) {
          for (String col : COLUMNS) {
            // the driver's java.sql.Time, as a hub bound it into a TEXT column before
            Object driver = rs.getObject(col);
            String before = Jdbc.queryOne(c, "bound", "SELECT ?::text", ps -> ps.setObject(1, driver),
                r -> r.getString(1)).orElseThrow();
            if (!before.equals(DynamicTableWriter.bindable(read.get(rs.getLong("id")).get(col), "TEXT"))) {
              changed.add(col + " " + rs.getLong("id"));
            }
          }
        }
      }
      assertThat(changed).containsExactlyInAnyOrder("t 4", "t 5", "t 6", "tz 4");
    });
  }

  /** Every row of {@code src}, by id, as the jdbc reader reads it; {@code parameters} go on the source's URL. */
  private static Map<Long, Map<String, Object>> readAll(String parameters) {
    HikariPoolRegistry registry = new HikariPoolRegistry(TestOutbound.ADDRESSES);
    try {
      // Testcontainers' URL already carries a parameter
      JdbcChunkReader reader = new JdbcChunkReader(PG.getJdbcUrl() + parameters, "u", "p", "postgres", "public",
          "src", null, List.of("id"), JdbcChunkReader.Mode.FULL, new PostgresDialect(), registry, ZoneOffset.UTC, JdbcChunkReader.DEFAULT_LOOKBACK);
      ReadResult<Map<String, Object>> r = reader.read(100, ConnectorCursor.empty(), null);
      Map<Long, Map<String, Object>> byId = new HashMap<>();
      for (Map<String, Object> row : ((ReadResult.HasMore<Map<String, Object>>) r).records()) {
        byId.put((Long) row.get("id"), row);
      }
      return byId;
    } finally {
      registry.evictAll();
    }
  }

  private static Connection connect() throws Exception {
    return DriverManager.getConnection(PG.getJdbcUrl(), "u", "p");
  }
}
