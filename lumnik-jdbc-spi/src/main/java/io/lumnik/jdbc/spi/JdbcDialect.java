package io.lumnik.jdbc.spi;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Dialect-specific JDBC operations of one source database. A provider module implements this and
 * is selected per connector by {@code dialect:} or, when absent, by the URL it accepts.
 *
 * <p>{@link #keyComparison} and {@link #limitClause} have no default on purpose: a default
 * (row-value tuple, {@code LIMIT n}) would let a provider compile while emitting SQL its database
 * rejects or reads differently — the silent row loss the key paging must never have. Every provider
 * states both; {@link #listViews} has none either, so a provider does not inherit another catalog's views.
 */
public interface JdbcDialect {

  /** Stable id used in registry lookup and in connector config (lowercase). */
  String id();

  /** Other names the {@code dialect:} field may carry for this provider. Default: none. */
  default Set<String> aliases() { return Set.of(); }

  /** Whether this provider recognises the JDBC URL (its scheme). */
  boolean acceptsUrl(String url);

  /** The JDBC driver class this provider owns; the pool loads it explicitly. */
  String driverClass();

  /**
   * The hosts {@code url} connects to, as this provider's driver reads it (#2002): the hub judges each one before a
   * pool opens. A URL whose hosts the provider cannot tell — an alias resolved elsewhere, a parameter that picks its
   * own socket — is an {@link IllegalArgumentException} that says so and never quotes the URL; so is a URL setting a
   * parameter the provider does not take, or one of {@link #isolationProperties()} (#2027). No default, like
   * {@link #keyComparison}: a provider that inherited one would let its URLs past unjudged.
   */
  List<String> connectHosts(String url);

  /**
   * The driver properties that bound a connection (#2002): {@code connect} for opening it and logging in, always;
   * {@code read} for each read, when present. The hub's doors ask for one; a run does not, its query may rightly run
   * long. With or without {@code read}, the properties that make the driver notice a connection the network dropped
   * (#2741): a dead connection is not a slow query. No default: the names and units are the driver's.
   */
  Map<String, String> timeoutProperties(Duration connect, Optional<Duration> read);

  /**
   * The driver properties set on every connection so the driver offers nothing of the hub's own to a tenant's server:
   * no file, key or ticket it would read by default (#2027). A URL cannot override them, {@link #connectHosts} refuses
   * the names. No default: what a driver reads by itself is the driver's.
   */
  Map<String, String> isolationProperties();

  /**
   * The driver properties {@link #readColumn} needs to read every value whole, set on every connection like the
   * others: PostgreSQL's driver cannot read a {@code timetz} at 24:00 in its binary format (#2607). Default: none.
   */
  default Map<String, String> readProperties() {
    return Map.of();
  }

  /** Why a database that answered did not open a connection: what an integrator corrects, never the driver's words. */
  enum ConnectRefusal { CREDENTIALS, LOGIN, DATABASE, SETTINGS }

  /**
   * Whether {@code failure}, thrown while a connection was opened, is the database's refusal of the login, of the
   * database's name, or of how the connection is asked for. Default: the SQLSTATEs PostgreSQL and its driver give; a provider whose driver tells them by its own error codes
   * overrides it.
   */
  default Optional<ConnectRefusal> connectRefusal(SQLException failure) {
    String state = failure.getSQLState();
    if (state == null) return Optional.empty();
    if (state.equals("28P01")) return Optional.of(ConnectRefusal.CREDENTIALS);
    if (state.startsWith("28")) return Optional.of(ConnectRefusal.LOGIN);
    return switch (state) {
      case "3D000" -> Optional.of(ConnectRefusal.DATABASE);
      case "08004" -> Optional.of(ConnectRefusal.SETTINGS);   // no password for a server that wants one, no SSL on one that has none
      default -> Optional.empty();
    };
  }

  /** Quote an identifier for safe SQL composition. */
  String quoteIdentifier(String identifier);

  /**
   * The comparison of the (already quoted) key columns against the cursor or the run ceiling, with
   * its bind plan. See {@link KeyComparison}. The SQL is joined to other clauses with a bare
   * {@code AND}: an expansion containing {@code OR} must carry its own outer parentheses.
   */
  KeyComparison keyComparison(List<String> quotedColumns, Comparison comparison);

  /** The row-limit clause appended after {@code ORDER BY}, e.g. {@code LIMIT 100}. */
  String limitClause(int limit);

  /**
   * A statement run once on every new connection of this dialect's pool, before it is used — or empty.
   * For a database whose session settings can change what a query means (a sort order or number format
   * taken from the client's locale), so that keyset paging compares in the same order it sorts in.
   * Default: none.
   */
  default Optional<String> sessionInitSql() {
    return Optional.empty();
  }

  /**
   * A statement run on every new connection that the hub can do without: a source that refuses it, by a right its owner
   * took away or a version that does not know it, or that does not answer it in time, is read all the same (#2875). One
   * whose absence would change what a query means is {@link #sessionInitSql}'s. Default: none.
   */
  default Optional<String> optionalSessionSql() {
    return Optional.empty();
  }

  /**
   * The value of column {@code index} (1-based) of the current row, as the reader hands it to the
   * writer. A value hook, not SQL — so unlike {@link #keyComparison} a default is safe: plain
   * {@code getObject}. A provider overrides it for types whose {@code getObject} is not a plain Java
   * value (a LOB locator, a driver-specific timestamp class), and may refuse a type it cannot read by
   * throwing {@link SQLException} (it is wrapped with the table's name by the reader).
   *
   * <p>A time of day keeps every digit when it is read as a {@code LocalTime} (a time without a
   * zone; {@code LocalTime.MAX} is 24:00, as pgJDBC reads it) or an {@code OffsetTime} (a time with
   * one): the reader hands either over as the {@code java.sql.Time} the driver would have
   * built, its fraction of a second kept for the row hash and the stored text (#2601), and for a
   * key: its equality, the cursor and the binding (#2607). A plain {@code java.sql.Time} keeps
   * milliseconds only. The run's ceiling is read through this method too, so it is the rows' own value.
   *
   * <p>A wall-clock time ({@link #isWallClock}) is best read as a {@code LocalDateTime} (#2877): a {@code Timestamp} is
   * built in the hub JVM's zone, which skips an hour in spring, and says nothing of an era.
   */
  default Object readColumn(ResultSet rs, int index) throws SQLException {
    return rs.getObject(index);
  }

  /**
   * Why a read cannot go on from a value of column {@code index}, or empty when it can (#2877): the hub keeps a key and a
   * watermark as text and asks for the rows after it, so a type that does not compare with what was kept, or compares
   * otherwise than it sorts, would fail each run or skip rows. Asked of each before the first page. No default: a provider that forgot it would have
   * those failures back.
   */
  Optional<String> notPageable(ResultSetMetaData md, int index) throws SQLException;

  /**
   * Whether column {@code index} holds a wall-clock time — a date and time the source wrote with no
   * time zone. The driver reads it in the hub JVM's zone, so the hub must not take it for an instant
   * (#1093). Default: JDBC's own reading, {@code Types.TIMESTAMP} being the type without a zone. A
   * provider whose driver reports a zoned type with that same code overrides it — PostgreSQL's does.
   */
  default boolean isWallClock(ResultSetMetaData md, int index) throws SQLException {
    return md.getColumnType(index) == Types.TIMESTAMP;
  }

  /**
   * Why this provider cannot read {@code column}, or empty when it can. Discovery lists the table but
   * names every column answered here, and the guided add refuses a table that has one — so a column the
   * provider cannot read never reaches ingestion. Default: every column is readable.
   */
  default Optional<String> unsupportedReason(ColumnDescriptor column) {
    return Optional.empty();
  }

  /** Table-name globs excluded from discovery unless the request supplies its own patterns. */
  List<String> defaultSkipPatterns();

  /** List user-visible tables in a schema, excluding system tables. */
  List<String> listTables(Connection conn, String schema) throws SQLException;

  /**
   * List user-visible views in a schema, excluding system views — what {@code --include-views} adds to
   * the listing. No default on purpose, like {@link #keyComparison}: a provider must state its own
   * catalog's answer, and one that cannot list views throws {@link SQLException} saying so rather
   * than returning an empty list, which an integrator would read as "this schema has no view".
   */
  List<String> listViews(Connection conn, String schema) throws SQLException;

  /** Whether {@code schema.table} is a base table — one catalog lookup by name, no listing. */
  boolean tableExists(Connection conn, String schema, String table) throws SQLException;

  /** Describe columns for a table (name, jdbc type, nullable). */
  List<ColumnDescriptor> listColumns(Connection conn, String schema, String table) throws SQLException;

  /** Describe foreign keys for a table. */
  List<FkDescriptor> listForeignKeys(Connection conn, String schema, String table) throws SQLException;

  /** Primary key columns of a table, in ordinal order. */
  List<String> listPrimaryKey(Connection conn, String schema, String table) throws SQLException;

  /** Estimated row count (Postgres uses pg_class.reltuples). */
  long estimateRowCount(Connection conn, String schema, String table) throws SQLException;

  /**
   * Pick a watermark column heuristically. Order: updated_at, updated, modified_at,
   * last_modified, then any timestamp-typed column, then numeric PK fallback.
   */
  Optional<String> inferWatermarkColumn(List<ColumnDescriptor> columns, List<String> pk);
}
