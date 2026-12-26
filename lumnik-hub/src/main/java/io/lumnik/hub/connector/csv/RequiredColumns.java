package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.mapping.SourceColumns;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The columns a file must bring (#2721): those the mapping reads and those an Entity maps from the connector's table.
 * A file whose header lacks one is refused before any of its rows is written. Loaded, the column would be empty from
 * that day on, and every figure over it wrong with nothing to say so. A column the manifest lists in
 * {@code parser.optional_columns} is never required.
 */
final class RequiredColumns {

  /** Nothing required: a one-shot load, a file without a header line. */
  static final RequiredColumns NONE = new RequiredColumns(null, Set.of(), Set.of());

  private final SourceColumns mapping;
  private final Set<String> entities;
  private final Set<String> optional;

  /** @param entities the columns of the connector's table its tenant's Entities read, as the table names them */
  RequiredColumns(SourceColumns mapping, Set<String> entities, Set<String> optional) {
    this.mapping = mapping;
    this.entities = entities;
    this.optional = optional;
  }

  /** Refuses {@code file} when its header lacks a required column, naming each and who reads it. */
  void check(String file, List<String> header) {
    if (mapping == null) return;
    List<String> missing = new ArrayList<>();
    for (String column : mapping.read()) {
      if (lacks(header, column)) missing.add("no column '" + column + "', which the mapping reads");
    }
    for (List<String> candidates : mapping.anyOf()) {
      if (candidates.stream().allMatch(c -> lacks(header, c))) {
        missing.add("none of the columns " + candidates.stream().map(c -> "'" + c + "'").collect(Collectors.joining(", "))
            + ", one of which the mapping reads");
      }
    }
    if (!mapping.opaque()) {   // after a script, a column missing here may be one it adds
      for (String column : entities) {
        if (mapping.fromSource(column) && !mapping.read().contains(column) && lacks(header, column)) {
          missing.add("no column '" + column + "', which an Entity reads");
        }
      }
    }
    if (missing.isEmpty()) return;
    throw new CsvHeaderRefusedException(file, "its header row has " + String.join("; ", missing) + " — no row of the "
        + "file was loaded. Put the column back in the file, or, if the file may come without it, name it in "
        + "parser.optional_columns", null);
  }

  private boolean lacks(List<String> header, String column) {
    return !header.contains(column) && !optional.contains(column);
  }
}
