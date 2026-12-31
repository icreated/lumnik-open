package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.common.sql.Jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Which row of a key is current in a drop folder's table (#2856): the one of the most recent file, by its modification date,
 * then its path. Neither the order files are read in nor the limits of a run change it. The two columns say, for each row,
 * the most recent file that holds it; a row landed before they existed has neither, and any dated row is newer than it.
 */
public final class FileOrder {

  /** The modification date of the row's file. */
  public static final String FILE_AT = "_file_at";
  /** The row's file, by its path in the source. */
  public static final String FILE = "_file";
  /** The lot of runs, by its first, in which the row last took a file ({@link FolderRun}). */
  static final String FILE_RUN = "_file_run";
  /**
   * The {@link #rank} of the file it was of before that lot; null for a row the lot brought, {@link #MOVED_SINCE} for one it
   * brought and met again in a more recent file.
   */
  static final String FILE_BEFORE = "_file_before";
  /** No rank: one begins with a year, or is empty. */
  static final String MOVED_SINCE = "+";
  /** The columns, in table order. */
  static final List<TableColumn> DECLARED = List.of(new TableColumn(FILE_AT, "TIMESTAMPTZ"), new TableColumn(FILE, "TEXT"),
      new TableColumn(FILE_RUN, "UUID"), new TableColumn(FILE_BEFORE, "TEXT"));
  public static final Set<String> COLUMNS = TableColumn.namesOf(DECLARED);

  /**
   * What the hub writes on {@link #FILE_AT} as it adds the columns, in the same transaction: a source's own columns of these
   * names, and types, are never taken for them (#2943 review). It goes with the table, and with a dump of it.
   */
  private static final String MARK = "lumnik: the file of each row";

  /** Paths are compared byte by byte: a collation would make the answer the database's, not the folder's. */
  private static final String PATH = " COLLATE \"C\"";

  private FileOrder() {}

  /** Whether {@code table}, by name in the {@code connector} schema, says each row's file. */
  public static boolean in(DataSource ds, String table) {
    return Jdbc.transaction(ds, "FileOrder.in", (Jdbc.TxFunction<Boolean>) c -> !among(c, List.of(table)).isEmpty());
  }

  /** {@code ORDER BY} terms, a table's last row first: by its file where the table says it, then by its {@code id}. */
  public static String lastFirst(boolean files, String prefix) {
    return (files ? String.join(", ", newestFirst(prefix)) + ", " : "") + prefix + "id DESC";
  }

  /** The same rows, the last one last. */
  public static String lastLast(boolean files) {
    return (files ? FILE_AT + " NULLS FIRST, " + FILE + PATH + " NULLS FIRST, " : "") + "id";
  }

  /** The terms of the file alone, the most recent first; {@code prefix} is a relation's, with its dot, or empty. */
  static List<String> newestFirst(String prefix) {
    return List.of(prefix + FILE_AT + " DESC NULLS LAST", prefix + FILE + PATH + " DESC NULLS LAST");
  }

  /**
   * A row's file as one text that sorts as {@link #newestFirst} does, under the collation it carries; empty for a row landed
   * before the columns.
   */
  static String rank(String prefix) {
    return "(coalesce(to_char(" + prefix + FILE_AT + " AT TIME ZONE 'UTC', 'YYYYMMDDHH24MISSUS') || ' ' || " + prefix + FILE
        + ", '')" + PATH + ")";
  }

  /** What tells the rows of one version of a key apart from another's: their file, or their run where they have none. */
  public static String version(String prefix) {
    return "coalesce(" + prefix + FILE_AT + "::text || ' ' || " + prefix + FILE + ", " + prefix + "_run_id::text)";
  }

  /**
   * What a row met again in a more recent file becomes: that file's, and nothing else. In the same file, or an older one,
   * nothing moves. What it was before the lot stays, whatever the lot's files make of it.
   */
  static String upsert(String table, UUID lot) {
    return " ON CONFLICT (tenant_id, _row_hash) DO UPDATE SET " + FILE_AT + " = EXCLUDED." + FILE_AT + ", " + FILE + " = EXCLUDED."
        + FILE + ", " + FILE_RUN + " = EXCLUDED." + FILE_RUN + ", " + FILE_BEFORE + " = CASE WHEN " + table + "." + FILE_RUN
        + " = '" + lot + "' THEN coalesce(" + table + "." + FILE_BEFORE + ", '" + MOVED_SINCE + "') ELSE " + rank(table + ".") + " END WHERE " + olderThanExcluded(table);
  }

  /** Whether the row {@code table} holds is of an older file than the one an upsert brings. */
  private static String olderThanExcluded(String table) {
    return table + "." + FILE_AT + " IS NULL OR (" + table + "." + FILE_AT + ", " + table + "." + FILE + PATH + ") < (EXCLUDED."
        + FILE_AT + ", EXCLUDED." + FILE + PATH + ")";
  }

  /** The statement that marks the columns the hub has just added to {@code table}, a quoted name. */
  public static String mark(String table) {
    return "COMMENT ON COLUMN " + table + "." + FILE_AT + " IS '" + MARK + "'";
  }

  /** Those of {@code tables}, by name in the {@code connector} schema, that say each row's file, by the hub's own mark. */
  public static Set<String> among(Connection c, List<String> tables) {
    return new HashSet<>(Jdbc.query(c, "FileOrder.among", "SELECT r.relname FROM pg_catalog.pg_class r "
        + "JOIN pg_catalog.pg_attribute a ON a.attrelid = r.oid AND a.attname = '" + FILE_AT + "' AND NOT a.attisdropped "
        + "WHERE r.relnamespace = 'connector'::regnamespace AND r.relname = ANY (?) "
        + "AND pg_catalog.col_description(r.oid, a.attnum) = '" + MARK + "'", ps -> Jdbc.textArray(ps, 1, tables), rs -> rs.getString(1)));
  }
}
