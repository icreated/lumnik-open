package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.sql.SqlIdentifiers;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Whether a row can enter a table that keeps the types its first rows gave it (#2860). A batch is one statement: a row that
 * cannot fails the others with it, and a source read by position fails on it at every run. Asked before the write, for a
 * source whose rows each have their own fields.
 */
public final class RowFit {

  /** The table's columns by the name PostgreSQL keeps, whoever named them: the catalog, or a source by a longer one. */
  private final Map<String, String> columns = new HashMap<>();
  /** Each field by the name PostgreSQL keeps of it, 63 bytes: two fields under one are one column. */
  private final Map<String, String> fields = new HashMap<>();

  /** How many columns the table can still be given: PostgreSQL counts those dropped too. */
  private int room;

  /** The columns a table can have. */
  static final int MOST_COLUMNS = 1600;

  /**
   * @param columns the table's columns with their types; none for a table not made yet
   * @param written the fields written in it so far, by their whole names
   * @param room how many columns it can still be given
   */
  RowFit(Map<String, String> columns, Set<String> written, int room) {
    this.room = room;
    columns.forEach((name, type) -> this.columns.put(SqlIdentifiers.keptName(name), type));
    written.forEach(name -> fields.put(SqlIdentifiers.keptName(name), name));
  }

  /**
   * Why {@code row} cannot be written, naming its field and never its value; empty when it can. The fields of an accepted
   * row are then the table's.
   */
  public Optional<String> refusal(Map<String, Object> row) {
    Map<String, String> own = new HashMap<>();
    for (Map.Entry<String, Object> field : row.entrySet()) {
      String name = field.getKey();
      if (name.isEmpty()) return Optional.of("a field has no name");
      if (SqlIdentifiers.OF_EVERY_TABLE.contains(name)) return Optional.of("field '" + name + "' has a name PostgreSQL keeps for itself");
      String kept = SqlIdentifiers.keptName(name);
      if (keptByTheHub(name) && !fields.containsKey(kept)) return Optional.of("field '" + name + "' has a name the hub keeps");
      if (own.put(kept, name) != null || !fields.getOrDefault(kept, name).equals(name))
        return Optional.of("field '" + name + "' begins with the same " + SqlIdentifiers.MAX_NAME_BYTES + " bytes as another, all "
            + "PostgreSQL keeps of a name");
      String type = columns.get(kept);
      if (type != null && !enters(field.getValue(), type))
        return Optional.of("field '" + name + "' holds " + JsonNodes.typeOf(field.getValue()) + ", and its column takes " + takes(type));
    }
    long added = own.keySet().stream().filter(kept -> !columns.containsKey(kept) && !fields.containsKey(kept)).count();
    if (added > room) return Optional.of("it brings " + added + " new fields, and its table can take " + room + " more columns of the "
        + MOST_COLUMNS + " PostgreSQL allows");
    room -= (int) added;
    fields.putAll(own);
    return Optional.empty();
  }

  /**
   * Whether a write failed for what a row holds: a value (class 22), or a limit it exceeds (class 54, a row larger than a page
   * among them). Written alone, each of its rows then says which. Any other failure is not a row's.
   */
  public static boolean ofARow(Throwable failure) {
    String state = Jdbc.sqlStateOf(failure);
    return state != null && (state.startsWith("22") || state.startsWith("54"));
  }

  /**
   * Why the table cannot take the columns a manifest declares, by name and type; empty when it can. The manifest is to correct,
   * not the rows: each of them would be set aside.
   */
  public Optional<String> refusalOf(Map<String, String> declared) {
    return declared.entrySet().stream().filter(col -> {
      String type = columns.get(SqlIdentifiers.keptName(col.getKey()));
      return type != null && !"TEXT".equals(type) && !takes(type).equals(takes(col.getValue()));
    }).findFirst().map(col -> "column '" + col.getKey() + "' is declared to hold " + takes(col.getValue()) + ", and in its table it takes "
        + takes(columns.get(SqlIdentifiers.keptName(col.getKey()))));
  }

  /**
   * Whether these are a source's first rows, several, each with a name the hub keeps: the source is made so, and the write
   * refuses it whole, in words, rather than setting every row aside.
   */
  public boolean madeOfKeptNames(List<Map<String, Object>> rows) {
    return fields.isEmpty() && rows.size() > 1 && rows.stream().allMatch(row -> row.keySet().stream().anyMatch(RowFit::keptByTheHub));
  }

  /** Whether no source can have a column of that name. */
  public static boolean reserved(String name) {
    return keptByTheHub(name) || SqlIdentifiers.OF_EVERY_TABLE.contains(name);
  }

  private static boolean keptByTheHub(String name) {
    return DynamicTableWriter.SYSTEM_COLUMNS.contains(name) || FileOrder.COLUMNS.contains(name);
  }

  /**
   * Whether PostgreSQL takes {@code v}, bound as {@code DynamicTableWriter.bindValue} binds it, in a column of {@code type}.
   * A number too large for its column, or with decimals, enters: the column is widened.
   */
  static boolean enters(Object v, String type) {
    if (v == null) return true;
    boolean nested = v instanceof List<?> || v instanceof Map<?, ?>;
    return switch (type) {
      case SchemaInferrer.BIGINT, SchemaInferrer.NUMERIC, SchemaInferrer.LEGACY_NUMERIC -> v instanceof Number;
      case "BOOLEAN" -> v instanceof Boolean;
      case "JSONB" -> nested;
      case "TIMESTAMPTZ", "DATE" -> !(nested || v instanceof String || v instanceof Number || v instanceof Boolean);
      default -> true;   // a text column takes any of them
    };
  }

  /** What a column of {@code type} takes; a text one takes any value too. */
  private static String takes(String type) {
    return switch (type) {
      case SchemaInferrer.BIGINT, SchemaInferrer.NUMERIC, SchemaInferrer.LEGACY_NUMERIC -> "numbers";
      case "BOOLEAN" -> "booleans";
      case "JSONB" -> "lists and objects";
      case "TIMESTAMPTZ", "DATE" -> "dates";
      default -> "texts";
    };
  }
}
