package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.event.RunTableStats;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.search.mark.SearchProjectionRunHook;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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
 * <p>The stage is a logged table: a run that resumes a file after a crash publishes what the failed run staged, and
 * crash recovery empties an unlogged one. It has the live table's columns and types, and one of its own, {@link
 * #FORM_ONE} (#2603), with a partial index for the rows that fill it; no default, no constraint, one unique index
 * on {@code (tenant_id, _source, _row_hash, _run_id)}, which collapses a run's duplicate rows as the live table's
 * {@code (tenant_id, _row_hash)} does, and keeps a failed run's leftovers from shadowing the next run's rows.
 */
@ApplicationScoped
public class RefreshStage {

  static final String SCHEMA = "connector_refresh";

  /** The conflict target a staged insert dedups on. */
  static final String CONFLICT = " ON CONFLICT (tenant_id, _source, _row_hash, _run_id) DO NOTHING";

  /** The live table's own columns, never copied from the stage: its id, its ingestion time, the run that met it. */
  private static final Set<String> NOT_COPIED = Set.of("id", "_ingested_at", DynamicTableWriter.SEEN_RUN);

  /**
   * The stage's own column, never in the live table (#2603): a staged row's form-1 hash ({@link RowHasher#hashFormOne})
   * when its hash form moved (#2552), null otherwise. The publication pairs it with the live row it replaces.
   */
  static final String FORM_ONE = "_row_hash_form_one";

  /** The corrected hashes of the rows a publication replaces by themselves (#2603): a table of its transaction. */
  private static final String HASH_ONLY = "pg_temp.refresh_hash_only";

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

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

  /**
   * What the publication's transaction hands back: what it did, the rows it met but did not insert, and its rows that
   * met the transition (#2603): replaced by themselves under their corrected hash, or stored twice by a resumed one.
   */
  private record Done(Published published, long skipped, RunTableStats.HashTransition transition) {

    Done storedTwice(long rows) {
      return new Done(published, skipped, transition.plus(new RunTableStats.HashTransition(0, rows)));
    }
  }

  private static final RunTableStats.HashTransition NONE = RunTableStats.HashTransition.NONE;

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
        refuseFormOneColumn(liveColumns, live);
        DynamicTableWriter.exec(c, "CREATE TABLE IF NOT EXISTS " + stage + " AS SELECT * FROM "
            + DynamicTableWriter.fqn(live) + " WITH NO DATA");
        DynamicTableWriter.exec(c, "CREATE UNIQUE INDEX IF NOT EXISTS " + index + " ON " + stage
            + " (tenant_id, _source, _row_hash, _run_id)");
        DynamicTableWriter.exec(c, "ALTER TABLE " + stage + " ADD COLUMN IF NOT EXISTS " + FORM_ONE + " text");
        String moved = quoteIdent(SourceKeyIndex.fitted(live.name() + "_moved", ""));
        DynamicTableWriter.exec(c, "CREATE INDEX IF NOT EXISTS " + moved + " ON " + stage
            + " (tenant_id, _source, _run_id) WHERE " + FORM_ONE + " IS NOT NULL");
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
    } catch (ConfigValidationException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new ConnectorException(Jdbc.failureText("RefreshStage.ensure", e), e);
    }
    synced.put(key, Map.copyOf(registered));
  }

  /**
   * Refuses a live table holding a column of the stage's own name (#2603). No writer can give it one since the name is
   * reserved ({@link DynamicTableWriter#refuseSystemColumnCollisions}): it comes from before. The stage would take it
   * over, and a publication write form-1 hashes into it.
   */
  private static void refuseFormOneColumn(Map<String, String> liveColumns, MappingTarget.Table live) {
    if (liveColumns.containsKey(FORM_ONE)) {
      throw new ConfigValidationException("table " + live.schema() + "." + live.name() + " has a column named '"
          + FORM_ONE + "', a name a full refresh keeps for its own use: publishing would write into it. Write this "
          + "source to another table, or rename that column in the table");
    }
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

  /** Counts this run's staged rows against the live table, changing nothing: the caller's guards decide. */
  public Count count(MappingTarget.Table live, long tenantId, String source, UUID runId) {
    String table = DynamicTableWriter.fqn(live);
    String stage = DynamicTableWriter.fqn(of(live));
    try (Connection c = adminDs.getConnection()) {
      if (!DynamicTableWriter.tableExists(c, table)) return new Count(0, 0, 0);
      boolean staged = DynamicTableWriter.tableExists(c, stage);
      String sql = "SELECT (SELECT count(*) FROM " + table + " l WHERE " + mine("l") + "), "
          + (staged ? "(SELECT count(DISTINCT s._row_hash) FROM " + stage + " s WHERE " + staged(true)
                    + " AND " + notElsewhere(table) + "), "
                    + "(SELECT count(*) FROM " + table + " l WHERE " + mine("l") + " AND " + notStaged(stage) + ")"
                    : "0, (SELECT count(*) FROM " + table + " l WHERE " + mine("l") + ")");
      return Jdbc.queryOne(c, "RefreshStage.count", sql, ps -> {
        int at = bind(ps, 1, tenantId, source, null);
        if (staged) {
          at = bind(ps, at, tenantId, source, runId);
          ps.setString(at++, source);   // notElsewhere
          bind(ps, bind(ps, at, tenantId, source, null), tenantId, source, runId);
        }
        else bind(ps, at, tenantId, source, null);
      }, rs -> new Count(rs.getLong(1), rs.getLong(2), rs.getLong(3))).orElseThrow();
    } catch (SQLException e) {
      throw new ConnectorException(Jdbc.failureText("RefreshStage.count", e), e);
    }
  }

  /**
   * Publishes the rows this run staged, reading the file from its first row: the new ones inserted, and, when
   * {@code sweep}, the live rows it did not meet removed. The source's stage is emptied.
   */
  public Published publish(MappingTarget.Table live, long tenantId, String source, UUID runId, UUID connectorId,
                           boolean sweep) {
    return publish(live, tenantId, source, runId, connectorId, true, sweep);
  }

  /**
   * Publishes every row the source staged, a failed run's first half and this run's second half — the whole file —
   * when this run resumed a file mid-way. It removes nothing: no guard judged a whole read.
   */
  public Published publishResumed(MappingTarget.Table live, long tenantId, String source, UUID runId,
                                  UUID connectorId) {
    return publish(live, tenantId, source, runId, connectorId, false, false);
  }

  private Published publish(MappingTarget.Table live, long tenantId, String source, UUID runId, UUID connectorId,
                            boolean thisRunOnly, boolean sweep) {
    String tableName = live.schema() + "." + live.name();
    // Asked before the transaction, as the other writers ask it: a run holds its lock and ONE connection more (#897),
    // and a gate waiting for a third inside it ran out of slots and published the rows without events (#2576).
    RowEventGate.Emission emission = gate.emission(tenantId, tableName);
    Done done;
    try {
      done = Jdbc.transaction(adminDs, "RefreshStage.publish", c -> {
        String table = DynamicTableWriter.fqn(live);
        String stage = DynamicTableWriter.fqn(of(live));
        if (!DynamicTableWriter.tableExists(c, stage)) return new Done(new Published(0, 0), 0, NONE);
        Map<String, String> columns = types(c, live);
        refuseFormOneColumn(columns, live);   // given to the live table since the stage last matched it
        Map<String, String> staged = types(c, of(live));
        List<String> business = columns.keySet().stream().filter(col -> staged.containsKey(col)
            && !DynamicTableWriter.SYSTEM_COLUMNS.contains(col) && !NOT_COPIED.contains(col)).toList();
        // A stage made before #2603 has no form-1 column until a chunk is staged into it: a run that resumes at the end
        // of its file publishes it as it stands, and none of its rows carries a form-1 hash.
        boolean moved = staged.containsKey(FORM_ONE)
            && stagedMoved(c, stage, tenantId, source, thisRunOnly ? runId : null);
        if (sweep && moved) hashOnly(c, business, table, stage, tenantId, source, runId);
        // The old versions go first: a declared unique index over a changed row would refuse the new one beside them.
        long removed = !sweep ? 0 : Jdbc.update(c, "RefreshStage.publish", "DELETE FROM " + table + " l WHERE "
            + mine("l") + " AND " + notStaged(stage), ps -> bind(ps, bind(ps, 1, tenantId, source, null), tenantId,
                source, runId));
        Done published = insert(c, columns, staged, table, stage, tableName, emission, tenantId, source, runId,
            connectorId, thisRunOnly, sweep && moved, removed);
        if (!sweep && moved) {
          published = published.storedTwice(storedTwice(c, business, table, stage, tenantId, source, runId));
        }
        RunMutations.record(c, tenantId, runId, live.schema(), live.name(), published.published().inserted(), removed);
        empty(c, stage, tenantId, source);
        return published;
      });
    } catch (ConfigValidationException e) {
      forget(live);
      throw e;
    } catch (RuntimeException e) {
      forget(live);   // the next chunk checks the stage against the live table again
      throw new ConnectorException(Jdbc.failureText("RefreshStage.publish", e), e);
    }
    // After the commit, never inside it: the run's counts are memory, which a failed commit would not take back.
    stats.recordCounts(runId, tableName, Math.toIntExact(done.published().inserted()), Math.toIntExact(done.skipped()));
    stats.recordHashTransition(runId, tableName, done.transition());
    if (done.published().removed() > 0) searchMarks.tableLostRows(tenantId, live.name());
    return done.published();
  }

  /** Whether these staged rows hold one whose hash form moved (#2552): the stage's partial index answers. */
  private static boolean stagedMoved(Connection c, String stage, long tenantId, String source, UUID runId)
      throws SQLException {
    return Jdbc.queryOne(c, "RefreshStage.stagedMoved", "SELECT EXISTS (SELECT 1 FROM " + stage + " s WHERE "
        + staged(runId != null) + " AND s." + FORM_ONE + " IS NOT NULL)", ps -> bind(ps, 1, tenantId, source, runId),
        rs -> rs.getBoolean(1)).orElse(false);
  }

  /**
   * The staged rows a sweep replaces by themselves (#2603): a live row this publication removes holds a staged row's
   * form-1 hash, and every {@code business} column of the two is the same. Collected before the old versions go, in
   * {@link #HASH_ONLY}, which the insert reads: their insert is no business event, a hash-only migration.
   */
  private static void hashOnly(Connection c, List<String> business, String table, String stage, long tenantId,
                               String source, UUID runId) throws SQLException {
    DynamicTableWriter.exec(c, "CREATE TEMP TABLE " + HASH_ONLY + " (_row_hash text PRIMARY KEY) ON COMMIT DROP");
    Jdbc.update(c, "RefreshStage.hashOnly", "INSERT INTO " + HASH_ONLY + " SELECT DISTINCT s._row_hash FROM " + stage
        + " s JOIN " + table + " l ON l.tenant_id = s.tenant_id AND l._row_hash = s." + FORM_ONE + " WHERE "
        + staged(true) + " AND " + mine("l") + " AND " + notStaged(stage) + " AND "
        + DynamicTableWriter.sameContent("s", "l", business),
        ps -> bind(ps, bind(ps, bind(ps, 1, tenantId, source, runId), tenantId, source, null), tenantId, source,
            runId));
  }

  /**
   * A resumed publication removes nothing: a staged row it inserted under its corrected hash, beside the live row that
   * holds its form-1 hash with the same {@code business} columns, is now stored twice. Counted, as the keyless write
   * counts it (#2552): the run's end warns.
   */
  private static long storedTwice(Connection c, List<String> business, String table, String stage, long tenantId,
                                  String source, UUID runId) throws SQLException {
    return Jdbc.queryOne(c, "RefreshStage.storedTwice", "SELECT count(DISTINCT n._row_hash) FROM " + stage + " s JOIN "
        + table + " n ON n.tenant_id = s.tenant_id AND n._row_hash = s._row_hash AND n._run_id = ? JOIN " + table
        + " l ON l.tenant_id = s.tenant_id AND l._row_hash = s." + FORM_ONE + " WHERE " + staged(false) + " AND "
        + DynamicTableWriter.sameContent("n", "l", business), ps -> {
          ps.setObject(1, runId);
          bind(ps, 2, tenantId, source, null);
        }, rs -> rs.getLong(1)).orElse(0L);
  }

  /**
   * The staged rows into the live table, landed under this run, one event per new row when the table emits. The
   * columns are the ones both tables have — a column another writer gave the shared live table is null for this
   * source. The rows come back and their events are flushed {@link #FLUSH_EVERY} at a time; a row {@link #hashOnly}
   * collected raises none.
   */
  private Done insert(Connection c, Map<String, String> liveColumns, Map<String, String> staged, String table,
                      String stage, String tableName, RowEventGate.Emission emission, long tenantId, String source,
                      UUID runId, UUID connectorId, boolean thisRunOnly, boolean hashOnly, long removed)
      throws SQLException {
    List<String> columns = liveColumns.keySet().stream()
        .filter(col -> !NOT_COPIED.contains(col) && staged.containsKey(col)).toList();
    List<String> present = emission.carried().stream().filter(columns::contains).toList();
    List<String> select = columns.stream().map(col -> col.equals("_run_id") ? "?::uuid" : "s." + quoteIdent(col))
        .toList();
    String sql = "INSERT INTO " + table + " AS live ("
        + String.join(", ", columns.stream().map(col -> quoteIdent(col)).toList())
        + ") SELECT DISTINCT ON (s._row_hash) " + String.join(", ", select) + " FROM " + stage
        + " s WHERE " + staged(thisRunOnly) + " ORDER BY s._row_hash, s._run_id"
        + " ON CONFLICT (tenant_id, _row_hash) DO NOTHING RETURNING _row_hash, "
        + (hashOnly ? "EXISTS (SELECT 1 FROM " + HASH_ONLY + " h WHERE h._row_hash = live._row_hash)" : "false")
        + DynamicTableWriter.returningCarried(null, present);
    long inserted = 0;
    long replaced = 0;
    long events = 0;
    try (PreparedStatement ps = c.prepareStatement(sql);
         PreparedStatement outbox = c.prepareStatement(DynamicTableWriter.OUTBOX_SQL)) {
      ps.setFetchSize(FLUSH_EVERY);
      ps.setObject(1, runId);
      bind(ps, 2, tenantId, source, thisRunOnly ? runId : null);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          inserted++;
          if (rs.getBoolean(2)) {
            replaced++;
            continue;
          }
          if (!emission.emits()) continue;
          DynamicTableWriter.stageEvent(outbox, mapper, tenantId, connectorId != null ? connectorId.toString()
              : "ingest", tableName, rs.getString(1), runId, "insert", null,
              DynamicTableWriter.carriedOf(rs, 3, emission.carried(), present));
          if (++events % FLUSH_EVERY == 0) outbox.executeBatch();
        }
      }
      if (emission.emits()) outbox.executeBatch();
    } catch (JsonProcessingException e) {
      throw new SQLException("RefreshStage.publish: an event payload", e);
    }
    long met = Jdbc.queryOne(c, "RefreshStage.publish", "SELECT count(DISTINCT s._row_hash) FROM " + stage + " s WHERE "
        + staged(thisRunOnly), ps -> bind(ps, 1, tenantId, source, thisRunOnly ? runId : null), rs -> rs.getLong(1))
        .orElse(0L);
    return new Done(new Published(inserted, removed), Math.max(0, met - inserted),
        new RunTableStats.HashTransition(replaced, 0));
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

  /** The staged rows of this tenant and source, this run's only when {@code thisRunOnly}. */
  private static String staged(boolean thisRunOnly) {
    return mine("s") + (thisRunOnly ? " AND s._run_id = ?" : "");
  }

  /** A live row {@code l} this run did not stage. */
  private static String notStaged(String stage) {
    return "NOT EXISTS (SELECT 1 FROM " + stage + " s WHERE " + staged(true) + " AND s._row_hash = l._row_hash)";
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
