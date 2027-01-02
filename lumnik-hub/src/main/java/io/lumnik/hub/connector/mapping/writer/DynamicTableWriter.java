package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.error.Throwables;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.event.RunTableStats;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.spec.SourceFile;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.EntityViewCompiler.Rebuilt;
import io.lumnik.hub.entity.NewWriterScopes;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.search.mark.SearchProjectionRunHook;
import io.lumnik.hub.search.mark.SearchProjectionRunHook.RowKeys;
import io.lumnik.hub.sql.JsonbSql;
import io.lumnik.hub.sql.TableLock;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.postgresql.util.PGobject;

import java.math.BigDecimal;
import org.postgresql.util.PSQLException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * Writes rows to per-tenant dynamic Postgres tables.
 * Auto-creates the table (with RLS + indexes) on first write.
 *
 * <p>Uses the admin datasource for all DDL and DML so that:
 * <ul>
 *   <li>DDL executes without RLS restrictions.
 *   <li>Inserts bypass RLS (admin BYPASSRLS in production; same user in tests).
 * </ul>
 *
 * <p>Each table carries a {@code tenant_id} column so RLS can isolate per-tenant rows
 * when accessed via the default (app) datasource.
 */
@ApplicationScoped
public class DynamicTableWriter {

  private static final Logger LOG = Logger.getLogger(DynamicTableWriter.class);

  @Inject SchemaInferrer inferrer;
  @Inject DynamicTableRegistry registry;
  @Inject RunTableStats stats;
  @Inject RowEventGate gate;
  @Inject ObjectMapper mapper;
  @Inject DriftDetector driftDetector;
  @Inject SourceKeyIndex keyIndex;
  @Inject EntityViewCompiler viewCompiler;
  @Inject RefreshStage stage;
  @Inject SearchProjectionRunHook searchMarks;

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  /**
   * Write a batch of rows to the target table.
   * Creates the table on first call for this (tenantId, mappingId) pair.
   *
   * @param spec   table spec from mapping configuration
   * @param rows   data rows (column → value), one map per row
   * @param sys    system context maps (one per row): _row_hash, _source, _run_id, _mapping_version, _mapping
   * @param tenantId current tenant
   */
  /** Overload without a connector link (internal/test paths). */
  public void write(MappingTarget.Table spec, List<Map<String, Object>> rows,
                    List<Map<String, Object>> systemContexts, Long tenantId) {
    write(spec, rows, systemContexts, tenantId, null);
  }

  public void write(MappingTarget.Table spec, List<Map<String, Object>> rows,
                    List<Map<String, Object>> systemContexts, Long tenantId,
                    UUID connectorId) {
    write(spec, rows, systemContexts, tenantId, connectorId, Map.of());
  }

  /**
   * @param sourceTypeHints column → PostgreSQL type from the source's declared metadata
   *   (e.g. JDBC {@code ResultSetMetaData}). Used by {@link SchemaInferrer} only for columns the
   *   batch could not type because every sampled value was NULL — fixing sparse columns that would
   *   otherwise freeze to TEXT and break cross-table joins. Pass {@code Map.of()} when unavailable.
   */
  public void write(MappingTarget.Table spec, List<Map<String, Object>> rows,
                    List<Map<String, Object>> systemContexts, Long tenantId,
                    UUID connectorId, Map<String, String> sourceTypeHints) {
    if (rows.isEmpty()) return;
    refuseSystemColumnCollisions(rows);
    if (spec.marksSeen()) refuseSeenRunCollision(rows);
    if (spec.key() != null) SourceKeyIndex.refuseRepeatedKeyInChunk(spec, rows, systemContexts);

    String mappingId = (String) systemContexts.get(0).get("_mapping");

    Map<String, String> registered = registry.findSchema(tenantId, mappingId, connectorId);
    refuseFileColumnCollisions(rows, spec.file() == null && registered != null ? registered.keySet() : Set.of());
    SourceFile file = spec.file() == null ? null : spec.file().get();
    if (file != null) sayTheFile(systemContexts, file);
    // A first write creates, then evolves: a widening is the evolve step's, in its own transaction (#1600).
    if (registered == null) registered = createSchema(spec, rows, sourceTypeHints, tenantId, mappingId, connectorId);
    registered = evolveSchema(spec, rows, registered, sourceTypeHints, tenantId, mappingId, connectorId);
    refuseALostTime(spec, rows, registered, connectorId);
    if (spec.file() != null) addFileColumns(spec);
    if (spec.key() != null) {
      UUID runId = runIdOf(systemContexts);
      stats.recordRemoved(runId, keyIndex.ensure(spec, sourceOf(systemContexts), tenantId, runId));
      keyIndex.refuseRepeatedKeyInRun(spec, rows, systemContexts, registered, tenantId, sourceOf(systemContexts), runId);
    }

    // A full refresh stages its rows; the guards publish them whole at the end of the stream, or discard them (#2268).
    Written w;
    try {
      w = land(spec, rows, systemContexts, tenantId, registered, connectorId);
      if (file != null && !spec.marksSeen()) FolderRun.redate(adminDs, spec, tenantId, file.lot(), file.redated());
    } catch (ConnectorException e) {
      throw DATATYPE_MISMATCH.equals(Jdbc.sqlStateOf(e)) ? typesKept(spec, connectorId, e) : e;
    }
    // Recorded here, once, whatever insert path ran: the incremental resolution pass reads only the
    // tables a run recorded (#904), so a path stamping _run_id unrecorded would go unresolved. A full refresh's
    // stage is nothing a reader sees: RefreshStage records the table when it publishes (#2268).
    if (!spec.marksSeen()) {
      stats.recordCounts(runIdOf(systemContexts), fqnUnquoted(spec), w.written(), w.skipped());
    }
  }

  private Written land(MappingTarget.Table spec, List<Map<String, Object>> rows, List<Map<String, Object>> systemContexts,
                       Long tenantId, Map<String, String> registered, UUID connectorId) {
    if (spec.marksSeen()) {
      stage.ensure(spec, registered);
      try {
        return insertRowsBatched(RefreshStage.of(spec), RefreshStage.CONFLICT, null, rows, systemContexts, tenantId,
            registered);
      } catch (ConnectorException e) {
        stage.forget(spec);   // the next chunk checks the stage against the live table again
        throw e;
      }
    }
    return insertRows(spec, rows, systemContexts, tenantId, registered, connectorId);
  }

  /**
   * A value of another type than its column's (42804) fails every run (#2859): the column was typed by the first rows, and
   * a mapping or a source changed since. The database names the column and the two types, after these words. The live
   * table's name: a full refresh writes its stage first (#2268), which nobody else knows.
   */
  private ConnectorException typesKept(MappingTarget.Table spec, UUID connectorId, ConnectorException e) {
    return new ConnectorException(DynamicTableRegistry.DYNAMIC_SCHEMA + "." + spec.name() + " keeps the types it was created "
        + "with, and a value read has another: " + retype(spec, connectorId), e.getCause());
  }

  /** How {@code spec}'s table, and every column's type with it, is made anew. */
  private String retype(MappingTarget.Table spec, UUID connectorId) {
    return TableAnew.retype("<connector>",
        DynamicTableRegistry.goesWith(adminDs, connectorId, DynamicTableRegistry.DYNAMIC_SCHEMA, spec.name()), OWN_TABLE);
  }

  /**
   * A value with a time for a {@code DATE} column (#2877): PostgreSQL takes it and drops its time in silence, on another day
   * in some zones. The source's column, or its mapping's format, changed since the first rows typed the column.
   */
  private void refuseALostTime(MappingTarget.Table spec, List<Map<String, Object>> rows, Map<String, String> registered,
                               UUID connectorId) {
    for (Map.Entry<String, String> column : registered.entrySet()) {
      if (!"date".equalsIgnoreCase(column.getValue())
          || rows.stream().noneMatch(row -> SchemaInferrer.isTimestamp(row.get(column.getKey())))) continue;
      throw new ConfigValidationException("column " + column.getKey() + " of " + DynamicTableRegistry.DYNAMIC_SCHEMA + "."
          + spec.name() + " is a date since its first rows, and the source now gives it with a time, which would be lost: "
          + retype(spec, connectorId));
    }
  }

  /** How a connector is given a hub table of its own, by its type. */
  private static final String OWN_TABLE = "jdbc: source.tables[].target; csv: the table is named after the connector, rename it; "
      + "kafka: the endpoint's name";

  /**
   * What tells which of {@code rows} the table cannot take from the connector's mapping (#2860). The mapping's own columns are
   * known by its registry; the table itself is read only when a row brings another.
   */
  public RowFit fit(MappingTarget.Table spec, long tenantId, String mappingId, UUID connectorId, List<Map<String, Object>> rows) {
    Map<String, String> registered = registry.findSchema(tenantId, mappingId, connectorId);
    if (registered != null && registered.keySet().containsAll(columnsOf(rows))) return new RowFit(registered, registered.keySet(), 0);
    Map<String, String> columns = driftDetector.actualSchema(spec.schema(), spec.name());
    if (registered == null && columns != null) {   // another connector's table refuses this one, never its rows one by one
      Jdbc.transaction(adminDs, "DynamicTableWriter.fit", (Jdbc.TxBody) c -> refuseSecondWriter(c, spec, tenantId, connectorId));
    }
    int used = columns == null ? SYSTEM_PRELUDE.size() + 1   // and the tenant's
        : Jdbc.queryOne(adminDs, "DynamicTableWriter.fit columns", "SELECT relnatts::int FROM pg_catalog.pg_class WHERE oid = to_regclass(?)",
            ps -> ps.setString(1, fqn(spec)), rs -> rs.getInt(1)).orElse(0);
    return new RowFit(columns == null ? Map.of() : columns, registered == null ? Set.of() : registered.keySet(), RowFit.MOST_COLUMNS - used);
  }

  /**
   * First write for THIS mapping: {@code registry.findSchema} came back null, but the physical
   * table may not be new — a sibling mapping can already have created {@code spec}'s table, an
   * earlier registry row for this same mapping can have been deleted with the table left
   * standing, or a CONCURRENT first write from another mapping onto the same new table can be
   * racing this one right now (connector runs fan out onto virtual threads). {@code CREATE TABLE
   * IF NOT EXISTS} is then a silent no-op for whichever call loses that race, so registering
   * whatever THIS chunk infers would let the registry disagree with the table it is supposed to
   * describe from the very first write — the gap #525 named.
   *
   * <p>A {@code pg_advisory_xact_lock} keyed by {@code schema.table} removes the concurrent case
   * outright: only one writer at a time runs this body for a given physical table, so
   * {@code CREATE TABLE IF NOT EXISTS} is a genuine, uncontended existence check exactly like the
   * sequential case, and {@link DriftDetector#actualSchema} — read only AFTER creation, never
   * before — sees the table whichever writer created it. Two earlier review rounds tried to reach
   * this by catching the specific SQLSTATEs a lost "IF NOT EXISTS" race can surface as; that could
   * not stay correct, because {@code createIndexes()} can raise that exact same SQLSTATE for a
   * genuine unique constraint violated by real duplicate data, which must still fail the write.
   *
   * <p>Everything the locked body touches — the create DDL, the physical-schema read, and the
   * registry write — runs on this ONE connection {@code c}, never a second one checked out from
   * the same pool while this one sits idle: round 3 review found that shape starves the admin
   * pool once enough concurrent first-writes to DISTINCT tables are each holding a lock connection
   * and blocking on a second. {@code pg_advisory_xact_lock} then releases automatically on commit
   * or rollback, including the exceptional path.
   */
  private Map<String, String> createSchema(MappingTarget.Table spec, List<Map<String, Object>> rows,
                                           Map<String, String> sourceTypeHints, Long tenantId,
                                           String mappingId, UUID connectorId) {
    try {
      return Jdbc.transaction(adminDs, "DynamicTableWriter.createSchema", c -> {
        firstWriteLock(c, spec.schema(), spec.name());
        refuseSecondWriter(c, spec, tenantId, connectorId);
        NewWriterScopes.requireNewWriterWithinReaders(c, tenantId, spec.schema(), spec.name(), connectorId);

        Map<String, String> inferred = inferrer.infer(rows, sourceTypeHints);
        createTable(c, spec, inferred);
        createIndexes(c, spec, tenantId);
        enableRLS(c, spec);

        Map<String, String> actual = driftDetector.actualSchema(c, spec.schema(), spec.name());
        actual.keySet().removeAll(SYSTEM_COLUMNS);
        if (spec.marksSeen()) actual.keySet().remove(SEEN_RUN);   // elsewhere a column of that name is the source's
        if (spec.file() != null) actual.keySet().removeAll(FileOrder.COLUMNS);
        // Never widen here (#1600): enableRLS holds the table, and a widening may rebuild entity views, whose locks
        // come first. write() runs evolveSchema right after this commits; it widens in a transaction of its own.
        Map<String, String> reconciled = applyDrift(c, spec, rows, actual, sourceTypeHints, null, tenantId);
        // #2023: the table may be another tenant's already, with columns of its own. This tenant's schema — what its
        // card lists, what its Entities may name — is the columns its own data brings, typed as the table holds them.
        reconciled.keySet().retainAll(columnsOf(rows));

        registry.register(c, tenantId, mappingId, spec.schema(), spec.name(), reconciled, connectorId);
        return reconciled;
      });
    } catch (ConfigValidationException e) {
      throw e;   // refuseSecondWriter's refusal, rolled back
    } catch (RuntimeException e) {
      // The body's database failures arrive labelled by Jdbc.transaction: one text for all, as SourceKeyIndex.ensure.
      throw refused(spec, tenantId, "DynamicTableWriter.createSchema", e);
    }
  }

  /**
   * A hub table is named after its source, so a second connector of the tenant can reach a table
   * another one writes without anyone deciding it; their rows would merge and their scopes with
   * them (#1199). Refused at this connector's first write, naming the holder. A connector already
   * registered for the table never gets here: a sharing that predates the refusal keeps working.
   * Per connector type, the gesture that names another hub table, as in
   * {@link #refuseSystemColumnCollisions}.
   */
  private void refuseSecondWriter(Connection c, MappingTarget.Table spec, Long tenantId, UUID connectorId)
      throws SQLException {
    if (connectorId == null) return;
    String holder = registry.otherWriter(c, tenantId, spec.schema(), spec.name(), connectorId);
    if (holder == null) return;
    throw new ConfigValidationException(
        fqnUnquoted(spec) + " is already written by connector '" + holder + "'; a second connector "
        + "cannot write it — give this one its own hub table: " + OWN_TABLE);
  }

  /** The lock a table's first write holds; a connector delete takes it too before dropping the table. */
  static void firstWriteLock(Connection c, String schema, String table) throws SQLException {
    TableLock.exclusive(c, schema, table);
  }

  /**
   * The same lock, shared and held by the session: a write that registers outside
   * {@link #firstWriteLock} (the hybrid writer) holds it for the whole write, so a connector delete
   * deciding whether to drop the table waits for it, and writers never wait on each other (#1186).
   * Pair it with {@link #releaseWriteLock} in a {@code finally}: a pooled connection keeps it otherwise.
   */
  static void writeLock(Connection c, String schema, String table) throws SQLException {
    TableLock.shared(c, schema, table);
  }

  static void releaseWriteLock(Connection c, String schema, String table) throws SQLException {
    TableLock.releaseShared(c, schema, table);
  }

  /**
   * Subsequent writes: ALTER TABLE for any columns not seen before, then re-register the schema.
   *
   * <p>The new column is typed from the chunk that introduces it, by the same inferrer and the
   * same source hints the first chunk used. It used to be added as TEXT, always: type inference
   * ran only in {@link #createSchema}, so a number or a boolean a producer added on day two froze
   * to its string form — {@code "42"}, {@code "true"} — and a nested object to JSON text rather
   * than jsonb, silently, with no warning and no report. Schema drift is a kafka topic's daily
   * bread and a jdbc source gains columns the same way, so "later" is not a rare path (#485).
   *
   * <p>The bound is the chunk: inference reads only the rows in hand, exactly as creation does,
   * and a column all-NULL across them falls back to its source hint and then to TEXT. The line is
   * logged because a schema decision taken from a partial sample is one an operator may want to
   * revisit — that gesture is `lm endpoint reset-cursor` once the producer has settled.
   */
  private Map<String, String> evolveSchema(MappingTarget.Table spec, List<Map<String, Object>> rows,
                                           Map<String, String> registered,
                                           Map<String, String> sourceTypeHints, Long tenantId,
                                           String mappingId, UUID connectorId) {
    Map<String, String> updated = applyDrift(spec, rows, registered, sourceTypeHints, tenantId);
    if (updated.equals(registered)) return registered;

    // Run all DDL BEFORE advancing the registry — mirrors the creation branch, where register()
    // is the last step (the "commit" of successful DDL). If createIndexes throws, the registry
    // stays in its pre-evolution state so the next run re-detects newCols and retries; ALTER and
    // index DDL are both IF NOT EXISTS, so the retry is safe.
    registry.register(tenantId, mappingId, spec.schema(), spec.name(), updated, connectorId);
    return updated;
  }

  /** {@link #applyDrift(Connection, MappingTarget.Table, List, Map, Map, List, long)} on its own connection —
   *  {@link #evolveSchema}'s unlocked call, where no wider transaction is already in hand. */
  private Map<String, String> applyDrift(MappingTarget.Table spec, List<Map<String, Object>> rows,
                                         Map<String, String> base, Map<String, String> sourceTypeHints, long tenantId) {
    List<Rebuilt> rebuilt = new ArrayList<>();
    Map<String, String> drifted;
    try {
      try (Connection c = adminDs.getConnection()) {
        drifted = applyDrift(c, spec, rows, base, sourceTypeHints, rebuilt, tenantId);
      } catch (SQLException e) {
        throw refused(spec, tenantId, "DynamicTableWriter.applyDrift", e);
      }
    } finally {
      // Once c is back (the cards are read on the admin pool too), and even when a later step of this drift failed:
      // a reshape that committed must still recycle the plans and refresh the cards. Best-effort, it never hides
      // that failure (#1600).
      viewCompiler.afterRebuilt(rebuilt);
    }
    return drifted;
  }

  /**
   * Widens too-narrow columns then adds new ones against {@code base}, issuing whatever ALTER DDL
   * each requires, and returns the resulting schema — equal to {@code base} (by content) when
   * this chunk drove no change. {@code base} is registry truth for {@link #evolveSchema}'s own
   * call and physical truth (via {@link DriftDetector}) for {@link #createSchema}'s — the one
   * place #525 found the two disagreeing.
   */
  private Map<String, String> applyDrift(Connection c, MappingTarget.Table spec, List<Map<String, Object>> rows,
                                         Map<String, String> base, Map<String, String> sourceTypeHints,
                                         List<Rebuilt> rebuilt, long tenantId) throws SQLException {
    Set<String> newCols = detectNewColumns(rows, base);
    // rebuilt == null: never widen here (createSchema); otherwise what a widening rebuilt is added to it.
    if (newCols.isEmpty() && (rebuilt == null || widenings(rows, base).isEmpty())) return base;

    Map<String, String> updated = new LinkedHashMap<>(base);
    // The physical schema decides (#1600, #2023): the table is shared, and another tenant may have widened a column or
    // made one already — then only this tenant's registry is behind, and no DDL is due.
    Map<String, String> actual = driftDetector.actualSchema(c, spec.schema(), spec.name());

    if (!newCols.isEmpty()) {
      Map<String, String> inferred = inferrer.infer(rows, sourceTypeHints);
      Set<String> added = new LinkedHashSet<>();
      for (String col : newCols) {
        String made = physical(actual, col);   // made by another tenant: its type is the table's
        if (made == null) {
          alterAddColumn(c, spec, col, inferred.getOrDefault(col, "TEXT"));
          added.add(col);
        }
        updated.put(col, made != null ? made : inferred.getOrDefault(col, "TEXT"));
      }
      if (!added.isEmpty()) {
        // ADD COLUMN IF NOT EXISTS does nothing when another tenant's writer added it meanwhile: its type is the table's.
        actual = driftDetector.actualSchema(c, spec.schema(), spec.name());
        for (String col : added) if (physical(actual, col) != null) updated.put(col, physical(actual, col));
        // In the order they were ADDED, which is now the chunk's own order and therefore the
        // table's — the sort this line used to carry existed only to make an unordered set
        // deterministic, and it read as a different order from the one `\d` shows.
        LOG.infof("%s.%s: %d column(s) added mid-run, typed from this chunk: %s",
            spec.schema(), spec.name(), added.size(),
            added.stream().map(col -> col + " " + updated.get(col)).collect(Collectors.joining(", ")));
        // Index DDL only has something to do when a column appeared; widening one changes no index.
        createIndexes(c, spec, tenantId);
      }
    }

    // After the new columns: one another tenant made whole-number is judged against this chunk too (#2023).
    Set<String> tooNarrow = rebuilt != null ? widenings(rows, updated) : Set.of();
    if (!tooNarrow.isEmpty()) {
      Set<String> narrow = new LinkedHashSet<>();
      for (String col : tooNarrow) {
        String physical = physical(actual, col);
        if (BIGINT.equals(physical) || LEGACY_NUMERIC.equals(physical)) narrow.add(col);
        else if (physical != null) updated.put(col, physical);
      }
      if (!narrow.isEmpty()) {
        rebuilt.add(widenColumns(c, spec, narrow));
        for (String col : narrow) updated.put(col, NUMERIC);
        LOG.infof("%s.%s: %d column(s) widened to %s by this chunk (a fraction, a whole number past 2^63, or a decimal past the old scale of 4): %s",
            spec.schema(), spec.name(), narrow.size(), NUMERIC, String.join(", ", narrow));
      }
    }

    return updated;
  }

  /** The type of {@code col} in the catalog's columns, which holds 63 bytes of a name (#2860); null when it has none. */
  private static String physical(Map<String, String> actual, String col) {
    return actual == null ? null : actual.get(SqlIdentifiers.keptName(col));
  }

  /** The columns the chunk's rows carry. */
  private static Set<String> columnsOf(List<Map<String, Object>> rows) {
    Set<String> cols = new LinkedHashSet<>();
    for (var r : rows) cols.addAll(r.keySet());
    return cols;
  }

  /**
   * Columns this chunk carries that the registry has never seen, in the order the chunk presents
   * them.
   *
   * <p>ORDERED, and that is load-bearing: {@code evolveSchema} adds them by iterating this set,
   * and Postgres's physical column order follows the order columns are ADDED. A {@code HashSet}
   * here meant a producer adding three fields on day two got them in hash order — the exact
   * scramble #496 removed from the creation path, left standing on the path schema drift actually
   * takes (caught in review).
   */
  private Set<String> detectNewColumns(List<Map<String, Object>> rows, Map<String, String> registered) {
    Set<String> newCols = columnsOf(rows);
    newCols.removeAll(registered.keySet());
    return newCols;
  }

  private void alterAddColumn(Connection c, MappingTarget.Table spec, String column, String pgType)
      throws SQLException {
    exec(c, "ALTER TABLE " + fqn(spec) + " ADD COLUMN IF NOT EXISTS " + quoteIdent(column) + " " + pgType);
  }

  /** The widening types, read from the inferrer that emits them: {@code bigint} and {@code numeric(18,4)} -> {@code numeric}. */
  private static final String BIGINT = SchemaInferrer.BIGINT;
  private static final String LEGACY_NUMERIC = SchemaInferrer.LEGACY_NUMERIC;
  private static final String NUMERIC = SchemaInferrer.NUMERIC;

  /**
   * The registered {@code BIGINT} columns this chunk feeds a number that is not whole.
   *
   * <p>{@link SchemaInferrer} types a column of whole numbers {@code BIGINT} so a whole number
   * reads as one (#497) — but it only ever sees the chunk in hand, and a {@code credit_limit} of
   * {@code 1000, 2000} in the first chunk can be {@code 748.5} in the fifth. Without this, that
   * fifth chunk's INSERT would die ("column is of type bigint but expression is of type double
   * precision") and take the run with it, for what is a cosmetic gain.
   *
   * <p>ONE direction, two origins. {@code bigint → numeric} loses nothing, so it needs no arbitration; neither
   * does {@code numeric(18,4) → numeric}, the column of a table created before #1862, and it is due only for a
   * value that type cannot hold as read (a fifth decimal, or past 14 digits before the point) — a value that fits rewrites
   * nothing. Every other drift stays what it was — the first chunk types the column, and a
   * value that cannot be bound to it is the source contradicting itself. Pure and
   * package-visible so the detection can be pinned without a datasource.
   */
  static Set<String> widenings(List<Map<String, Object>> rows, Map<String, String> registered) {
    Set<String> out = new LinkedHashSet<>();
    for (Map<String, Object> row : rows) {
      for (Map.Entry<String, Object> e : row.entrySet()) {
        if (out.contains(e.getKey())) continue;
        String type = registered.get(e.getKey());
        Object v = e.getValue();
        if (BIGINT.equals(type) ? v instanceof Number && !SchemaInferrer.isIntegral(v)
            : LEGACY_NUMERIC.equals(type) && exceedsLegacyNumeric(v)) {
          out.add(e.getKey());
        }
      }
    }
    return out;
  }

  /** True when {@code v} does not fit {@code numeric(18,4)}: more than four decimals, or more than 14 digits before the point. */
  private static boolean exceedsLegacyNumeric(Object v) {
    if (!(v instanceof Number n)) return false;
    if ((v instanceof Double || v instanceof Float) && !Double.isFinite(n.doubleValue())) return false;
    // toString, not doubleValue: a Float 1.1f is 1.1, not the 1.10000002384... its binary expansion gives.
    BigDecimal d = v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
    return d.precision() - d.scale() > 14 || d.scale() > 4 && d.stripTrailingZeros().scale() > 4;
  }

  /**
   * Widens every too-narrow column of this chunk in ONE statement.
   * {@code ALTER COLUMN TYPE} rewrites the whole table under an ACCESS EXCLUSIVE lock, so a
   * statement per column would rewrite it once per column and take the lock once per column —
   * three narrowed columns discovered together, three full rewrites. Postgres accepts the
   * comma-separated form and pays for one. (Its {@code ADD COLUMN} neighbour above stays a
   * statement per column on purpose: adding a column without a default is metadata-only.)
   */
  private Rebuilt widenColumns(Connection c, MappingTarget.Table spec, Set<String> columns) {
    String alters = columns.stream()
        .map(col -> "ALTER COLUMN " + quoteIdent(col) + " TYPE " + NUMERIC)
        .collect(Collectors.joining(", "));
    // On the connection applyDrift already holds: a second one from the admin pool while it waits would starve it.
    return viewCompiler.reshape(c, spec.schema(), spec.name(), columns,
        conn -> exec(conn, "ALTER TABLE " + fqn(spec) + " " + alters));
  }

  // ── DDL ────────────────────────────────────────────────────────────────────

  // ── System column names ────────────────────────────────────────────────────
  // Declared BEFORE SYSTEM_COLUMNS on purpose: static initialisers run in source order, and
  // Set.of() rejects null, so a name declared after the set it feeds would fail at class load.

  private static final String ID = "id";
  /** Content-hash system column — the per-row dedup key written by MultiTargetWriter. */
  private static final String ROW_HASH = "_row_hash";
  private static final String INGESTED_AT = "_ingested_at";
  /** The originating connector, or "ingest" when none is known. */
  private static final String SOURCE = "_source";
  /** Ingestion-run system column carrying the originating run id. */
  private static final String RUN_ID = "_run_id";
  private static final String MAPPING_VERSION = "_mapping_version";
  /**
   * The last run that met the row again (#1195) — only on a table whose writer {@code marksSeen}, so it is not one of
   * {@link #SYSTEM_COLUMNS}: every other table, and every page that shows one, keeps the seven. No longer written since
   * #2268: a full refresh judges what it did not meet against its stage ({@link RefreshStage}); the column stays on
   * the tables that have it.
   */
  public static final String SEEN_RUN = "_seen_run";
  private static final String TENANT_ID = "tenant_id";

  /** The system columns every table starts with, in table order; {@code tenant_id} follows them (and {@link #SEEN_RUN}). */
  private static final List<TableColumn> SYSTEM_PRELUDE = List.of(
      new TableColumn(ID, "BIGSERIAL PRIMARY KEY"),
      new TableColumn(ROW_HASH, "TEXT NOT NULL"),
      new TableColumn(INGESTED_AT, "TIMESTAMPTZ NOT NULL DEFAULT now()"),
      new TableColumn(SOURCE, "TEXT"),
      new TableColumn(RUN_ID, "UUID"),
      new TableColumn(MAPPING_VERSION, "INT"));
  private static final TableColumn TENANT = new TableColumn(TENANT_ID, "BIGINT NOT NULL");

  /**
   * The columns {@link #createTableDdl} always creates. A payload column carrying one of these
   * names cannot be written: on a fresh table Postgres refuses the duplicate, and on an existing
   * one {@code ADD COLUMN IF NOT EXISTS} would silently no-op and drop the values from then on.
   * The names of the declarations the DDL is written from ({@link #SYSTEM_PRELUDE}, {@link #TENANT});
   * {@code DynamicTableSystemColumnsTest} still reads them back from the DDL.
   */
  public static final Set<String> SYSTEM_COLUMNS = TableColumn.namesOf(SYSTEM_PRELUDE, List.of(TENANT));

  /**
   * The system columns as a message renders them: comma-separated, alphabetical. The TreeSet is
   * load-bearing — {@code SYSTEM_COLUMNS} is a {@code Set.of()} whose iteration order is
   * unspecified, so rendering it directly makes any test asserting the message flaky. Written
   * once here, where the set lives, because three call sites had copied the same subtlety.
   */
  public static String systemColumnList() {
    return columnList(SYSTEM_COLUMNS);
  }

  /** Any set of column names as a message renders them — see {@link #systemColumnList()} for why sorted. */
  public static String columnList(Set<String> columns) {
    return String.join(", ", new TreeSet<>(columns));
  }

  /**
   * Refuses payload columns that collide with {@link #SYSTEM_COLUMNS}. Static + package-visible so
   * the refusal can be pinned without a datasource.
   *
   * <p>The remedy names each connector that reaches this writer, because the gesture differs and
   * one of them has none: jdbc declares {@code rename}, csv reads row hooks from its manifest
   * ({@code CsvFileConnectorType.buildSpec}), but {@code KafkaConnectorType.dumpSpec} hardcodes
   * empty hook tiers — a kafka field must be renamed upstream, in the payload the topic carries.
   * Promising a map-columns hook to every connector would send that installer after a gesture that
   * does not exist.
   */
  static void refuseSystemColumnCollisions(List<Map<String, Object>> rows) {
    for (Map<String, Object> row : rows) {
      for (String col : row.keySet()) {
        if (SYSTEM_COLUMNS.contains(col)) {
          throw new ConfigValidationException(
              "source column '" + col + "' collides with a hub system column "
              + "(" + systemColumnList() + "); " + UNDER_ANOTHER_NAME);
        }
      }
    }
  }

  /** The remedy of a refused source column name, per connector: see {@link #refuseSystemColumnCollisions}. */
  private static final String UNDER_ANOTHER_NAME = "it must reach the hub under another name — "
      + "jdbc: source.tables[].rename; "
      + "csv: a map-columns row hook under spec.mapping; "
      + "kafka: no rename exists, the field must be renamed in the topic payload";

  /** The one column a full-refresh table adds to the seven: a source column of that name cannot be written either. */
  static void refuseSeenRunCollision(List<Map<String, Object>> rows) {
    for (Map<String, Object> row : rows) {
      if (row.containsKey(SEEN_RUN)) {
        throw new ConfigValidationException("source column '" + SEEN_RUN + "' collides with the column a "
            + "full refresh keeps on this table; it must reach the hub under another name — "
            + "csv: a map-columns row hook under spec.mapping");
      }
    }
  }

  private void createTable(Connection c, MappingTarget.Table spec, Map<String, String> schema)
      throws SQLException {
    exec(c, "CREATE SCHEMA IF NOT EXISTS " + quoteIdent(spec.schema()));
    boolean ofAFolder = spec.file() != null && !tableExists(c, fqn(spec));   // one there already has its own columns
    exec(c, createTableDdl(spec, schema));
    if (ofAFolder) exec(c, FileOrder.mark(fqn(spec)));
  }

  /**
   * The {@code CREATE TABLE} body: the fixed system prelude ({@link #SYSTEM_PRELUDE}, then
   * {@code _seen_run} when the table marks seen rows, then {@link #TENANT}) followed by every inferred
   * payload column. Package-visible and pure so it can be pinned in a test without a
   * datasource.
   */
  String createTableDdl(MappingTarget.Table spec, Map<String, String> schema) {
    StringBuilder t = new StringBuilder();
    t.append("CREATE TABLE IF NOT EXISTS ").append(fqn(spec)).append(" (");
    SYSTEM_PRELUDE.forEach(col -> t.append(col.sql()).append(", "));
    if (spec.marksSeen()) t.append(SEEN_RUN).append(" UUID, ");
    if (spec.file() != null) FileOrder.DECLARED.forEach(col -> t.append(col.sql()).append(", "));
    t.append(TENANT.sql());
    for (var e : schema.entrySet()) {
      t.append(", ").append(quoteIdent(e.getKey())).append(' ').append(e.getValue());
    }
    // Per tenant: the table holds every tenant's rows, and the hash covers the row's content only (#1198).
    t.append(", UNIQUE (tenant_id, _row_hash))");
    return t.toString();
  }

  /**
   * The indexes a connector declares. A {@code t_*} table holds every tenant's rows: a plain index is shared and led
   * by {@code tenant_id} (#1990, V96); a unique one is the declaring tenant's own, partial on its {@code tenant_id}
   * and named for it (#2088, V100), so it never binds another tenant's rows.
   */
  private void createIndexes(Connection c, MappingTarget.Table spec, long tenantId) throws SQLException {
    if (spec.indexes() == null || spec.indexes().isEmpty()) return;
    for (var idx : spec.indexes()) {
      List<String> columns = idx.columns().stream().filter(col -> !col.equals(TENANT_ID)).toList();
      String quoted = columns.stream().map(col -> quoteIdent(col)).collect(Collectors.joining(", "));
      if (idx.unique()) {
        exec(c, "CREATE UNIQUE INDEX IF NOT EXISTS " + quoteIdent(declaredIndexName(spec, columns, tenantId))
            + " ON " + fqn(spec) + " (" + (quoted.isEmpty() ? quoteIdent(TENANT_ID) : quoted) + ")"
            + " WHERE " + TENANT_ID + " = " + tenantId);
      } else {
        exec(c, "CREATE INDEX IF NOT EXISTS " + quoteIdent(plainIndexName(spec, idx.columns()))
            + " ON " + fqn(spec) + " (" + quoteIdent(TENANT_ID) + (quoted.isEmpty() ? "" : ", " + quoted) + ")");
      }
    }
  }

  /** {@code <table>_uidx_<columns>_<tenant>}, fitted to 63 bytes as V100 fits it: {@code _uidx_}, so it never takes the
   *  name of a plain index ({@code _idx_}) on a column whose name ends with the tenant. */
  static String declaredIndexName(MappingTarget.Table spec, List<String> columns, long tenantId) {
    return SourceKeyIndex.fitted(spec.name() + "_uidx_" + String.join("_", columns), "_" + tenantId);
  }

  /**
   * {@code failure} of a write in {@code spec}, in words: a declared unique index that refuses a row names its columns
   * and what the source's rows do (#2873), as PostgreSQL's own words would quote the row. Any other keeps its SQLSTATE.
   */
  static ConnectorException refused(MappingTarget.Table spec, long tenantId, String label, Throwable failure) {
    String violated = "23505".equals(Jdbc.sqlStateOf(failure)) ? constraintOf(failure) : null;
    if (violated != null && spec.indexes() != null) {
      for (MappingTarget.Index index : spec.indexes()) {
        List<String> columns = index.columns().stream().filter(col -> !col.equals(TENANT_ID)).toList();
        if (!index.unique() || !violated.equals(declaredIndexName(spec, columns, tenantId))) continue;
        String named = String.join(", ", columns);
        return new ConnectorException("two rows hold the same " + named + ", which target.indexes declares unique (SQLSTATE "
            + "23505)" + (spec.key() != null || spec.marksSeen() ? "" : ": a row of this source is added, it replaces none, so "
            + "a corrected row is refused as well. Without unique, both are kept"), failure);
      }
    }
    return new ConnectorException(Jdbc.failureText(label, failure), failure);
  }

  private static String constraintOf(Throwable failure) {
    for (Throwable t : Throwables.causeChain(failure)) {
      if (t instanceof PSQLException sql && sql.getServerErrorMessage() != null) return sql.getServerErrorMessage().getConstraint();
    }
    return null;
  }

  /** {@code <table>_idx_<columns>}, the shared plain index, fitted to 63 bytes too (#2131): two names PostgreSQL would
   *  cut to the same 63 bytes would name one index, and the second declaration would be skipped. */
  static String plainIndexName(MappingTarget.Table spec, List<String> columns) {
    return SourceKeyIndex.fitted(spec.name() + "_idx_" + String.join("_", columns), "");
  }

  /**
   * Stamps the shared tenant-isolation DDL ({@link RlsDdl}) on a freshly created table.
   * Package-visible so the emitted DDL can be pinned without a live datasource ({@code
   * RlsDdlCharacterizationTest} calls this exact connectionless overload against a mocked
   * {@code adminDs}).
   */
  void enableRLS(MappingTarget.Table spec) {
    try (Connection c = adminDs.getConnection()) {
      enableRLS(c, spec);
    } catch (SQLException e) {
      throw new ConnectorException(Jdbc.failureText("DynamicTableWriter.enableRLS", e), e);
    }
  }

  /** Each row's file (#2856), beside its other system columns. */
  private static void sayTheFile(List<Map<String, Object>> sys, SourceFile file) {
    for (Map<String, Object> s : sys) {
      s.put(FileOrder.FILE_AT, Timestamp.from(file.modified()));
      s.put(FileOrder.FILE, file.path());
      s.put(FileOrder.FILE_RUN, file.lot());
    }
  }

  /**
   * The columns that say a row's file, on a table made before them or by a connector that read one file (#2856): the views
   * that read the table are compiled again with them, or they would keep telling the current row by its run.
   */
  private void addFileColumns(MappingTarget.Table spec) {
    if (FileOrder.in(adminDs, spec.name())) return;
    try (Connection c = adminDs.getConnection()) {
      if (!Collections.disjoint(driftDetector.actualSchema(c, spec.schema(), spec.name()).keySet(), FileOrder.COLUMNS)) {
        throw new ConfigValidationException(fqnUnquoted(spec) + " has a column " + columnList(FileOrder.COLUMNS).replace(", ", " or ")
            + " that a source filled, and a folder's table keeps these names for the file of each row — give this connector "
            + "another endpoint name");
      }
      viewCompiler.recompileOver(c, spec.schema(), spec.name(), conn -> {
        exec(conn, "LOCK TABLE " + fqn(spec) + " IN ACCESS EXCLUSIVE MODE");   // the ALTER's own, taken before it is asked again
        if (!FileOrder.among(conn, List.of(spec.name())).isEmpty()) return;    // another tenant's folder came first
        exec(conn, "ALTER TABLE " + fqn(spec) + " " + FileOrder.DECLARED.stream().map(col -> "ADD COLUMN " + col.sql())
            .collect(Collectors.joining(", ")));
        exec(conn, FileOrder.mark(fqn(spec)));
      });
    } catch (SQLException e) {
      throw new ConnectorException(Jdbc.failureText("DynamicTableWriter.addFileColumns", e), e);
    }
  }

  /**
   * The columns that say a row's file (#2856), refused as new columns to every writer: the table is shared, and a source's
   * column of that name would keep a folder from writing in it. {@code known}: the columns this mapping has already.
   */
  static void refuseFileColumnCollisions(List<Map<String, Object>> rows, Set<String> known) {
    for (Map<String, Object> row : rows) {
      for (String column : FileOrder.COLUMNS) {
        if (row.containsKey(column) && !known.contains(column)) {
          throw new ConfigValidationException("source column '" + column + "' is a name the hub keeps, for the file a folder's "
              + "row comes from; " + UNDER_ANOTHER_NAME);
        }
      }
    }
  }

  private void enableRLS(Connection c, MappingTarget.Table spec) throws SQLException {
    String schema = spec.schema();
    String table = spec.name();
    exec(c, RlsDdl.enableRowLevelSecurity(schema, table));
    exec(c, RlsDdl.tenantIsolationPolicy(schema, table));
    exec(c, RlsDdl.tenantIdIndex(schema, table));
    // One guarded block per grant: each stands or falls on its own, so a missing lumnik_app never
    // costs the table its lumnik_readonly grant.
    exec(c, RlsDdl.guarded(RlsDdl.grantAppDml(schema, table)));
    exec(c, RlsDdl.readonlySelectGrant(schema, table));
    exec(c, RlsDdl.guarded(RlsDdl.grantSequenceUsage(schema, table + "_id_seq")));
  }

  // ── DML ────────────────────────────────────────────────────────────────────

  /** Fixed system columns, in bind order, always first in the INSERT. */
  private static final List<String> FIXED_COLS =
      List.of(ROW_HASH, SOURCE, RUN_ID, MAPPING_VERSION, TENANT_ID);

  /** {@link #FIXED_COLS}, and the row's file in a folder's table (#2856). */
  private static List<String> fixedCols(MappingTarget.Table spec) {
    return spec.file() == null ? FIXED_COLS : Stream.concat(FIXED_COLS.stream(), Stream.of(FileOrder.FILE_AT, FileOrder.FILE, FileOrder.FILE_RUN)).toList();
  }

  // Upper bound on rows per gated multi-row INSERT. The real per-statement size is clamped by
  // {@link #subBatchSize(int)} so that rows × colsPerRow never exceeds Postgres' 65535 bind-param
  // cap — wide ERP tables (>163 cols) would otherwise overflow it.
  private static final int EMIT_SUB_BATCH = 400;

  // Postgres / pgjdbc hard cap on bind parameters in one statement.
  private static final int MAX_BIND_PARAMS = 65535;

  /** Rows per gated sub-batch: {@link #EMIT_SUB_BATCH}, clamped so rows × colsPerRow ≤ 65535
   *  (always ≥ 1, even for absurdly wide tables). */
  static int subBatchSize(int colsPerRow) {
    return Math.clamp(MAX_BIND_PARAMS / colsPerRow, 1, EMIT_SUB_BATCH);
  }

  /** The outbox insert a row writer stages its {@code data.row.changed} with — the hybrid writer's too (#1816). */
  static final String OUTBOX_SQL =
      "INSERT INTO core.event_outbox "
      + "(tenant_id, event_type, source, entity, entity_key, payload, carried, occurred_at, created_at) "
      + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, NOW(), NOW())";

  /** What one insert path wrote: rows inserted (or touched by DO UPDATE) and rows it skipped. */
  private record Written(int written, int skipped) {
    Written plus(Written other) {
      return new Written(written + other.written, skipped + other.skipped);
    }
  }

  /**
   * Dispatcher: the returning path emits per-new-row events in the data tx, and hands Search the key a rewritten row was
   * found by (#2863); the plain batch, the default, cannot.
   */
  private Written insertRows(MappingTarget.Table spec, List<Map<String, Object>> rows,
                             List<Map<String, Object>> sys, Long tenantId,
                             Map<String, String> schema, UUID connectorId) {
    // Only a keyed table rewrites a row's content in place, and never its key.
    RowKeys indexed = spec.key() == null ? RowKeys.NONE : searchMarks.rowKeys(tenantId, spec.name(), spec.key());
    // a folder's rows come back whoever listens: a new one is counted apart from one that only takes a more recent file
    return gate.told(tenantId, fqnUnquoted(spec), emission ->
        emission.emits() || spec.file() != null || !indexed.columns().isEmpty()
            ? insertRowsReturning(spec, rows, sys, tenantId, schema, connectorId, emission, indexed)
            : insertRowsBatched(spec, emission, rows, sys, tenantId, schema));
  }

  /**
   * Un-gated path (default): pgjdbc batch + Task-1 written/skipped counts, in one transaction with what it records in
   * the run's mutation ledger (#2168).
   */
  private Written insertRowsBatched(MappingTarget.Table spec, RowEventGate.Emission emission, List<Map<String, Object>> rows,
                                    List<Map<String, Object>> sys, Long tenantId,
                                    Map<String, String> schema) {
    List<String> schemaCols = new ArrayList<>(schema.keySet());
    return insertRowsBatched(spec, conflictClause(spec, schemaCols, sys, tenantId), emission, rows, sys, tenantId, schema);
  }

  /**
   * The batch into {@code spec} with its {@code conflict} clause; {@code live}: what the write to a live table was told of
   * who listens, held for it, and the run's mutation-ledger row too. A full refresh's stage (#2268) has none: nothing a
   * reader sees has changed yet.
   */
  private Written insertRowsBatched(MappingTarget.Table spec, String conflict, RowEventGate.Emission live,
                                    List<Map<String, Object>> rows, List<Map<String, Object>> sys, Long tenantId,
                                    Map<String, String> schema) {
    List<String> schemaCols = new ArrayList<>(schema.keySet());
    String sql = buildInsertSql(spec, schemaCols, conflict, false, 1);

    try {
      return Jdbc.transaction(adminDs, "DynamicTableWriter.insertRows", c -> {
        if (live != null) gate.hold(c, tenantId, fqnUnquoted(spec), live);
        takeRowsHeldByContent(c, spec, sys, tenantId);
        int[] counts;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
          for (int r = 0; r < rows.size(); r++) {
            bindRow(ps, 0, spec, rows.get(r), sys.get(r), tenantId, schemaCols, schema);
            ps.addBatch();
          }
          counts = ps.executeBatch();
        }
        int written = 0;
        int skipped = 0;
        for (int n : counts) {
          // pgjdbc returns 1 for a real insert, 0 for an ON CONFLICT DO NOTHING no-op, and -2 (SUCCESS_NO_INFO) when it can't report a per-row count; treat anything != 0 as written, 0 as skipped.
          if (n != 0) written++; else skipped++;
        }
        if (live != null) RunMutations.record(c, tenantId, runIdOf(sys), spec.schema(), spec.name(), written, 0);
        return new Written(written, skipped);
      });
    } catch (RuntimeException e) {
      throw refused(spec, tenantId, "DynamicTableWriter.insertRows", e);
    }
  }

  /**
   * Returning path: a multi-row {@code INSERT … RETURNING _row_hash, (old.id IS NULL), unchanged} detects
   * genuinely-new rows and writes one {@code data.row.changed} outbox event per insert, all in ONE admin {@link Jdbc#transaction}, so data rows, their events and the run's ledger row (#2168) commit
   * atomically.
   *
   * <p>PostgreSQL 18's {@code old} is the row a DO UPDATE replaced, and none for an insert; DO NOTHING
   * conflicts return no row at all. So conflicts are event-silent and re-ingesting a file emits nothing.
   *
   * <p>A keyed row rewritten while no business column differs moved its hash alone: the hash is an internal
   * representation, the data did not change, so it is no event (decided with Sergey: a webhook, a decision or an audit
   * would say the source changed).
   *
   * @param indexed what Search knows the rows by: the values a rewritten row leaves are marked with it (#2863)
   */
  private Written insertRowsReturning(MappingTarget.Table spec, List<Map<String, Object>> rows,
                                      List<Map<String, Object>> sys, Long tenantId,
                                      Map<String, String> schema, UUID connectorId, RowEventGate.Emission emission,
                                      RowKeys indexed) {
    List<String> schemaCols = new ArrayList<>(schema.keySet());
    String fqn = fqnUnquoted(spec);
    String source = connectorId != null ? connectorId.toString() : "ingest";
    UUID runId = runIdOf(sys); // nullable: omitted from the event payload when absent

    // Fix A: de-dup the whole chunk by _row_hash (first occurrence wins) BEFORE building the
    // multi-row INSERT. Two identical rows share a content hash; with ON CONFLICT DO UPDATE,
    // Postgres rejects a statement that touches the same target row twice ("cannot affect row a
    // second time"). De-duping makes UPDATE/SKIP mode safe, keeps written/skipped truthful, and
    // emits one event per unique content. Done across the full chunk so dups straddling a sub-batch
    // boundary are caught too.
    //
    // ERROR mode: de-dup is intentionally skipped — an intra-chunk duplicate must hit the UNIQUE
    // constraint and fail, exactly as the un-gated path does. A subscription must never change
    // ingestion success/failure.
    boolean hasConflictClause = spec.onConflict() != MappingTarget.OnConflict.ERROR;
    List<Integer> idx = hasConflictClause ? dedupIndices(sys) : allIndices(rows.size());
    int droppedDups = rows.size() - idx.size();

    int colsPerRow = fixedCols(spec).size() + schemaCols.size();
    int sub = subBatchSize(colsPerRow);

    try {
      return Jdbc.transaction(adminDs, "DynamicTableWriter.insertRows", c -> {
        gate.hold(c, tenantId, fqn, emission);
        takeRowsHeldByContent(c, spec, sys, tenantId);
        // skipped = dropped intra-chunk dups + each sub-batch's conflicts (uniques that didn't come back).
        Written total = new Written(0, droppedDups);
        List<String> left = new ArrayList<>();
        try (PreparedStatement outbox = c.prepareStatement(OUTBOX_SQL)) {
          for (int start = 0; start < idx.size(); start += sub) {
            int end = Math.min(start + sub, idx.size());
            total = total.plus(writeSubBatch(c, outbox, spec, rows, sys, tenantId, schemaCols, schema,
                                             idx, start, end, fqn, source, runId, emission, indexed, left));
            // Flush the staged events per sub-batch so the outbox JDBC batch never grows past `sub`
            // rows — a 100k-row chunk would otherwise hold 100k addBatch() entries before one flush.
            // Still ONE transaction (commit once): data + events stay atomic.
            outbox.executeBatch();
          }
        }
        searchMarks.markLeft(c, tenantId, spec.name(), indexed, left);
        RunMutations.record(c, tenantId, runId, spec.schema(), spec.name(), total.written(), 0);
        return total;
      });
    } catch (RuntimeException e) {
      throw refused(spec, tenantId, "DynamicTableWriter.insertRows", e);
    }
  }

  /** Not a column: the hash a row was written under before its source named it ({@link SourceIdentity#mayBeHeldByContent}). */
  static final String CONTENT_HASH = "_content_hash";

  /**
   * #2891: the rows written when messages were known by their content, given to the messages read again. Equal messages had
   * made one row: the first of them takes it, its name written in the row's place of the content, and the others land as the
   * rows they are. One statement in the chunk's own transaction, and a message whose row is there already takes none: a chunk
   * read again, after an interruption or another reset, changes nothing.
   */
  private static void takeRowsHeldByContent(Connection c, MappingTarget.Table spec, List<Map<String, Object>> sys, long tenantId) {
    List<Map<String, Object>> asked = sys.stream().filter(s -> s.containsKey(CONTENT_HASH)).toList();
    if (asked.isEmpty()) return;
    String table = fqn(spec);
    Jdbc.update(c, "DynamicTableWriter.takeRowsHeldByContent", "UPDATE " + table + " held SET _row_hash = first.name FROM ("
        + "SELECT DISTINCT ON (content) content, name FROM unnest(?::text[], ?::text[]) WITH ORDINALITY AS asked(content, name, at) "
        + "WHERE NOT EXISTS (SELECT 1 FROM " + table + " there WHERE there.tenant_id = ? AND there._row_hash = asked.name) "
        + "ORDER BY content, at) first "
        + "WHERE held.tenant_id = ? AND held._source = ? AND held._row_hash = first.content", ps -> {
          ps.setArray(1, c.createArrayOf("text", asked.stream().map(s -> s.get(CONTENT_HASH)).toArray()));
          ps.setArray(2, c.createArrayOf("text", asked.stream().map(s -> s.get(ROW_HASH)).toArray()));
          ps.setLong(3, tenantId);
          ps.setLong(4, tenantId);
          ps.setString(5, sourceOf(sys));
        });
  }

  private static final String DATATYPE_MISMATCH = "42804";

  /** First-occurrence-wins ordered index list over the chunk, keyed by {@code _row_hash}. */
  private List<Integer> dedupIndices(List<Map<String, Object>> sys) {
    LinkedHashMap<String, Integer> firstByHash = new LinkedHashMap<>();
    for (int i = 0; i < sys.size(); i++) {
      String hash = (String) sys.get(i).get(ROW_HASH);
      firstByHash.putIfAbsent(hash, i);
    }
    return new ArrayList<>(firstByHash.values());
  }

  /** Identity index list (no de-dup): 0, 1, …, size-1. Used for ERROR mode. */
  private List<Integer> allIndices(int size) {
    List<Integer> idx = new ArrayList<>(size);
    for (int i = 0; i < size; i++) idx.add(i);
    return idx;
  }

  /**
   * Executes one multi-row INSERT … RETURNING over the de-duped indices {@code idx[start,end)}, stages the outbox
   * events, and adds to {@code left} what Search knew each rewritten row by, when that changed. Written: the rows that came back; skipped: the conflicts that did not.
   */
  // S107: these are the row-binding coordinates for one INSERT … RETURNING sub-batch (statement,
  // spec, the parallel rows/sys lists, tenant, schema, the de-duped index window, run/source tags).
  // They travel together for one call; bundling them into a parameter object would only add an
  // allocation and indirection on the ingest hot path.
  @SuppressWarnings("java:S107")
  private Written writeSubBatch(Connection c, PreparedStatement outbox, MappingTarget.Table spec,
                            List<Map<String, Object>> rows, List<Map<String, Object>> sys,
                            Long tenantId, List<String> schemaCols, Map<String, String> schema,
                            List<Integer> idx, int start, int end, String fqn, String source, UUID runId,
                            RowEventGate.Emission emission, RowKeys indexed, List<String> left)
                            throws SQLException, JsonProcessingException {
    int n = end - start;
    List<String> carried = emission.carried();
    // A carried column the table does not have is carried as null: a Workflow never fails a write (#2232).
    List<String> present = carried.stream().filter(schemaCols::contains).toList();
    String sql = buildInsertSql(spec, schemaCols, conflictClause(spec, schemaCols, sys, tenantId), true, n)
        + returningCarried(null, present) + returningLeft(emission.leaving().stream().filter(schemaCols::contains).toList())
        + returningLeft(indexed.columns().stream().filter(schemaCols::contains).toList());
    int moved = 0;
    int written = 0;
    int returned = 0;
    int colsPerRow = fixedCols(spec).size() + schemaCols.size();
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int k = start; k < end; k++) {
        int r = idx.get(k);
        bindRow(ps, (k - start) * colsPerRow, spec, rows.get(r), sys.get(r), tenantId, schemaCols, schema);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          returned++;
          String hash = rs.getString(1);
          boolean inserted = rs.getBoolean(2);
          // UPDATE touches (inserted=false) count as written too, to match the un-gated path.
          written++;
          if (spec.file() != null && !inserted) {   // it took another file: what that changes is judged at the run's end
            moved++;
            continue;
          }
          String unindexed = rs.getString(5 + present.size());
          if (unindexed != null) left.add(unindexed);
          // No business column changed: no business event, whatever moved the hash.
          if (!emission.emits() || rs.getBoolean(3)) continue;
          // A keyed table returns a row only when it changed (#1196): its new version is an event too.
          if (inserted || spec.key() != null) {
            stageEvent(outbox, mapper, tenantId, source, fqn, hash, runId, inserted ? "insert" : "update", null,
                carriedOf(rs, 4, carried, present));
          }
          stageLeft(outbox, mapper, tenantId, source, fqn, runId, rs.getString(1), rs.getString(4 + present.size()));
        }
      }
    }
    return new Written(written - moved, n - returned + moved);
  }

  /**
   * One {@code data.row.changed} added to {@code outbox}'s batch: the payload every row writer stages (#1816).
   *
   * @param rowId the row's own id, which a hybrid table is read back by; {@code null} leaves it out. A JSON string:
   *              a bigserial can exceed 2^53, past what a JavaScript number holds exactly.
   */
  static void stageEvent(PreparedStatement outbox, ObjectMapper mapper, Long tenantId, String source, String fqn,
                         String hash, UUID runId, String op, Long rowId, Map<String, String> carried)
      throws SQLException, JsonProcessingException {
    // Omit run_id when absent rather than emitting the string "null" — an ambiguous value to consumers.
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("entity", fqn);
    payload.put("entity_key", hash);
    payload.put("op", op);
    if (runId != null) payload.put("run_id", runId.toString());
    if (rowId != null) payload.put("row_id", rowId.toString());
    stage(outbox, tenantId, RowEventGate.DATA_ROW_CHANGED, source, fqn, hash, mapper.writeValueAsString(payload),
        carried == null ? null : mapper.writeValueAsString(carried));
  }

  /**
   * One {@link RowEventGate#ROW_LEFT} added to {@code outbox}'s batch, for a row that took another key ({@link
   * #returningLeft}): the fused row it was part of is evaluated without it. Nothing when {@code left} is null.
   */
  static void stageLeft(PreparedStatement outbox, ObjectMapper mapper, Long tenantId, String source, String fqn, UUID runId,
                        String hash, String left) throws SQLException, JsonProcessingException {
    if (left == null) return;
    Map<String, Object> payload = new LinkedHashMap<>(Map.of("entity", fqn, "op", "delete"));
    if (runId != null) payload.put("run_id", runId.toString());
    stage(outbox, tenantId, RowEventGate.ROW_LEFT, source, fqn, hash, mapper.writeValueAsString(payload), left);
  }

  private static void stage(PreparedStatement outbox, long tenantId, String type, String source, String fqn, String hash,
                            String payload, String carried) throws SQLException {
    outbox.setLong(1, tenantId);
    outbox.setString(2, type);
    outbox.setString(3, source);
    outbox.setString(4, fqn);
    outbox.setString(5, hash);
    outbox.setString(6, payload);
    outbox.setString(7, carried);
    outbox.addBatch();
  }

  /** Each of {@code keys} of the row {@code alias} as text, in one JSON object: what a {@code ROW_LEFT} event carries. */
  static String keyObject(String alias, List<String> keys) {
    return "(" + JsonbSql.object(keys.stream().map(k -> quoteLiteral(k) + ", " + alias + "." + quoteIdent(k) + "::text").toList()) + ")";
  }

  /** One more RETURNING column: the {@code keys} an updated row held, when it holds others now; null for any other row. */
  static String returningLeft(List<String> keys) {
    return keys.isEmpty() ? ", NULL::text" : ", CASE WHEN old.id IS NOT NULL AND " + keyObject("old", keys)
        + " IS DISTINCT FROM " + keyObject("new", keys) + " THEN " + keyObject("old", keys) + "::text END";
  }

  /**
   * The carried columns' text, appended to an emitting statement's RETURNING (#2232): PostgreSQL's {@code ::text},
   * never Java's, so a key reads the same here and in a Workflow entry's baseline.
   */
  static String returningCarried(String alias, List<String> present) {
    StringBuilder sql = new StringBuilder();
    for (String column : present)
      sql.append(", ").append(alias == null ? "" : alias + ".").append(quoteIdent(column)).append("::text");
    return sql.toString();
  }

  /** The carried values of the row {@code rs} is on, read from column {@code first}; null when nothing is carried. */
  static Map<String, String> carriedOf(ResultSet rs, int first, List<String> carried, List<String> present)
      throws SQLException {
    if (carried.isEmpty()) return null;
    Map<String, String> values = new LinkedHashMap<>();
    for (String column : carried) {
      int at = present.indexOf(column);
      values.put(column, at < 0 ? null : rs.getString(first + at));
    }
    return values;
  }

  // ── SQL / binding shared by both paths ───────────────────────────────────────

  private String conflictClause(MappingTarget.Table spec, List<String> schemaCols, List<Map<String, Object>> sys,
                                long tenantId) {
    if (spec.key() != null) return upsertClause(spec, schemaCols, tenantId, sourceOf(sys));
    if (spec.file() != null) return FileOrder.upsert(quoteIdent(spec.name()), (UUID) sys.getFirst().get(FileOrder.FILE_RUN));   // #2856
    return switch (spec.onConflict()) {
      case SKIP   -> " ON CONFLICT (tenant_id, _row_hash) DO NOTHING";
      case UPDATE -> " ON CONFLICT (tenant_id, _row_hash) DO UPDATE SET _ingested_at = now()";
      case ERROR  -> "";
    };
  }

  /**
   * A keyed table (#1196): a row whose key is there replaces it when its content differs, and is skipped
   * when it does not — so an unchanged row keeps its run, its ingestion time and its id. The key index is
   * partial, over this tenant's rows of this source, and is named as the arbiter by repeating its predicate.
   */
  static String upsertClause(MappingTarget.Table spec, List<String> schemaCols, long tenantId, String source) {
    StringBuilder set = new StringBuilder("_row_hash = EXCLUDED._row_hash, _run_id = EXCLUDED._run_id, "
        + "_mapping_version = EXCLUDED._mapping_version, _ingested_at = now()");
    for (String col : schemaCols) {
      if (!spec.key().contains(col)) set.append(", ").append(quoteIdent(col)).append(" = EXCLUDED.").append(quoteIdent(col));
    }
    return " ON CONFLICT (" + SourceKeyIndex.columns(spec) + ") WHERE " + SourceKeyIndex.predicate(tenantId, source)
        + " DO UPDATE SET " + set + " WHERE " + quoteIdent(spec.name()) + "._row_hash IS DISTINCT FROM EXCLUDED._row_hash";
  }

  /** Builds INSERT with {@code rowCount} value tuples; appends RETURNING on the returning path. */
  private String buildInsertSql(MappingTarget.Table spec, List<String> schemaCols,
                                String conflictClause, boolean returning, int rowCount) {
    StringBuilder sql = new StringBuilder("INSERT INTO ").append(fqn(spec)).append(" (");
    boolean first = true;
    List<String> fixed = fixedCols(spec);
    for (String col : fixed) {
      if (!first) sql.append(',');
      sql.append(quoteIdent(col));
      first = false;
    }
    for (String col : schemaCols) {
      sql.append(',').append(quoteIdent(col));
    }
    sql.append(") VALUES ");
    int totalCols = fixed.size() + schemaCols.size();
    for (int row = 0; row < rowCount; row++) {
      if (row > 0) sql.append(',');
      sql.append('(');
      for (int i = 0; i < totalCols; i++) {
        if (i > 0) sql.append(',');
        sql.append('?');
      }
      sql.append(')');
    }
    sql.append(conflictClause);
    if (returning) sql.append(" RETURNING _row_hash, (old.id IS NULL) AS inserted, ").append(unchanged(spec, schemaCols));
    return sql.toString();
  }

  /**
   * Whether a keyed row's rewrite left every business column as it was (#2552): all but the system columns, as text,
   * since a {@code json}, {@code xml} or {@code point} column has no equality. Never for a keyless table, whose
   * DO UPDATE touches {@code _ingested_at} alone.
   */
  static String unchanged(MappingTarget.Table spec, List<String> schemaCols) {
    if (spec.key() == null || schemaCols.isEmpty()) return "FALSE AS unchanged";
    return "(old.id IS NOT NULL AND " + sameContent("old", "new", schemaCols) + ") AS unchanged";
  }

  /**
   * Whether rows {@code a} and {@code b} hold the same content: every one of {@code cols}, as text, since a
   * {@code json}, {@code xml} or {@code point} column has no equality. The one judgement of a hash-only change on
   * every write path (#2552, #2603): the keyed rewrite and the hybrid upsert.
   */
  static String sameContent(String a, String b, List<String> cols) {
    return "ROW(" + asText(a, cols) + ") IS NOT DISTINCT FROM ROW(" + asText(b, cols) + ")";
  }

  /** {@code cols} of the row {@code alias} names, each as text. */
  private static String asText(String alias, List<String> cols) {
    return cols.stream().map(col -> alias + "." + quoteIdent(col) + "::text").collect(Collectors.joining(", "));
  }

  /** Binds one row's columns into ps starting at {@code base} (0-based offset; +1 for JDBC index). */
  private void bindRow(PreparedStatement ps, int base, MappingTarget.Table spec, Map<String, Object> row,
                       Map<String, Object> s, Long tenantId, List<String> schemaCols,
                       Map<String, String> schema) throws SQLException {
    ps.setString(base + 1, (String) s.get(ROW_HASH));
    ps.setString(base + 2, (String) s.getOrDefault(SOURCE, "unknown"));
    ps.setObject(base + 3, s.get(RUN_ID));
    ps.setInt(base + 4, (int) s.getOrDefault(MAPPING_VERSION, 1));
    ps.setLong(base + 5, tenantId);
    if (spec.file() != null) {
      ps.setTimestamp(base + 6, (Timestamp) s.get(FileOrder.FILE_AT));
      ps.setString(base + 7, (String) s.get(FileOrder.FILE));
      ps.setObject(base + 8, s.get(FileOrder.FILE_RUN));
    }
    int first = base + fixedCols(spec).size() + 1;
    for (int i = 0; i < schemaCols.size(); i++) {
      String col = schemaCols.get(i);
      bindValue(ps, first + i, row.get(col), schema.get(col));
    }
  }

  /** The source every row of a chunk carries, as {@link #bindRow} writes it. */
  private static String sourceOf(List<Map<String, Object>> sys) {
    return (String) sys.get(0).getOrDefault(SOURCE, "unknown");
  }

  /**
   * The run a write's system columns name, or {@code null}. {@link HybridJsonbWriter} reads it here too, for the
   * ledger and its staged data.row.changed (#1816).
   */
  static UUID runIdOf(List<Map<String, Object>> sys) {
    // defensive: write() returns early on empty rows, so sys is normally non-empty here.
    return sys == null || sys.isEmpty() ? null : (UUID) sys.get(0).get(RUN_ID);
  }

  static String fqnUnquoted(MappingTarget.Table spec) {
    return spec.schema() + "." + spec.name();
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  /**
   * Binds one cell. A nested value goes as its JSON text under {@code Types.OTHER}, which makes
   * pgJDBC send it untyped so Postgres reads it as the column's own type — the idiom
   * {@link HybridJsonbWriter} already uses, and the reason the INSERT builder can stay type-blind
   * and positional.
   *
   * <p>Sending it any other way does not work, measured both ways: a plain {@code setObject} of the
   * JSON String reaches a jsonb column as {@code character varying} and Postgres refuses it, and a
   * raw {@code Map} hits pgJDBC's hstore mapping and dies before Postgres sees anything. Both threw,
   * and a throw here becomes a {@code ChunkResult.Failure} — cursor unmoved, nothing dead-lettered,
   * the retry replaying the same failure.
   */
  private void bindValue(PreparedStatement ps, int idx, Object v, String columnType) throws SQLException {
    if (v instanceof List<?> || v instanceof Map<?, ?>) {
      ps.setObject(idx, toJson(v), Types.OTHER);
      return;
    }
    ps.setObject(idx, bindable(v, columnType));
  }

  /**
   * pgJDBC infers a SQL type from the Java type it is handed, and its {@code java.time} support
   * does not cover every temporal {@link SchemaInferrer#isTimestamp} accepts: an {@code Instant}
   * or {@code ZonedDateTime} reaches a bare {@code setObject} and pgJDBC refuses it ("Impossible
   * de déduire le type SQL…") — on the FIRST chunk, since the column is already TIMESTAMPTZ before
   * any row is bound. Both convert losslessly to {@code OffsetDateTime}, which pgJDBC does bind to
   * TIMESTAMPTZ, so the inferrer's promise and the binder's capability stay pinned together
   * (#506, {@code SchemaTypingInventoryTest}).
   *
   * <p>A {@code LocalDateTime} (parse-date without a {@code zone}) going into a TIMESTAMPTZ column
   * is stored as UTC: pgJDBC sends it as a {@code timestamp}, which PostgreSQL places in the session
   * zone — the hub JVM's — so the same 23:30 landed 23:30Z on a UTC hub and 21:30Z on a Paris one
   * (#1092). Into any other column (a TEXT column whose first chunk mixed dates and times) it stays
   * as it is: there an offset would be rendered in the session zone, "2026-08-03 01:30:00+02".
   * A {@link WallClockTimestamp} — a jdbc source time with no zone (#1093) — is the same case, read
   * in the zone its connection declares (#1328).
   *
   * <p>A {@link TimeOfDay} — a jdbc time of day, in a TEXT column like every time — is stored as pgJDBC stored its
   * {@code java.sql.Time} on a UTC hub, with the digits the driver lost (#2601).
   *
   * <p>A finite {@code Float} or {@code Double} going into a NUMERIC column is bound as the decimal its text says
   * (#2831): cast by PostgreSQL, it kept 6 or 15 digits. NUMERIC takes the others, NaN and the infinities, as they are.
   *
   * <p>A value the PostgreSQL driver has no class for goes into a TEXT column as its text (#2877): bound as it is, the
   * driver looks its type up in the hub's own database, which has none of the source's enums and extensions.
   */
  static Object bindable(Object v, String columnType) {
    boolean timestamptz = "TIMESTAMPTZ".equals(columnType);
    return switch (v) {
      case Instant instant -> instant.atOffset(ZoneOffset.UTC);
      case LocalDateTime local when timestamptz -> local.atOffset(ZoneOffset.UTC);
      case WallClockTimestamp wallClock when timestamptz -> wallClock.instant();
      case TimeOfDay time -> time.text() + "+00";
      case ZonedDateTime zdt -> zdt.toOffsetDateTime();
      case Float f when Float.isFinite(f) && isNumeric(columnType) -> decimal(f);
      case Double d when Double.isFinite(d) && isNumeric(columnType) -> decimal(d);
      case PGobject read when read.getClass() == PGobject.class && "TEXT".equals(columnType) -> read.getValue();
      case null, default -> v;
    };
  }

  /** 20000 for 20000.0, as PostgreSQL casts it. */
  private static BigDecimal decimal(Number floating) {
    BigDecimal d = new BigDecimal(floating.toString()).stripTrailingZeros();
    return d.scale() < 0 ? d.setScale(0) : d;
  }

  private static boolean isNumeric(String columnType) {
    return NUMERIC.equals(columnType) || LEGACY_NUMERIC.equals(columnType);
  }

  /**
   * The value as JSON text, or a failure that says so.
   *
   * <p>It used to fall back to {@code v.toString()}, which for a nested value is not JSON —
   * {@code [java.lang.Object@1a2b]}, {@code {k=v}} — and reached the jsonb column as
   * "invalid input syntax for type json": the same poison pill this class now avoids, wearing a
   * cause that points at Postgres instead of at the value. {@code HybridJsonbWriter} throws here
   * and so does this.
   */
  private String toJson(Object v) throws SQLException {
    try {
      return mapper.writeValueAsString(v);
    } catch (Exception e) {
      throw new SQLException("DynamicTableWriter: JSON serialization failed", e);
    }
  }

  /**
   * Whether the relation ({@code "schema"."name"}, quoted) is there now. Asked through {@code pg_class}, on purpose
   * (#2765): a bare {@code to_regclass} reads no table, so it takes no lock and may answer from what the session
   * remembers. After a wait on {@link #firstWriteLock} it still said « no » of the table the holder had just made, and
   * its creation failed (42P07).
   */
  static boolean tableExists(Connection c, String relation) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(
        "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_class WHERE oid = to_regclass(?))")) {
      ps.setString(1, relation);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getBoolean(1);
      }
    }
  }

  static void exec(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  static String fqn(MappingTarget.Table spec) {
    return quoteIdent(spec.schema()) + '.' + quoteIdent(spec.name());
  }
}
