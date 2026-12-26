package io.lumnik.hub.entity;

import io.lumnik.common.sql.Jdbc;

import java.sql.Connection;
import java.sql.Types;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.sql.DataSource;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.tenant.ManifestOwner;

/**
 * Whether a scope still carries a table (#2729): an Entity's view, when the Entity is one of the scope's; a table the
 * connectors write, when every one that writes it carries the scope — the rule the scope's schema card is built on
 * ({@code RegistrySchemaBuilder}), which a Process's and a Workflow's apply asks. Asked again where a decision is born and
 * where a period is closed: the Entity re-applied elsewhere, or the connector re-tagged, moves the data out of the scope,
 * and what the scope declared over it must not follow the data. Nothing is stored: back in the scope, it carries on.
 */
public final class TableScope {

  private static final String VIEW = EntityViewCompiler.VIEW_PREFIX;

  private TableScope() {
  }

  /**
   * The SQL condition, over the expressions of the caller's query: a {@code scope}, a {@code table} with its schema, a
   * {@code tenant}. A table nothing registered yet has no writer that lacks the scope.
   */
  public static String carries(String scope, String table, String tenant) {
    return "CASE WHEN lower(" + table + ") LIKE 'connector.v\\_%' THEN EXISTS (SELECT 1 FROM connector.entity_manifest ts_e "
        + "WHERE 'v_' || lower(ts_e.name) = lower(split_part(" + table + ", '.', 2)) "
        + "AND " + ManifestOwner.READS.replace("?", tenant) + " AND " + scope + " = ANY (ts_e.scopes)) "
        + "ELSE NOT EXISTS (SELECT 1 FROM connector.dynamic_table ts_d JOIN connector.connector ts_c "
        + "ON ts_c.id = ts_d.connector_id AND ts_c.tenant_id = ts_d.tenant_id AND ts_c.deleted_at IS NULL "
        + "WHERE ts_d.tenant_id = " + tenant + " AND ts_d.table_schema || '.' || ts_d.table_name = " + table
        + " AND (" + scope + " = ANY (ts_c.tags)) IS NOT TRUE) END";
  }

  /** Whether {@code scope} carries {@code table} for {@code tenant} now, read on the caller's connection. */
  public static boolean carried(Connection c, long tenant, String scope, String table) {
    return Jdbc.queryOne(c, "TableScope.carried", "SELECT " + carries("q.scope", "q.tab", "q.tenant")
        + " FROM (SELECT ?::text AS scope, ?::text AS tab, ?::bigint AS tenant) q", ps -> {
          ps.setString(1, scope);
          ps.setString(2, table);
          ps.setLong(3, tenant);
        }, rs -> rs.getBoolean(1)).orElse(false);
  }

  /**
   * {@link #carried}, and it stays so until the caller's transaction ends (#2761): the Entity's row, or those of the
   * connectors writing the table, are held {@code FOR SHARE}, so an Entity's apply or a re-tag in flight is waited for,
   * and one after waits; so does a connector registering as a new writer ({@link DynamicTableRegistry#writersKey}). For
   * what is written on the strength of the answer, in that same transaction. Asked before any other row is locked there:
   * an Entity's apply takes its own row first, then the Workflows' and the watches'.
   *
   * <p>In {@code READ COMMITTED} only: a repeatable read keeps the snapshot it had before it waited.
   */
  public static boolean held(Connection c, long tenant, String scope, String table) {
    String name = table.toLowerCase(Locale.ROOT);
    if (name.startsWith(VIEW)) {
      return Jdbc.query(c, "TableScope.held entity", "SELECT scopes FROM connector.entity_manifest WHERE name = ? AND "
          + ManifestOwner.READS + " FOR SHARE", ps -> {
            ps.setString(1, name.substring(VIEW.length()));
            ps.setLong(2, tenant);
          }, rs -> EntityRegistry.scopes(rs.getArray(1))).stream().anyMatch(scopes -> scopes.contains(scope));
    }
    Jdbc.advisoryXactLockShared(c, "TableScope.held", DynamicTableRegistry.writersKey(tenant, table));
    return Jdbc.query(c, "TableScope.held writers", "SELECT c.tags FROM connector.connector c WHERE c.tenant_id = ? "
        + "AND c.deleted_at IS NULL AND c.id IN (SELECT d.connector_id FROM connector.dynamic_table d WHERE d.tenant_id = ? "
        + "AND d.table_schema || '.' || d.table_name = ?) ORDER BY c.id FOR SHARE OF c", ps -> {
          ps.setLong(1, tenant);
          ps.setLong(2, tenant);
          ps.setString(3, table);
        }, rs -> EntityRegistry.scopes(rs.getArray(1))).stream().allMatch(tags -> tags.contains(scope));
  }

  /**
   * The tenant's enabled Processes and Workflows on {@code view} whose scope the Entity's apply left without it, those
   * the caller may read only ({@code callerScopes} null: every scope): what the apply answers as warnings.
   */
  public static List<String> leftOn(DataSource admin, long tenant, String view, Set<String> callerScopes) {
    String on = " m WHERE m.tenant_id = ? AND m.enabled AND m.on_table = ? AND (?::text[] IS NULL OR m.scope = ANY (?::text[])) "
        + "AND NOT (" + carries("m.scope", "m.on_table", "m.tenant_id") + ")";
    String sql = "SELECT 'process ' || m.name, m.scope FROM core.process_manifest" + on
        + " UNION ALL SELECT 'workflow ' || m.name, m.scope FROM core.workflow_manifest" + on + " ORDER BY 1";
    return Jdbc.query(admin, "TableScope.leftOn", sql, ps -> {
      for (int at = 1; at <= 5; at += 4) {
        ps.setLong(at, tenant);
        ps.setString(at + 1, view);
        for (int i = at + 2; i <= at + 3; i++) {
          if (callerScopes == null) ps.setNull(i, Types.ARRAY);
          else ps.setArray(i, ps.getConnection().createArrayOf("text", callerScopes.toArray()));
        }
      }
    }, rs -> rs.getString(1) + " is suspended: " + left(rs.getString(2), view));
  }

  /** Why nothing is decided: said to whoever reads the Process or the Workflow, which both names are its own. */
  public static String left(String scope, String table) {
    return table + " is not in the '" + scope + "' scope — nothing is decided until it is, or until this is applied in "
        + "the scope that has it";
  }
}
