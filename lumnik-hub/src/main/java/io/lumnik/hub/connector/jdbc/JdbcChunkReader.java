package io.lumnik.hub.connector.jdbc;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.ItemReader;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.exceptions.KeyValueException;
import io.lumnik.hub.connector.mapping.Infinity;
import io.lumnik.jdbc.spi.JdbcDialect;
import io.lumnik.hub.connector.mapping.Lookback;
import io.lumnik.hub.connector.mapping.writer.SchemaInferrer;
import io.lumnik.hub.connector.mapping.writer.TimeOfDay;
import io.lumnik.hub.connector.mapping.writer.WallClockTimestamp;

import org.jboss.logging.Logger;
import java.sql.*;
import java.sql.Date;
import java.util.*;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.ZoneId;

/**
 * Executes paginated JDBC reads against an external source database.
 *
 * <p>Two modes:
 * <ul>
 *   <li>WATERMARK — reads rows changed since the last cursor (watermark column, with the whole
 *       primary key as tiebreak), a run starting {@code lookback} before the last one's (#2717)</li>
 *   <li>FULL — reads all rows ordered by the whole primary key, enabling chunked full scans</li>
 * </ul>
 *
 * <p>The cursor keeps every key and the watermark in its type and with every digit, from the ceiling to the resume
 * ({@link JdbcCursor}, #2607).
 */
public class JdbcChunkReader implements ItemReader<Map<String, Object>> {

  public enum Mode {
    WATERMARK, FULL;

    /**
     * The query builder's mode for this one. ONE owner: the reader and
     * {@code JdbcConnectorType.runStart} both need it, and the whole risk the ceiling introduces is
     * a probe measuring a key layout the reader does not page on — so the mapping that decides that
     * layout is not a thing to write twice.
     */
    public JdbcQueryBuilder.Mode forQuery() {
      return this == FULL ? JdbcQueryBuilder.Mode.FULL : JdbcQueryBuilder.Mode.WATERMARK;
    }
  }

  private static final Logger LOG = Logger.getLogger(JdbcChunkReader.class);

  /**
   * Key under which this reader stashes {@code Map<columnLabel, pgType>} (the source's declared
   * column types) on the shared {@link ConnectorContext} config, so the writer can authoritatively
   * type columns whose sampled values were all NULL. See {@code JdbcConnectorType.writer}.
   */
  public static final String SOURCE_COLUMN_TYPES_KEY = "_sourceColumnTypes";

  private final String url;
  private final String user;
  private final String password;
  private final String schema;
  private final String table;
  private final String watermarkColumn;
  private final List<String> pkColumns;
  private final Mode mode;
  private final JdbcDialect dialect;
  private final HikariPoolRegistry poolRegistry;
  private final JdbcQueryBuilder qb;
  /** The zone the source writes its date-times in, without saying it: the connection's {@code zone} (#1328). */
  private final ZoneId zone;
  /** How far before the last run's watermark this one starts (#2717). */
  private final Duration lookback;

  /**
   * A change stamped at or before the watermark a run reached may become visible after it passed: a transaction still
   * open then. Ten minutes covers a long one. A manifest that declares none gets it (JdbcConnectorType).
   */
  public static final Duration DEFAULT_LOOKBACK = Duration.ofMinutes(10);

  public JdbcChunkReader(String url, String user, String password, String dialectId,
                         String schema, String table, String watermarkColumn,
                         List<String> pkColumns, Mode mode,
                         JdbcDialect dialect, HikariPoolRegistry poolRegistry, ZoneId zone, Duration lookback) {
    this.url = url;
    this.user = user;
    this.password = password;
    this.schema = schema;
    this.table = table;
    this.watermarkColumn = watermarkColumn;
    this.pkColumns = pkColumns;
    this.mode = mode;
    this.dialect = dialect;
    this.poolRegistry = poolRegistry;
    this.qb = new JdbcQueryBuilder(dialect);
    this.zone = zone;
    this.lookback = lookback;
  }

  @Override
  public ReadResult<Map<String, Object>> read(int chunkSize, ConnectorCursor cursor,
                                              ConnectorContext ctx) {
    // A watermark reader with no watermark column cannot honour its mode: paging on the primary
    // key alone would silently make it a full scan, run after run. Refuse on the first chunk —
    // the declarative validator refuses it at apply time (JdbcConnectorValidator.validateTable), so
    // only a row that predates that check gets here. NOT validateConfig: nothing on the jdbc path
    // calls it.
    if (mode == Mode.WATERMARK && watermarkColumn == null) {
      throw new ConfigValidationException(schema + "." + table
          + ": mode 'watermark' declares no watermark_column — the reader cannot page on a column"
          + " it does not have; set watermark_column, or switch the table to mode 'full'");
    }
    long tenantId = ctx != null ? ctx.tenantId() : -1L;
    JdbcCursor jc = JdbcCursor.fromConnectorCursor(cursor);
    // A re-applied manifest that changes mode, watermark_column or pk_columns meets the cursor the
    // previous configuration persisted (apply upserts the endpoint, keeps the cursor row). Honouring
    // it binds NULL or resumes mid-table — silently. A cursor this reader would not itself write
    // (see buildNextCursor) is ignored: the table restarts. See JdbcChunkReaderModeSwitchIT.
    String mine = cursorColumn();
    if (!jc.pk().isEmpty() && !jc.resumableBy(mine, pkColumns)) {
      LOG.warnf("%s.%s: ignoring cursor persisted by another configuration, or on a key that is empty or not known (col='%s', pk=%s; this reader writes col='%s', pk=%s) — restarting from the beginning",
          schema, table, jc.col(), jc.pk().keySet(), mine, pkColumns);
      jc = JdbcCursor.empty();
    }
    JdbcQueryBuilder.Mode qMode = mode.forQuery();

    // The run's target, measured once by JdbcConnectorType.runStart and carried on the context.
    // Both sides derive their key layout from Mode.forQuery() + JdbcQueryBuilder.keyColumns, so
    // there is nothing here to reconcile. The first version compared the two layouts and fell back
    // to NO bound when they differed — a guard for a state that cannot occur, whose failure mode
    // was a silent return to the endless run this ceiling exists to end.
    JdbcRunBound bound = ctx != null && ctx.bound() instanceof JdbcRunBound b ? b : null;

    // One row past the chunk, read only to see whether it repeats the chunk's last key (#1196).
    // #2717: a run starts a little before the greatest watermark another one reached, that value included, until
    // nothing older can arrive; it goes on from its own positions exactly.
    String run = ctx != null ? String.valueOf(ctx.runId()) : null;
    JdbcCursor.Passage passage = jc.passage();
    boolean startsBefore = run != null && jc.value() != null && !lookback.isZero()
        && (passage == null || !run.equals(passage.run()) && mayStillArrive(passage));
    JdbcQueryBuilder.Select select = startsBefore
        ? qb.buildFirstSelect(schema, table, watermarkColumn, pkColumns, bound, chunkSize + 1)
        : qb.buildSelect(schema, table, watermarkColumn, pkColumns, jc, bound, chunkSize + 1, qMode);
    List<Object> from = startsBefore
        ? List.of(Lookback.before(passage == null ? jc.value() : passage.mark(), lookback)) : cursorKeyValues(jc, qMode);
    String sql = select.sql();

    // The pool is asked inside the try: one that cannot start is the same unreachable source (#1389).
    try (Connection conn = poolRegistry.acquire(url, user, password, tenantId, dialect).getConnection();
         PreparedStatement ps = conn.prepareStatement(sql)) {

      // The whole chunk in one round trip. Left unset, the batch is the driver's: ojdbc 23 read a 500-row
      // chunk in 5 round trips. At the chunk size it took 2, the second only to learn there was no more; one
      // row past the limit (here, past the peeked row), the first fetch comes back short and that says it. pgjdbc honours a fetch size
      // only inside a transaction (it then reads through a server-side cursor); this pool's connections are
      // autocommit, so PostgreSQL still sends the whole result at once, as before.
      ps.setFetchSize(chunkSize + 2);
      int next = bind(ps, select.cursorPlan(), from, 1);
      bind(ps, select.ceilingPlan(), bound == null ? List.of() : bound.values(), next);

      try (ResultSet rs = ps.executeQuery()) {
        List<Map<String, Object>> rows = new ArrayList<>();
        ResultSetMetaData md = rs.getMetaData();
        int colCount = md.getColumnCount();
        captureSourceColumnTypes(md, colCount, ctx);
        boolean[] wallClock = new boolean[colCount + 1];
        for (int i = 1; i <= colCount; i++) wallClock[i] = dialect.isWallClock(md, i);

        while (rs.next()) {
          Map<String, Object> row = new LinkedHashMap<>();
          for (int i = 1; i <= colCount; i++) {
            Object value = dialect.readColumn(rs, i);
            boolean marked = wallClock[i];
            row.put(md.getColumnLabel(i), switch (value) {
              // A source time with no zone, read in the JVM's zone: marked, so the writer stores the
              // wall-clock time in the connection's zone (#1093, #1328). Same time and nanos, so the
              // cursor is unmoved.
              case Timestamp read when marked && !Infinity.is(read) -> WallClockTimestamp.of(read, zone);
              case LocalDateTime clock -> WallClockTimestamp.of(clock, zone);
              // A time of day with every digit (#2601), the driver's java.sql.Time still; a key from its exact value (#2607).
              case LocalTime time -> TimeOfDay.of(time);
              case OffsetTime time -> TimeOfDay.of(time);
              case null, default -> value;
            });
          }
          for (String key : pkColumns) {
            if (row.get(key) == null) throw KeyValueException.missing(schema + "." + table, List.of(key));
          }
          if (!mine.isEmpty() && Infinity.after(row.get(mine))) {
            throw KeyValueException.infiniteWatermark(schema + "." + table, mine);
          }
          rows.add(row);
        }

        // Every non-empty chunk is HasMore (one with no watermark row at all excepted, below) and the stream ends on the read that finds nothing:
        // the engine persists a position only from HasMore (see ReadResult.EndOfStream), so a
        // loaded EndOfStream would forfeit its tail. Costs one 0-row keyset query per run.
        if (rows.isEmpty()) {
          return new ReadResult.EndOfStream<>(rows);
        }
        if (rows.size() > chunkSize) refuseKeyCutByTheChunk(rows.getLast(), rows.get(chunkSize - 1), qMode);
        boolean more = rows.size() > chunkSize;
        if (more) rows.removeLast();
        Map<String, Object> resumeRow = lastRowToResumeFrom(rows);
        // Rows with no watermark only: none can be a resume point, and the same cursor back as HasMore
        // would read them again for ever. The stream ends on them, bare: no position is stored, so the
        // next run reads them again (an upsert by key, IN counts them) (#1921).
        if (resumeRow == null) return new ReadResult.EndOfStream<>(rows);
        return new ReadResult.HasMore<>(rows, buildNextCursor(resumeRow, jc, bound, ctx, !more).toConnectorCursor());
      }

    } catch (SQLException | RuntimeException e) {
      JdbcUnreachable.refuse(schema + "." + table, dialect, e);
      if (e instanceof RuntimeException r) throw r;
      // Families, so the table travels (#2683). A provider refusing a column type (JdbcDialect.readColumn) names the
      // column and the type: the run reads them as the root, class 0A.
      if (e instanceof SQLFeatureNotSupportedException)
        throw new ConnectorException("JDBC read failed on " + schema + "." + table, e);
      throw new ConnectorException(Jdbc.failureText("JDBC read on " + schema + "." + table, e), e);
    }
  }

  /**
   * The row past the chunk under the chunk's last key (#1196): the next read resumes past that key, so it
   * would never read this row — the key does not identify a row, and the hub table holds one row per key.
   * Before, the row was skipped without a word; now the run fails, naming the key.
   */
  private void refuseKeyCutByTheChunk(Map<String, Object> peeked, Map<String, Object> last,
                                      JdbcQueryBuilder.Mode qMode) {
    for (String key : JdbcQueryBuilder.keyColumns(watermarkColumn, pkColumns, qMode)) {
      if (!Objects.equals(peeked.get(key), last.get(key))) return;
    }
    throw new ConfigValidationException("pk_columns (" + String.join(", ", pkColumns) + ") does not identify one "
        + "row of " + schema + "." + table + ": two rows share the key where a read ends, and paging past it would "
        + "skip one — declare the columns of the source table's primary key");
  }

  /**
   * Records the source's declared column types (label → PostgreSQL type) on the shared context so
   * the writer can type all-NULL-sampled columns authoritatively. Best-effort: skipped when there
   * is no context or its config map is immutable (e.g. unit tests).
   */
  private static void captureSourceColumnTypes(ResultSetMetaData md, int colCount, ConnectorContext ctx)
      throws SQLException {
    if (ctx == null || ctx.config() == null) return;
    Map<String, String> colTypes = new LinkedHashMap<>();
    for (int i = 1; i <= colCount; i++) {
      colTypes.put(md.getColumnLabel(i), SchemaInferrer.pgTypeForSqlType(md.getColumnType(i)));
    }
    try {
      ctx.config().put(SOURCE_COLUMN_TYPES_KEY, colTypes);
    } catch (UnsupportedOperationException _) {
      // Immutable config (tests) — hints are an optimization; value inference remains the fallback.
    }
  }

  /**
   * The cursor's value for each key column, in the very order {@link JdbcQueryBuilder#keyColumns} gave
   * the SELECT — so a change to the key layout moves the plan's targets and their values together.
   * Empty when the cursor carries nothing (a first read). Each value comes back in its type ({@link JdbcCursor}).
   */
  private List<Object> cursorKeyValues(JdbcCursor jc, JdbcQueryBuilder.Mode m) {
    if (jc == null || jc.pk().isEmpty()) return List.of();

    List<String> keys = JdbcQueryBuilder.keyColumns(watermarkColumn, pkColumns, m);
    List<Object> values = new ArrayList<>(keys.size());
    for (int i = 0; i < keys.size(); i++) {
      // keyColumns puts the watermark first in WATERMARK mode; every other key is a pk column,
      // read by name so it cannot drift with the order the store returned the cursor in.
      values.add(i == 0 && m == JdbcQueryBuilder.Mode.WATERMARK ? jc.value() : jc.pk().get(keys.get(i)));
    }
    return values;
  }

  /**
   * Bind one value per {@code ?} of a comparison: placeholder {@code i} takes
   * {@code keyValues[plan[i]]}, starting at JDBC index {@code firstIndex}. Returns the index the next
   * clause starts at — the count the previous binder RETURNS is what places the ceiling, not a
   * re-derivation of "did the cursor emit a clause?", which is the same question answered twice and
   * the way the two drift apart. A dialect that expands a tuple repeats an index in its plan, and the
   * value is bound once per occurrence.
   *
   * <p>A {@link Timestamp} goes through {@code setTimestamp}; everything else through
   * {@code setObject} with the driver's own value — the ceiling's values never went through jsonb, so
   * there is nothing to parse back (that is the point of measuring the ceiling per run and never
   * persisting it).
   */
  static int bind(PreparedStatement ps, List<Integer> plan, List<Object> keyValues, int firstIndex)
      throws SQLException {
    for (int i = 0; i < plan.size(); i++) {
      Object v = keyValues.get(plan.get(i));
      if (v instanceof WallClockTimestamp clock) {
        ps.setObject(firstIndex + i, clock.toLocalDateTime());   // a Timestamp of this JVM may ask from another time (#2877)
      } else if (v instanceof Timestamp ts) {
        ps.setTimestamp(firstIndex + i, ts);
      } else {
        ps.setObject(firstIndex + i, v);
      }
    }
    return firstIndex + plan.size();
  }

  /**
   * The row the next read resumes after. A row with no watermark cannot be one: it sorts last, its
   * cursor would hold no value, and {@code (wm, pk) > (NULL, …)} is unknown for every row, so every
   * later run would read nothing (#1921). The last row that HAS a watermark is the resume point;
   * {@code null} when none does. A full scan has no watermark, its last row always serves.
   */
  private Map<String, Object> lastRowToResumeFrom(List<Map<String, Object>> rows) {
    String col = cursorColumn();
    if (col.isEmpty()) return rows.getLast();
    for (int i = rows.size() - 1; i >= 0; i--) {
      if (rows.get(i).get(col) != null) return rows.get(i);
    }
    return null;
  }

  /** Build the next cursor from the last row read, the watermark's value as read: {@link JdbcCursor} keeps its type. */
  private JdbcCursor buildNextCursor(Map<String, Object> lastRow, JdbcCursor before, JdbcRunBound bound,
                                     ConnectorContext ctx, boolean ended) {
    String col = cursorColumn();
    Object wmValue = col.isEmpty() ? null : lastRow.get(col);

    // Every primary-key column, in declaration order: a cursor holding only the first one resumes
    // at the next distinct value of that column and skips the rest of the group it stopped inside.
    Map<String, Object> pkMap = new LinkedHashMap<>();
    for (String pkCol : pkColumns) {
      pkMap.put(pkCol, lastRow.get(pkCol));
    }

    // A full scan has no watermark to start before.
    return new JdbcCursor(col, wmValue, pkMap,
        wmValue == null || ctx == null ? null : passage(wmValue, before, bound, ctx, ended));
  }

  /**
   * The passage stored with a position at {@code value} (#2717). A watermark never reached before is seen now; one
   * already reached is settled once a run that began late enough after it was first seen has passed again.
   */
  private JdbcCursor.Passage passage(Object value, JdbcCursor before, JdbcRunBound bound, ConnectorContext ctx,
                                     boolean ended) {
    String run = String.valueOf(ctx.runId());
    JdbcCursor.Passage last = before.passage();
    if (last == null || passes(value, last.mark())) {
      return new JdbcCursor.Passage(run, value, ctx.clock().instant(), null, ended);
    }
    Duration open = Lookback.settlesAfter(last.mark(), lookback);
    boolean settled = open != null && bound != null && !bound.measuredAt().isBefore(last.since().plus(open));
    return new JdbcCursor.Passage(run, last.mark(), last.since(), settled ? lookback : null, ended);
  }

  /**
   * Whether a run that starts from another's {@code passage} looks before it. What settled with a shorter lookback than
   * the manifest now declares is looked at again (#2757): the window it closed was not that long. A value that says
   * nothing of elapsed time never settles: a run stopped among rows sharing one is gone on from exactly, or a load cut
   * each time would never get past them.
   */
  private boolean mayStillArrive(JdbcCursor.Passage passage) {
    boolean settled = passage.settled() != null && passage.settled().compareTo(lookback) >= 0;
    return !settled && (passage.ended() || Lookback.settlesAfter(passage.mark(), lookback) != null);
  }

  /** Whether {@code value}, read after {@code mark} was reached, is past it. Only a timestamp or a date is read before it. */
  private static boolean passes(Object value, Object mark) {
    if (Infinity.is(mark)) return !Infinity.is(value);   // -infinity: the other is refused (#2722)
    return switch (value) {
      case Timestamp t when mark instanceof Timestamp m -> t.toLocalDateTime().isAfter(m.toLocalDateTime());
      case Date d when mark instanceof Date m -> d.toLocalDate().isAfter(m.toLocalDate());
      default -> !value.equals(mark);
    };
  }

  /** The {@code col} this reader stamps on the cursors it writes: the watermark column, or {@code ""} for a full scan. */
  private String cursorColumn() {
    return cursorColumn(mode, watermarkColumn);
  }

  static String cursorColumn(Mode mode, String watermarkColumn) {
    return (mode == Mode.WATERMARK && watermarkColumn != null) ? watermarkColumn : "";
  }
}
