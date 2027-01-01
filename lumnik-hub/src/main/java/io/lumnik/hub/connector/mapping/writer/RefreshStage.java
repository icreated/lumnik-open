package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.event.RunTableStats;
import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.exceptions.RunCancelledException;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.search.mark.SearchProjectionRunHook;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.postgresql.PGConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * A full refresh's rows, from the run that reads the file to the readers (#1195, #2268; see {@code CsvFullRefresh},
 * which holds the guards). {@link DynamicTableWriter} stages each chunk in {@code connector_refresh.t_<name>}, one
 * stage per live table, which no reader reaches (V117). At the end of the stream the guards {@link #count} the run
 * against the live table, then the run is {@link #publish}ed in one admin transaction — the new rows inserted with
 * their {@code data.row.changed} events, the rows it did not meet removed, its mutations recorded (#2168) — or
 * {@link #discard}ed: a refused run leaves the live table, its events and its ledger as the last accepted run left them.
 *
 * <p>The guard is how much the table would SHRINK: a changed row is one version met and one unmet, so the unmet alone
 * would refuse a refresh that changed many values and lost nothing. A row another source landed is neither counted
 * nor removed.
 *
 * <p>The stage is a logged table: crash recovery empties an unlogged one, and a run that outlives a database restart
 * between two of its chunks would publish the rest of the file as the whole of it. It has the live table's columns and types; no
 * default, no constraint, one unique index on {@code (tenant_id, _source, _row_hash, _run_id)}, which collapses a run's duplicate rows as the live table's
 * {@code (tenant_id, _row_hash)} does, and keeps a failed run's leftovers from shadowing the next run's rows.
 */
@ApplicationScoped
public class RefreshStage {

  static final String SCHEMA = "connector_refresh";

  /** The conflict target a staged insert dedups on. */
  static final String CONFLICT = " ON CONFLICT (tenant_id, _source, _row_hash, _run_id) DO NOTHING";

  /** The live table's own columns, never copied from the stage: its id, its ingestion time, the run that met it. */
  private static final Set<String> NOT_COPIED = Set.of("id", "_ingested_at", DynamicTableWriter.SEEN_RUN);

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  private static final Logger LOG = Logger.getLogger(RefreshStage.class);

  @Inject SearchProjectionRunHook searchMarks;
  @Inject RowEventGate gate;
  @Inject ObjectMapper mapper;
  @Inject RunTableStats stats;

  /** Each stage and the live schema it was last made to match: a chunk with the same schema runs no DDL. */
  private final Map<String, Map<String, String>> synced = new ConcurrentHashMap<>();

  /**
   * One source's rows as a full read of it would leave them: {@code before} it ran, {@code met} by it (the distinct
   * rows it staged), and {@code unseen} — the live rows it did not stage, what a sweep would remove.
   */
  public record Count(long before, long met, long unseen) {

    /**
     * How much the table shrinks: the rows the source lost (#1544). A changed row is one of the
     * {@code unseen} versions but no loss — its new version was met. Without a key, a row lost beside
     * a row added reads as a change: this is the loss the counts prove, never more.
     */
    public long lost() {
      return Math.max(0, before - met);
    }

    /** Would the table shrink by more than {@code maxRemoved} of what it held? 1 lifts the limit. */
    public boolean shrinksBeyond(double maxRemoved) {
      return maxRemoved < 1 && lost() > before * maxRemoved;
    }
  }

  /** What a publication did: rows inserted, rows removed. */
  public record Published(long inserted, long removed) {}

  /** What the publication's transaction hands back: what it did, and the rows it met but did not insert. */
  private record Done(Published published, long skipped) {}

  /** The stage of a live table: same name, in {@link #SCHEMA}. */
  static MappingTarget.Table of(MappingTarget.Table live) {
    return new MappingTarget.Table(SCHEMA, live.name(), true, MappingTarget.OnConflict.SKIP, List.of(), false);
  }

  /**
   * Makes the stage match the live table before a chunk is staged: created from it when absent, then every column the
   * live table has and the stage lacks added, every type the live table widened widened. Skipped while
   * {@code registered} — the live schema the writer holds — is the one last matched. Under a transaction-scoped
   * advisory lock on the stage, so two tenants staging into one table never race its DDL.
   */
  public void ensure(MappingTarget.Table live, Map<String, String> registered) {
    String key = key(live.schema(), live.name());
    if (registered.equals(synced.get(key))) return;
    String stage = DynamicTableWriter.fqn(of(live));
    String index = quoteIdent(SourceKeyIndex.fitted(live.name() + "_staged", ""));
    try {
      Jdbc.transaction(adminDs, "RefreshStage.ensure", c -> {
        Jdbc.advisoryXactLock(c, "RefreshStage.ensure", "connector_refresh.stage:" + stage);
        Map<String, String> liveColumns = types(c, live);
        DynamicTableWriter.exec(c, "CREATE TABLE IF NOT EXISTS " + stage + " AS SELECT * FROM "
            + DynamicTableWriter.fqn(live) + " WITH NO DATA");
        DynamicTableWriter.exec(c, "CREATE UNIQUE INDEX IF NOT EXISTS " + index + " ON " + stage
            + " (tenant_id, _source, _row_hash, _run_id)");
        // The admin role's default privileges hand a new table to lumnik_app; the stage is the admin writer's alone.
        DynamicTableWriter.exec(c, "REVOKE ALL ON " + stage + " FROM PUBLIC");
        for (String role : List.of("lumnik_app", "lumnik_readonly")) {
          DynamicTableWriter.exec(c, "DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + role
              + "') THEN EXECUTE 'REVOKE ALL ON " + stage.replace("'", "''") + " FROM " + role + "'; END IF; END $$");
        }
        Map<String, String> have = types(c, of(live));
        for (Map.Entry<String, String> col : liveColumns.entrySet()) {
          String type = have.get(col.getKey());
          String name = quoteIdent(col.getKey());
          if (type == null) {
            DynamicTableWriter.exec(c, "ALTER TABLE " + stage + " ADD COLUMN " + name + " " + col.getValue());
          } else if (!type.equals(col.getValue())) {
            DynamicTableWriter.exec(c, "ALTER TABLE " + stage + " ALTER COLUMN " + name + " TYPE " + col.getValue()
                + " USING " + name + "::" + col.getValue());
          }
        }
        return null;
      });
    } catch (RuntimeException e) {
      throw new ConnectorException(Jdbc.failureText("RefreshStage.ensure", e), e);
    }
    synced.put(key, Map.copyOf(registered));
  }

  /** Forgets that a stage matches its live table: the next chunk checks it again (a staged insert failed). */
  void forget(MappingTarget.Table live) {
    forget(live.schema(), live.name());
  }

  /** Forgets the stage of {@code schema.table}: a connector delete dropped it with its live table (#2413). */
  void forget(String schema, String table) {
    synced.remove(key(schema, table));
  }

  /** The cache key of a live table's stage: plain text, so forgetting never fails on the way out of a failure. */
  private static String key(String schema, String table) {
    return schema + "." + table;
  }

  /**
   * Counts this run's staged rows against the live table, changing nothing: the caller's guards decide. Analysed first
   * (#2830): both tables may have been filled a moment ago, and without statistics PostgreSQL takes them for empty and joins
   * them row by row, minutes for 20,000 rows. {@code scope}: a cancel of the run ends the query it is at.
   */
  public Count count(MappingTarget.Table live, long tenantId, String source, UUID runId, RunScope scope) {
    String table = DynamicTableWriter.fqn(live);
    String stage = DynamicTableWriter.fqn(of(live));
    try (Connection c = adminDs.getConnection()) {
      if (!DynamicTableWriter.tableExists(c, table)) return new Count(0, 0, 0);
      boolean staged = DynamicTableWriter.tableExists(c, stage);
      if (staged) {
        analyse(c, scope, stage + " (tenant_id, _source, _run_id, _row_hash)", Duration.ofMinutes(1));
        // Each time: another tenant's or source's statistics know nothing of the rows this one has just landed.
        analyse(c, scope, table + " (tenant_id, _source, _row_hash)", Duration.ofSeconds(5));
      }
      String sql = "SELECT (SELECT count(*) FROM " + table + " l WHERE " + mine("l") + "), "
          + (staged ? "(SELECT count(*) FROM " + stage + " s WHERE " + staged()
                    + " AND " + notElsewhere(table) + "), "
                    + "(SELECT count(*) FROM " + table + " l WHERE " + mine("l") + " AND " + notStaged(stage) + ")"
                    : "0, (SELECT count(*) FROM " + table + " l WHERE " + mine("l") + ")");
      return scope.stoppable(() -> cancelOn(c), () -> Jdbc.queryOne(c, "RefreshStage.count", sql, ps -> {
        int at = bind(ps, 1, tenantId, source, null);
        if (staged) {
          at = bind(ps, at, tenantId, source, runId);
          ps.setString(at++, source);   // notElsewhere
          bind(ps, bind(ps, at, tenantId, source, null), tenantId, source, runId);
        }
        else bind(ps, at, tenantId, source, null);
      }, rs -> new Count(rs.getLong(1), rs.getLong(2), rs.getLong(3))).orElseThrow());
    } catch (SQLException e) {
      throw new ConnectorException(Jdbc.failureText("RefreshStage.count", e), e);
    }
  }

  /**
   * Statistics on the columns the count joins, no others: a wide file has hundreds. An autovacuum lets go of the table within a
   * second or so of being waited for; an index built beside holds it for minutes: past {@code patience}, the count goes with
   * the statistics there are.
   */
  private static void analyse(Connection c, RunScope scope, String columns, Duration patience) {
    try {
      scope.stoppable(() -> cancelOn(c), () -> Jdbc.transaction(c, "RefreshStage.analyse", tx -> {
        Jdbc.lockTimeout(tx, "RefreshStage.analyse", patience);
        return Jdbc.update(tx, "RefreshStage.analyse", "ANALYZE " + columns, ps -> { });
      }));
    } catch (RuntimeException e) {
      if (!Jdbc.LOCK_NOT_AVAILABLE.equals(Jdbc.sqlStateOf(e))) throw e;
      LOG.infof("another session holds %s: counted with the statistics there are", columns);
    }
  }

  private static final String QUERY_CANCELED = "57014";

  /** Ends the statement {@code c} is at, in the database; one that cannot be reached leaves it to finish. */
  private static void cancelOn(Connection c) {
    try {
      c.unwrap(PGConnection.class).cancelQuery();
    } catch (SQLException unreachable) {
      LOG.warnf("a cancel did not reach the database: %s", Jdbc.failureText("RefreshStage.cancel", unreachable));
    }
  }

  /**
   * Publishes the rows this run staged, reading the file from its first row: the new ones inserted, and, when
   * {@code sweep}, the live rows it did not meet removed. Without it nothing goes: the caller counted none to remove, and
   * one landed since was judged by no guard. The source's stage is emptied. A cancel of the run undoes all of it until the
   * database has committed, a COMMIT that waits included. Past that it is too late: this returns, and the run ends as one that
   * published.
   */
  public Published publish(MappingTarget.Table live, long tenantId, String source, UUID runId, UUID connectorId,
                           boolean sweep, RunScope scope) {
    // Asked before the transaction, as the other writers ask it: a run holds its lock and ONE connection more (#897),
    // and a gate waiting for a third inside it ran out of slots and published the rows without events (#2576).
    return gate.told(tenantId, live.schema() + "." + live.name(),
        emission -> publish(live, tenantId, source, runId, connectorId, sweep, scope, emission));
  }

  private Published publish(MappingTarget.Table live, long tenantId, String source, UUID runId, UUID connectorId,
                            boolean sweep, RunScope scope, RowEventGate.Emission emission) {
    String tableName = live.schema() + "." + live.name();
    Done done;
    try (Connection c = adminDs.getConnection()) {
      done = scope.stoppableWrite(() -> cancelOn(c), () -> Jdbc.transaction(c, "RefreshStage.publish",
          tx -> {
            gate.hold(tx, tenantId, tableName, emission);
            return publish(tx, live, tenantId, source, runId, connectorId, sweep, emission, scope);
          }));
    } catch (RunCancelledException cancelled) {
      throw cancelled;
    } catch (RuntimeException | SQLException e) {
      // the database ended a statement, the COMMIT included, and undid them all
      if (scope.cancelRequested() && QUERY_CANCELED.equals(Jdbc.sqlStateOf(e))) throw new RunCancelledException();
      forget(live);   // the next chunk checks the stage against the live table again
      throw DynamicTableWriter.refused(live, tenantId, "RefreshStage.publish", e);
    }
    // After the commit, never inside it: the run's counts are memory, which a failed commit would not take back.
    stats.recordCounts(runId, tableName, Math.toIntExact(done.published().inserted()), Math.toIntExact(done.skipped()));
    if (done.published().removed() > 0) searchMarks.tableLostRows(tenantId, live.name());
    return done.published();
  }

  /** {@link #publish}, inside its transaction. */
  private Done publish(Connection c, MappingTarget.Table live, long tenantId, String source, UUID runId, UUID connectorId,
                       boolean sweep, RowEventGate.Emission emission, RunScope scope) {
    String tableName = live.schema() + "." + live.name();
    try {
      String table = DynamicTableWriter.fqn(live);
      String stage = DynamicTableWriter.fqn(of(live));
      if (!DynamicTableWriter.tableExists(c, stage)) return new Done(new Published(0, 0), 0);
      Map<String, String> columns = types(c, live);
      Map<String, String> staged = types(c, of(live));
      // The old versions go first: a declared unique index over a changed row would refuse the new one beside them.
      List<String> keys = emission.leaving().stream().filter(k -> columns.containsKey(k) && staged.containsKey(k)).toList();
      long removed = !sweep ? 0 : remove(c, keys, table, stage, tableName, tenantId, source, runId, connectorId);
      stopIfCancelled(scope);
      Done published = insert(c, columns, staged, table, stage, tableName, emission, tenantId, source, runId,
          connectorId, removed, scope);
      RunMutations.record(c, tenantId, runId, live.schema(), live.name(), published.published().inserted(), removed);
      empty(c, stage, tenantId, source);
      stopIfCancelled(scope);
      return published;
    } catch (SQLException e) {
      throw new ConnectorException(Jdbc.failureText("RefreshStage.publish", e), e);
    }
  }

  /**
   * The live rows this run did not stage, removed. One {@link RowEventGate#ROW_LEFT} for each value of {@code keys} they
   * held and no new row of the run holds: that row's own event evaluates it. Grouped, never joined: neither side of the
   * comparison has statistics.
   */
  private static long remove(Connection c, List<String> keys, String table, String stage, String tableName, long tenantId,
                             String source, UUID runId, UUID connectorId) {
    String delete = "DELETE FROM " + table + " l WHERE " + mine("l") + " AND " + notStaged(stage);
    if (keys.isEmpty()) {
      return Jdbc.update(c, "RefreshStage.publish", delete, ps -> bind(ps, bind(ps, 1, tenantId, source, null), tenantId,
          source, runId));
    }
    return Jdbc.queryOne(c, "RefreshStage.publish", "WITH gone AS (" + delete + " RETURNING l._row_hash AS h, "
        + DynamicTableWriter.keyObject("l", keys) + " AS k), told AS (INSERT INTO core.event_outbox (tenant_id, event_type, "
        + "source, entity, entity_key, payload, carried, occurred_at, created_at) SELECT ?, '" + RowEventGate.ROW_LEFT
        + "', ?, ?, min(h), jsonb_build_object('entity', ?::text, 'op', 'delete', 'run_id', ?::text), k, now(), now() FROM ("
        + "SELECT k, h FROM gone UNION ALL SELECT " + DynamicTableWriter.keyObject("s", keys) + ", NULL FROM " + stage
        + " s WHERE " + staged() + " AND NOT EXISTS (SELECT 1 FROM " + table + " o WHERE o.tenant_id = s.tenant_id "
        + "AND o._row_hash = s._row_hash)) v GROUP BY k HAVING count(h) = count(*)) SELECT count(*) FROM gone", ps -> {
          int at = bind(ps, bind(ps, 1, tenantId, source, null), tenantId, source, runId);
          ps.setLong(at++, tenantId);
          ps.setString(at++, connectorId != null ? connectorId.toString() : "ingest");
          ps.setString(at++, tableName);
          ps.setString(at++, tableName);
          ps.setString(at++, runId.toString());
          bind(ps, at, tenantId, source, runId);
        }, rs -> rs.getLong(1)).orElseThrow();
  }

  /**
   * The staged rows into the live table, landed under this run, one event per new row when the table emits. The
   * columns are the ones both tables have — a column another writer gave the shared live table is null for this
   * source. The rows come back and their events are flushed {@link #FLUSH_EVERY} at a time.
   */
  private Done insert(Connection c, Map<String, String> liveColumns, Map<String, String> staged, String table,
                      String stage, String tableName, RowEventGate.Emission emission, long tenantId, String source,
                      UUID runId, UUID connectorId, long removed, RunScope scope) throws SQLException {
    List<String> columns = liveColumns.keySet().stream()
        .filter(col -> !NOT_COPIED.contains(col) && staged.containsKey(col)).toList();
    List<String> present = emission.carried().stream().filter(columns::contains).toList();
    List<String> select = columns.stream().map(col -> col.equals("_run_id") ? "?::uuid" : "s." + quoteIdent(col))
        .toList();
    String sql = "INSERT INTO " + table + " AS live ("
        + String.join(", ", columns.stream().map(col -> quoteIdent(col)).toList())
        + ") SELECT " + String.join(", ", select) + " FROM " + stage
        + " s WHERE " + staged()
        + " ON CONFLICT (tenant_id, _row_hash) DO NOTHING RETURNING _row_hash"
        + DynamicTableWriter.returningCarried(null, present);
    long inserted = 0;
    long events = 0;
    try (PreparedStatement ps = c.prepareStatement(sql);
         PreparedStatement outbox = c.prepareStatement(DynamicTableWriter.OUTBOX_SQL)) {
      ps.setFetchSize(FLUSH_EVERY);
      ps.setObject(1, runId);
      bind(ps, 2, tenantId, source, runId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (++inserted % FLUSH_EVERY == 0) stopIfCancelled(scope);
          if (!emission.emits()) continue;
          DynamicTableWriter.stageEvent(outbox, mapper, tenantId, connectorId != null ? connectorId.toString()
              : "ingest", tableName, rs.getString(1), runId, "insert", null,
              DynamicTableWriter.carriedOf(rs, 2, emission.carried(), present));
          if (++events % FLUSH_EVERY == 0) outbox.executeBatch();
        }
      }
      if (emission.emits()) outbox.executeBatch();
    } catch (JsonProcessingException e) {
      throw new SQLException("RefreshStage.publish: an event payload", e);
    }
    long met = Jdbc.queryOne(c, "RefreshStage.publish", "SELECT count(*) FROM " + stage + " s WHERE "
        + staged(), ps -> bind(ps, 1, tenantId, source, runId), rs -> rs.getLong(1))
        .orElse(0L);
    return new Done(new Published(inserted, removed), Math.max(0, met - inserted));
  }

  /** Between two statements the database has nothing to cancel, and drops the ask: it is read here. */
  private static void stopIfCancelled(RunScope scope) {
    if (scope.cancelRequested()) throw new RunCancelledException();
  }

  /** How many returned rows, and staged events, a publication holds before it reads or flushes more. */
  private static final int FLUSH_EVERY = 1000;

  /** Throws away what the source staged: a refused run publishes nothing. */
  public void discard(MappingTarget.Table live, long tenantId, String source) {
    String stage = DynamicTableWriter.fqn(of(live));
    try {
      Jdbc.transaction(adminDs, "RefreshStage.discard", c -> {
        if (DynamicTableWriter.tableExists(c, stage)) empty(c, stage, tenantId, source);
        return null;
      });
    } catch (RuntimeException e) {
      throw new ConnectorException(Jdbc.failureText("RefreshStage.discard", e), e);
    }
  }

  private static void empty(Connection c, String stage, long tenantId, String source) {
    Jdbc.update(c, "RefreshStage.empty", "DELETE FROM " + stage + " s WHERE " + mine("s"),
        ps -> bind(ps, 1, tenantId, source, null));
  }

  /** This tenant's rows of this source, under {@code alias}. */
  private static String mine(String alias) {
    return alias + ".tenant_id = ? AND " + alias + "._source = ?";
  }

  /** The rows this run staged for this tenant and source. */
  private static String staged() {
    return mine("s") + " AND s._run_id = ?";
  }

  /** A live row {@code l} this run did not stage. */
  private static String notStaged(String stage) {
    return "NOT EXISTS (SELECT 1 FROM " + stage + " s WHERE " + staged() + " AND s._row_hash = l._row_hash)";
  }

  /** A staged row {@code s} whose content another source of the tenant does not already hold in {@code table}. */
  private static String notElsewhere(String table) {
    return "NOT EXISTS (SELECT 1 FROM " + table + " o WHERE o.tenant_id = s.tenant_id AND o._row_hash = s._row_hash"
        + " AND o._source <> ?)";
  }

  /** Binds {@link #mine} from {@code at}, then the run when given; returns the next index. */
  private static int bind(PreparedStatement ps, int at, long tenantId, String source, UUID runId) throws SQLException {
    ps.setLong(at++, tenantId);
    ps.setString(at++, source);
    if (runId != null) ps.setObject(at++, runId);
    return at;
  }

  /** Each column of a table and its exact type ({@code format_type}), in column order; empty when it is absent. */
  static Map<String, String> types(Connection c, MappingTarget.Table table) throws SQLException {
    Map<String, String> out = new LinkedHashMap<>();
    try (PreparedStatement ps = c.prepareStatement("SELECT attname, format_type(atttypid, atttypmod) FROM pg_attribute "
        + "WHERE attrelid = to_regclass(?) AND attnum > 0 AND NOT attisdropped ORDER BY attnum")) {
      ps.setString(1, DynamicTableWriter.fqn(table));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.put(rs.getString(1), rs.getString(2));
      }
    }
    return out;
  }
}
