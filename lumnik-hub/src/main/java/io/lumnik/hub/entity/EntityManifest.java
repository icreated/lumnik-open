package io.lumnik.hub.entity;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import io.lumnik.common.text.Text;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricExpr;
import io.lumnik.hub.metric.MetricExprParser;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A v1 canonical entity fused from one or more sources.
 *
 * @param match      canonical column(s) of the single v1 match rule (composite if &gt;1). Mutually
 *                   exclusive with {@code resolution} — a manifest declares one or the other.
 * @param sources    ordered list of sources; the order is the deterministic merge tiebreak (_ord).
 * @param resolution the #613 cascade policy (null when the manifest uses {@code match} instead).
 * @param joins      the #846 relational lookups: they enrich the fused rows and never fuse or add one.
 * @param zone       the business's time zone (#1881), where a date meets a time: a date is its midnight there, a time
 *                   falls on the day it has there. Null: UTC, as every entity applied before it.
 * @param points     the #1974 points: two canonical columns read as one WGS84 point, which the chat may measure.
 * @param formulas   the #2300 formulas: columns computed from the others of the row, in declared order.
 */
public record EntityManifest(String kind, String name, String label,
    List<String> match, List<Source> sources, List<String> scopes,
    String description, Map<String, ColumnMeta> columns, Resolution resolution,
    List<Join> joins, String zone, List<Point> points, List<MetricJoin> metricJoins,
    @JsonDeserialize(as = LinkedHashMap.class) Map<String, Formula> formulas) {

  /**
   * Null-safe collections (a manifest with no scopes is simply not discoverable; no columns = no extra grounding).
   * {@code metricJoins} (#2288) are the {@code joins[]} entries that name a {@code metric}, filed apart by the parser:
   * {@code joins} keeps the table lookups only, which every reader of it expects.
   */
  public EntityManifest {
    scopes = scopes == null ? List.of() : scopes;
    columns = columns == null ? Map.of() : columns;
    joins = joins == null ? List.of() : joins;
    points = points == null ? List.of() : points;
    metricJoins = metricJoins == null ? List.of() : metricJoins;
    formulas = formulas == null ? new LinkedHashMap<>() : formulas;
  }

  /** The pre-#2300 shape: no formulas. */
  public EntityManifest(String kind, String name, String label,
      List<String> match, List<Source> sources, List<String> scopes,
      String description, Map<String, ColumnMeta> columns, Resolution resolution,
      List<Join> joins, String zone, List<Point> points, List<MetricJoin> metricJoins) {
    this(kind, name, label, match, sources, scopes, description, columns, resolution, joins, zone, points, metricJoins,
        null);
  }

  /** The pre-#2288 shape: no metric joins. */
  public EntityManifest(String kind, String name, String label,
      List<String> match, List<Source> sources, List<String> scopes,
      String description, Map<String, ColumnMeta> columns, Resolution resolution,
      List<Join> joins, String zone, List<Point> points) {
    this(kind, name, label, match, sources, scopes, description, columns, resolution, joins, zone, points, List.of());
  }

  /** The pre-#1974 shape: no points. */
  public EntityManifest(String kind, String name, String label,
      List<String> match, List<Source> sources, List<String> scopes,
      String description, Map<String, ColumnMeta> columns, Resolution resolution,
      List<Join> joins, String zone) {
    this(kind, name, label, match, sources, scopes, description, columns, resolution, joins, zone, List.of());
  }

  /**
   * A formula (#2300): a column computed from the others of the row, in the grammar of a metric's {@code formula}
   * measure. A reference names a column of the Entity (a {@code MeasureRef} to the parser, which knows no other kind).
   */
  public record Formula(String formula, String unit) {
    public MetricExpr expr() {
      return MetricExprParser.parse(formula, true);
    }

    /** The columns it reads, in order of appearance, each once. */
    public List<String> operands() {
      return MetricValidator.measureRefs(expr());
    }
  }

  /** A point (#1974): its name, then the canonical columns of its latitude and its longitude, in that order. */
  public record Point(String name, String lat, String lon) {}

  /** The pre-#1881 shape: no zone, so UTC. */
  public EntityManifest(String kind, String name, String label,
      List<String> match, List<Source> sources, List<String> scopes,
      String description, Map<String, ColumnMeta> columns, Resolution resolution,
      List<Join> joins) {
    this(kind, name, label, match, sources, scopes, description, columns, resolution, joins, null);
  }

  /** The zone the SQL names: the declared one, stripped, UTC when there is none. */
  public String sqlZone() {
    return sqlZone(zone);
  }

  /** {@link #sqlZone()}'s rule for any declared zone: a null or blank one is UTC, a padded one is stripped. */
  public static String sqlZone(String zone) {
    return Text.blank(zone) ? "UTC" : zone.strip();
  }

  /** The pre-#846 shape: no joins. Keeps every existing call site valid. */
  public EntityManifest(String kind, String name, String label,
      List<String> match, List<Source> sources, List<String> scopes,
      String description, Map<String, ColumnMeta> columns, Resolution resolution) {
    this(kind, name, label, match, sources, scopes, description, columns, resolution, List.of());
  }

  /** Convenience for Java callers/tests that don't set scopes/grounding/resolution. */
  public EntityManifest(String kind, String name, List<String> match, List<Source> sources) {
    this(kind, name, null, match, sources, List.of(), null, Map.of(), null, List.of());
  }

  /** One source: a connector dynamic table + its sourceColumn -&gt; canonicalColumn map (ordered). */
  public record Source(String table,
      @JsonDeserialize(as = LinkedHashMap.class) Map<String, String> map) {
    /** The table as an event or a card names it: schema-qualified ({@code connector.t_orders}). */
    public String fqn() {
      return EntityViewCompiler.SCHEMA + "." + table;
    }
  }

  /**
   * One relational lookup (#846): enriches the fused rows from {@code table} without fusing
   * anything. {@code from} is a CANONICAL column of the fused entity; {@code to} a PHYSICAL column
   * of the lookup; {@code map} is {@code lookup column: canonical column}, as for a source.
   */
  public record Join(String table, String from, String to,
      @JsonDeserialize(as = LinkedHashMap.class) Map<String, String> map) {}

  /**
   * A materialised metric joined to the Entity (#2288): {@code on} is {@code metric by column: canonical column} over the
   * metric's whole non-temporal {@code by}; {@code map} is {@code metric measure: canonical column}. The Entity's view
   * reads the tenant's current generation and its point for the row's key, and carries {@link #metadataColumns}.
   */
  public record MetricJoin(String metric,
      @JsonDeserialize(as = LinkedHashMap.class) Map<String, String> on,
      @JsonDeserialize(as = LinkedHashMap.class) Map<String, String> map) {

    /** Each reserved column's suffix, in order, and the {@code core.metric_generation} column it is read from. */
    static final Map<String, String> METADATA = orderedMetadata();

    private static Map<String, String> orderedMetadata() {
      Map<String, String> m = new LinkedHashMap<>();
      m.put("generation", "id");
      m.put("definition_version", "definition_version");
      m.put("as_of", "as_of");
      m.put("computed_at", "computed_at");
      return Collections.unmodifiableMap(m);
    }

    /** The reserved columns a metric join adds beside its values: what was read, from which generation. */
    public static List<String> metadataColumns(String metric) {
      return METADATA.keySet().stream().map(suffix -> "_" + metric + "_" + suffix).toList();
    }

    /** The hidden column carrying the generation's windows, present when the join maps a period's column (#2304). */
    public static String windowsColumn(String metric) {
      return "_" + metric + "_windows";
    }

    /** The three that say which result a row read: its generation, definition version and {@code as_of}, in order. */
    public static List<String> resultColumns(String metric) {
      return metadataColumns(metric).subList(0, 3);
    }

    /** The measure {@code map} puts on a canonical column; null for a column it does not map. */
    String measureOf(String column) {
      return map.entrySet().stream().filter(e -> e.getValue().equals(column)).map(Map.Entry::getKey).findFirst()
          .orElse(null);
    }
  }

  /**
   * Per-canonical-column grounding. A {@code label} is the human display name a surface (kind:View,
   * the SchemaCard) shows instead of the raw canonical name; it flows to {@code SchemaCard.Column.label}
   * (null/blank falls back to the canonical name). The rest feeds the SQL-generation prompt so the model
   * stops guessing: a business {@code description}, an {@code example} value, and the allowed {@code values}
   * domain (enforced by the DomainGuard — a filter on a value not in this set is refused). {@code prefer} names
   * the source table that goes first for this column's value (#1379): each system is the reference for its own
   * fields; the other sources keep the declared order, and the {@code _conflicts} ledger keeps the same
   * entries, the preferred source's first. {@code conflicts: false} (#1449) says the column's sources progress rather
   * than disagree — a stage each flow stamps — so its value follows the same order and it is never compared: no
   * {@code _conflicts} entry, no disputed row. Null means compared.
   */
  public record ColumnMeta(String label, String description, String example, List<String> values, String prefer,
                           Boolean conflicts) {
    public ColumnMeta {
      values = values == null ? List.of() : values;
    }
  }

  /**
   * The #613 resolution policy: which column identifies a row of each source, and the ordered
   * cascade that resolves a source row to a canonical entity. See design doc §4.
   *
   * @param identity source table -&gt; its canonical identity column (v1: one column per source).
   * @param cascade  ordered rules; the cascade stops only on an unambiguous accepted decision.
   */
  public record Resolution(Map<String, String> identity, List<CascadeRule> cascade) {

    /**
     * The physical column of {@code s} carrying this resolution's declared identity for its
     * table — the canonical column {@link #identity} names, resolved through {@code s}'s own
     * {@code map()} to the physical column that produces it. Shared by {@code EntityViewCompiler}
     * (the live view's join) and {@code EntityResolutionPass} (the post-run pass), so "which
     * physical column identifies a row of this source" is expressed once, not independently
     * retyped in each consumer.
     */
    public String physicalIdentityColumn(Source s) {
      String identityCanon = identity.get(s.table());
      if (Text.blank(identityCanon))
        throw new IllegalStateException("source '" + s.table()
            + "' has no resolution.identity column — manifest must be validated before use");
      // Last match wins, not first: mirrors the canonical->physical map this method replaces
      // (built via repeated put(), so a source that maps the same canonical column from two
      // physical columns — not forbidden by EntityManifestParser — let the later mapping
      // overwrite the earlier one). Keeping that exact tiebreak makes this extraction a pure
      // refactor rather than a silent behavior change for a duplicate-mapped manifest.
      String physicalCol = null;
      for (Map.Entry<String, String> e : s.map().entrySet()) {
        if (identityCanon.equals(e.getValue())) physicalCol = e.getKey();
      }
      if (physicalCol == null)
        throw new IllegalStateException("resolution.identity column '" + identityCanon + "' for source '"
            + s.table() + "' is not mapped by that source — manifest must be validated before use");
      return physicalCol;
    }
  }

  /**
   * One cascade step: exactly one of {@code exact} (native match) or {@code propose} (a candidate
   * provider) — never both, never neither.
   *
   * @param id evidence names this rule by it, and the fingerprint versions it (design doc §6).
   */
  public record CascadeRule(String id, Exact exact, Propose propose) {}

  /**
   * A native exact-match rule: normalize each field (allowlisted hook ids), then look up by the
   * resulting fingerprint. The object form is the only shape — no shorthand.
   */
  public record Exact(List<String> fields, List<String> normalize) {
    public Exact {
      normalize = normalize == null ? List.of() : normalize;
    }
  }

  /** A candidate provider step. The verb {@code propose} states it never decides. */
  public record Propose(String provider, Double acceptAbove, Double reviewAbove) {}

  /** What fusion produces: the ordered, de-duplicated union of every source's map values (match key included). */
  public List<String> fusedColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>();
    if (sources != null)
      for (Source s : sources)
        if (s != null && s.map() != null) cols.addAll(s.map().values());
    return new ArrayList<>(cols);
  }

  /** What the lookups add, in {@code joins[]} then {@code map} order. */
  public List<String> joinedColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>();
    for (Join j : joins)
      if (j != null && j.map() != null) cols.addAll(j.map().values());
    return new ArrayList<>(cols);
  }

  /** What the metric joins add, in their order then {@code map} order (#2288). */
  public List<String> metricColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>();
    for (MetricJoin j : metricJoins) cols.addAll(j.map().values());
    return new ArrayList<>(cols);
  }

  /** What the formulas add, in declared order (#2300). */
  public List<String> formulaColumns() {
    return List.copyOf(formulas.keySet());
  }

  /** What the view computes beside the row's own columns: the metrics' values (#2288), then the formulas (#2300). */
  public List<String> computedColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>(metricColumns());
    cols.addAll(formulaColumns());
    return new ArrayList<>(cols);
  }

  /** The formula that computes a column (#2300); empty for a column the row holds. */
  public Optional<Formula> formulaOf(String column) {
    return Optional.ofNullable(formulas.get(column));
  }

  /**
   * {@code read}, in its order, then every column the formulas among them compute from, transitively, each once: what
   * a reader must select so a formula it shows can be computed (#2300).
   */
  public Set<String> withFormulaOperands(Collection<String> read) {
    LinkedHashSet<String> all = new LinkedHashSet<>(read);
    ArrayDeque<String> pending = new ArrayDeque<>(all);
    while (!pending.isEmpty()) {
      Formula f = formulas.get(pending.poll());
      if (f == null) continue;
      for (String operand : f.operands())
        if (all.add(operand)) pending.add(operand);
    }
    return all;
  }

  /** The metric join a canonical column comes from (#2288); empty for a column the row holds itself. */
  public Optional<MetricJoin> metricJoinOf(String column) {
    return metricJoins.stream().filter(j -> j.map().containsValue(column)).findFirst();
  }

  /** The metric a canonical column is joined from (#2288); empty for a column the row holds itself. */
  public Optional<String> metricOf(String column) {
    return metricJoinOf(column).map(MetricJoin::metric);
  }

  /**
   * What the compiled view shows: {@link #canonicalColumns()}, then the metrics' values (#2288), then the formulas (#2300). Asked by the readers
   * that show a value as it stands (the Entity's read), and by those that write one and say which result they read (an
   * Export's run records it); a reader that indexes, cites or computes from a value asks {@link #canonicalColumns()}.
   */
  public List<String> viewColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>(canonicalColumns());
    cols.addAll(computedColumns());
    return new ArrayList<>(cols);
  }

  /**
   * What a row holds: fused, then joined from tables. Every consumer (read, filters, schema card, grounding, export,
   * search definition) asks this, so a joined column reaches them without a list of places to remember; only the
   * compiler needs {@link #fusedColumns()}. A metric's values are not in it (#2288): {@link #viewColumns()}.
   */
  public List<String> canonicalColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>(fusedColumns());
    cols.addAll(joinedColumns());
    return new ArrayList<>(cols);
  }
}
