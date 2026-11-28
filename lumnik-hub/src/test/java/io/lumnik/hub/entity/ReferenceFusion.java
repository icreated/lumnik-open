package io.lumnik.hub.entity;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Today's fusion rule before #2159, kept as the oracle of {@link EntityFusionDifferentialIT} and
 * {@link EntityFusionRankIT}: a verbatim copy of the old {@code Fusion} record — its ordered-aggregate rendering and
 * the factory that built it — so the oracle depends on nothing the rewrite touched. Never edit it: it is what the new
 * rule must equal, row for row.
 */
record ReferenceFusion(String type, List<Integer> timeSources, Integer preferred, boolean compared, String zone) {

  /** The old {@code EntityViewCompiler.fusion}, verbatim but for reading a source's column through its public twin. */
  static ReferenceFusion of(EntityManifest m, EntityViewCompiler.Sources sources, String canon) {
    String type = EntityViewCompiler.fusedType(m, sources, canon);
    EntityManifest.ColumnMeta meta = m.columns().get(canon);
    Integer preferred = meta == null || meta.prefer() == null ? null
        : m.sources().stream().map(EntityManifest.Source::table).toList().indexOf(meta.prefer());
    boolean compared = meta == null || meta.conflicts() == null || meta.conflicts();
    if (!"timestamptz".equals(type)) return new ReferenceFusion(type, null, preferred, compared, m.sqlZone());
    List<Integer> times = new ArrayList<>();
    boolean anyDay = false;
    for (int i = 0; i < m.sources().size(); i++) {
      EntityManifest.Source s = m.sources().get(i);
      String phys = EntityViewCompiler.sourceColumn(m, s, canon);
      if (phys == null) continue;
      if ("date".equals(sources.typeOf(s.table(), phys))) anyDay = true;
      else times.add(i);
    }
    return new ReferenceFusion(type, anyDay ? List.copyOf(times) : null, preferred, compared, m.sqlZone());
  }

  /** The old rule over the same fields as a new {@code Fusion}: the rank IT compares orders, not factories. */
  static ReferenceFusion of(EntityViewCompiler.Fusion f) {
    return new ReferenceFusion(f.type(), f.timeSources(), f.preferred(), f.compared(), f.zone());
  }

  String representative(String c) {
    String col = quoteIdent(c);
    return "(array_agg(" + col + " ORDER BY " + order() + col + ") FILTER (WHERE " + col
        + " IS NOT NULL))[1]";
  }

  String ledger(String c) {
    if (!compared) return "NULL::jsonb";   // #1449, stripped from _conflicts
    String col = quoteIdent(c);
    String value = type != null ? col + "::text" : col;
    String disagree = timeSources == null ? "count(DISTINCT " + col + ") > 1"
        : "count(DISTINCT " + col + ") FILTER (WHERE _ord IN (" + ordinals() + ")) > 1"
            + " OR count(DISTINCT (" + col + " AT TIME ZONE " + quoteLiteral(zone) + ")::date) > 1";
    return "CASE WHEN " + disagree + " THEN jsonb_agg(jsonb_build_object('src', _src, 'value', "
        + value + ") ORDER BY " + order() + col + ") FILTER (WHERE " + col + " IS NOT NULL) END";
  }

  String order() {
    return (timeSources == null ? "" : "_ord NOT IN (" + ordinals() + "), ")
        + (preferred == null ? "" : "_ord <> " + preferred + ", ") + "_ord, ";
  }

  private String ordinals() {
    return timeSources.stream().map(String::valueOf).collect(Collectors.joining(", "));
  }
}
