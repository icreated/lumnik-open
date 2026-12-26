package io.lumnik.hub.connector.api.writers;

import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.WriteOutcome;
import io.lumnik.hub.connector.api.types.WritePerformanceProfile;
import io.lumnik.hub.sql.SqlFailureText;

import jakarta.enterprise.inject.spi.CDI;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/**
 * Base class for batch writes via JDBC PreparedStatement batches.
 * <p>
 * Executes a single INSERT statement with multiple parameter sets, using JDBC batch mode.
 * Profile: {@link WritePerformanceProfile.Bulk Bulk}.
 * </p>
 */
public abstract class BulkItemWriter<T> implements ItemWriter<T> {

  /**
   * Returns Bulk profile (batch INSERT, good throughput).
   */
  public WritePerformanceProfile profile() {
    return new WritePerformanceProfile.Bulk();
  }

  /**
   * Returns the INSERT SQL statement (parameterized).
   * <p>
   * Example: {@code "INSERT INTO users (name, email) VALUES (?, ?)"}
   * </p>
   */
  protected abstract String insertSql();

  /**
   * Binds a single item to the PreparedStatement before adding it to the batch.
   *
   * @param ps   the prepared statement
   * @param item the item to bind
   * @throws Exception if binding fails — a {@code SQLException} is the batch's {@link WriteOutcome.AllFailed AllFailed};
   *                   anything else a chunk failure, worded by the run's funnel
   */
  protected abstract void bindRow(PreparedStatement ps, T item) throws Exception;

  /** The datasource the batch runs on; a seam so a test can hand a failing one. */
  protected DataSource dataSource() {
    return CDI.current().select(DataSource.class).get();
  }

  /**
   * Executes a batch INSERT for all items.
   * <p>
   * If the list is empty, returns {@link WriteOutcome.AllWritten AllWritten}(0).
   * A database failure returns {@link WriteOutcome.AllFailed AllFailed}; anything else propagates as a chunk failure.
   * </p>
   */
  @Override
  public WriteOutcome write(List<T> items, ConnectorContext ctx) {
    if (items.isEmpty()) {
      return new WriteOutcome.AllWritten(0);
    }
    DataSource ds = dataSource();
    try (Connection conn = ds.getConnection();
         PreparedStatement ps = conn.prepareStatement(insertSql())) {
      for (var item : items) {
        bindRow(ps, item);
        ps.addBatch();
      }
      ps.executeBatch();
      return new WriteOutcome.AllWritten(items.size());
    } catch (Exception e) {
      return switch (e) {
        // A database failure, as the run's funnel says one: the server's sentence beneath the batch, which quotes its
        // row in its own first line, class 22/23 text withheld (#1648, #1679).
        case SQLException sql -> new WriteOutcome.AllFailed(SqlFailureText.rootMessage(sql), sql);
        // Anything else is a row the subclass could not write — its message may quote it: a chunk failure, which the
        // run's funnel words (#2688).
        case RuntimeException r -> throw r;
        default -> throw new IllegalStateException("a row could not be written", e);
      };
    }
  }
}
