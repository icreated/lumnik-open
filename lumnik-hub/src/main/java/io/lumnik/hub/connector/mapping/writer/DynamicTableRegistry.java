package io.lumnik.hub.connector.mapping.writer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ExtractionSink;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.process.RowWatchStore;
import io.lumnik.hub.search.mark.SearchProjectionRunHook;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.sql.TableLock;
import io.lumnik.hub.sql.TableLock.Ref;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jboss.logging.Logger;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * Stores per-tenant per-mapping schema metadata for dynamic tables.
 * Uses the admin datasource (BYPASSRLS) for cross-tenant operations.
 */
@ApplicationScoped
public class DynamicTableRegistry {

  private static final ObjectMapper M = Mappers.reading().build();
  private static final Logger LOG = Logger.getLogger(DynamicTableRegistry.class);

  /** Hub dynamic tables are created by every built-in connector type as
   * {@code connector.t_<name>} (see CsvFile/Jdbc/KafkaConnectorType). purge only
   * drops tables matching this convention, so a corrupted/foreign registry row can
   * never make it drop a core/identity/platform table (blast-radius bound). */
  static final String DYNAMIC_SCHEMA = "connector";
  static final String DYNAMIC_PREFIX = "t_";
  /** The hybrid writer's schema (V98 creates it); a table in it is the hub's only when recorded ({@link #ownsHybridTable}). */
  static final String HYBRID_SCHEMA = "ext";
  /** {@code mapping_id} marker {@link HybridJsonbWriter} registers its targets under — the one
   *  field that tells the two row writers apart in this table (the schema does not: a hybrid target
   *  may sit under {@code connector}, as DynamicTableWriter's {@code t_*} do, #1627). */
  public static final String HYBRID_MAPPING_PREFIX = "hybrid:";

  /** The column a hybrid table stamps with the time a row last changed (#903), where the others have {@code _ingested_at}. */
  public static final String HYBRID_WRITTEN_AT_COLUMN = "indexed_at";
  public static final String DYNAMIC_WRITTEN_AT_COLUMN = "_ingested_at";

  public static boolean isHubDynamicTable(String schema, String name) {
    return name != null && DYNAMIC_SCHEMA.equals(schema) && name.startsWith(DYNAMIC_PREFIX);
  }

  /**
   * Whether the hybrid writer made {@code schema.table} (#2010): it records each table in the transaction that creates
   * it, and V98 recorded the ones made before. A shape is not enough, any DDL can copy it. The writer asks before
   * touching an existing table, the endpoint purge before deleting from one, the connector delete before dropping one.
   */
  public static boolean ownsHybridTable(Connection c, String schema, String table) {
    return Jdbc.exists(c, "DynamicTableRegistry.ownsHybridTable", "SELECT 1 FROM connector.hybrid_table "
        + "WHERE table_schema = ? AND table_name = ?", ledgerKey(schema, table));
  }

  /** Records {@code schema.table} as the hybrid writer's, in the transaction that creates it. */
  static void recordHybridTable(Connection c, String schema, String table) {
    Jdbc.update(c, "DynamicTableRegistry.recordHybridTable", "INSERT INTO connector.hybrid_table "
        + "(table_schema, table_name) VALUES (?, ?) ON CONFLICT DO NOTHING", ledgerKey(schema, table));
  }

  /** The record goes with its table: a table made later under that name is not the hub's until it makes it. */
  private static void forgetHybridTable(Connection c, String schema, String table) {
    Jdbc.update(c, "DynamicTableRegistry.forgetHybridTable", "DELETE FROM connector.hybrid_table "
        + "WHERE table_schema = ? AND table_name = ?", ledgerKey(schema, table));
  }

  /**
   * The record's key: the table under the name Postgres keeps ({@link SqlIdentifiers#keptName}), as V98 recorded it from
   * the catalog. A longer target names the same table.
   */
  private static Jdbc.Binder ledgerKey(String schema, String table) {
    return ps -> {
      ps.setString(1, schema);
      ps.setString(2, SqlIdentifiers.keptName(table));
    };
  }

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  @Inject Instance<ExtractionSink> sinks;

  @Inject HybridJsonbWriter hybridWriter;

  @Inject RefreshStage stage;

  @Inject MetricRefreshStore metricRefreshes;

  @Inject SearchProjectionRunHook searchMarks;

  /**
   * Does a row written into this table emit {@code data.row.changed}? The positive form of the
   * question on purpose: both row writers stage the event, so the answer is "a registry row exists
   * for this table". Everything else — a fused {@code connector.v_} entity view, a table the card
   * grew from some future source — answers false, so drift refuses instead of going silent.
   *
   * <p>That silence is what this exists to end: a subscription declared on a table nothing writes
   * rows into is accepted, listed, and never heard from again.
   *
   * @param fqn schema-qualified, exactly as the writer stamps it on the event's {@code entity}
   */
  public boolean emitsRowEvents(Long tenantId, String fqn) {
    return registered("DynamicTableRegistry.emitsRowEvents", tenantId, fqn, false);
  }

  /** The content-hash column of a hybrid table. */
  public static final String HYBRID_HASH_COLUMN = "row_hash";
  /** The content-hash column of a {@code DynamicTableWriter} table. */
  public static final String DYNAMIC_HASH_COLUMN = "_row_hash";

  /**
   * The column holding a row's content hash: {@code row_hash} in a hybrid table, {@code _row_hash}
   * in a {@code DynamicTableWriter} one. Two values only, told apart by the registry row's
   * {@code mapping_id} marker. A table with no registry row answers the dynamic one.
   *
   * @param fqn schema-qualified, as for {@link #emitsRowEvents}
   */
  public String rowHashColumn(Long tenantId, String fqn) {
    return registered("DynamicTableRegistry.rowHashColumn", tenantId, fqn, true)
        ? HYBRID_HASH_COLUMN : DYNAMIC_HASH_COLUMN;
  }

  /**
   * Is {@code fqn} registered for the tenant — by the hybrid writer only, when {@code hybridOnly}?
   *
   * @param label the asking door's: a failure names it
   */
  private boolean registered(String label, Long tenantId, String fqn, boolean hybridOnly) {
    if (tenantId == null || fqn == null) return false;
    int dot = fqn.indexOf('.');
    if (dot <= 0 || dot == fqn.length() - 1) return false;
    String sql = "SELECT 1 FROM connector.dynamic_table WHERE tenant_id = ? AND table_schema = ? AND table_name = ?"
        + (hybridOnly ? " AND mapping_id LIKE ?" : "") + " LIMIT 1";
    return Jdbc.exists(adminDs, label, sql, ps -> {
      ps.setLong(1, tenantId);
      ps.setString(2, fqn.substring(0, dot));
      ps.setString(3, fqn.substring(dot + 1));
      if (hybridOnly) ps.setString(4, HYBRID_MAPPING_PREFIX + "%");
    });
  }

  /** Is the table written by the hybrid writer — a REST {@code ext.*} target, or one registered under {@code connector}? */
  public boolean isHybrid(Long tenantId, String fqn) {
    return registered("DynamicTableRegistry.isHybrid", tenantId, fqn, true);
  }

  /**
   * The column holding the time a row was written, by the table's kind (#1820): {@code indexed_at} in a hybrid table,
   * {@code _ingested_at} in the others. Told by the registry's marker, never by the schema a table lives in.
   */
  public String writtenAtColumn(Long tenantId, String fqn) {
    return isHybrid(tenantId, fqn) ? HYBRID_WRITTEN_AT_COLUMN : DYNAMIC_WRITTEN_AT_COLUMN;
  }

  /**
   * How a table's rows come one after the other, the last first: {@code ORDER BY} terms without their relation, the row's id
   * aside. By the time each was written, and first by its file in a drop folder's table (#2856).
   */
  public List<String> lastFirst(Long tenantId, String fqn) {
    String written = writtenAtColumn(tenantId, fqn) + " DESC";
    boolean files = fqn.startsWith(DYNAMIC_SCHEMA + ".") && FileOrder.in(adminDs, fqn.substring(DYNAMIC_SCHEMA.length() + 1));
    return files ? Stream.concat(FileOrder.newestFirst("").stream(), Stream.of(written)).toList() : List.of(written);
  }

  /**
   * The scopes of every connector writing one of the tables {@code connectorId} writes, its own
   * included: the cards a change in those tables' writers changes (#1186). A table holds the rows of
   * each of its writers, and a card shows it only while every one of them carries the card's scope.
   */
  public List<String> scopesOfTablesWrittenBy(long tenantId, UUID connectorId) {
    return Jdbc.query(adminDs, "DynamicTableRegistry.scopesOfTablesWrittenBy",
        "SELECT DISTINCT unnest(c.tags) FROM connector.dynamic_table o "
            + "JOIN connector.connector c ON c.id = o.connector_id AND c.tenant_id = o.tenant_id "
            + "WHERE o.tenant_id = ? AND (o.table_schema, o.table_name) IN "
            + "(SELECT table_schema, table_name FROM connector.dynamic_table WHERE tenant_id = ? AND connector_id = ?)",
        ps -> { ps.setLong(1, tenantId); ps.setLong(2, tenantId); ps.setObject(3, connectorId); },
        rs -> rs.getString(1));
  }

  /**
   * #2023: what the registry says of a hub table's columns, read for {@code tenantId}: whether it records the table,
   * and the columns it registered.
   */
  public record Columns(boolean tenantIngests, Set<String> mine) {}

  public static Columns columns(Connection c, long tenantId, String schema, String table) {
    List<List<String>> rows = Jdbc.query(c, "DynamicTableRegistry.columns",
        "SELECT ARRAY(SELECT jsonb_object_keys(schema_inferred)) FROM connector.dynamic_table "
            + "WHERE tenant_id = ? AND table_schema = ? AND table_name = ?",
        ps -> { ps.setLong(1, tenantId); ps.setString(2, schema); ps.setString(3, table); },
        rs -> Arrays.asList((String[]) rs.getArray(1).getArray()));
    Set<String> mine = new HashSet<>();
    rows.forEach(mine::addAll);
    return new Columns(!rows.isEmpty(), mine);
  }

  /**
   * The scopes of each connector of the tenant registered as writing {@code schema.table}, one list per writer (#2048):
   * empty for a scopeless writer or one deleted since. No writer registered, an empty list. The writers' rows are read
   * {@code FOR SHARE}: a re-tag holds its connector's row {@code FOR UPDATE} until its commit, so an entity applied
   * meanwhile is judged on the scopes the re-tag decided.
   */
  public static List<List<String>> writerTags(Connection c, long tenantId, String schema, String table) {
    Jdbc.query(c, "DynamicTableRegistry.writerTags lock",
        "SELECT c.id FROM connector.connector c WHERE c.id IN (SELECT dt.connector_id FROM connector.dynamic_table dt "
            + "WHERE dt.tenant_id = ? AND dt.table_schema = ? AND dt.table_name = ?) FOR SHARE",
        ps -> { ps.setLong(1, tenantId); ps.setString(2, schema); ps.setString(3, table); },
        rs -> rs.getObject(1));
    return Jdbc.query(c, "DynamicTableRegistry.writerTags",
        "SELECT c.tags FROM connector.dynamic_table dt "
            + "LEFT JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = dt.tenant_id "
            + "WHERE dt.tenant_id = ? AND dt.table_schema = ? AND dt.table_name = ?",
        ps -> { ps.setLong(1, tenantId); ps.setString(2, schema); ps.setString(3, table); },
        rs -> {
          Array tags = rs.getArray(1);
          return tags == null ? List.<String>of() : Arrays.asList((String[]) tags.getArray());
        });
  }

  /**
   * The name of another connector of the tenant already writing {@code schema.table}, or null (#1199).
   * Read on the connection holding {@link DynamicTableWriter#firstWriteLock}, so two first writes
   * cannot both find the table free.
   */
  String otherWriter(Connection c, long tenantId, String schema, String table, UUID connectorId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(
        "SELECT o.name FROM connector.dynamic_table d "
            + "JOIN connector.connector o ON o.id = d.connector_id AND o.tenant_id = d.tenant_id "
            + "WHERE d.tenant_id = ? AND d.table_schema = ? AND d.table_name = ? AND d.connector_id <> ? "
            + "ORDER BY d.created_at LIMIT 1")) {
      ps.setLong(1, tenantId);
      ps.setString(2, schema);
      ps.setString(3, table);
      ps.setObject(4, connectorId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  /** Returns the inferred schema {column: pg_type} the connector registered, or null if it has not. */
  public Map<String, String> findSchema(Long tenantId, String mappingId, UUID connectorId) {
    String sql = "SELECT schema_inferred::text FROM connector.dynamic_table " +
                 "WHERE tenant_id = ? AND mapping_id = ? AND connector_id IS NOT DISTINCT FROM ?";
    return Jdbc.queryOne(adminDs, "DynamicTableRegistry.findSchema", sql, ps -> {
      ps.setLong(1, tenantId);
      ps.setString(2, mappingId);
      ps.setObject(3, connectorId);
    }, rs -> M.readValue(rs.getString(1), new TypeReference<Map<String, String>>() {})).orElse(null);
  }

  /** One of a connector's tables and the views that read it ({@code schema.view}, by name). */
  public record ViewedTable(Ref table, List<String> views) {}

  /**
   * The tables of this connector that views read, but for one another connector of its tenant still writes: that one
   * stays, and still feeds its views (#2855). Asks Postgres's ACTUAL dependency graph ({@code pg_depend}), so no
   * in-memory manifest cache a second hub instance may not have loaded. Both plain views ({@code relkind 'v'}) and
   * materialized views ({@code 'm'}) block a {@code DROP TABLE}, so both are read. Admin datasource (BYPASSRLS); keyed
   * by the globally-unique connector UUID, tenant-safe exactly like purge.
   */
  public static List<ViewedTable> viewedTables(Connection c, UUID connectorId) {
    // Canonical pg_depend form: OIDs are unique per catalog, not globally, so pin the catalogs
    // (refclassid = pg_class, classid = pg_rewrite) and take only NORMAL dependencies (deptype 'n',
    // the edge a view's rule holds on the tables it reads: one per column, hence the DISTINCT).
    String sql =
        "SELECT dt.table_schema, dt.table_name, array_agg(DISTINCT vns.nspname || '.' || v.relname) "
      + "FROM connector.dynamic_table dt "
      + "JOIN pg_catalog.pg_class tc ON tc.relname = dt.table_name "
      + "JOIN pg_catalog.pg_namespace tns ON tns.oid = tc.relnamespace AND tns.nspname = dt.table_schema "
      + "JOIN pg_catalog.pg_depend d ON d.refobjid = tc.oid "
      + "  AND d.refclassid = 'pg_catalog.pg_class'::regclass "
      + "  AND d.classid = 'pg_catalog.pg_rewrite'::regclass "
      + "  AND d.deptype = 'n' "
      + "JOIN pg_catalog.pg_rewrite rw ON rw.oid = d.objid "
      + "JOIN pg_catalog.pg_class v ON v.oid = rw.ev_class AND v.relkind IN ('v', 'm') AND v.oid <> tc.oid "
      + "JOIN pg_catalog.pg_namespace vns ON vns.oid = v.relnamespace "
      + "WHERE dt.connector_id = ? AND NOT EXISTS (SELECT 1 FROM connector.dynamic_table o "
      + "  WHERE o.tenant_id = dt.tenant_id AND o.table_schema = dt.table_schema AND o.table_name = dt.table_name "
      + "  AND o.connector_id <> dt.connector_id) "
      + "GROUP BY dt.table_schema, dt.table_name ORDER BY dt.table_schema, dt.table_name";
    return Jdbc.query(c, "DynamicTableRegistry.viewedTables", sql, ps -> ps.setObject(1, connectorId),
        rs -> new ViewedTable(new Ref(rs.getString(1), rs.getString(2)),
            Arrays.asList((String[]) rs.getArray(3).getArray())));
  }

  /**
   * Whether deleting the connector drops the table, by the purge's own {@link #plan}: it may read the whole table. No
   * lock: a writer gone since makes the drop itself fail under a view ({@code 2BP01}), nothing changed.
   */
  public static boolean dropsWith(Connection c, UUID connectorId, Ref t) throws SQLException {
    return plan(c, connectorId, t.schema(), t.table()).drop();
  }

  /** What a delete may be refused for, asked on the connection given: see {@link #purgeForConnector(UUID, MayGo)}. */
  @FunctionalInterface
  public interface MayGo {
    void ask(Connection c) throws SQLException;
  }

  /** Overload without a connector link (internal/test paths). */
  public void register(Long tenantId, String mappingId, String tableSchema, String tableName,
                       Map<String, String> schema) {
    register(tenantId, mappingId, tableSchema, tableName, schema, null);
  }

  /** {@link #purgeForConnector(UUID, MayGo)}, refusing nothing. */
  public void purgeForConnector(UUID connectorId) {
    purgeForConnector(connectorId, _ -> { });
  }

  /**
   * Removes what the connector wrote and deletes its registry rows, atomically: each of its
   * dynamic tables is dropped, or — while another writer shares it — only emptied of this
   * connector's rows ({@link #dropIfLastWriter}). Admin datasource (BYPASSRLS); connector_id is a globally-unique UUID
   * so filtering by it alone is tenant-safe.
   *
   * <p>The whole purge runs in ONE transaction (Postgres DDL is transactional): a
   * mid-loop failure rolls back, so we never half-purge (some tables dropped, registry
   * rows left). A single {@code DELETE … RETURNING} both removes the connector's
   * registry rows AND yields the exact set to drop, in one atomic statement — closing
   * the SELECT-then-DELETE race where a row registered concurrently (READ COMMITTED)
   * could be deleted without its table being dropped. DROP quotes the stored identifiers
   * the same way the writer created them (DDL cannot be parameterised) and uses IF EXISTS
   * (idempotent). Only a {@code connector.t_*} table or one the hybrid writer recorded ({@link #ownsHybridTable}) is
   * dropped — a corrupted/foreign registry row is skipped (logged), bounding blast
   * radius. Any error propagates so the caller can abort the delete rather than half-clean.
   *
   * @param mayGo asked once the purge holds the first-write lock of every table, before it takes anything: no connector
   *     registers on them, writes them or leaves them until it ends. It throws to refuse, and nothing has changed (#2855). It
   *     reads on the connection it is given: purges that held one each and waited for a second would starve the pool.
   */
  public void purgeForConnector(UUID connectorId, MayGo mayGo) {
    // One transaction: any failure rolls back, an Error included (#1649). Left open, the pool's reset would COMMIT
    // the registry delete without the drops, every table left behind with no row naming it.
    Set<Ref> kept = new LinkedHashSet<>();
    long[] tenant = {0};
    List<Dropped> dropped = Jdbc.transaction(adminDs, "DynamicTableRegistry.purgeForConnector", c -> {
      // First, by polling: no index build is running on any table of the connector, and none starts until this ends (#2337).
      TableLock.pollBuildsOver(c, polled -> tablesOf(polled, connectorId), buildWait);
      for (Ref t : tablesOf(c, connectorId)) DynamicTableWriter.firstWriteLock(c, t.schema(), t.table());   // by name: two purges never cross
      mayGo.ask(c);
      List<String[]> tables = new ArrayList<>();
      try (PreparedStatement del = c.prepareStatement(
          "DELETE FROM connector.dynamic_table WHERE connector_id = ? "
          + "RETURNING table_schema, table_name, tenant_id")) {
        del.setObject(1, connectorId);
        try (ResultSet rs = del.executeQuery()) {
          while (rs.next()) tables.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
        }
      }
      List<Dropped> drops = new ArrayList<>();
      for (String[] t : tables) {
        // Read before the drop takes the record with the table.
        boolean hybrid = ownsHybridTable(c, t[0], t[1]);
        if (!hybrid && !isHubDynamicTable(t[0], t[1])) {
          LOG.warnf("purgeForConnector(%s): skipping unexpected registry table %s.%s "
              + "(neither %s.%s* nor a hybrid table the hub recorded); not dropping it", connectorId, t[0], t[1],
              DYNAMIC_SCHEMA, DYNAMIC_PREFIX);
          continue;
        }
        long tenantId = Long.parseLong(t[2]);
        // #2858: a table made again counts its ids from 1, and a new row would be read as an old one. The watches first, as
        // every reader of the table under one takes them. Another connector of the tenant still writes it: nothing starts over
        if (!Jdbc.exists(c, "DynamicTableRegistry.stillWritten", "SELECT 1 FROM connector.dynamic_table WHERE tenant_id = ? "
            + "AND table_schema = ? AND table_name = ?", ps -> {
              ps.setLong(1, tenantId);
              ps.setString(2, t[0]);
              ps.setString(3, t[1]);
            })) RowWatchStore.emptied(c, tenantId, t[0] + "." + t[1]);
        if (dropIfLastWriter(c, connectorId, t[0], t[1])) drops.add(new Dropped(t[0], t[1], tenantId, hybrid));
        else kept.add(new Ref(t[0], t[1]));
        tenant[0] = tenantId;   // a connector's tables are its tenant's
        forgetWatermark(c, tenantId, t[0], t[1]);
      }
      if (!kept.isEmpty()) withdrawMetrics(c, connectorId, tenant[0], kept);
      for (Ref t : kept) {   // here, not after the commit: an index over it that kept the rows would say nothing (#2855)
        if (DYNAMIC_SCHEMA.equals(t.schema())) searchMarks.tableLosesRows(c, tenant[0], t.table());
      }
      return drops;
    });
    // The DROP above ran on the admin datasource with its own commit (JTA enlistment disabled),
    // so it is already durable here: this post-drop cleanup is not part of the caller's
    // transaction and cannot un-drop anything (the delete's atomicity is partial by design).
    //
    // A dropped table's in-memory schema caches must not outlive it, or a re-ingest under the same name skips its
    // CREATE TABLE and fails with "relation … does not exist": RefreshStage's for a connector.t_* table's stage
    // (#2413; forgetting a table that had no stage does nothing), HybridJsonbWriter's for a hybrid one. A hybrid table also carries the one-shot corpus descriptor keyed
    // oneshot:<schema.table>. One written since #2635 carries the connector's id: the fk cascade takes it with the
    // connector's delete, the table dropped or kept for another writer. One written before carries none, and is cleared
    // here with a dropped table. A successor of the name cannot have one yet: it waits on the connector's row, which the
    // delete holds until it commits. The caches are
    // forgotten FIRST, before the corpus clear's try/catch, so a corpus-clear failure can never skip them.
    for (Dropped t : dropped) {
      stage.forget(t.schema(), t.table());
      if (!t.hybrid()) continue;
      hybridWriter.forget(t.schema() + "." + t.table());
      for (ExtractionSink sink : sinks) {
        try {
          sink.clear(t.tenantId(), "oneshot:" + t.schema() + "." + t.table());
        } catch (RuntimeException e) {
          LOG.warnf(e, "purgeForConnector(%s): descriptor clear failed for %s.%s",
              connectorId, t.schema(), t.table());
        }
      }
    }
  }

  /**
   * The rows left tables that stay, so what the tenant's materialised metrics summed over them is withdrawn, as an endpoint
   * purge does (#2855). The connector's lines go from the mutation ledger here, not with its runs just after: a build in
   * between would count them, and later runs could bring the count back to it, the metric then read as unchanged.
   */
  private void withdrawMetrics(Connection c, UUID connectorId, long tenantId, Set<Ref> kept) {
    Jdbc.update(c, "DynamicTableRegistry.forgetMutations", "DELETE FROM connector.run_table_mutation WHERE tenant_id = ? "
        + "AND run_id IN (SELECT id FROM connector.connector_run WHERE connector_id = ?)", ps -> {
          ps.setLong(1, tenantId);
          ps.setObject(2, connectorId);
        });
    Set<String> tables = kept.stream().map(t -> t.schema() + "." + t.table()).collect(Collectors.toSet());
    for (MetricRefreshStore.Materialised m : metricRefreshes.materialisedOver(c, tenantId, tables)) {
      metricRefreshes.withdraw(c, tenantId, m.metric(), m.definitionVersion(), "purge");
    }
  }

  /** How long {@link #purgeForConnector} waits for an index build to end: below the delete door's 300 s transaction timeout. */
  private Duration buildWait = Duration.ofSeconds(60);

  /** A test's shorter wait. */
  void buildWait(Duration wait) {
    this.buildWait = wait;
  }

  /** The tables a connector's registry rows name: what {@link #purgeForConnector} locks before it deletes them. */
  private static List<Ref> tablesOf(Connection c, UUID connectorId) throws SQLException {
    List<Ref> tables = new ArrayList<>();
    try (PreparedStatement ps = c.prepareStatement("SELECT table_schema, table_name FROM connector.dynamic_table "
        + "WHERE connector_id = ? ORDER BY table_schema, table_name")) {
      ps.setObject(1, connectorId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) tables.add(new Ref(rs.getString(1), rs.getString(2)));
      }
    }
    return tables;
  }

  /** A table {@link #purgeForConnector} dropped, and whether the hybrid writer had made it. */
  private record Dropped(String schema, String table, long tenantId, boolean hybrid) {}

  /**
   * What {@link #purgeForConnector} would take, read without taking it (#1218): {@code "schema.table"
   * -> rows}, by the purge's own {@link #plan}. No lock: a count, not a promise.
   */
  public Map<String, Long> rowsGoingWith(UUID connectorId) {
    return Jdbc.transaction(adminDs, "DynamicTableRegistry.rowsGoingWith", c -> {
      Map<String, Long> rows = new LinkedHashMap<>();
      for (Ref t : tablesOf(c, connectorId)) {
        if (isHubDynamicTable(t.schema(), t.table()) || ownsHybridTable(c, t.schema(), t.table()))
          rows.put(t.schema() + "." + t.table(), rowsGoing(c, connectorId, t.schema(), t.table()));
      }
      return rows;
    });
  }

  private static long rowsGoing(Connection c, UUID connectorId, String schema, String table) throws SQLException {
    String rel = quoteIdent(schema) + "." + quoteIdent(table);
    if (!DynamicTableWriter.tableExists(c, rel)) return 0;
    Plan plan = plan(c, connectorId, schema, table);
    if (!plan.drop() && plan.mine() == null) return 0;
    try (PreparedStatement ps = c.prepareStatement(
        "SELECT count(*) FROM " + rel + (plan.drop() ? "" : " WHERE " + plan.mine()))) {
      if (!plan.drop()) ps.setObject(1, connectorId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /**
   * A table's name carries neither its tenant nor its connector ({@code t_<name>}), so two
   * connectors — of one tenant or of two — can write into the same table (#1186). The table goes
   * only with its last writer: while another registration names it, or it holds a row that is not
   * this connector's, only this connector's rows are deleted. A row is this connector's by
   * its lineage column: {@code _run_id} (a run of the connector) on a {@code t_*} table,
   * {@code connector_id} on a hybrid one, the last connector that changed it (#2812). A table with
   * neither is dropped once no registration names it, as before.
   *
   * <p>Runs under {@link DynamicTableWriter}'s first-write lock on {@code schema.table}, taken
   * exclusively, the blocking way: a {@code t_*} table's first write holds it too, and a hybrid write holds it shared
   * for the whole write ({@link DynamicTableWriter#writeLock}), so no other connector registers or
   * writes the table between the check and the drop. An index build never holds that key, so the wait has no cycle
   * with one. The purge has already waited, polling, for the builds on every table of the connector to end and holds
   * their build keys ({@link TableLock#pollBuildsOver}), so no build is mid-way when the table goes (#2337). The
   * {@code connector_refresh} stage table is outside that set: no builder builds on that schema.
   *
   * @return whether the table was dropped
   */
  private static boolean dropIfLastWriter(Connection c, UUID connectorId, String schema, String table)
      throws SQLException {
    String rel = quoteIdent(schema) + "." + quoteIdent(table);
    DynamicTableWriter.firstWriteLock(c, schema, table);
    Plan plan = plan(c, connectorId, schema, table);
    // A full refresh's stage (#2268) goes with its table, or loses this connector's staged rows with its live ones.
    String stage = quoteIdent(RefreshStage.SCHEMA) + "." + quoteIdent(table);
    boolean staged = "connector".equals(schema) && DynamicTableWriter.tableExists(c, stage);
    if (plan.drop()) {
      try (Statement st = c.createStatement()) {
        st.execute("DROP TABLE IF EXISTS " + rel);
        if (staged) st.execute("DROP TABLE IF EXISTS " + stage);
      }
      forgetHybridTable(c, schema, table);   // #2010
    } else if (plan.mine() != null) {
      try (PreparedStatement del = c.prepareStatement("DELETE FROM " + rel + " WHERE " + plan.mine())) {
        del.setObject(1, connectorId);
        del.executeUpdate();
      }
      String stagedMine = staged ? lineage(c, stage) : null;
      if (stagedMine != null) {
        try (PreparedStatement del = c.prepareStatement("DELETE FROM " + stage + " WHERE " + stagedMine)) {
          del.setObject(1, connectorId);
          del.executeUpdate();
        }
      }
    }
    return plan.drop();
  }

  /**
   * What a delete of {@code connectorId} does to one of its tables — the rule {@link #dropIfLastWriter}
   * applies and {@link #rowsGoingWith} counts: drop it, or keep it and delete the rows {@code mine}
   * picks (null: none). Kept while another connector's registration names it, or it holds a row
   * that is not this connector's.
   */
  private record Plan(boolean drop, String mine) {}

  /**
   * Whether deleting {@code connectorId} would drop the table, by the purge's own {@link #plan}: advice, not a promise.
   * False when it cannot be told, so nobody is advised to delete for nothing.
   */
  public static boolean goesWith(AgroalDataSource admin, UUID connectorId, String schema, String table) {
    try {
      return Jdbc.transaction(admin, "DynamicTableRegistry.goesWith",
          (Jdbc.TxFunction<Boolean>) c -> plan(c, connectorId, schema, table).drop());
    } catch (RuntimeException unknown) {
      LOG.warnf(unknown, "whether %s.%s goes with its connector could not be read", schema, table);
      return false;
    }
  }

  private static Plan plan(Connection c, UUID connectorId, String schema, String table) throws SQLException {
    String rel = quoteIdent(schema) + "." + quoteIdent(table);
    String mine = lineage(c, rel);
    try (PreparedStatement ps = c.prepareStatement(
        "SELECT EXISTS (SELECT 1 FROM connector.dynamic_table WHERE table_schema = ? AND table_name = ? "
            + "AND connector_id IS DISTINCT FROM ?)"
            + (mine == null ? "" : " OR EXISTS (SELECT 1 FROM " + rel + " WHERE (" + mine + ") IS NOT TRUE)"))) {
      ps.setString(1, schema);
      ps.setString(2, table);
      ps.setObject(3, connectorId);
      if (mine != null) ps.setObject(4, connectorId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new Plan(!rs.getBoolean(1), mine);
      }
    }
  }

  /**
   * The Search watermark of a table this tenant no longer writes goes in the same purge (#1188). Per
   * tenant: a {@code t_*} table is shared between tenants, and so is its name in this ledger.
   */
  private static void forgetWatermark(Connection c, long tenantId, String schema, String table) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(
        "DELETE FROM core.search_projection_mark_watermark WHERE tenant_id = ? AND table_name = ? "
            + "AND NOT EXISTS (SELECT 1 FROM connector.dynamic_table "
            + "WHERE tenant_id = ? AND table_schema = ? AND table_name = ?)")) {
      ps.setLong(1, tenantId);
      ps.setString(2, schema + "." + table);
      ps.setLong(3, tenantId);
      ps.setString(4, schema);
      ps.setString(5, table);
      ps.executeUpdate();
    }
  }

  /** The predicate (one {@code ?}: the connector id) that picks a connector's rows in {@code rel}, or null. */
  private static String lineage(Connection c, String rel) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (PreparedStatement ps = c.prepareStatement("SELECT attname FROM pg_catalog.pg_attribute "
        + "WHERE attrelid = to_regclass(?) AND attname IN ('_run_id', 'connector_id') AND NOT attisdropped")) {
      ps.setString(1, rel);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) columns.add(rs.getString(1));
      }
    }
    if (columns.contains("_run_id")) {
      return "_run_id IN (SELECT id FROM connector.connector_run WHERE connector_id = ?)";
    }
    return columns.contains("connector_id") ? "connector_id = ?" : null;
  }

  /**
   * The advisory lock on who writes a table for a tenant (#2761): a registration takes it exclusive, whoever acts on the
   * table's writers in a transaction ({@code TableScope.held}) shared — a writer not registered yet has no row to lock.
   * Its own key, not {@code TableLock}'s table key: a hybrid write holds that one shared while it registers. The table
   * under the name PostgreSQL keeps: two longer names that begin the same are one table.
   */
  public static String writersKey(long tenantId, String fqn) {
    int dot = fqn.indexOf('.') + 1;
    return "table-writers:" + tenantId + ":" + fqn.substring(0, dot) + SqlIdentifiers.keptName(fqn.substring(dot));
  }

  /**
   * Whether a connector other than {@code own} is recorded as writing the table for the tenant. Under a shared
   * {@link #writersKey} in {@code c}'s transaction, the answer holds until its end: a writer is recorded before its first
   * row, and waits for that lock.
   */
  public static boolean writtenByAnother(Connection c, long tenantId, String tableSchema, String tableName, UUID own) {
    return Jdbc.exists(c, "DynamicTableRegistry.writtenByAnother", "SELECT 1 FROM connector.dynamic_table WHERE tenant_id = ? "
        + "AND table_schema = ? AND table_name::name = ?::name "   // the name cast keeps what PostgreSQL keeps of a table's
        + "AND connector_id IS NOT NULL AND connector_id IS DISTINCT FROM ?", ps -> {
      ps.setLong(1, tenantId);
      ps.setString(2, tableSchema);
      ps.setString(3, tableName);
      ps.setObject(4, own, Types.OTHER);
    });
  }

  /** Upsert the schema registry entry, linking it to its owning connector (for scope discovery). */
  public void register(Long tenantId, String mappingId, String tableSchema, String tableName,
                       Map<String, String> schema, UUID connectorId) {
    Jdbc.transaction(adminDs, "DynamicTableRegistry.register",
        (Jdbc.TxBody) c -> register(c, tenantId, mappingId, tableSchema, tableName, schema, connectorId));
  }

  /**
   * Same as {@link #register(Long, String, String, String, Map, UUID)}, on a caller-supplied
   * connection — so {@code DynamicTableWriter.createSchema} can write it inside the SAME
   * transaction that holds its advisory lock and creates the table, instead of checking out a
   * second connection from the pool while the first sits idle (round 3 review: that pattern
   * starves the admin pool under enough concurrent distinct-table creations). Within a transaction: it takes the
   * table's {@link #writersKey} until the end of it.
   */
  public void register(Connection c, Long tenantId, String mappingId, String tableSchema, String tableName,
                       Map<String, String> schema, UUID connectorId) {
    Jdbc.advisoryXactLock(c, "DynamicTableRegistry.register writers", writersKey(tenantId, tableSchema + "." + tableName));
    Jdbc.update(c, "DynamicTableRegistry.register", REGISTER_SQL,
        registerBinder(tenantId, mappingId, tableSchema, tableName, schema, connectorId));
  }

  /**
   * The columns {@code connectorId} is recorded with, none when it is not: read under the {@link #writersKey} a
   * registration in the same transaction takes, so no other changes them in between.
   */
  Map<String, String> recordedColumns(Connection c, long tenantId, String mappingId, String tableSchema, String tableName,
                                      UUID connectorId) {
    Jdbc.advisoryXactLock(c, "DynamicTableRegistry.recordedColumns writers", writersKey(tenantId, tableSchema + "." + tableName));
    Map<String, String> columns = new LinkedHashMap<>();
    Jdbc.query(c, "DynamicTableRegistry.recordedColumns", "SELECT col.key, col.value FROM connector.dynamic_table dt, "
        + "jsonb_each_text(dt.schema_inferred) col WHERE dt.tenant_id = ? AND dt.mapping_id = ? AND dt.connector_id = ?", ps -> {
      ps.setLong(1, tenantId);
      ps.setString(2, mappingId);
      ps.setObject(3, connectorId);
    }, rs -> columns.put(rs.getString(1), rs.getString(2)));
    return columns;
  }

  private static final String REGISTER_SQL = "INSERT INTO connector.dynamic_table " +
      "(tenant_id, mapping_id, table_schema, table_name, schema_inferred, connector_id) " +
      "VALUES (?, ?, ?, ?, ?::jsonb, ?) " +
      "ON CONFLICT (tenant_id, mapping_id, connector_id) DO UPDATE SET " +
      "  schema_inferred = EXCLUDED.schema_inferred, " +
      "  table_schema = EXCLUDED.table_schema, " +
      "  table_name = EXCLUDED.table_name, " +
      "  updated_at = now()";

  private static Jdbc.Binder registerBinder(Long tenantId, String mappingId, String tableSchema, String tableName,
                                            Map<String, String> schema, UUID connectorId) {
    return ps -> {
      ps.setLong(1, tenantId);
      ps.setString(2, mappingId);
      ps.setString(3, tableSchema);
      ps.setString(4, tableName);
      ps.setString(5, M.writeValueAsString(schema));
      ps.setObject(6, connectorId);
    };
  }
}
