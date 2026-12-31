package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.search.mark.SearchProjectionRunHook;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Collectors;

import static io.lumnik.hub.connector.mapping.writer.DynamicTableWriter.exec;
import static io.lumnik.hub.connector.mapping.writer.DynamicTableWriter.fqn;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * The unique index that makes a keyed table hold one row per source key (#1196), and the one-time move
 * of a table written before it, which held one row per VERSION.
 *
 * <p>The index is partial, over one tenant's rows of one source, one index per tenant: a table can
 * hold another source's rows (a sharing older than #1199) and another tenant's (a connector of the same
 * name, reading another database, keyed its own way), and neither is moved, constrained or counted by
 * this one's key. {@code NULLS NOT DISTINCT}: a key with a NULL is still one key, as the upsert has to
 * find it again.
 *
 * <p>The move runs under the table's lock ({@link DynamicTableWriter#firstWriteLock}), in one
 * transaction: per key it keeps the newest row — the highest {@code id}, the row #1185's entity view
 * already reads — deletes the others and creates the index. A key one run read twice with two values
 * is not a key: then nothing is removed and the run fails.
 */
@ApplicationScoped
public class SourceKeyIndex {

  /** PostgreSQL's identifier length, in bytes; a longer name is cut, and must be cut the same way here. */
  private static final int MAX_IDENTIFIER = 63;
  /** One tenant's rows of one source. */
  private static final String MINE = " WHERE tenant_id = ? AND _source = ?";

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  @Inject SearchProjectionRunHook searchMarks;

  /**
   * Puts the index in place, moving the table to one row per key first if it predates it, and returns the
   * rows the move removed. Asked of the catalog on every chunk, not remembered: a table dropped and created
   * again (a connector deleted, then applied again) has lost its index, and the upsert cannot run without
   * one. The lock is taken only when the index is missing. A table not created yet has nothing to move.
   * The rows removed are recorded in {@code runId}'s mutation ledger, in the move's transaction (#2168).
   */
  public long ensure(MappingTarget.Table spec, String source, long tenantId, UUID runId) {
    long removed;
    try (Connection c = adminDs.getConnection()) {
      if (spec.key().equals(indexedKey(c, spec, tenantId)) || !DynamicTableWriter.tableExists(c, fqn(spec))) return 0;
      // The move is one transaction, rolled back on any failure, an Error included (#1649).
      removed = Jdbc.transaction(c, "SourceKeyIndex.ensure", tx -> {
        DynamicTableWriter.firstWriteLock(tx, spec.schema(), spec.name());
        if (spec.key().equals(indexedKey(tx, spec, tenantId))) return 0L;
        long moved = move(tx, spec, source, tenantId);
        RunMutations.record(tx, tenantId, runId, spec.schema(), spec.name(), 0, moved);
        return moved;
      });
    } catch (ConfigValidationException e) {
      throw e;
    } catch (SQLException | RuntimeException e) {
      // The move's database failures arrive labelled by Jdbc.transaction, as RuntimeExceptions: one text for all.
      throw new ConnectorException(Jdbc.failureText("SourceKeyIndex.ensure", e), e);
    }
    if (removed > 0) searchMarks.tableLostRows(tenantId, spec.name());
    return removed;
  }

  private long move(Connection c, MappingTarget.Table spec, String source, long tenantId) throws SQLException {
    refuseRepeatedKeyInTable(c, spec, source, tenantId);
    // Another key declared since the index was built: the rows are moved to the new one.
    exec(c, "DROP INDEX IF EXISTS " + quoteIdent(spec.schema()) + "." + quoteIdent(indexName(spec, tenantId)));
    long removed;
    try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + fqn(spec) + " WHERE id IN (SELECT id FROM "
        + "(SELECT id, row_number() OVER (PARTITION BY " + columns(spec) + " ORDER BY id DESC) AS n "
        + "FROM " + fqn(spec) + MINE + ") v WHERE n > 1)")) {
      ps.setLong(1, tenantId);
      ps.setString(2, source);
      removed = ps.executeUpdate();
    }
    exec(c, "CREATE UNIQUE INDEX " + quoteIdent(indexName(spec, tenantId)) + " ON " + fqn(spec)
        + " (" + columns(spec) + ") NULLS NOT DISTINCT WHERE " + predicate(tenantId, source));
    return removed;
  }


  /**
   * Two different rows one run brought for one key: the source holds both, so the declared key does not
   * identify a row, and keeping the newest would delete a row the source still has. Rows older than the
   * run id (no {@code _run_id}) cannot be told apart from versions, and are not asked.
   */
  private static void refuseRepeatedKeyInTable(Connection c, MappingTarget.Table spec, String source, long tenantId)
      throws SQLException {
    if (!HybridJsonbWriter.loadColumns(c, spec.schema() + "." + spec.name()).containsAll(spec.key())) throw rowsWithoutKey(spec);
    // The rows with nothing in the key come last: a key that repeats is said first, whatever else the table holds.
    String nothing = spec.key().stream().map(k -> quoteIdent(k) + " IS NULL").collect(Collectors.joining(" OR "));
    try (PreparedStatement ps = c.prepareStatement("SELECT (" + nothing + ") FROM " + fqn(spec) + MINE
        + " AND _run_id IS NOT NULL GROUP BY _run_id, " + columns(spec)
        + " HAVING count(DISTINCT _row_hash) > 1 ORDER BY 1 LIMIT 1")) {
      ps.setLong(1, tenantId);
      ps.setString(2, source);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) return;
        throw rs.getBoolean(1) ? rowsWithoutKey(spec)
            : repeatedKey(spec, "one earlier run read two different rows with the same key", true);
      }
    }
  }

  /** The rows landed before the key had its name (#2859): not one key read twice, and the source is not at fault. */
  private static ConfigValidationException rowsWithoutKey(MappingTarget.Table spec) {
    return new ConfigValidationException(spec.schema() + "." + spec.name() + " holds rows with nothing in pk_columns ("
        + String.join(", ", spec.key()) + "): they landed before the column had this name, or the source has no key there. "
        + "After a new `rename`, " + TableAnew.recipe("<connector>") + "; nothing was removed");
  }

  /**
   * Two different rows of one chunk under one key (#1196): the source holds both, so the declared key does
   * not identify a row, and the upsert would keep one of them. Identical rows are one row, read twice.
   */
  static void refuseRepeatedKeyInChunk(MappingTarget.Table spec, List<Map<String, Object>> rows,
                                       List<Map<String, Object>> sys) {
    Map<List<Object>, Object> hashByKey = new HashMap<>();
    for (int i = 0; i < rows.size(); i++) {
      Map<String, Object> row = rows.get(i);
      List<Object> key = spec.key().stream().map(row::get).toList();
      Object hash = sys.get(i).get("_row_hash");
      Object seen = hashByKey.putIfAbsent(key, hash);
      if (seen != null && !seen.equals(hash)) {
        throw repeatedKey(spec, "one read brought two different rows with the same key", false);
      }
    }
  }

  /**
   * A key of this chunk that this run already wrote with other content (#1196): a watermark reader pages
   * on {@code (watermark, key)}, so the rows of a key that is not one sit in any two chunks, and the upsert
   * would keep the later without a word. A row this run rewrote unchanged (a chunk read again) has the same
   * hash and is not one. Read through this tenant's key index ({@link KeyProbe}): a chunk costs its own keys, however
   * many rows the run has written.
   */
  public void refuseRepeatedKeyInRun(MappingTarget.Table spec, List<Map<String, Object>> rows,
                                     List<Map<String, Object>> sys, Map<String, String> types,
                                     long tenantId, String source, UUID runId) {
    if (runId == null) return;
    try (Connection c = adminDs.getConnection()) {
      for (KeyProbe probe : probes(spec, rows, sys)) {
        try (PreparedStatement ps = c.prepareStatement(probe.sql(spec, types, tenantId, source))) {
          probe.bind(ps, types, runId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) throw repeatedKey(spec, "this run read two different rows with the same key", false);
          }
        }
      }
    } catch (SQLException e) {
      throw new ConnectorException(Jdbc.failureText("SourceKeyIndex.refuseRepeatedKeyInRun", e), e);
    }
  }

  /** The chunk's rows, one probe per set of key columns they leave NULL: one probe for a key always filled. */
  static Collection<KeyProbe> probes(MappingTarget.Table spec, List<Map<String, Object>> rows,
                                     List<Map<String, Object>> sys) {
    Map<List<String>, KeyProbe> byFilled = new LinkedHashMap<>();
    for (int i = 0; i < rows.size(); i++) {
      Map<String, Object> row = rows.get(i);
      List<String> filled = spec.key().stream().filter(col -> row.get(col) != null).toList();
      KeyProbe probe = byFilled.computeIfAbsent(filled, f -> new KeyProbe(f, new ArrayList<>()));
      probe.rows().add(new Keyed(row, (String) sys.get(i).get("_row_hash")));
    }
    return byFilled.values();
  }

  /** A row of the chunk and its {@code _row_hash}. */
  record Keyed(Map<String, Object> row, String hash) {}

  /**
   * Rows that fill the same key columns, and the question asked for them. A filled column is compared with {@code =}
   * and an empty one with {@code IS NULL}, the two forms an index serves: PostgreSQL has none for
   * {@code IS NOT DISTINCT FROM}, which compared every row of the chunk with every row of the run (#2714).
   *
   * <p>One lookup per key, {@code LIMIT 1} since the index holds one row for it. The limit also keeps the planner from
   * joining the two sets: a first load outruns ANALYZE, and a table believed small would be read whole at each chunk.
   */
  record KeyProbe(List<String> filled, List<Keyed> rows) {

    /** The index's predicate is written out, so the planner can use it. */
    String sql(MappingTarget.Table spec, Map<String, String> types, long tenantId, String source) {
      String row = filled.stream().map(col -> "CAST(? AS " + types.getOrDefault(col, "TEXT") + "), ")
          .collect(Collectors.joining("", "(", "?)"));
      String columns = IntStream.range(0, filled.size()).mapToObj(i -> "c" + i + ", ").collect(Collectors.joining());
      String sameKey = spec.key().stream()
          .map(col -> "t." + quoteIdent(col) + (filled.contains(col) ? " = v.c" + filled.indexOf(col) : " IS NULL"))
          .collect(Collectors.joining(" AND "));
      return "SELECT 1 FROM (VALUES " + String.join(", ", Collections.nCopies(rows.size(), row)) + ") v(" + columns
          + "h) CROSS JOIN LATERAL (SELECT t._run_id, t._row_hash FROM " + fqn(spec) + " t WHERE " + sameKey + " AND "
          + predicate("t.", tenantId, source) + " LIMIT 1) held WHERE held._run_id = ? AND held._row_hash <> v.h LIMIT 1";
    }

    void bind(PreparedStatement ps, Map<String, String> types, UUID runId) throws SQLException {
      int i = 1;
      for (Keyed keyed : rows) {
        for (String col : filled) ps.setObject(i++, DynamicTableWriter.bindable(keyed.row().get(col), types.get(col)));
        ps.setString(i++, keyed.hash());
      }
      ps.setObject(i, runId);
    }
  }

  /** The refusal for a declared key that does not identify a row; {@code moving}: the table was not changed. */
  private static ConfigValidationException repeatedKey(MappingTarget.Table spec, String evidence, boolean moving) {
    return new ConfigValidationException("pk_columns (" + String.join(", ", spec.key()) + ") does not identify "
        + "one row of " + spec.schema() + "." + spec.name() + ": " + evidence + " — declare the columns of the "
        + "source table's primary key" + (moving ? "; nothing was removed" : ""));
  }

  /** The key the index was built on, or null when there is none. */
  private static List<String> indexedKey(Connection c, MappingTarget.Table spec, long tenantId) throws SQLException {
    return declaredKey(c, fqn(spec), spec.name(), tenantId).orElse(null);
  }

  /**
   * The key a table holds this tenant's rows by, as its index stands (#1196): what keeps a row's {@code id} when its
   * content changes, so a Process on the table sees one row, not a new one per version (#2287). Empty when the table
   * has no key index for the tenant — a key declared but not ingested yet has none.
   *
   * @param table {@code schema.name}, as a Process names its table
   */
  public static Optional<List<String>> declaredKey(Connection c, String table, long tenantId) throws SQLException {
    return declaredKey(c, SqlIdentifiers.quoteTable(table), table.substring(table.indexOf('.') + 1), tenantId);
  }

  private static Optional<List<String>> declaredKey(Connection c, String regclass, String name, long tenantId)
      throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT a.attname FROM pg_index i "
        + "JOIN pg_class x ON x.oid = i.indexrelid "
        + "CROSS JOIN LATERAL unnest(i.indkey) WITH ORDINALITY k(attnum, ord) "
        + "JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum "
        + "WHERE i.indrelid = to_regclass(?) AND x.relname = ? ORDER BY k.ord")) {
      ps.setString(1, regclass);
      ps.setString(2, fitted(name, "_key_" + tenantId));
      List<String> cols = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) cols.add(rs.getString(1));
      }
      return cols.isEmpty() ? Optional.empty() : Optional.of(cols);
    }
  }

  /**
   * {@code <table>_key_<tenant>}, within what PostgreSQL keeps of a name (63 bytes), so the lookup finds
   * what it created. A table name too long for that is cut and followed by 12 hex digits of its SHA-256:
   * two long names sharing their start must not name one index, and a Java hash code collides on purpose
   * built names.
   */
  static String indexName(MappingTarget.Table spec, long tenantId) {
    return fitted(spec.name(), "_key_" + tenantId);
  }

  /**
   * {@code base + suffix}, or, when longer than 63 bytes, {@code base} cut and followed by 12 hex digits of its hash.
   * Measured in UTF-8 bytes, as PostgreSQL measures, and cut on a character (#2131): an accented column name takes
   * more bytes than characters, and a name fitted in characters lost its tenant suffix to PostgreSQL's own cut.
   */
  static String fitted(String base, String suffix) {
    String name = base + suffix;
    if (utf8Length(name) <= MAX_IDENTIFIER) return name;
    String hash = sha256Hex(base).substring(0, 12);
    return clip(base, MAX_IDENTIFIER - utf8Length(suffix) - hash.length() - 1) + "_" + hash + suffix;
  }

  /** The longest start of {@code s} within {@code maxBytes} UTF-8 bytes, ending on a whole character. */
  private static String clip(String s, int maxBytes) {
    int end = 0;
    int bytes = 0;
    while (end < s.length()) {
      int cp = s.codePointAt(end);
      int width = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
      if (bytes + width > maxBytes) break;
      bytes += width;
      end += Character.charCount(cp);
    }
    return s.substring(0, end);
  }

  private static int utf8Length(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }

  private static String sha256Hex(String s) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every JVM ships SHA-256", e);
    }
  }

  /** The index predicate, which the upsert repeats so PostgreSQL picks this index as its arbiter. */
  static String predicate(long tenantId, String source) {
    return predicate("", tenantId, source);
  }

  /** The same, its columns read through {@code alias} ({@code "t."}), or {@code ""} for the table's own. */
  private static String predicate(String alias, long tenantId, String source) {
    return alias + "tenant_id = " + tenantId + " AND " + alias + "_source = " + quoteLiteral(source);
  }

  static String columns(MappingTarget.Table spec) {
    return spec.key().stream().map(SqlIdentifiers::quoteIdent).collect(Collectors.joining(", "));
  }

}
