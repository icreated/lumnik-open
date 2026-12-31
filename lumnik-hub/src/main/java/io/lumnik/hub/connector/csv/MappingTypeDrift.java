package io.lumnik.hub.connector.csv;

import io.lumnik.hub.validator.ValidationError;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * A mapping that types a column the table already holds as another type (#1882). A table keeps the types it was
 * created with: a {@code parse-date} added once the column landed as text makes the next run write instants into it as
 * text, and an entity over the column stays text. The hub does not retype a table in place — {@code t_*} tables are
 * shared between tenants — so the apply says it, and says the gesture.
 */
public final class MappingTypeDrift {

  private MappingTypeDrift() {}

  private static final Set<String> NUMBERS = Set.of("int2", "int4", "int8", "numeric", "float4", "float8");

  /** The hooks that type a column, with the types (PostgreSQL's {@code udt_name}) the column may hold for them. */
  private static final Map<String, Set<String>> TYPED_BY = Map.of(
      "parse-date", Set.of("date", "timestamptz", "timestamp"),
      "parse-number", NUMBERS,
      "parse-coordinates", NUMBERS,
      "parse-quantity", NUMBERS,
      "parse-boolean", Set.of("bool"));

  /**
   * The parameters that name the columns a hook types: {@code column}, unless the hook types a pair (#1966) or writes
   * its number into another column (#2520: its unit is text).
   */
  private static final Map<String, List<String>> COLUMN_KEYS = Map.of("parse-coordinates", List.of("lat", "lon"),
      "parse-quantity", List.of("value"));
  private static final List<String> ONE_COLUMN = List.of("column");

  /**
   * One warning per column a typing hook of {@code after} names and that {@code held} (column → {@code udt_name}, what
   * the table has) holds as another type; a column typed by two hooks is told twice. A column the table does not hold yet is
   * not drift: its first write creates it typed. And the other way round (#2859), one per column {@code before} typed, that
   * the table holds so, and that {@code after} types no more: the file's text does not enter it, and every run fails.
   *
   * @param retype what to do about it ({@code TableAnew.retype})
   */
  public static List<ValidationError> warnings(String table, Map<String, Object> before, Map<String, Object> after,
                                               Map<String, String> held, String retype) {
    List<ValidationError> out = new ArrayList<>();
    Set<String> said = new HashSet<>();
    typed(after, (name, column) -> {
      said.add(column);
      String type = held.get(column);
      if (type == null || TYPED_BY.get(name).contains(type)) return;
      out.add(warning("column \"" + column + "\" is " + type + " in " + table + ", and `" + name + "` types it: a table keeps"
          + " the types it was created with, so the next run writes the values into a " + type + " column", retype));
    });
    typed(before, (name, column) -> {
      String type = held.get(column);
      if (type == null || !TYPED_BY.get(name).contains(type) || !said.add(column)) return;
      out.add(warning("column \"" + column + "\" is " + type + " in " + table + ", and `" + name + "` types it no more: a table"
          + " keeps the types it was created with, so a run that writes the file's text into it fails", retype));
    });
    return out;
  }

  private static ValidationError warning(String message, String retype) {
    return new ValidationError("spec.mapping.cell", ValidationError.Severity.WARNING, message, List.of(retype));
  }

  /** Each typing hook of the mapping, by its name, with each column it types. */
  private static void typed(Map<String, Object> mapping, BiConsumer<String, String> column) {
    if (mapping == null || !(mapping.get("cell") instanceof List<?> cell)) return;
    for (Object entry : cell) {
      if (!(entry instanceof Map<?, ?> hook)) continue;
      hook.forEach((name, params) -> {
        if (!TYPED_BY.containsKey(String.valueOf(name)) || !(params instanceof Map<?, ?> p)) return;
        for (String key : COLUMN_KEYS.getOrDefault(String.valueOf(name), ONE_COLUMN)) {
          if (p.get(key) != null) column.accept(String.valueOf(name), String.valueOf(p.get(key)));
        }
      });
    }
  }
}
