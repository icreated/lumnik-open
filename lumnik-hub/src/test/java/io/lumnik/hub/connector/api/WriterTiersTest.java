package io.lumnik.hub.connector.api;

import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.WritePerformanceProfile;
import io.lumnik.hub.connector.api.writers.BulkItemWriter;
import io.lumnik.hub.connector.api.writers.CopyItemWriter;
import io.lumnik.hub.connector.api.writers.JpaItemWriter;
import io.lumnik.hub.connector.api.types.WriteOutcome;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import org.mockito.ArgumentMatchers;
import org.postgresql.core.BaseConnection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WriterTiersTest {
  @Test
  void jpa_writer_profile_is_safe() {
    var w = new JpaItemWriter<String>() {
      @Override
      protected Object toEntity(String item, ConnectorContext ctx) {
        return item;
      }
    };
    assertThat(w.profile()).isInstanceOf(WritePerformanceProfile.Safe.class);
  }

  @Test
  void bulk_writer_profile_is_bulk() {
    var w = new BulkItemWriter<String>() {
      @Override
      protected String insertSql() {
        return "INSERT INTO test (col) VALUES (?)";
      }

      @Override
      protected void bindRow(PreparedStatement ps, String item) {
      }
    };
    assertThat(w.profile()).isInstanceOf(WritePerformanceProfile.Bulk.class);
  }

  @Test
  void copy_writer_profile_is_bulkload() {
    var w = new CopyItemWriter<String>() {
      @Override
      protected String copyCommand() {
        return "COPY test (col) FROM STDIN";
      }

      @Override
      protected String toCsvRow(String item) {
        return item;
      }
    };
    assertThat(w.profile()).isInstanceOf(WritePerformanceProfile.BulkLoad.class);
  }

  /** The driver's own text for a unique violation: it quotes the stored value (#1679). */
  private static final SQLException QUOTES_A_VALUE =
      new SQLException("Batch entry 3 INSERT INTO t VALUES ('4111-1111') was aborted: Key (card)=(4111-1111) already exists", "23505");

  private static DataSource failingWith(SQLException failure) throws SQLException {
    DataSource ds = mock(DataSource.class);
    Connection conn = mock(Connection.class);
    when(ds.getConnection()).thenReturn(conn);
    when(conn.prepareStatement(ArgumentMatchers.anyString())).thenThrow(failure);
    when(conn.unwrap(ArgumentMatchers.any(Class.class))).thenThrow(failure);
    return ds;
  }

  @Test
  void bulk_writer_failure_names_the_sqlstate_not_the_row() throws Exception {
    DataSource ds = failingWith(QUOTES_A_VALUE);
    var w = new BulkItemWriter<String>() {
      @Override protected DataSource dataSource() { return ds; }
      @Override protected String insertSql() { return "INSERT INTO t (card) VALUES (?)"; }
      @Override protected void bindRow(PreparedStatement ps, String item) { }
    };
    var out = w.write(List.of("4111-1111"), null);
    assertThat(out).isInstanceOfSatisfying(WriteOutcome.AllFailed.class,
        f -> assertThat(f.reason()).contains("23505").doesNotContain("4111-1111"));
  }

  @Test
  void copy_writer_failure_names_the_sqlstate_not_the_row() throws Exception {
    DataSource ds = failingWith(QUOTES_A_VALUE);
    var w = new CopyItemWriter<String>() {
      @Override protected DataSource dataSource() { return ds; }
      @Override protected String copyCommand() { return "COPY t (card) FROM STDIN"; }
      @Override protected String toCsvRow(String item) { return item; }
    };
    var out = w.write(List.of("4111-1111"), null);
    assertThat(out).isInstanceOfSatisfying(WriteOutcome.AllFailed.class,
        f -> assertThat(f.reason()).contains("23505").doesNotContain("4111-1111"));
  }

  /**
   * #2688: a row a subclass could not bind is not the database's failure — its message may quote the row. It is a chunk
   * failure the run's funnel words, never AllFailed's text.
   */
  @Test
  void a_row_that_cannot_be_bound_is_no_database_failure() throws Exception {
    DataSource ds = mock(DataSource.class);
    Connection conn = mock(Connection.class);
    when(ds.getConnection()).thenReturn(conn);
    when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(mock(PreparedStatement.class));
    IllegalArgumentException unbindable = new IllegalArgumentException("cannot bind card 4111-1111");
    var w = new BulkItemWriter<String>() {
      @Override protected DataSource dataSource() { return ds; }
      @Override protected String insertSql() { return "INSERT INTO t (card) VALUES (?)"; }
      @Override protected void bindRow(PreparedStatement ps, String item) { throw unbindable; }
    };
    assertThatThrownBy(() -> w.write(List.of("4111-1111"), null)).isSameAs(unbindable);

    var copy = new CopyItemWriter<String>() {
      @Override protected DataSource dataSource() { return ds; }
      @Override protected String copyCommand() { return "COPY t (card) FROM STDIN"; }
      @Override protected String toCsvRow(String item) { throw unbindable; }
    };
    when(conn.unwrap(ArgumentMatchers.any(Class.class))).thenReturn(mock(BaseConnection.class));
    assertThatThrownBy(() -> copy.write(List.of("4111-1111"), null)).isSameAs(unbindable);
  }

  /**
   * #2688, altitude review: pgjdbc's batch failure quotes the row in its own first line ("Batch entry 0 INSERT … VALUES
   * (…) was aborted"), and a structural class would serve it whole. The writer reads the server's sentence beneath it,
   * as the run's funnel does.
   */
  @Test
  void a_structural_batch_failure_says_the_servers_sentence_never_the_row() throws Exception {
    SQLException server = new SQLException("ERROR: column \"card\" is of type integer but expression is of type text", "42804");
    SQLException batch = new BatchUpdateException(
        "Batch entry 0 INSERT INTO t (card) VALUES ('4111-1111') was aborted: ERROR: column \"card\" is of type integer",
        "42804", 0, new int[0], server);
    DataSource ds = failingWith(batch);
    var w = new BulkItemWriter<String>() {
      @Override protected DataSource dataSource() { return ds; }
      @Override protected String insertSql() { return "INSERT INTO t (card) VALUES (?)"; }
      @Override protected void bindRow(PreparedStatement ps, String item) { }
    };
    assertThat(w.write(List.of("4111-1111"), null)).isInstanceOfSatisfying(WriteOutcome.AllFailed.class,
        f -> assertThat(f.reason()).contains("is of type integer").doesNotContain("4111-1111"));
  }

  /** Sergey's review of #2752: the batch alone, no server exception beneath — its SQLSTATE, never the row it quotes. */
  @Test
  void a_batch_failure_with_nothing_beneath_says_its_sqlstate_never_the_row() throws Exception {
    SQLException batch = new BatchUpdateException(
        "Batch entry 0 INSERT INTO t (card) VALUES ('4111-1111') was aborted: ERROR: column \"card\" is of type integer",
        "42804", 0, new int[0]);
    DataSource ds = failingWith(batch);
    var w = new BulkItemWriter<String>() {
      @Override protected DataSource dataSource() { return ds; }
      @Override protected String insertSql() { return "INSERT INTO t (card) VALUES (?)"; }
      @Override protected void bindRow(PreparedStatement ps, String item) { }
    };
    assertThat(w.write(List.of("4111-1111"), null)).isInstanceOfSatisfying(WriteOutcome.AllFailed.class,
        f -> assertThat(f.reason()).startsWith("SQLSTATE 42804").doesNotContain("4111-1111").doesNotContain("INSERT"));
  }
}
