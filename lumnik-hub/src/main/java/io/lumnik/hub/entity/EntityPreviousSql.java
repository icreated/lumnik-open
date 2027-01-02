package io.lumnik.hub.entity;

import io.lumnik.hub.connector.mapping.writer.FileOrder;
import io.lumnik.hub.view.ClockOperand;
import io.lumnik.hub.view.ColumnKind;

import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * #2436: a source's reading a window before its latest. A source with {@code latest_by} and {@code previous} keeps, per
 * match key, its latest row (#2410); beside it, the view shows the row of the greatest {@code latest_by} at or before
 * that latest minus the window — each column the source maps as {@code <column>_before}, aligned as the view aligns the
 * column. The window is written ({@code 10m}) or read from the row ({@code {window_minutes}m}): a row with no window, a
 * window of zero or less or past a century, or no reading that old, shows none — unknown, never zero. The body is wrapped once per such
 * source, after the metric joins (a window may be a metric's value) and before the formulas (which read the change).
 */
final class EntityPreviousSql {

  private EntityPreviousSql() {
  }

  /** Whether {@code m} keeps a reading before the latest on any source: its view then has this layer. */
  static boolean any(EntityManifest m) {
    return m.sources().stream().anyMatch(s -> s.previous() != null);
  }

  /**
   * Before any DDL: each window counts back from a time — a {@code latest_by} that is a date or a timestamp — and a
   * window read from a column reads a number.
   */
  static void preflight(EntityManifest m, EntityViewCompiler.Sources sources) {
    for (EntityManifest.Source s : m.sources()) {
      if (s.previous() == null) continue;
      String at = "source '" + s.table() + "' keeps the reading '" + s.previous() + "' before its latest";
      String byType = sources.typeOf(s.table(), s.latestBy());
      if (byType != null && !ColumnKind.ofType(byType).temporal())
        throw new PreviousReadingRefusedException(at + " by '" + s.latestBy() + "', a number: a duration counts back "
            + "from a date or a timestamp");
      String column = ClockOperand.ago(s.previous()).column();
      if (column != null && !EntityViewCompiler.isNumber(EntityFormulaSql.typeOf(m, sources, column)))
        throw new PreviousReadingRefusedException(at + ": " + column + " is a text column — name a number column");
    }
  }

  /** {@code body} with each previous reading after its columns. */
  static String wrap(EntityManifest m, String body, EntityViewCompiler.Sources sources) {
    int k = 0;
    for (EntityManifest.Source s : m.sources()) {
      if (s.previous() == null) continue;
      body = layer(m, body, sources, s, "pv" + k++);
    }
    return body;
  }

  private static String layer(EntityManifest m, String body, EntityViewCompiler.Sources sources,
                              EntityManifest.Source s, String alias) {
    Map<String, String> before = s.previousColumns(m.match());
    StringBuilder sql = new StringBuilder("SELECT f.*");
    before.values().forEach(b -> sql.append(", ").append(alias).append('.').append(quoteIdent(b)));
    String columns = before.entrySet().stream().map(e -> {
      EntityViewCompiler.Aligned a = EntityViewCompiler.aligned(m, sources, s, e.getKey());
      return (a.type() == null ? a.expression() + "::text" : a.expression()) + " AS " + quoteIdent(e.getValue());
    }).collect(Collectors.joining(", "));
    return sql.append("\nFROM (").append(body).append(") f").append(reading(m, sources, s, columns, "", alias)).toString();
  }

  /**
   * #2720: beside each row {@code f} of the view, whether source {@code s}'s reading before has a value in a unit that
   * converts into none, per column of {@code before} (a column to its {@code _before}), under that name; read only where
   * the view has no value for one of them.
   */
  static String unread(EntityManifest m, EntityViewCompiler.Sources sources, EntityManifest.Source s,
                       Map<String, String> before, String alias) {
    return reading(m, sources, s, before.entrySet().stream().map(e -> SourceUnits.unconvertible(sources.vocabulary(), m, s,
        e.getKey(), "") + " IS NOT NULL AS " + quoteIdent(e.getValue())).collect(Collectors.joining(", ")), before.values().stream()
        .map(b -> "f." + quoteIdent(b) + " IS NULL").collect(Collectors.joining(" OR ", " AND (", ")")), alias);
  }

  /** {@code columns} of the row of {@code s} that is row {@code f}'s reading before, {@code only} there, joined as {@code alias}. */
  private static String reading(EntityManifest m, EntityViewCompiler.Sources sources, EntityManifest.Source s,
                                String columns, String only, String alias) {
    String rel = EntityViewCompiler.SCHEMA + "." + quoteIdent(s.table());
    String by = quoteIdent(s.latestBy());
    String key = sameKey(m, sources, s) + EntityViewCompiler.ownRows(s.table(), sources, " AND ", "");
    String window = window(ClockOperand.ago(s.previous()));
    String span = span(ClockOperand.ago(s.previous()), window);
    // unqualified, a physical column is the innermost relation's: the row read, then the latest of its key
    return "\nLEFT JOIN LATERAL (SELECT " + columns + " FROM " + rel + " WHERE " + key + " AND " + by + " <= (SELECT max("
        + by + ") FROM " + rel + " WHERE " + key + ") - " + span + only + " ORDER BY " + by + " DESC NULLS LAST, "
        + FileOrder.lastFirst(sources.files().contains(s.table()), "") + " LIMIT 1) "
        + alias + " ON true";
  }

  /** The source's match key, as the view groups it — text when the sources type it each their own way — equal to the row's. */
  private static String sameKey(EntityManifest m, EntityViewCompiler.Sources sources, EntityManifest.Source s) {
    List<String> key = EntityViewCompiler.groupedKey(m, sources, s);
    return IntStream.range(0, key.size()).mapToObj(i -> key.get(i) + " = f." + quoteIdent(m.match().get(i)))
        .collect(Collectors.joining(" AND "));
  }

  /** The longest window counted, in each unit: a century. Past it, or at zero or less, the reading before is unknown. */
  static final Map<ChronoUnit, Long> MAX_UNITS =
      Map.of(ChronoUnit.MINUTES, 52_596_000L, ChronoUnit.HOURS, 876_600L, ChronoUnit.DAYS, 36_525L);

  /**
   * The window as an interval — a day of 24 hours, as a clock line counts it, never the session zone's calendar day —
   * or null when it cannot be counted: no window, zero or less, NaN, past a century. A CASE, so the database never
   * computes an instant out of its range.
   */
  private static String span(ClockOperand w, String window) {
    String one = w.unit() == ChronoUnit.MINUTES ? "1 minute" : w.unit() == ChronoUnit.HOURS ? "1 hour" : "24 hours";
    return "(CASE WHEN " + window + " > 0 AND " + window + " <= " + MAX_UNITS.get(w.unit()) + " THEN " + window
        + "::float8 * interval '" + one + "' END)";
  }

  /** The window's number of units: written, or the row's column. */
  private static String window(ClockOperand w) {
    return w.column() == null ? w.amount().toPlainString() : "f." + quoteIdent(w.column());
  }

}
