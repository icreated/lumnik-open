package io.lumnik.hub.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import io.lumnik.common.text.Text;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricExpr;
import io.lumnik.hub.metric.MetricExprParser;
import io.lumnik.hub.view.ClockOperand;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 * @param durations  the #2399 durations: whole days between two dates of the row, columns in declared order.
 * @param spans      the #2439 spans: the time a stream of readings spent in a condition within the row's interval.
 */
public record EntityManifest(String kind, String name, String label,
    List<String> match, List<Source> sources, List<String> scopes,
    String description, Map<String, ColumnMeta> columns, Resolution resolution,
    List<Join> joins, String zone, List<Point> points, List<MetricJoin> metricJoins,
    @JsonDeserialize(as = LinkedHashMap.class) Map<String, Formula> formulas,
    @JsonDeserialize(as = LinkedHashMap.class) Map<String, Duration> durations,
    @JsonDeserialize(as = LinkedHashMap.class) Map<String, Span> spans) {

  /**
   * Null-safe collections (a manifest with no scopes is simply not discoverable; no columns = no extra grounding).
   * {@code metricJoins} (#2288) are the {@code joins[]} entries that name a {@code metric}, filed apart by the parser:
   * {@code joins} keeps the table lookups only, which every reader of it expects.
   */
  public EntityManifest {
    scopes = scopes == null ? List.of() : scopes;
    columns = withPrevious(columns == null ? Map.of() : columns, sources, match);
    joins = joins == null ? List.of() : joins;
    points = points == null ? List.of() : points;
    metricJoins = metricJoins == null ? List.of() : metricJoins;
    formulas = formulas == null ? new LinkedHashMap<>() : formulas;
    durations = durations == null ? new LinkedHashMap<>() : durations;
    spans = spans == null ? new LinkedHashMap<>() : spans;
  }

  /**
   * #2436: {@code columns} and, for each reading a window before the latest that declares nothing of its own, what its
   * column declares of a reading — its unit, and when it was measured: the same source's reading before. A unit or an
   * instant read from another source's column is not the reading before's: none.
   */
  private static Map<String, ColumnMeta> withPrevious(Map<String, ColumnMeta> columns, List<Source> sources,
                                                      List<String> match) {
    if (sources == null) return columns;
    Map<String, ColumnMeta> all = new LinkedHashMap<>(columns);
    for (Source s : sources) {
      if (s == null) continue;
      Map<String, String> before = s.previousColumns(match);
      before.forEach((column, previous) -> {
        ColumnMeta meta = columns.get(column);
        if (meta == null || columns.containsKey(previous)) return;
        String unit = meta.unitColumn() == null ? meta.unit()
            : before.containsKey(meta.unitColumn()) ? "{" + before.get(meta.unitColumn()) + "}" : null;
        String observedAt = meta.observedAt() == null ? null : before.get(meta.observedAt());
        if (unit != null || observedAt != null)
          all.put(previous, new ColumnMeta(null, null, null, null, null, null, unit, observedAt, null));
      });
    }
    return all.size() == columns.size() ? columns : all;
  }

  /** The pre-#2439 shape: no spans. */
  public EntityManifest(String kind, String name, String label,
      List<String> match, List<Source> sources, List<String> scopes,
      String description, Map<String, ColumnMeta> columns, Resolution resolution,
      List<Join> joins, String zone, List<Point> points, List<MetricJoin> metricJoins, Map<String, Formula> formulas,
      Map<String, Duration> durations) {
    this(kind, name, label, match, sources, scopes, description, columns, resolution, joins, zone, points, metricJoins,
        formulas, durations, null);
  }

  /** The pre-#2399 shape: no durations. */
  public EntityManifest(String kind, String name, String label,
      List<String> match, List<Source> sources, List<String> scopes,
      String description, Map<String, ColumnMeta> columns, Resolution resolution,
      List<Join> joins, String zone, List<Point> points, List<MetricJoin> metricJoins, Map<String, Formula> formulas) {
    this(kind, name, label, match, sources, scopes, description, columns, resolution, joins, zone, points, metricJoins,
        formulas, null);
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

  /**
   * A duration (#2399): the whole calendar days from {@code from}'s day to {@code to}'s, two dates the row holds, in the
   * Entity's zone — a metric's closed duration ({@code open: empty}), the same SQL. Empty when either date is.
   */
  public record Duration(String from, String to) {}

  /**
   * A span (#2439): how long a stream of readings in another table spent in a condition while the row's interval ran.
   * The readings of the row are those whose {@code on} column equals the row's; each holds from its {@code at} until the
   * next one, at most {@code at_most}; the interval runs from the row's {@code from} to its {@code to}, or, without one,
   * to the end of the last reading. The view shows the minutes a reading in {@code when} held, the first and the last
   * such reading, and the minutes no reading covers — a gap never counts as in the condition.
   *
   * @param readings the readings' table, a table a connector writes, without its schema
   * @param on       one entry: the row's column, the readings' column it equals
   * @param at       the readings' column holding when each was taken
   * @param atMost   how long a reading holds at most: {@code 15m}, {@code 2h}, {@code 1d}
   * @param from     the row's column where its interval starts
   * @param to       the row's column where it ends; null: to the end of the last reading
   * @param when     one condition on a reading: its column, an operator, a number or {@code {column}} of the row
   */
  public record Span(String readings, @JsonDeserialize(as = LinkedHashMap.class) Map<String, String> on, String at,
                     @JsonProperty("at_most") String atMost, String from, String to, String when) {

    /** The columns a span adds, by what each holds. */
    public static final List<String> SUFFIXES = List.of("_minutes", "_from", "_to", "_gap_minutes");

    /** The row's column the readings are matched by. */
    public String rowColumn() {
      return on.keySet().iterator().next();
    }

    /** The readings' column that equals it. */
    public String readingColumn() {
      return on.values().iterator().next();
    }

    /** The columns of the readings' table it reads. */
    public Set<String> columnsRead() {
      return new LinkedHashSet<>(List.of(readingColumn(), at, condition().column()));
    }

    private static final Pattern WHEN =
        Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)(>=|<=|>|<|=)(?:(-?[0-9]{1,15}(?:\\.[0-9]{1,15})?)|\\{([A-Za-z_][A-Za-z0-9_]*)})$");

    /** {@code when} read: null when it is out of its grammar. */
    public When condition() {
      Matcher m = when == null ? null : WHEN.matcher(when);
      if (m == null || !m.matches()) return null;
      return new When(m.group(1), m.group(2), m.group(3), m.group(4));
    }

    /** A condition on a reading: its column, an operator, then a written number or the row's column. */
    public record When(String column, String op, String number, String rowColumn) {}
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

  /** The columns of {@code table} (without its schema) this Entity reads: as a source, a lookup or a span's readings. */
  public Set<String> columnsReadFrom(String table) {
    Set<String> columns = new LinkedHashSet<>();
    if (sources != null) sources.stream().filter(s -> table.equals(s.table())).forEach(s -> columns.addAll(s.map().keySet()));
    joins.stream().filter(j -> table.equals(j.table())).forEach(j -> columns.addAll(j.columnsRead()));
    spans.values().stream().filter(s -> table.equals(s.readings())).forEach(s -> columns.addAll(s.columnsRead()));
    return columns;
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

  /**
   * One source: a connector dynamic table + its sourceColumn -&gt; canonicalColumn map (ordered). {@code latest_by}
   * (#2410), a physical column the source maps: per match key, only the row with its greatest value takes part — the
   * latest observation by event time, whatever order the rows landed in. Null: every row. {@code previous} (#2436), a
   * duration ({@code 10m}, {@code {window_minutes}m}): beside its latest row, the source keeps the one taken that long
   * before it or earlier, each column it maps as {@code <column>_before}. Null: none.
   */
  public record Source(String table,
      @JsonDeserialize(as = LinkedHashMap.class) Map<String, String> map,
      @JsonProperty("latest_by") String latestBy,
      String previous,
      @JsonDeserialize(as = LinkedHashMap.class) Map<String, String> units,
      @JsonProperty("rows_without_key") String rowsWithoutKey) {

    /** The suffix of a column's reading a window before its latest (#2436). */
    public static final String BEFORE = "_before";

    /**
     * {@code units} (#2480): the unit this source writes each canonical column it maps in, as written — a text of the
     * catalogue, or {@code {column}}, a canonical column this source maps that gives it per row. Absent: the column's.
     */
    public Source {
      units = units == null ? new LinkedHashMap<>() : units;
    }

    /** The one value of {@code rows_without_key} (#2720): the rows the view leaves out are ordinary in this source. */
    public static final String ACCEPTED = "accepted";

    /** Whether a row without its key, still counted and shown, lowers no figure's trust (#2720). */
    public boolean acceptsRowsWithoutKey() {
      return ACCEPTED.equals(rowsWithoutKey);
    }

    /** A source writing every column in the column's own unit. */
    public Source(String table, Map<String, String> map, String latestBy, String previous) {
      this(table, map, latestBy, previous, null, null);
    }

    /** A source whose every row takes part in the fusion. */
    public Source(String table, Map<String, String> map) {
      this(table, map, null, null);
    }

    /** A source keeping its latest row by {@code latestBy} (#2410), and no reading before it. */
    public Source(String table, Map<String, String> map, String latestBy) {
      this(table, map, latestBy, null);
    }

    /** {@code canonical} and its reading a window before the latest (#2436), each column this source maps but the match. */
    public Map<String, String> previousColumns(List<String> match) {
      Map<String, String> before = new LinkedHashMap<>();
      if (previous == null || map == null) return before;
      for (String canonical : map.values())
        if (match == null || !match.contains(canonical)) before.put(canonical, canonical + BEFORE);
      return before;
    }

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
      @JsonDeserialize(as = LinkedHashMap.class) Map<String, String> map) {

    /** The columns of the lookup it reads. */
    public Set<String> columnsRead() {
      Set<String> columns = new LinkedHashSet<>(List.of(to));
      columns.addAll(map.keySet());
      return columns;
    }
  }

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
   * {@code _conflicts} entry, no disputed row. Null means compared. {@code unit} and {@code observed_at} (#2411) say
   * what a decision citing the value carries beside it: its unit — a text, or {@code {column}} read from the row — and
   * the column holding the instant it was measured. {@code valid_for} (#2419) says how long after that instant the value
   * stays attested ({@code 12h}, {@code {column}h}): past it, a Process line reads it as unknown. Null: none.
   */
  public record ColumnMeta(String label, String description, String example, List<String> values, String prefer,
                           Boolean conflicts, String unit, @JsonProperty("observed_at") String observedAt,
                           @JsonProperty("valid_for") String validFor) {
    public ColumnMeta {
      values = values == null ? List.of() : values;
    }

    /** The column {@code unit} is read from, when it is written {@code {column}} (#2411); null for a text, or no unit. */
    public String unitColumn() {
      return unit != null && UnitRef.of(unit) instanceof UnitRef.PerRow p ? p.column() : null;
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

  /** What the sources keeping a previous reading add (#2436), in source then {@code map} order. */
  public List<String> previousColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>();
    if (sources != null)
      for (Source s : sources)
        if (s != null) cols.addAll(s.previousColumns(match).values());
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

  /** What the spans add, in declared order, each its four columns (#2439). */
  public List<String> spanColumns() {
    List<String> cols = new ArrayList<>();
    for (String name : spans.keySet()) for (String suffix : Span.SUFFIXES) cols.add(name + suffix);
    return cols;
  }

  /**
   * #2439: each span as the lookup it is for whoever follows a table's changes to the rows they reach — its readings'
   * table, joined from the row's {@code on} column to the readings' — with no column of its own: the view never joins it.
   */
  public List<Join> spanJoins() {
    List<Join> joined = new ArrayList<>();
    for (Span s : spans.values()) joined.add(new Join(s.readings(), s.rowColumn(), s.readingColumn(), Map.of()));
    return joined;
  }

  /**
   * Every table whose change reaches a row: the lookups of {@code joins}, then the spans' readings ({@link #spanJoins}).
   * What follows a table's changes to the rows (the fan-out, its indexes, a Process's apply) and what a row's data is
   * as of read it; the view joins the first only.
   */
  public List<Join> watchedJoins() {
    List<Join> watched = new ArrayList<>(joins);
    watched.addAll(spanJoins());
    return watched;
  }

  /** What the durations add, in declared order (#2399). */
  public List<String> durationColumns() {
    return List.copyOf(durations.keySet());
  }

  /**
   * What the view computes beside the row's own columns: the metrics' values (#2288), then the formulas (#2300), then
   * the durations (#2399), then the spans (#2439).
   */
  public List<String> computedColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>(metricColumns());
    cols.addAll(formulaColumns());
    cols.addAll(durationColumns());
    cols.addAll(spanColumns());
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

  /**
   * {@code read} and every column of the row they come from, transitively: a formula's operands, as
   * {@link #withFormulaOperands}, and a lookup's {@code from}, a metric join's keys, a duration's dates, what a span
   * reads of the row, a previous reading's window (#2720: which figures a missing value reaches).
   */
  public Set<String> dependencies(Collection<String> read) {
    LinkedHashSet<String> all = new LinkedHashSet<>();
    ArrayDeque<String> pending = new ArrayDeque<>(read);
    Set<String> fused = new HashSet<>(fusedColumns());
    while (!pending.isEmpty()) {
      String column = pending.poll();
      if (!all.add(column) || fused.contains(column)) continue;
      for (Join j : joins) if (j.map().containsValue(column)) pending.add(j.from());
      for (Source s : sources)   // a reading before is found by its window, which may be a column of the row
        if (s.previous() != null && s.previousColumns(match).containsValue(column)
            && ClockOperand.ago(s.previous()).column() != null) pending.add(ClockOperand.ago(s.previous()).column());
      metricJoinOf(column).ifPresent(j -> pending.addAll(j.on().values()));
      formulaOf(column).ifPresent(f -> pending.addAll(f.operands()));
      Duration d = durations.get(column);
      if (d != null) pending.addAll(List.of(d.from(), d.to()));
      spans.forEach((name, span) -> {
        if (Span.SUFFIXES.stream().noneMatch(suffix -> column.equals(name + suffix))) return;
        pending.addAll(List.of(span.rowColumn(), span.from()));
        if (span.to() != null) pending.add(span.to());
        if (span.condition().rowColumn() != null) pending.add(span.condition().rowColumn());
      });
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
   * What the compiled view shows: {@link #canonicalColumns()}, then the metrics' values (#2288), then the formulas (#2300),
   * then the durations (#2399). Asked by the readers
   * that show a value as it stands (the Entity's read), and by those that write one and say which result they read (an
   * Export's run records it); a reader that indexes, cites or computes from a value asks {@link #canonicalColumns()}.
   */
  public List<String> viewColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>(canonicalColumns());
    cols.addAll(computedColumns());
    return new ArrayList<>(cols);
  }

  /**
   * Every column the compiled view returns, by name: {@link #viewColumns()}, the hidden ones each metric join adds
   * beside its values ({@link MetricJoin#metadataColumns}, {@link MetricJoin#windowsColumn}), and the hub's own
   * as this view's shape returns them ({@link EntityViewCompiler#keyColumns}, then the {@code _conflicts} ledger; the
   * other reserved names stay inside its fusion). What a Process or a Workflow on the view may read (#2412); built once
   * per judgement, asked per column.
   */
  public Set<String> viewColumnSet() {
    Set<String> held = new HashSet<>(viewColumns());
    for (MetricJoin j : metricJoins) {
      held.addAll(MetricJoin.metadataColumns(j.metric()));
      held.add(MetricJoin.windowsColumn(j.metric()));
    }
    held.addAll(EntityViewCompiler.keyColumns(this));
    held.add(EntityViewCompiler.CONFLICTS);
    if (!SourceUnits.perRow(this).isEmpty()) held.add(SourceUnits.UNITS);   // #2480
    return Collections.unmodifiableSet(held);
  }

  /**
   * What a row holds: fused, then joined from tables, then the readings a window before the latest (#2436). Every
   * consumer (read, filters, schema card, grounding, export, search definition) asks this, so a joined column reaches
   * them without a list of places to remember; only the compiler needs {@link #fusedColumns()}. A metric's values are
   * not in it (#2288): {@link #viewColumns()}.
   */
  public List<String> canonicalColumns() {
    LinkedHashSet<String> cols = new LinkedHashSet<>(fusedColumns());
    cols.addAll(joinedColumns());
    cols.addAll(previousColumns());
    return new ArrayList<>(cols);
  }
}
