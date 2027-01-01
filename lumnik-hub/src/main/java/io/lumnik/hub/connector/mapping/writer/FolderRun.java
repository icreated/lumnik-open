package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.event.RunTableStats;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.EntityViewCompiler.RowKey;
import io.lumnik.hub.event.RowEventGate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * What a run over a drop folder changed among the rows its table held already (#2856), judged once, when the folder is read
 * to its end. A row met again in a more recent file takes that file, and changes something only when its key shows other rows
 * than before the run: 10, then 12, then 10 again. An export that repeats yesterday's rows moves every one of them, and
 * changes none. A changed row is the run's: told, counted for the metrics, read by the resolution. A new row is all of it as
 * it is written. The runs that stop before the folder's end are judged with the first that does not: together they are a lot,
 * named by its first run.
 */
@ApplicationScoped
public class FolderRun {

  private static final Logger LOG = Logger.getLogger(FolderRun.class);

  @Inject @io.quarkus.agroal.DataSource("admin") AgroalDataSource adminDs;
  @Inject EntityRegistry entities;
  @Inject RowEventGate gate;
  @Inject RunTableStats stats;

  /** The lot {@code run} is of: the first run of its endpoint since the last that judged, itself most often. */
  public UUID lot(UUID endpoint, UUID run) {
    return Jdbc.queryOne(adminDs, "FolderRun.lot", "SELECT id FROM connector.connector_run WHERE endpoint_id = ? AND started_at > "
        + "coalesce((SELECT max(started_at) FROM connector.connector_run WHERE endpoint_id = ? AND folder_judged), '-infinity') "
        + "ORDER BY started_at, id LIMIT 1", ps -> {
          ps.setObject(1, endpoint);
          ps.setObject(2, endpoint);
        }, rs -> rs.getObject(1, UUID.class)).orElse(run);
  }

  /** The folder is read to its end: judges what {@code lot} moved, once. */
  public void end(MappingTarget.Table spec, long tenantId, UUID connectorId, UUID runId, UUID lot, Map<String, Instant> redated) {
    if (!FileOrder.in(adminDs, spec.name())) return;   // no row was ever written
    redate(adminDs, spec, tenantId, lot, redated);
    Set<RowKey> keys = keysOver(tenantId, spec.name());
    String table = DynamicTableWriter.fqnUnquoted(spec);
    long changed = gate.told(tenantId, table, told -> Jdbc.transaction(adminDs, "FolderRun.end", (Jdbc.TxFunction<Long>) c -> {
      gate.hold(c, tenantId, table, told);
      long taken = 0;
      for (RowKey key : keys) taken += take(c, spec, tenantId, connectorId, runId, lot, key, told.emits());
      RunMutations.record(c, tenantId, runId, spec.schema(), spec.name(), taken, 0);
      Jdbc.update(c, "FolderRun.judged", "UPDATE connector.connector_run SET folder_judged = true WHERE id = ?", ps -> ps.setObject(1, runId));
      return taken;
    }));
    if (changed > 0) stats.recordCounts(runId, table, (int) Math.min(changed, Integer.MAX_VALUE), 0);
  }

  /** How the Entities this tenant reads know a row of the table; one whose definition or tables cannot be read is left out, said. */
  private Set<RowKey> keysOver(long tenantId, String table) {
    Set<RowKey> keys = new HashSet<>();
    for (EntityManifest m : entities.all(tenantId)) {
      try {
        keys.addAll(Jdbc.transaction(adminDs, "FolderRun.keysOver",
            (Jdbc.TxFunction<List<RowKey>>) c -> EntityViewCompiler.keysOver(c, m, table)));
      } catch (RuntimeException unreadable) {
        LOG.warnf(unreadable, "connector.%s: a value that comes back in a file is not told to entity %s", table, m.name());
      }
    }
    return keys;
  }

  /** The rows of the lot in each file of {@code redated} take its last date: they are of one version of it, whole. */
  static void redate(DataSource admin, MappingTarget.Table spec, long tenantId, UUID lot, Map<String, Instant> redated) {
    redated.forEach((path, modified) -> Jdbc.update(admin, "FolderRun.redate", "UPDATE " + DynamicTableWriter.fqn(spec) + " SET "
        + FileOrder.FILE_AT + " = ? WHERE tenant_id = ? AND " + FileOrder.FILE + " = ? AND " + FileOrder.FILE_RUN + " = ? AND "
        + FileOrder.FILE_AT + " < ?", ps -> {
          ps.setObject(1, modified.atOffset(ZoneOffset.UTC));
          ps.setLong(2, tenantId);
          ps.setString(3, path);
          ps.setObject(4, lot);
          ps.setObject(5, modified.atOffset(ZoneOffset.UTC));
        }));
  }

  /**
   * The rows met again that are now current for {@code key}, where it shows other rows than before the lot: made this run's,
   * and told when {@code emits}. A row the lot brought, replaced since and back again, is one of them: told as new, it may have
   * been read as replaced. Out of the lot once taken, a row is not told for another key. One read of the table, for the keys these rows hold. The order is the entity view's
   * ({@code EntityViewCompiler.current}), rows without a file by their id.
   *
   * @return how many
   */
  private static long take(Connection c, MappingTarget.Table spec, long tenantId, UUID connectorId, UUID runId, UUID lot, RowKey key,
                           boolean emits) {
    String table = DynamicTableWriter.fqn(spec);
    int width = key.columns().size();
    String ks = IntStream.range(0, width).mapToObj(i -> "k" + i).collect(Collectors.joining(", "));
    String values = IntStream.range(0, width).mapToObj(i -> key.columns().get(i) + " AS k" + i).collect(Collectors.joining(", "));
    String keyed = IntStream.range(0, width).mapToObj(i -> "k" + i + " IS NOT NULL").collect(Collectors.joining(" AND "));
    String latest = key.latestBy() == null ? "" : ", " + key.latestBy() + " AS latest";
    String moved = "'" + FileOrder.MOVED_SINCE + "'";
    String rows = "WITH t AS NOT MATERIALIZED (SELECT id, " + values + ", " + FileOrder.rank("") + " AS now, " + FileOrder.FILE_RUN
        + " IS NOT DISTINCT FROM ? AS ours, " + FileOrder.FILE_BEFORE + " COLLATE \"C\" AS before" + latest + " FROM " + table
        + " WHERE tenant_id = ?), "
        + "held AS (SELECT id, " + ks + ", now, CASE WHEN ours THEN before ELSE now END AS was, ours, "
        + "ours AND (before IS NULL OR before = " + moved + ") AS fresh, before"
        + (key.latestBy() == null ? "" : ", latest") + " FROM t WHERE (" + ks + ") IN (SELECT " + ks
        + " FROM t WHERE ours AND before IS NOT NULL AND " + keyed + ")), "
        + "p AS (SELECT id, " + ks + ", ours, fresh, before, " + place(key, "now", ks) + " AS place, " + place(key, "was", ks + ", fresh")
        + " AS placed FROM held), "
        + "v AS (SELECT " + ks + ", array_agg(id ORDER BY id) FILTER (WHERE place = 1) AS shows, "
        + "array_agg(id ORDER BY id) FILTER (WHERE NOT fresh AND placed = 1) AS showed, bool_or(ours AND place > 1) AS replaced FROM p GROUP BY " + ks + "), "
        + "taken AS (UPDATE " + table + " r SET _run_id = ?, _ingested_at = now(), " + FileOrder.FILE_RUN + " = NULL FROM p JOIN v USING (" + ks
        + ") WHERE r.id = p.id AND p.ours AND p.place = 1 AND (p.before = " + moved + " AND v.replaced OR p.before <> " + moved
        + " AND v.shows IS DISTINCT FROM v.showed) RETURNING r._row_hash) ";
    String fqn = DynamicTableWriter.fqnUnquoted(spec);
    Jdbc.Binder read = ps -> {
      ps.setObject(1, lot);
      ps.setLong(2, tenantId);
      ps.setObject(3, runId);
    };
    if (!emits) return Jdbc.query(c, "FolderRun.take", rows + "SELECT count(*) FROM taken", read, rs -> rs.getLong(1)).getFirst();
    return Jdbc.update(c, "FolderRun.take", rows + "INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, "
        + "payload, occurred_at, created_at) SELECT ?, ?, ?, ?, _row_hash, jsonb_build_object('entity', ?::text, 'entity_key', _row_hash, "
        + "'op', 'update', 'run_id', ?::text), now(), now() FROM taken", ps -> {
          read.bind(ps);
          ps.setLong(4, tenantId);
          ps.setString(5, RowEventGate.DATA_ROW_CHANGED);
          ps.setString(6, connectorId == null ? "ingest" : connectorId.toString());
          ps.setString(7, fqn);
          ps.setString(8, fqn);
          ps.setString(9, runId.toString());
        });
  }

  /** The place of a row of its key by {@code rank}, 1 for those the view shows. */
  private static String place(RowKey key, String rank, String by) {
    return "rank() OVER (PARTITION BY " + by + " ORDER BY " + (key.latestBy() == null
        ? rank + " DESC, CASE WHEN " + rank + " = '' THEN id END DESC)" : "latest DESC NULLS LAST, " + rank + " DESC, id DESC)");
  }
}
