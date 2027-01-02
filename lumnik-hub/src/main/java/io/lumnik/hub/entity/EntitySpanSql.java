package io.lumnik.hub.entity;

import io.lumnik.hub.connector.mapping.writer.FileOrder;
import io.lumnik.hub.view.ClockOperand;
import io.lumnik.hub.view.ColumnKind;

import io.lumnik.hub.sql.JoinKeys;

import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * #2439: an Entity's spans — how long a stream of readings in another table spent in a condition while the row's
 * interval ran. The readings of a row are those whose {@code on} column equals the row's. Each holds from its {@code at}
 * until the next one, at most {@code at_most}, and never past what its stream is known to cover: the readings table's
 * « data as of » for the connection's tenant ({@code connector.table_as_of}, #2455) — never a minute no run attests.
 * The latest holds until that date; with no date, or no tenant on the connection, it holds nothing yet: a minute counts
 * once a later reading makes it sure. A reading delivered late, after its stream was dated past it, lowers what the one
 * before it held, by at most {@code at_most}. The interval runs from the row's {@code from} to its {@code to}, or
 * without one to what the latest reading holds.
 *
 * <p>The view shows, per span: the minutes a reading in {@code when} held within the interval, the
 * first and the last such reading, and the minutes no reading with a value covers: a gap, or a reading without a value,
 * is never in the condition. A row with no {@code from}, a {@code to} before it, no limit for {@code when}, or no
 * {@code to} and no reading holding past its {@code from} yet, shows none of them: unknown, never zero. Wrapped once per
 * span after the formulas and the durations, whose columns {@code when} may name; nothing reads a span's columns but
 * the view's readers.
 */
public final class EntitySpanSql {

  private EntitySpanSql() {
  }

  /** The SQL interval one unit of {@code at_most} is. */
  private static String unit(ChronoUnit unit) {
    return unit == ChronoUnit.MINUTES ? "1 minute" : unit == ChronoUnit.HOURS ? "1 hour" : "24 hours";
  }

  /**
   * Before any DDL: {@code at} is a timestamp of the readings, the column {@code when} compares is a number, and so is
   * the row's, and {@code from} and {@code to} are timestamps the row holds. A date is a day, not an instant: a span
   * counts minutes.
   */
  static void preflight(EntityManifest m, EntityViewCompiler.Sources sources) {
    m.spans().forEach((name, s) -> {
      String at = "spans." + name;
      requireInstant(sources.typeOf(s.readings(), s.at()), at + ".at: " + s.at(), "of " + s.readings());
      EntityManifest.Span.When when = s.condition();
      if (!EntityViewCompiler.isNumber(sources.typeOf(s.readings(), when.column())))
        throw new FormulaRefusedException(at + ".when: " + when.column() + " is a text column of " + s.readings()
            + " — a reading is compared as a number");
      if (when.rowColumn() != null && !m.formulaColumns().contains(when.rowColumn())
          && !m.durationColumns().contains(when.rowColumn())
          && !EntityViewCompiler.isNumber(EntityFormulaSql.typeOf(m, sources, when.rowColumn())))
        throw new FormulaRefusedException(at + ".when: " + when.rowColumn() + " is a text column of the row — a reading "
            + "is compared with a number");
      for (String column : s.to() == null ? List.of(s.from()) : List.of(s.from(), s.to()))
        requireInstant(EntityViewCompiler.rowColumnType(m, sources, column), at + ": " + column, "of the row");
    });
  }

  private static void requireInstant(String type, String what, String of) {
    if ("date".equals(type))
      throw new FormulaRefusedException(what + " is a date, not an instant " + of + " — a span counts minutes between two "
          + "timestamps");
    if (type == null || !ColumnKind.ofType(type).temporal())
      throw new FormulaRefusedException(what + " is not a timestamp " + of);
  }

  /** {@code body} with each span's four columns after its own. */
  static String wrap(EntityManifest m, String body, EntityViewCompiler.Sources sources) {
    int k = 0;
    for (var e : m.spans().entrySet()) body = layer(m, body, sources, e.getKey(), e.getValue(), "sp" + k++);
    return body;
  }

  private static String layer(EntityManifest m, String body, EntityViewCompiler.Sources sources, String name,
                              EntityManifest.Span s, String alias) {
    String zone = m.sqlZone();
    String rel = EntityViewCompiler.SCHEMA + "." + quoteIdent(s.readings());
    String at = instant(quoteIdent(s.at()), sources.typeOf(s.readings(), s.at()), zone);
    String from = instant("f." + quoteIdent(s.from()), EntityViewCompiler.rowColumnType(m, sources, s.from()), zone);
    String to = s.to() == null ? "NULL::timestamptz"
        : instant("f." + quoteIdent(s.to()), EntityViewCompiler.rowColumnType(m, sources, s.to()), zone);
    String end = "coalesce(" + to + ", 'infinity'::timestamptz)";
    ClockOperand most = ClockOperand.ago(s.atMost());
    String atMost = "(" + most.amount().toPlainString() + " * interval '" + unit(most.unit()) + "')";
    String key = keyed(m, sources, s) + EntityViewCompiler.ownRows(s.readings(), sources, " AND ", "");
    EntityManifest.Span.When w = s.condition();
    String hit = quoteIdent(w.column()) + " " + w.op() + " "
        + (w.rowColumn() != null ? "f." + quoteIdent(w.rowColumn()) : w.number());

    // the readings that may cover the interval: from at_most before it, to the first one at or after its end — which
    // ends the one before it — each with the next one
    String readings = "SELECT " + at + " AS at, (" + hit + ") AS hit, lead(" + at + ") OVER (ORDER BY " + at
        + ", " + FileOrder.lastLast(sources.files().contains(s.readings())) + ") AS nxt FROM " + rel + " WHERE " + key + " AND " + at + " >= " + from + " - " + atMost + " AND " + at
        + " <= coalesce((SELECT min(" + at + ") FROM " + rel + " WHERE " + key + " AND " + at + " >= " + to
        + "), 'infinity'::timestamptz)";
    // until when each holds: the next one, at most at_most, and never past what its stream attests (#2455); the
    // latest until that date, nothing without one. A reading newer than the date holds nothing: it ends before it
    // starts. The date is read once (d), and without one bounds nothing
    String held = "SELECT at, hit, asof, least(coalesce(nxt, asof, at), coalesce(asof, 'infinity'::timestamptz), at + "
        + atMost + ") AS upto FROM (" + readings + ") r CROSS JOIN (SELECT " + attested(rel) + " AS asof) d";
    // what each covers of the interval, in seconds
    String covered = "SELECT at, hit, asof, upto, extract(epoch FROM least(upto, " + end + ") - greatest(at, " + from
        + ")) AS s FROM (" + held + ") h";
    // how far the readings are observed: the latest reading, or what it holds — never past the date
    // (least ignores a null: without a date, or without a reading, it is what the readings say, null for none)
    String seen = "CASE WHEN max(asof) IS NULL THEN greatest(max(at), max(upto)) "
        + "ELSE least(greatest(max(at), max(upto)), max(asof)) END";
    String minutes = "trim_scale(round(coalesce(sum(s) FILTER (WHERE hit AND s > 0), 0) / 60, 2))";
    // no end without a to nor a reading: unknown, not none
    String gap = "CASE WHEN coalesce(" + to + ", " + seen + ") IS NULL THEN NULL ELSE trim_scale(round(greatest(extract(epoch "
        + "FROM coalesce(" + to + ", " + seen + ") - " + from + ") - coalesce(sum(s) FILTER (WHERE hit IS NOT NULL AND s > 0), 0), 0) / 60, "
        + "2)) END";
    // no start, an end before it, no limit to compare a reading with, or an open interval no reading has seen yet — the
    // readings, and what the latest holds, end before its start (#2450 review): no span, never a zero nor a gap
    String none = from + " IS NULL OR " + to + " < " + from
        + (w.rowColumn() == null ? "" : " OR f." + quoteIdent(w.rowColumn()) + " IS NULL")
        + " OR (" + to + " IS NULL AND NOT coalesce(" + seen + " > " + from + ", false))";
    return "SELECT f.*, " + alias + ".* FROM (" + body + ") f\nLEFT JOIN LATERAL (SELECT "
        + "CASE WHEN " + none + " THEN NULL ELSE " + minutes + " END AS " + quoteIdent(name + "_minutes") + ", "
        + "CASE WHEN " + none + " THEN NULL ELSE min(at) FILTER (WHERE hit AND s > 0) END AS " + quoteIdent(name + "_from") + ", "
        + "CASE WHEN " + none + " THEN NULL ELSE max(at) FILTER (WHERE hit AND s > 0) END AS " + quoteIdent(name + "_to") + ", "
        + "CASE WHEN " + none + " THEN NULL ELSE " + gap + " END AS " + quoteIdent(name + "_gap_minutes")
        + " FROM (" + covered + ") c) " + alias + " ON true";   // the latest reading, covering nothing, ends the interval
  }

  /**
   * The readings of the row: the readings' {@code on} column equal to the row's. Two texts or two numbers are compared as
   * they are, the readings' column bare, so the index the hub keeps on it ({@link #indexKeys}) serves each row's read;
   * any other pair as a join meets its key (#1329), which no index serves.
   */
  private static String keyed(EntityManifest m, EntityViewCompiler.Sources sources, EntityManifest.Span s) {
    String bare = bareKey(m, sources, s);
    if (bare != null) return bare + " = f." + quoteIdent(s.rowColumn());
    EntityManifest.Join j = new EntityManifest.Join(s.readings(), s.rowColumn(), s.readingColumn(), Map.of());
    return EntityViewCompiler.lookupToKey(m, sources, j) + " = " + JoinKeys.compared("f." + quoteIdent(s.rowColumn()),
        EntityViewCompiler.fusedType(m, sources, s.rowColumn()), sources.typeOf(s.readings(), s.readingColumn()),
        m.sqlZone());
  }

  /** The readings' {@code on} column as it compares with the row's, bare; null when the two are not both texts or numbers. */
  private static String bareKey(EntityManifest m, EntityViewCompiler.Sources sources, EntityManifest.Span s) {
    String reading = sources.typeOf(s.readings(), s.readingColumn());
    String row = EntityViewCompiler.fusedType(m, sources, s.rowColumn());
    if (reading == null && row == null) return quoteIdent(s.readingColumn()) + "::text";   // the view holds the row's as text
    if (EntityViewCompiler.isNumber(reading) && EntityViewCompiler.isNumber(row)) return quoteIdent(s.readingColumn());
    return null;
  }

  /**
   * The index that serves a span's read of its readings, under row-level security: the tenant, the {@code on} column,
   * then {@code at} — each bare, so every comparison is one PostgreSQL lets an index serve. Empty when the key is not.
   */
  public static List<String> indexKeys(EntityManifest m, EntityViewCompiler.Sources sources, EntityManifest.Span s) {
    String bare = bareKey(m, sources, s);
    return bare == null ? List.of() : List.of("tenant_id", bare, quoteIdent(s.at()));
  }

  /**
   * The « data as of » of the readings table {@code rel} for the connection's tenant (V147), once per read: none when
   * the connection names no tenant — a background read, or the cross-tenant sentinel, which the function refuses —
   * and then the latest reading holds nothing, as before #2455. The relation is a constant: the view depends on it.
   */
  private static String attested(String rel) {
    return "(SELECT CASE WHEN pg_catalog.current_setting('app.current_tenant', true) ~ '^[1-9][0-9]*$' THEN "
        + "connector.table_as_of(" + quoteLiteral(rel) + "::regclass) END)";
  }

  /** A naive timestamp (read as UTC) as an instant; an instant as it is. */
  private static String instant(String column, String type, String zone) {
    return "timestamp".equals(type) ? "(" + column + " AT TIME ZONE 'UTC')" : column;
  }
}
