package io.lumnik.hub.entity;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #846: canonicalColumns() means "everything the view exposes", joined columns included. A new
 * caller must be looked at on purpose — this list is that look. The compiler must NOT be on it: it
 * asks fusedColumns().
 */
class CanonicalColumnsConsumersInventoryTest {

  /**
   * The consumers reviewed in #846 that see joined columns on purpose. #2399: {@code EntityFormulaSql} asks it for the
   * type of a column the row holds, a looked-up one included ({@code EntityViewCompiler.rowColumnType}). #2523:
   * {@code ReadUnits} asks it for the columns holding a row's readings, a looked-up one included: a reading of the row it
   * was looked up from.
   */
  private static final Set<String> REVIEWED = Set.of(
      "ask/EntitySchemaBuilder.java", "entity/EntityFormulaSql.java", "entity/EntityManifest.java",
      "entity/EntityManifestParser.java",
      "entity/EntityReadResource.java", "export/EntitySnapshotDownloadResource.java",
      "export/EntitySnapshotStreamer.java", "export/ExportDefinitionCheck.java",
      "export/ExportManifestParser.java", "metric/MetricViewCompiler.java", "search/SearchIndexDefinitionCheck.java",
      "unit/ReadUnits.java");

  /**
   * #2288: what shows a metric's joined values as they stand, generation unsaid. Anything else reads canonicalColumns().
   * #2523: {@code ReadUnits} orders the units of the values a read shows, a joined metric's in its newest citation's —
   * the generation the read shows.
   */
  private static final Set<String> SHOWS_METRIC_VALUES = Set.of(
      "entity/EntityManifest.java", "entity/EntityManifestParser.java", "entity/EntityReadResource.java",
      "unit/ReadUnits.java");

  /** #2288: what writes a metric's joined values in a file, and records the result it read with the run. */
  private static final Set<String> RECORDS_THE_RESULT = Set.of(
      "export/EntitySnapshotStreamer.java", "export/ExportDefinitionCheck.java");

  /**
   * What judges the names of the view's columns and reads no value: #2330, a duration named like one of them, a formula's
   * or a joined metric's included; #2893, a name PostgreSQL would cut.
   */
  private static final Set<String> NAMES_THE_VIEW = Set.of("entity/EntityApplyResource.java", "metric/MetricValidator.java");

  private static final Path ROOT =
      Path.of(System.getProperty("basedir", ".")).toAbsolutePath().resolve("src/main/java/io/lumnik/hub");

  @Test
  void every_caller_of_canonicalColumns_has_been_reviewed_for_joined_columns() throws Exception {
    Set<String> found = new TreeSet<>();
    try (Stream<Path> walk = Files.walk(ROOT)) {
      for (Path p : (Iterable<Path>) walk.filter(f -> f.toString().endsWith(".java"))::iterator)
        if (Files.readString(p).contains("canonicalColumns()")) found.add(ROOT.relativize(p).toString());
    }
    assertThat(found).isSubsetOf(REVIEWED);
  }

  @Test
  void every_caller_of_viewColumns_shows_a_value_or_records_the_result_it_wrote() throws Exception {
    Set<String> found = new TreeSet<>();
    try (Stream<Path> walk = Files.walk(ROOT)) {
      for (Path p : (Iterable<Path>) walk.filter(f -> f.toString().endsWith(".java"))::iterator)
        if (Files.readString(p).contains("viewColumns()")) found.add(ROOT.relativize(p).toString());
    }
    Set<String> reviewed = new TreeSet<>(SHOWS_METRIC_VALUES);
    reviewed.addAll(RECORDS_THE_RESULT);
    reviewed.addAll(NAMES_THE_VIEW);
    assertThat(found).isSubsetOf(reviewed);
  }

  @Test
  void the_compiler_asks_for_the_fused_columns_only() throws Exception {
    assertThat(Files.readString(ROOT.resolve("entity/EntityViewCompiler.java")))
        .doesNotContain("canonicalColumns()");
  }
}
