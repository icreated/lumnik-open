package io.lumnik.hub.connector.api.writers;

import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.WriteOutcome;
import io.lumnik.hub.connector.api.types.WritePerformanceProfile;
import io.lumnik.hub.sql.SqlFailureText;

import jakarta.enterprise.inject.spi.CDI;
import org.postgresql.copy.CopyManager;
import org.postgresql.core.BaseConnection;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Base class for bulk loads via PostgreSQL COPY.
 * <p>
 * Uses PostgreSQL's native COPY FROM STDIN for maximum throughput.
 * Requires PostgreSQL JDBC driver (provided by quarkus-jdbc-postgresql).
 * Profile: {@link WritePerformanceProfile.BulkLoad BulkLoad}.
 * </p>
 */
public abstract class CopyItemWriter<T> implements ItemWriter<T> {

  /**
   * Returns BulkLoad profile (COPY FROM STDIN, maximum throughput).
   */
  public WritePerformanceProfile profile() {
    return new WritePerformanceProfile.BulkLoad();
  }

  /**
   * Returns the COPY command (e.g., {@code "COPY users (id, name, email) FROM STDIN"}).
   * <p>
   * The CSV format is assumed (default: pipe-delimited).
   * </p>
   */
  protected abstract String copyCommand();

  /**
   * Converts a single item to a CSV row (newline-separated fields).
   * <p>
   * Example: {@code "42|john.doe|john@example.com"}
   * </p>
   *
   * @param item the item to convert
   * @return the CSV row (without trailing newline)
   */
  protected abstract String toCsvRow(T item);

  /** The datasource the batch runs on; a seam so a test can hand a failing one. */
  protected DataSource dataSource() {
    return CDI.current().select(DataSource.class).get();
  }

  /**
   * Executes a COPY FROM for all items.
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
    try (Connection conn = ds.getConnection()) {
      var pg = conn.unwrap(BaseConnection.class);
      var copy = new CopyManager(pg);
      var sb = new StringBuilder();
      for (var item : items) {
        sb.append(toCsvRow(item)).append('\n');
      }
      long rows = copy.copyIn(copyCommand(), new StringReader(sb.toString()));
      return new WriteOutcome.AllWritten((int) rows);
    } catch (SQLException e) {
      // A database failure, as the run's funnel says one: the server's sentence, class 22/23 text withheld (#1648, #1679).
      // Anything else — a row toCsvRow could not write — propagates: a chunk failure the funnel words (#2688).
      return new WriteOutcome.AllFailed(SqlFailureText.rootMessage(e), e);
    } catch (IOException e) {
      throw new UncheckedIOException(e);   // copyIn's signature: a StringReader does not throw
    }
  }
}
