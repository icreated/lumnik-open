package io.lumnik.hub.metric;

import io.lumnik.hub.entity.EntityLeftOutSql;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.AcrossColumns.AcrossColumn;
import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.AcrossMeasure.Rank;
import io.lumnik.hub.metric.AcrossMeasure.Share;
import io.lumnik.hub.metric.Durations.Duration;
import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Call;
import io.lumnik.hub.metric.MetricExpr.Column;
import io.lumnik.hub.metric.MetricExpr.Literal;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricExpr.Neg;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.OverTimeColumns.OverTimeColumn;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;
import io.lumnik.hub.metric.PeriodColumns.Role;
import io.lumnik.hub.sql.HubRelations;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.unit.UnitSql;
import io.lumnik.hub.unit.UnitWarnings.Converted;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.view.FilterSql;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Gatherers;
import java.util.stream.Stream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * Pure: a validated metric becomes the statements of its view, {@code connector.metric_<name>}, a
 * {@code security_invoker} view over the entity view. The SQL is written from the parsed tree, never from the text
 * it came from; identifiers and literals are quoted only at the leaves.
 *
 * <p>A materialised metric (#2156) compiles two views instead: the same SELECT as its compute view,
 * {@code core.metric_compute_<name>}, which only {@code lumnik_app} reads, and {@code connector.metric_<name>} over its
 * stored points ({@link #publishedStatements}), with the columns, names, order and types of the live view.
 */
public final class MetricCompiler {

    private MetricCompiler() {}

    /**
     * What every metric view's qualified name starts with: {@link #metricNameFromView} reads the catalogue's unquoted
     * {@code schema.relname}, not {@link #viewName}'s quoted form. A 40-character name makes a 47-byte relname.
     */
    public static final String VIEW_PREFIX = EntityViewCompiler.SCHEMA + "." + HubRelations.METRIC_VIEW;

    /**
     * What one measure's SQL, the grouped SELECT and the whole view may weigh: a formula over formulas doubles at each
     * step. An Entity's formula is held to it too (#2300).
     */
    public static final int MAX_SQL = 64 * 1024;

    /** The column every metric view ends with: how many disputed rows each group counts. Never on a card. */
    public static final String DISPUTED_COLUMN = "_disputed";

    private static final String GRANT_TAG = "$lumnik_metric$";
    private static final String DISPUTED = quoteIdent(DISPUTED_COLUMN);
    /** The key-value pairs one {@code jsonb_build_object} takes: PostgreSQL passes a function 100 arguments at most. */
    private static final int MAX_PAIRS = 50;
    /** The precision the catalogue writes inside a type's name: {@code timestamp(3) with time zone}. */
    private static final Pattern PRECISION = Pattern.compile("\\(\\d+\\)");

    /**
     * Where a materialised metric's compute view lives, and what its name starts with: {@code core}, the hub's own
     * schema, where no card and no reader looks. A 40-character name makes a 55-byte relname.
     */
    static final String COMPUTE_SCHEMA = "core";
    static final String COMPUTE_VIEW = "metric_compute_";

    /** {@link #computeViewName}'s prefix, which is also the catalogue's unquoted {@code schema.relname}. */
    public static final String COMPUTE_PREFIX = COMPUTE_SCHEMA + "." + COMPUTE_VIEW;

    public static String viewName(String metric) {
        return EntityViewCompiler.SCHEMA + "." + quoteIdent(HubRelations.METRIC_VIEW + metric);
    }

    /** A materialised metric's compute view: the live SELECT. A metric's name is a plain identifier, never quoted. */
    public static String computeViewName(String metric) {
        return COMPUTE_PREFIX + metric;
    }

    /** The metric a view was compiled from, given the catalogue's unquoted {@code schema.relname}; null for anything else. */
    public static String metricNameFromView(String qualified) {
        return qualified != null && qualified.startsWith(VIEW_PREFIX) ? qualified.substring(VIEW_PREFIX.length()) : null;
    }

    /**
     * {@link #metricNameFromView}, the compute view of a materialised metric included: what the entity lifecycle drops
     * and compiles again with the metric. Never what a reader read: no reader reads a compute view.
     */
    public static String metricOfView(String qualified) {
        if (qualified != null && qualified.startsWith(COMPUTE_PREFIX)) return qualified.substring(COMPUTE_PREFIX.length());
        return metricNameFromView(qualified);
    }

    /** The query of a metric view, in its parts. */
    public record MetricSelect(List<String> dimensions, String grainSql, LinkedHashMap<String, String> measureSql,
                               String disputedSql, String fromView, List<String> whereSql, List<String> groupBy) {

        /** Dimensions, the grain, the measures, {@code _disputed}; then FROM, WHERE and GROUP BY where there are any. */
        public String toSql() {
            List<String> select = new ArrayList<>(dimensions);
            if (grainSql != null) select.add(grainSql);
            measureSql.forEach((name, sql) -> select.add(sql + " AS " + quoteIdent(name)));
            select.add(disputedSql);
            StringBuilder sb = new StringBuilder("SELECT ").append(String.join(", ", select))
                .append(" FROM ").append(fromView);
            if (!whereSql.isEmpty()) sb.append(" WHERE ").append(String.join(" AND ", whereSql));
            if (!groupBy.isEmpty()) sb.append(" GROUP BY ").append(String.join(", ", groupBy));
            return sb.toString();
        }
    }

    /**
     * [DROP, CREATE security_invoker, GRANT, guarded GRANT], the shape of {@code EntityViewCompiler.buildStatements}. A
     * materialised metric's are [DROP the published view, DROP the compute view, CREATE the compute view, GRANT it to
     * {@code lumnik_app} only]: its published view needs the types the compute view compiles to
     * ({@link #publishedStatements}).
     */
    public static List<String> buildStatements(Validated v) {
        String view = viewName(v.m().name());
        String select = sql(v);
        if (v.m().materialize()) {
            String compute = computeViewName(v.m().name());
            return List.of("DROP VIEW IF EXISTS " + view, "DROP VIEW IF EXISTS " + compute,
                "CREATE VIEW " + compute + " WITH (security_invoker = true) AS " + select,
                "GRANT SELECT ON " + compute + " TO lumnik_app");
        }
        List<String> statements = new ArrayList<>(List.of("DROP VIEW IF EXISTS " + view,
            "CREATE VIEW " + view + " WITH (security_invoker = true) AS " + select));
        statements.addAll(EntityViewCompiler.grantStatements(view, GRANT_TAG));
        return List.copyOf(statements);
    }

    /**
     * A materialised metric's published view, [CREATE security_invoker, GRANT, guarded GRANT]: the points of the
     * tenant's current generation at {@code version}, RLS keeping them the reader's own, each column cast back to the
     * type the compute view gives it ({@code types}, the catalogue's {@code format_type}), in the live view's order.
     */
    public static List<String> publishedStatements(Validated v, int version, Map<String, String> types) {
        MetricManifest m = v.m();
        List<String> columns = new ArrayList<>();
        for (String key : groupKeys(m))
            columns.add("(p.group_key ->> " + quoteLiteral(key) + ")::" + typeOf(types, key) + " AS " + quoteIdent(key));
        for (String value : valueColumns(v))
            columns.add("(p.measures ->> " + quoteLiteral(value) + ")::" + typeOf(types, value) + " AS "
                + quoteIdent(value));
        columns.add("p.disputed::" + typeOf(types, DISPUTED_COLUMN) + " AS " + DISPUTED);
        String view = viewName(m.name());
        List<String> statements = new ArrayList<>(List.of("CREATE VIEW " + view + " WITH (security_invoker = true) AS "
            + "SELECT " + String.join(", ", columns) + " FROM core.metric_point p JOIN core.metric_generation g "
            + "ON g.id = p.generation_id AND g.tenant_id = p.tenant_id WHERE g.metric = " + quoteLiteral(m.name())
            + " AND g.definition_version = " + version + " AND g.current AND g." + TenantRlsScope.OWN_ROWS));
        statements.addAll(EntityViewCompiler.grantStatements(view, GRANT_TAG));
        return List.copyOf(statements);
    }

    /**
     * What a build runs, its two parameters the generation's id and its tenant: one point per row of the compute view,
     * its dimensions and grain as their text, each value column ({@link #valueColumns}) as the JSON of its own value (a
     * number keeps every digit, a {@code real} its shortest exact form, a class label is a string), a null staying a
     * JSON null; and the key an Entity joining it looks the point up by ({@link PointKey}, #2288), from its {@code by}
     * columns as the compute view types them ({@code types}). PostgreSQL passes a function 100 arguments at most: the
     * values are built 50 pairs a call, the calls joined with {@code ||} (#2304: one periods entry over sixteen measures
     * is 54 values).
     */
    public static String pointsInsert(Validated v, Map<String, String> types) {
        MetricManifest m = v.m();
        String joinKey = m.by().isEmpty() ? "NULL" : PointKey.digest(m.by().stream()
            .map(key -> PointKey.canonical(quoteIdent(key), typeOf(types, key))).toList());
        String groupKey = String.join(", ", groupKeys(m).stream()
            .map(key -> quoteLiteral(key) + ", " + quoteIdent(key) + "::text").toList());
        List<String> pairs = valueColumns(v).stream()
            .map(value -> quoteLiteral(value) + ", to_jsonb(" + quoteIdent(value) + ")").toList();
        String measures = pairs.stream().gather(Gatherers.windowFixed(MAX_PAIRS))
            .map(window -> "jsonb_build_object(" + String.join(", ", window) + ")")
            .collect(Collectors.joining(" || "));
        return "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed, join_key) "
            + "SELECT ?, ?, jsonb_build_object(" + groupKey + "), " + measures + ", " + DISPUTED + ", "
            + joinKey + " FROM " + computeViewName(m.name());
    }

    /**
     * What a point stores in {@code measures}, in view order: the measures, then every {@code across}, {@code over_time}
     * and {@code periods} column. A materialised metric's published view casts each back to its compute view's type.
     */
    static List<String> valueColumns(Validated v) {
        List<String> columns = new ArrayList<>(v.m().measures().keySet());
        for (AcrossColumn c : v.across()) columns.add(c.column());
        for (OverTimeColumn c : v.overTime()) columns.add(c.column());
        for (PeriodColumn c : v.periods()) columns.add(c.column());
        return columns;
    }

    /** The output columns that key a point: the dimensions, then the grain's, named after its unit. */
    public static List<String> groupKeys(MetricManifest m) {
        List<String> keys = new ArrayList<>(m.by());
        if (m.grain() != null) keys.add(m.grain().unit());
        return keys;
    }

    private static String typeOf(Map<String, String> types, String column) {
        String type = types.get(column);
        if (type == null) throw new IllegalStateException("the compute view has no column " + column);
        return type;
    }

    /**
     * What the Ask cites for this compilation: the title, whether the view has groups ({@code by} or a grain; without,
     * it is one row), and each measure's output column, unit (null for a count or a date), expression and definition
     * (the expression, then the rows it is taken over), rendered from the parsed tree, never from the text it came
     * from; the description when there is one, and the grain (unit, column, zone) when there is one.
     */
    public static Map<String, Object> citation(Validated v) {
        MetricManifest m = v.m();
        List<Map<String, Object>> measures = new ArrayList<>();
        m.measures().forEach((name, measure) -> {
            Map<String, Object> cited = new LinkedHashMap<>();
            cited.put("column", name);
            cited.put("unit", v.unitByMeasure().get(name));
            cited.put("expression", definition(measure) + converted(v, name));
            cited.put("definition", measureDefinition(v, name));
            if (measure instanceof Measure.Formula f) cited.put("reads", reads(f));
            List<String> durations = durationsRead(v, List.of(name));
            if (!durations.isEmpty()) {
                cited.put("durations", durations);
                // the rows apart from the clauses, which a reader of the definition could not tell from them
                cited.put("over", rows(m, v.e()));
            }
            measures.add(cited);
        });
        Map<String, Object> citation = new LinkedHashMap<>();
        citation.put("title", m.title());
        if (m.description() != null) citation.put("description", m.description());
        if (m.grain() != null) citation.put("grain", cited(m.grain(), v.e().zone()));
        citation.put("grouped", !m.by().isEmpty() || m.grain() != null);
        citation.put("measures", measures);
        // the figures these move read under the same manifest as before (#2710, #2711): a watch reads them here
        List<String> rules = CompiledRules.of(v);
        if (!rules.isEmpty()) citation.put("rules", rules);
        if (m.across().declared()) citation.put("across", acrossCitation(v));
        if (m.overTime().declared()) citation.put("overTime", overTimeCitation(v));
        if (m.periods().declared()) citation.put("periods", periodsCitation(v));
        if (m.durations().declared()) citation.put("durations", durationsCitation(v));
        return citation;
    }

    /** Each duration (#2330) as written, in the entity's zone, with its rule ({@link #durationRule}). */
    private static List<Map<String, Object>> durationsCitation(Validated v) {
        String zone = v.e().zone();
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Duration d : v.m().durations().entries().values()) {
            Map<String, Object> cited = new LinkedHashMap<>();
            cited.put("name", d.name());
            cited.put("from", d.from());
            cited.put("to", d.to());
            cited.put("open", d.open().stored());
            cited.put("zone", zone);
            cited.put("definition", durationRule(d, zone));
            entries.add(cited);
        }
        return entries;
    }

    /**
     * A duration's rule, in words (#2330): {@code days from <from> to <to> (<zone>), an open line counted to the
     * sources' coverage}, or under {@code open: empty}, {@code …, an open line left empty}.
     */
    static String durationRule(Duration d, String zone) {
        return switch (d.open()) {
            case COVERAGE -> daysFrom(d.from(), d.to(), zone) + "an open line counted to the sources' coverage";
            case EMPTY -> closedDurationRule(d.from(), d.to(), zone);
        };
    }

    /**
     * A closed duration's rule, in words: {@code days from <from> to <to> (<zone>), an open line left empty} — a metric's
     * under {@code open: empty}, and an Entity's (#2399), whose card says it so.
     */
    public static String closedDurationRule(String from, String to, String zone) {
        return daysFrom(from, to, zone) + "an open line left empty";
    }

    private static String daysFrom(String from, String to, String zone) {
        return "days from " + from + " to " + to + " (" + zone + "), ";
    }

    /**
     * The durations {@code measures} read (#2330), in declared order: those the metric's {@code where} names, and
     * those each one names in its expression or filters, with each measure it takes in turn
     * ({@link MetricColumns#measuresOf}: a formula's, a periods formula's). The one answer the definition, the
     * citation and a decision's evidence share.
     */
    public static List<String> durationsRead(Validated v, Collection<String> measures) {
        return durationsOf(v, measures).stream().map(Duration::name).toList();
    }

    /**
     * The durations the cited column {@code column} reads (#2330), in declared order: those of the measures it takes
     * ({@link MetricColumns#measuresOf}). A column that takes no measure — a key, the disputed count, a periods bound,
     * the days or the coverage — reads none, whatever the metric's {@code where} names.
     */
    public static List<Duration> durationsCited(Validated v, String column) {
        return durationsOf(v, List.of(column));
    }

    /**
     * The durations {@code columns} read, each whole, in declared order: the measures they take are walked once
     * ({@link MetricColumns#measuresOf}), then the metric's {@code where} and each of those measures name theirs. No
     * measure, no duration, whatever the {@code where} names.
     */
    private static List<Duration> durationsOf(Validated v, Collection<String> columns) {
        MetricManifest m = v.m();
        if (!m.durations().declared()) return List.of();
        Set<String> measures = new LinkedHashSet<>();
        for (String column : columns) measures.addAll(MetricColumns.measuresOf(v, column));
        if (measures.isEmpty()) return List.of();
        Set<String> read = new HashSet<>();
        m.where().forEach(f -> read.add(f.column()));
        for (String measure : measures) readColumns(m.measures().get(measure), read);
        return m.durations().entries().values().stream().filter(d -> read.contains(d.name())).toList();
    }

    /** {@code durations} as a definition ends with them: each a {@link #durationClause}, in the entity's zone. */
    public static String durationClauses(Validated v, List<Duration> durations) {
        return durations.stream().map(d -> durationClause(d.name(), durationRule(d, v.e().zone())))
            .collect(Collectors.joining());
    }

    /** One duration as a definition ends with it: {@code ; <name> = <rule>}. */
    static String durationClause(String name, String rule) {
        return "; " + durationPart(name, rule);
    }

    /** One duration as a part of a definition (#2362): {@code <name> = <rule>}. */
    static String durationPart(String name, String rule) {
        return name + " = " + rule;
    }

    /**
     * Each periods entry (#2304) as written ({@code on}, {@code period}, {@code compare}, {@code span}) in the entity's
     * zone, its rule ({@link #periodsRule}), its formulas (each with its expression, its definition and the entry's
     * columns it reads, in its order, each once) and its columns in view order, each with its unit, role, meaning and,
     * for a side, the measure it reads. The rule, never a date: the windows are each result's own.
     */
    private static List<Map<String, Object>> periodsCitation(Validated v) {
        List<Map<String, Object>> entries = new ArrayList<>();
        v.m().periods().entries().forEach((name, entry) -> {
            List<Map<String, Object>> formulas = new ArrayList<>();
            List<Map<String, Object>> columns = new ArrayList<>();
            for (PeriodColumn c : v.periods()) {
                if (!c.entry().equals(name)) continue;
                boolean side = c.role() == Role.CURRENT || c.role() == Role.PREVIOUS;
                String definition = periodsDefinition(v, entry, c);
                Map<String, Object> column = new LinkedHashMap<>();
                column.put("column", c.column());
                column.put("unit", c.unit());
                column.put("role", c.role().stored());
                if (side) column.put("of", c.of());
                column.put("meaning", c.meaning());
                columns.add(column);
                // the column's own rule, the one a metric decision cites it by: a reader of the citation never rebuilds
                // it; a formula's is its formula's, below
                if (c.role() != Role.FORMULA) {
                    column.put("definition", definition);
                    continue;
                }
                Periods.Formula f = entry.formulas().get(c.of());
                Map<String, Object> formula = new LinkedHashMap<>();
                formula.put("column", c.column());
                formula.put("unit", c.unit());
                formula.put("expression", periodsExpression(entry, f));
                formula.put("definition", definition);
                formula.put("reads", f.operands().stream().map(operand -> OverTimeColumns.name(name, operand)).toList());
                formulas.add(formula);
            }
            Map<String, Object> cited = new LinkedHashMap<>();
            cited.put("entry", name);
            cited.put("on", entry.on());
            cited.put("period", entry.period());
            cited.put("compare", entry.compare().stored());
            cited.put("span", entry.span());
            cited.put("zone", v.e().zone());
            cited.put("definition", periodsRule(v, entry));
            cited.put("formulas", formulas);
            cited.put("columns", columns);
            entries.add(cited);
        });
        return entries;
    }

    /**
     * A periods column's rule (#2304), in words, never a date: a side is its measure's definition, then the window it is
     * read over; a formula its expression over the entry's columns, the rows, the rules of the durations the measures
     * it reads read (#2330), then the entry's rule; a bound, the days and the coverage the entry's rule alone. A new
     * period moves none of it: a roll is no change of definition.
     * {@code …; over <on>, the quarter to date (<zone>)}, {@code the previous quarter to the same day};
     * {@code the last 12 complete months}, {@code the 12 complete months before}; one complete period in the singular.
     */
    static String periodsDefinition(Validated v, Periods.Entry e, PeriodColumn c) {
        String zone = v.e().zone();
        return switch (c.role()) {
            case CURRENT -> measureDefinition(v, c.of()) + "; "
                + periodsOver(e, currentWindow(e), zone);
            case PREVIOUS -> measureDefinition(v, c.of()) + "; "
                + periodsOver(e, previousWindow(e), zone);
            case FORMULA -> periodsExpression(e, e.formulas().get(c.of())) + over(v.m(), v.e())
                + durationClauses(v, durationsOf(v, List.of(c.column()))) + "; " + periodsRule(v, e);
            case BOUND, DAYS, COVERAGE -> periodsRule(v, e);
        };
    }

    /** An entry's rule, both windows of its {@code on} column in the entity's zone: what its proofs say of it. */
    public static String periodsRule(Validated v, Periods.Entry e) {
        return periodsOver(e, currentWindow(e) + " against " + previousWindow(e), v.e().zone());
    }

    private static String periodsOver(Periods.Entry e, String windows, String zone) {
        return "over " + e.on() + ", " + windows + " (" + zone + ")";
    }

    /** An entry's formula as a reader writes it, each operand by its column's name: {@code <entry>_<operand>}. */
    private static String periodsExpression(Periods.Entry e, Periods.Formula f) {
        return "formula(" + written(f.expr(), operand -> OverTimeColumns.name(e.name(), operand)) + ")";
    }

    private static String currentWindow(Periods.Entry e) {
        return switch (e.compare()) {
            case TO_DATE -> "the " + e.period() + " to date";
            case COMPLETE -> e.span() == 1 ? "the last complete " + e.period()
                : "the last " + e.span() + " complete " + e.period() + "s";
        };
    }

    private static String previousWindow(Periods.Entry e) {
        return switch (e.compare()) {
            case TO_DATE -> "the previous " + e.period() + " to the same day";
            case COMPLETE -> e.span() == 1 ? "the complete " + e.period() + " before"
                : "the " + e.span() + " complete " + e.period() + "s before";
        };
    }

    /** The measures a formula names, in its order, each once (#2303): what a decision unfolds it with. */
    private static List<String> reads(Measure.Formula f) {
        return MetricValidator.measureRefs(f.expr());
    }

    /** A grain or a period as a citation states it: its unit, its column, the entity's zone. */
    private static Map<String, Object> cited(Grain g, String zone) {
        Map<String, Object> cited = new LinkedHashMap<>();
        cited.put("unit", g.unit());
        cited.put("column", g.column());
        cited.put("zone", zone);
        return cited;
    }

    /**
     * Each over_time entry (#2248): its measure, its period (unit, column, the entity's zone), its horizon, its rule
     * ({@link #overTimeDefinition}) and its columns in view order, each with its role; a column in the measure's unit
     * carries it. A preset's class labels (#2249), when it has some. The rule, never an instant: the coverage a result
     * was cut at is the result's own.
     */
    private static List<Map<String, Object>> overTimeCitation(Validated v) {
        List<Map<String, Object>> entries = new ArrayList<>();
        v.m().overTime().entries().forEach((name, entry) -> {
            List<Map<String, Object>> columns = new ArrayList<>();
            for (OverTimeColumn c : v.overTime()) {
                if (!c.entry().equals(name)) continue;
                Map<String, Object> column = new LinkedHashMap<>();
                column.put("column", c.column());
                column.put("unit", c.inMeasureUnit() ? v.unitByMeasure().get(entry.of()) : null);
                column.put("role", c.role().stored());
                column.put("meaning", c.meaning());
                if (c.explainsUnclassified()) column.put("explainsUnclassified", true);
                columns.add(column);
            }
            Map<String, Object> cited = new LinkedHashMap<>();
            cited.put("entry", name);
            cited.put("of", entry.of());
            cited.put("period", cited(entry.period(), v.e().zone()));
            cited.put("horizon", entry.horizon());
            if (entry.season() != null) cited.put("season", entry.season().cited());
            cited.put("definition", overTimeDefinition(entry, v.e().zone()));
            if (entry.preset() != null && !entry.preset().labels().isEmpty())
                cited.put("labels", entry.preset().labels());
            cited.put("columns", columns);
            entries.add(cited);
        });
        return entries;
    }

    /**
     * An over_time entry's rule, in words: {@code series of <of> by <unit> of <column> (<zone>): the <n> complete
     * <unit>s before the sources' coverage, from the group's first <unit>, a <unit> with no row counting 0}, then its
     * preset's rule after {@code ; } (#2249). A season names its months after the count, and for a week how a week is
     * placed in a month (#2333).
     */
    static String overTimeDefinition(OverTime.Entry e, String zone) {
        String unit = e.period().unit();
        String window = e.horizon() == 1 ? "the complete " + unit : "the " + e.horizon() + " complete " + unit + "s";
        if (e.season() != null) window += " of " + e.season().describe();
        String placed = e.season() == null ? "" : OverTime.Season.placement(unit);
        String series = "series of " + e.of() + " by " + unit + " of " + e.period().column() + " (" + zone + "): "
            + window + " before the sources' coverage" + placed + ", from the group's first " + unit + ", a " + unit
            + " with no row counting 0";
        return e.preset() == null ? series : series + "; " + e.preset().describe();
    }

    /** Each across entry in its expanded form (a preset is already its cut) and its output columns, in view order. */
    private static List<Map<String, Object>> acrossCitation(Validated v) {
        Across across = v.m().across();
        List<Map<String, Object>> entries = new ArrayList<>();
        across.entries().forEach((name, measure) -> {
            String definition = acrossDefinition(across, measure);
            List<Map<String, Object>> columns = new ArrayList<>();
            for (AcrossColumn c : v.across()) {
                if (!c.entry().equals(name)) continue;
                Map<String, Object> column = new LinkedHashMap<>();
                column.put("column", c.column());
                column.put("unit", c.unit());
                column.put("role", c.role().stored());
                column.put("meaning", c.meaning());
                columns.add(column);
            }
            Map<String, Object> cited = new LinkedHashMap<>();
            cited.put("entry", name);
            cited.put("definition", definition);
            if (!across.within().isEmpty()) cited.put("within", across.within());
            if (measure instanceof Cut c) cited.put("labels", c.labels());
            cited.put("columns", columns);
            entries.add(cited);
        });
        return entries;
    }

    /** One across entry in its expanded form, among the population {@code within} names. */
    static String acrossDefinition(Across across, AcrossMeasure measure) {
        String scope = across.within().isEmpty() ? "over every group" : "within " + String.join(", ", across.within());
        return switch (measure) {
            case Share s -> "share(" + s.of() + ") " + scope;
            case Rank r -> "rank(" + r.of() + ") " + scope + ", 1 = largest";
            case Cut c -> c.axis().key() + "(" + c.of() + ", bounds " + numbers(c.bounds()) + ", labels "
                + c.labels().stream().collect(Collectors.joining(", ", "[", "]")) + ") " + scope
                + switch (c.axis()) {
                    case WEIGHT -> ", prior mass, null and ≤ 0 unclassified";
                    case HEADCOUNT -> ", prior headcount, null unclassified";
                };
        };
    }

    private static String numbers(List<BigDecimal> values) {
        return values.stream().map(b -> b.stripTrailingZeros().toPlainString())
            .collect(Collectors.joining(", ", "[", "]"));
    }

    /**
     * A measure's definition: its expression, then the rows it is taken over, then each duration it reads with its rule
     * (#2330, {@link #durationsRead}). The one text the Ask cites and a watch compares (#2211), so the two can never
     * drift apart.
     */
    static String measureDefinition(Validated v, String name) {
        return definition(v.m().measures().get(name)) + converted(v, name) + over(v.m(), v.e())
            + durationClauses(v, durationsOf(v, List.of(name)));
    }

    private static String definition(Measure measure) {
        return switch (measure) {
            case Measure.CountRows c -> "count(rows)";
            case Measure.CountColumn c -> "count(" + c.column() + ")";
            case Measure.CountDistinct c -> "count_distinct(" + c.column() + ")";
            case Measure.Aggregate a -> a.fn() + "(" + written(a.expr()) + ")";
            case Measure.Formula f -> "formula(" + written(f.expr()) + ")";
            case Measure.Filtered f -> definition(f.measure()) + " filter (" + written(f.where()) + ")";
        };
    }

    /** Filters as written, joined by {@code and}, each value as {@link #writtenValue} writes it. */
    private static String written(List<ViewFilter> filters) {
        return String.join(" and ", filters.stream().map(f -> f.column() + f.op() + writtenValue(f.value())).toList());
    }

    /**
     * A filter's value in a definition: bare, unless it holds what separates filters there — a closing bracket, a comma,
     * {@code " and "}, the {@code ;} before a duration's clause (#2330) — or a quote; then in quotes, a quote doubled.
     * So two different metrics never read the same definition, which a watch compares (#2211): {@code filter (a=1)
     * where b=2)} is not {@code filter (a='1) where b=2)')}.
     */
    private static String writtenValue(String value) {
        boolean bare = value.indexOf(')') < 0 && value.indexOf(',') < 0 && value.indexOf('\'') < 0
            && value.indexOf(';') < 0 && !value.contains(" and ");
        return bare ? value : "'" + value.replace("'", "''") + "'";
    }

    /**
     * The rows a measure is taken over: {@code where} as written, the dimensions, the grain in its zone, joined by
     * {@code , }; empty for every row.
     */
    private static String rows(MetricManifest m, EntityColumns e) {
        List<String> parts = new ArrayList<>();
        if (!m.where().isEmpty()) parts.add("where " + written(m.where()));
        if (!m.by().isEmpty()) parts.add("by " + String.join(", ", m.by()));
        if (m.grain() != null) parts.add("by " + m.grain().unit() + " of " + m.grain().column() + ", " + e.zone());
        return String.join(", ", parts);
    }

    /** {@link #rows} as a definition writes them after its expression: {@code  where …}, else {@code , by …}. */
    private static String over(MetricManifest m, EntityColumns e) {
        String rows = rows(m, e);
        if (rows.isEmpty()) return "";
        return (m.where().isEmpty() ? ", " : " ") + rows;
    }

    /** An expression as a reader writes it; a nested operation keeps its parentheses. */
    public static String written(MetricExpr e) {
        return written(e, UnaryOperator.identity());
    }

    /** {@link #written(MetricExpr)}, each {@link MeasureRef} by the name {@code ref} gives it (#2304). */
    private static String written(MetricExpr e, UnaryOperator<String> ref) {
        return switch (e) {
            case Column c -> c.name();
            case MeasureRef r -> ref.apply(r.name());
            case Literal n -> n.value().toPlainString();
            case Neg n -> "-" + writtenOperand(n.e(), ref);
            case Binary b -> writtenOperand(b.l(), ref) + " " + b.op() + " " + writtenOperand(b.r(), ref);
            case Call c -> c.fn() + "(" + String.join(", ", c.args().stream().map(a -> written(a, ref)).toList()) + ")";
        };
    }

    private static String writtenOperand(MetricExpr e, UnaryOperator<String> ref) {
        return e instanceof Binary || e instanceof Neg ? "(" + written(e, ref) + ")" : written(e, ref);
    }

    static MetricSelect select(Validated v) {
        MetricManifest m = v.m();
        EntityColumns e = v.e();
        List<String> dimensions = m.by().stream().map(SqlIdentifiers::quoteIdent).toList();
        List<String> groupBy = new ArrayList<>(dimensions);
        String grainSql = null;
        if (m.grain() != null) {
            String expression = grainExpression(m.grain(), e);
            grainSql = expression + " AS " + quoteIdent(m.grain().unit());
            groupBy.add(expression);
        }
        return new MetricSelect(dimensions, grainSql, measureSql(v), disputedSql(m, e), fromView(m, e),
            inlined(m.where(), e), groupBy);
    }

    /**
     * What the metric reads its rows from: the entity view, or, when it declares durations (#2330), one subselect over
     * it adding each as a column of its rows, {@code (SELECT *, <duration> AS "<name>", … FROM <view>) r}. PostgreSQL
     * pulls a plain subselect up into its parent, so the grouped SELECT, {@code over_time} and {@code periods} read
     * the same rows.
     */
    private static String fromView(MetricManifest m, EntityColumns e) {
        return from(m, e, EntityViewCompiler.viewName(m.entity()));
    }

    /** {@link #fromView} over {@code relation}, which has the columns of the Entity's view (#2720). */
    static String from(Validated v, String relation) {
        return from(v.m(), v.e(), relation);
    }

    private static String from(MetricManifest m, EntityColumns e, String view) {
        if (!m.durations().declared()) return view;
        List<String> columns = m.durations().entries().values().stream()
            .map(d -> durationSql(d, e) + " AS " + quoteIdent(d.name())).toList();
        return "(SELECT *, " + String.join(", ", columns) + " FROM " + view + ") r";
    }

    /**
     * One duration's SQL: its {@code to} day less its {@code from} day, a whole number of days, negative when
     * {@code to} comes first, each day the column's in the entity's zone ({@link #day}). An empty {@code from} is an
     * empty duration; an empty {@code to} too under {@code open: empty}, the day of the coverage the build set
     * ({@link OverTimeSql#coverage}, NULL outside a build) under {@code open: coverage}, an uncorrelated subquery
     * PostgreSQL computes once per statement. Never the clock.
     */
    static String durationSql(Duration d, EntityColumns e) {
        String fromType = e.pgTypes().get(d.from());
        String toType = e.pgTypes().get(d.to());
        return switch (d.open()) {
            case EMPTY -> closedDurationSql(d.from(), fromType, d.to(), toType, e.zone());
            case COVERAGE -> "coalesce(" + day(d.to(), toType, e.zone()) + ", (SELECT (" + OverTimeSql.coverage()
                + " AT TIME ZONE " + quoteLiteral(e.zone()) + ")::date)) - " + day(d.from(), fromType, e.zone());
        };
    }

    /**
     * A closed duration's SQL: {@code to}'s day less {@code from}'s, a whole number of days, negative when {@code to}
     * comes first, empty when either is ({@link #day}). The one rule of a metric's {@code open: empty} duration and of an
     * Entity's duration (#2399), each column typed as the entity's view types it, {@code zone} the entity's as SQL names
     * it.
     */
    public static String closedDurationSql(String from, String fromType, String to, String toType, String zone) {
        return day(to, toType, zone) + " - " + day(from, fromType, zone);
    }

    /**
     * A column's calendar day in the entity's zone, as {@code periods} reads a row's: a date is its own day, a
     * timestamp's is its {@link #grainExpression}'s.
     */
    private static String day(String column, String type, String zone) {
        if (ColumnKind.ofType(type) == ColumnKind.DATE) return quoteIdent(column);
        return "(" + grainExpression("day", column, type, zone) + ")::date";
    }

    /** Filters as SQL, each typed by its entity column: the metric's {@code where} and a measure's own. */
    private static List<String> inlined(List<ViewFilter> filters, EntityColumns e) {
        return filters.stream().map(f -> FilterSql.inlined(inZone(f, e), e.pgTypes().get(f.column()))).toList();
    }

    /**
     * The filter, its date or time with no offset against a timestamp column read in the entity's zone (#2711), as the
     * grain, the windows and the durations read the row: midnight of the day there, the first when a clock change gives
     * it two, so the day is whole. Any other filter as it is, and one at the edge of the calendar too ({@code
     * 9999-12-31}, no bound meant): its instant would be in no year a date is written in.
     */
    static ViewFilter inZone(ViewFilter f, EntityColumns e) {
        if (e.zone().equals("UTC") || f.op().equals("~") || !f.temporalOperand()
            || ColumnKind.ofType(e.pgTypes().get(f.column())) != ColumnKind.DATETIME) return f;
        LocalDateTime clock = TemporalText.clock(f.value());
        if (clock == null) return f;
        OffsetDateTime at = clock.atZone(ZoneId.of(e.zone())).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
        return at.getYear() < 1 || at.getYear() > 9999 ? f : new ViewFilter(f.column(), f.op(), at.toInstant().toString());
    }

    /**
     * The view's SELECT: {@link #select}'s when the metric declares no {@code across}, {@code over_time} or
     * {@code periods}. Otherwise that SELECT is {@code g}, one row per group, {@code go} when {@link #overTime} adds its
     * series to it, {@code gp} (then {@code gf}) when {@link #periods} adds its windows (then their formulas) after
     * them, and window functions place each group among its peers (#2161), partitioned by
     * {@code within} (absent: the whole view is one population). A cut takes three levels, its internal columns
     * numbered by its index so that no two cuts collide, and none an output name, which never starts with {@code _}:
     * {@code a} its weight {@code _w<i>} (the value when above zero for a pareto, any value for a quantile: its
     * population, in the measure's own type: peers and order follow the value itself), {@code b} its prior mass
     * {@code _before<i>} (the weight strictly before the group's tie peers: the running sum to its last peer less its
     * peers' own, two peer-defined frames; an {@code EXCLUDE GROUP} frame would be summed again for every row, the
     * square of the population; for a quantile, their number, {@code rank() - 1}), {@code c} its
     * class {@code _label<i>}. Every sum of a weight is of its {@code numeric} form, so no sum depends on the order it
     * adds in; that form is PostgreSQL's cast, which keeps 6 significant digits of a {@code real} and 15 of a
     * {@code double}. A row's {@code _disputed} is its partition's: every value it places depends on all of it.
     * The windows live inside the view, so a reader's WHERE filters placed rows and never the population. The grouped
     * SELECT and the whole statement are each held to {@link #MAX_SQL}, a refusal naming the part that passes it.
     */
    static String sql(Validated v) {
        MetricSelect select = select(v);
        String grouped = select.toSql();
        if (grouped.length() > MAX_SQL)
            throw new IllegalArgumentException("spec.measures: the metric expands past 64 KiB of SQL; "
                + "reference fewer measures");
        boolean across = v.m().across().declared();
        boolean overTime = v.m().overTime().declared();
        boolean periods = v.m().periods().declared();
        if (!across && !overTime && !periods) return grouped;
        StringBuilder with = new StringBuilder("WITH g AS (").append(grouped).append(")");
        if (overTime) overTime(v, select, with);
        String base = overTime ? "go" : "g";
        if (periods) base = periods(v, select, with, base);
        String sql = across ? across(v, with, base) : with.append(" SELECT ")
            .append(String.join(", ", plainColumns(v))).append(" FROM ").append(base).toString();
        if (sql.length() > MAX_SQL) throw new IllegalArgumentException(tooLong(across, overTime, periods));
        return sql;
    }

    /** The statement's refusal past {@link #MAX_SQL}, naming every part the metric declares beside its measures. */
    private static String tooLong(boolean across, boolean overTime, boolean periods) {
        List<String> parts = new ArrayList<>();
        if (across) parts.add("across");
        if (overTime) parts.add("over_time");
        if (periods) parts.add("periods");
        return listed(parts.stream().map(part -> "spec." + part).toList()) + ": the metric and its " + listed(parts)
            + " entries expand past 64 KiB of SQL; declare fewer entries or reference fewer measures";
    }

    /** {@code a}, {@code a and b}, {@code a, b and c}. */
    private static String listed(List<String> parts) {
        if (parts.size() == 1) return parts.getFirst();
        return String.join(", ", parts.subList(0, parts.size() - 1)) + " and " + parts.getLast();
    }

    /**
     * {@code spec.over_time} (#2248): each entry's series ({@link OverTimeSql}) after {@code g}, then {@code go},
     * {@code g} with every entry's columns, named as {@link Validated#overTime} names them.
     */
    private static void overTime(Validated v, MetricSelect select, StringBuilder with) {
        List<String> columns = new ArrayList<>();
        List<String> joins = new ArrayList<>();
        int i = 0;
        for (OverTime.Entry e : v.m().overTime().entries().values()) {
            for (String cte : OverTimeSql.ctes(select, e, i, e.statistics(), v.e())) with.append(", ").append(cte);
            columns.addAll(OverTimeSql.columns(e, i, e.statistics()));
            joins.add(OverTimeSql.join(i, select.dimensions()));
            i++;
        }
        with.append(", go AS (SELECT g.*, ").append(String.join(", ", columns)).append(" FROM g")
            .append(String.join("", joins)).append(")");
    }

    /**
     * {@code spec.periods} (#2304): each entry's windows ({@link PeriodsSql}) after {@code base} ({@code g}, or
     * {@code go} with over_time), then {@code gp}, the base with every entry's sides and proofs, then {@code gf},
     * {@code gp} with the entries' formulas, which read the sides by name, when any entry declares one; columns named as
     * {@link Validated#periods} names them. Returns the last one's name, the base of what follows.
     */
    private static String periods(Validated v, MetricSelect select, StringBuilder with, String base) {
        List<String> keys = select.dimensions().stream().map(key -> base + "." + key).toList();
        List<String> columns = new ArrayList<>();
        List<String> formulas = new ArrayList<>();
        List<String> joins = new ArrayList<>();
        int i = 0;
        for (Periods.Entry e : v.m().periods().entries().values()) {
            for (String cte : PeriodsSql.ctes(select, e, i, v)) with.append(", ").append(cte);
            columns.addAll(PeriodsSql.columns(e, i, v));
            formulas.addAll(PeriodsSql.formulas(e, v));
            joins.add(PeriodsSql.join(i, keys));
            i++;
        }
        with.append(", gp AS (SELECT ").append(base).append(".*, ").append(String.join(", ", columns)).append(" FROM ")
            .append(base).append(String.join("", joins)).append(")");
        if (formulas.isEmpty()) return "gp";
        with.append(", gf AS (SELECT gp.*, ").append(String.join(", ", formulas)).append(" FROM gp)");
        return "gf";
    }

    /** A metric's columns with no across: the keys, then the values ({@link #valueColumns}), then {@code _disputed}. */
    private static List<String> plainColumns(Validated v) {
        List<String> select = new ArrayList<>();
        for (String key : groupKeys(v.m())) select.add(quoteIdent(key));
        for (String value : valueColumns(v)) select.add(quoteIdent(value));
        select.add(DISPUTED);
        return select;
    }

    /**
     * {@link #sql} over {@code base} ({@code g}, {@code go} with the over_time columns, {@code gp} or {@code gf} with
     * the periods ones): each entry's values, named by its own columns of {@link Validated#across} in their view order.
     * An entry reads a measure, never a series or a window.
     */
    private static String across(Validated v, StringBuilder sql, String base) {
        MetricManifest m = v.m();
        List<String> within = m.across().within().stream().map(SqlIdentifiers::quoteIdent).toList();
        String population = window(within);
        List<String> weights = new ArrayList<>();
        List<String> priors = new ArrayList<>();
        List<String> classes = new ArrayList<>();
        List<String> select = new ArrayList<>();
        for (String key : groupKeys(m)) select.add(quoteIdent(key));
        for (String measure : m.measures().keySet()) select.add(quoteIdent(measure));
        m.across().entries().forEach((name, entry) -> {
            String of = quoteIdent(entry.of());
            List<AcrossColumn> columns = v.across().stream().filter(column -> column.entry().equals(name)).toList();
            List<String> values = switch (entry) {
                case Share s -> {
                    String total = "sum(" + of + ")" + population;
                    yield List.of("CASE WHEN " + total + " > 0 THEN 100 * " + of + "::numeric / " + total
                        + "::numeric END", total);
                }
                case Rank r -> List.of("CASE WHEN " + of + " IS NOT NULL THEN rank()"
                    + window(within, "ORDER BY " + of + " DESC NULLS LAST") + " END", "count(" + of + ")" + population);
                case Cut c -> cut(c, within, weights, priors, classes,
                    columns.stream().anyMatch(column -> column.role() == AcrossColumns.Role.CLASS_SHARE));
            };
            if (values.size() != columns.size())
                throw new IllegalStateException("the across entry " + name + " compiles " + values.size()
                    + " values for " + columns.size() + " columns");
            for (int i = 0; i < values.size(); i++)
                select.add(values.get(i) + " AS " + quoteIdent(columns.get(i).column()));
        });
        for (OverTimeColumn c : v.overTime()) select.add(quoteIdent(c.column()));
        for (PeriodColumn c : v.periods()) select.add(quoteIdent(c.column()));
        select.add("sum(" + DISPUTED + ")" + population + "::bigint AS " + DISPUTED);
        String from = base;
        if (!weights.isEmpty()) {
            sql.append(", a AS (SELECT " + base + ".*, ").append(String.join(", ", weights)).append(" FROM " + base + ")")
                .append(", b AS (SELECT a.*, ").append(String.join(", ", priors)).append(" FROM a)")
                .append(", c AS (SELECT b.*, ").append(String.join(", ", classes)).append(" FROM b)");
            from = "c";
        }
        return sql.append(" SELECT ").append(String.join(", ", select)).append(" FROM ").append(from).toString();
    }

    /**
     * A cut's values, in its columns' order. Its weight, prior mass and class each join their level: {@code weights}
     * for {@code a}, {@code priors} for {@code b}, {@code classes} for {@code c}; their columns are numbered by the
     * cuts before it. Each level reads one relation, so a column needs no qualifier: the base's name ({@code g}, or
     * {@code go} with over_time) is {@link #sql}'s alone (#2249). The class share only when {@code carried}: a cut over
     * a measure that does not add up has none (#2392).
     */
    private static List<String> cut(Cut c, List<String> within, List<String> weights, List<String> priors,
                                    List<String> classes, boolean carried) {
        int i = weights.size();
        String of = quoteIdent(c.of());
        String population = window(within);
        String w = quoteIdent("_w" + i);
        String before = quoteIdent("_before" + i);
        String label = quoteIdent("_label" + i);
        String weight = "sum(" + w + "::numeric)";
        String descending = "ORDER BY " + w + " DESC NULLS LAST";
        // the population (w not null), then what lies strictly before the group's tie peers: their value or their number
        String member = switch (c.axis()) {
            case WEIGHT -> "CASE WHEN " + of + " > 0 THEN " + of + " END";
            case HEADCOUNT -> of;
        };
        String prior = switch (c.axis()) {
            case WEIGHT -> "(" + weight + window(within, descending) + " - " + weight
                + window(within, descending + " RANGE BETWEEN CURRENT ROW AND CURRENT ROW") + ") / " + weight + population;
            case HEADCOUNT -> "(rank()" + window(within, descending) + " - 1)::numeric / count(" + w + ")" + population;
        };
        weights.add(member + " AS " + w);
        priors.add("CASE WHEN " + w + " IS NOT NULL THEN 100 * " + prior + " END AS " + before);
        classes.add(classOf(c.bounds(), c.labels(), before) + " AS " + label);
        List<String> inClass = new ArrayList<>(within);
        inClass.add(label);
        String byClass = window(inClass);
        String classified = "CASE WHEN " + label + " IS NOT NULL THEN ";
        // a weight is positive; a headcount's values may not be, so its class share follows share:'s contract
        String shared = switch (c.axis()) {
            case WEIGHT -> classified;
            case HEADCOUNT -> "CASE WHEN " + label + " IS NOT NULL AND " + weight + population + " > 0 THEN ";
        };
        List<String> values = new ArrayList<>(List.of(label, before,
            classified + "count(*)" + byClass + " END",
            classified + "100 * count(*)" + byClass + "::numeric / count(" + w + ")" + population + " END"));
        if (carried) values.add(shared + "100 * " + weight + byClass + " / " + weight + population + " END");
        values.add("count(" + w + ")" + population);
        values.add("count(*)" + population + " - count(" + w + ")" + population);
        return values;
    }

    /** A window partitioned by {@code keys} when there are any: the whole view is one partition otherwise. */
    private static String window(List<String> keys) {
        return windowClause(keys, List.of());
    }

    /** {@link #window(List)}, ordered by {@code order}. */
    private static String window(List<String> keys, String order) {
        return windowClause(keys, List.of(order));
    }

    /** The one builder of both: {@code PARTITION BY keys} when there are any, then {@code order} (none or one). */
    private static String windowClause(List<String> keys, List<String> order) {
        List<String> clauses = new ArrayList<>();
        if (!keys.isEmpty()) clauses.add("PARTITION BY " + String.join(", ", keys));
        clauses.addAll(order);
        return " OVER (" + String.join(" ", clauses) + ")";
    }

    /**
     * The first label whose bound {@code value} is below, the last past every bound, none for a null value: a cut's
     * class by its prior mass, a preset's by its statistic (#2249).
     */
    static String classOf(List<BigDecimal> bounds, List<String> labels, String value) {
        StringBuilder sql = new StringBuilder("CASE WHEN ").append(value).append(" IS NULL THEN NULL");
        for (int i = 0; i < bounds.size(); i++)
            sql.append(" WHEN ").append(value).append(" < ").append(bounds.get(i).toPlainString())
                .append(" THEN ").append(quoteLiteral(labels.get(i)));
        return sql.append(" ELSE ").append(quoteLiteral(labels.getLast())).append(" END").toString();
    }

    /** The grain of a column, by its catalogued type, in the entity's business zone. */
    static String grainExpression(Grain grain, EntityColumns e) {
        return grainExpression(grain.unit(), grain.column(), e.pgTypes().get(grain.column()), e.zone());
    }

    /** {@link #grainExpression(Grain, EntityColumns)} of one column of {@code type}, in {@code zone}. */
    private static String grainExpression(String grainUnit, String grainColumn, String type, String sqlZone) {
        String unit = quoteLiteral(grainUnit);
        String column = quoteIdent(grainColumn);
        String zone = quoteLiteral(sqlZone);
        if (ColumnKind.ofType(type) == ColumnKind.DATE)
            return "date_trunc(" + unit + ", " + column + "::timestamp)::date";
        String t = PRECISION.matcher(type.toLowerCase(Locale.ROOT)).replaceAll("");
        boolean zoned = t.startsWith("timestamptz") || t.startsWith("timestamp with time zone");
        String instant = zoned ? column : "(" + column + " AT TIME ZONE 'UTC')";
        return "date_trunc(" + unit + ", " + instant + " AT TIME ZONE " + zone + ")";
    }

    /** Each measure's SQL; a formula is expanded inline from the SQL of the measures it names, never by alias. */
    private static LinkedHashMap<String, String> measureSql(Validated v) {
        Map<String, String> done = new HashMap<>();
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (String name : v.m().measures().keySet()) out.put(name, measureSql(v, name, done));
        return out;
    }

    private static String measureSql(Validated v, String name, Map<String, String> done) {
        String known = done.get(name);
        if (known != null) return known;
        MetricManifest m = v.m();
        String sql = inDeclaredUnit(v, name, switch (m.measures().get(name)) {
            case Measure.Formula f -> sql(f.expr(), ref ->
                m.measures().get(ref) instanceof Measure.Formula
                    ? "(" + measureSql(v, ref, done) + ")" : measureSql(v, ref, done));
            case Measure.Filtered f -> filteredSql(f, v.e());
            case Measure.Plain p -> aggregateSql(p);
        });
        if (sql.length() > MAX_SQL)
            throw new IllegalArgumentException("spec.measures." + name
                + ": the formula expands past 64 KiB of SQL; reference fewer measures");
        done.put(name, sql);
        return sql;
    }

    /**
     * #2507: {@code sql}, measure {@code name}'s figure over the column's unit, in the unit the measure declares — the
     * result converted, so its expression's numbers stay in the column's unit; as it is when there is nothing to convert
     * (a formula's measures are converted already).
     */
    private static String inDeclaredUnit(Validated v, String name, String sql) {
        Converted c = v.conversionByMeasure().get(name);
        return c == null ? sql : UnitSql.fixed(sql, c.conversion());
    }

    /**
     * #2507: how measure {@code name}'s figure is converted, as its definition says it — {@code " converted from kg to
     * t"}, empty when it is not: what the Ask cites and a watch compares changes with the conversion, so a figure moved
     * by a unit is never compared with one before it (#2211).
     */
    private static String converted(Validated v, String name) {
        Converted c = v.conversionByMeasure().get(name);
        return c == null ? "" : " converted from " + c.from() + " to " + c.to();
    }

    /**
     * A measure over the group's rows that pass its own filters (#2299), {@code spec.where}'s SQL. Over no such row a
     * count is 0 and so is a sum, written: PostgreSQL's sum over nothing is null; a sum of matched empty values stays
     * null; an average, a min or a max over nothing stays null.
     */
    private static String filteredSql(Measure.Filtered f, EntityColumns e) {
        return filteredSql(f.measure(), inlined(f.where(), e));
    }

    /**
     * The one writer of a measure over the group's rows that pass every condition: over none, a count is 0 and so is
     * a sum, written; a sum of empty values stays null.
     */
    private static String filteredSql(Measure.Plain measure, List<String> conditions) {
        String filter = " FILTER (WHERE " + String.join(" AND ", conditions) + ")";
        String aggregate = aggregateSql(measure) + filter;
        return measure instanceof Measure.Aggregate a && a.fn().equals("sum")
            ? "CASE WHEN count(*)" + filter + " = 0 THEN 0 ELSE " + aggregate + " END"
            : aggregate;
    }

    /**
     * A periods entry's measure (#2304), a count or a sum, filtered or not, over the group's rows inside a window: the
     * {@code window} condition, then the measure's own filters, as {@link #filteredSql} writes a filtered measure — 0
     * over no such row, a sum of empty values null — in the unit the measure declares (#2507).
     */
    static String windowSql(Validated v, String name, String window) {
        return inDeclaredUnit(v, name, switch (v.m().measures().get(name)) {
            case Measure.Filtered f -> {
                List<String> conditions = new ArrayList<>(List.of(window));
                conditions.addAll(inlined(f.where(), v.e()));
                yield filteredSql(f.measure(), conditions);
            }
            case Measure.Plain p -> filteredSql(p, List.of(window));
            case Measure.Formula f -> throw new IllegalStateException("a formula is never read over a window");
        });
    }

    /** A count or an aggregate over the group's rows. */
    private static String aggregateSql(Measure.Plain measure) {
        return switch (measure) {
            case Measure.CountRows c -> "count(*)";
            case Measure.CountColumn c -> "count(" + quoteIdent(c.column()) + ")";
            case Measure.CountDistinct c -> "count(DISTINCT " + quoteIdent(c.column()) + ")";
            case Measure.Aggregate a -> a.fn() + "(" + sql(a.expr()) + ")";
        };
    }

    /**
     * Rows whose {@code _conflicts} names a column the metric reads (measured, filtered, grouped, or the date an
     * {@code over_time} or {@code periods} entry places a row by) and that is not a match key. A duration (#2330) is no
     * column of the entity, so {@code _conflicts} never names it: it is read as its {@code from} and {@code to}.
     */
    private static String disputedSql(MetricManifest m, EntityColumns e) {
        Set<String> read = columnsRead(m);
        read.removeAll(e.matchColumns());
        if (read.isEmpty()) return "0::bigint AS " + DISPUTED;
        return "count(*) FILTER (WHERE " + quoteIdent("_conflicts") + " ?| ARRAY["
            + String.join(", ", read.stream().map(SqlIdentifiers::quoteLiteral).toList()) + "]) AS " + DISPUTED;
    }

    /**
     * The entity columns {@code m} reads anywhere — measured, filtered, grouped, or placing a row in time —, a duration
     * as its two dates.
     */
    static Set<String> columnsRead(MetricManifest m) {
        Set<String> named = new LinkedHashSet<>();
        m.measures().values().forEach(measure -> readColumns(measure, named));
        sharedColumns(m, named);
        return entityColumns(m, named);
    }

    /** What every measure reads beside its own columns: {@code spec.where}'s, the groups', and what places a row in time. */
    private static void sharedColumns(MetricManifest m, Set<String> named) {
        m.where().forEach(f -> named.add(f.column()));
        named.addAll(m.by());
        if (m.grain() != null) named.add(m.grain().column());
        m.overTime().entries().values().forEach(o -> named.add(o.period().column()));
        m.periods().entries().values().forEach(p -> named.add(p.on()));
    }

    private static Set<String> entityColumns(MetricManifest m, Set<String> named) {
        return named.stream().flatMap(column -> dated(m, column)).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** The entity columns {@link #within} and {@link #from} name: those of every filter, and of every duration. */
    static Set<String> columnsTested(MetricManifest m) {
        Stream<ViewFilter> filters = Stream.concat(m.where().stream(), m.measures().values().stream()
            .flatMap(x -> x instanceof Measure.Filtered f ? f.where().stream() : Stream.empty()));
        return Stream.concat(filters.map(ViewFilter::column), m.durations().entries().keySet().stream())
            .flatMap(column -> dated(m, column)).collect(Collectors.toSet());
    }

    /** The entity columns {@code column} is: its two dates for a duration, itself otherwise. */
    private static Stream<String> dated(MetricManifest m, String column) {
        return m.durations().of(column).map(d -> Stream.of(d.from(), d.to())).orElseGet(() -> Stream.of(column));
    }

    /**
     * #2720: the condition under which a row the Entity left out would have entered the result: {@code spec.where}, and
     * the filters of one measure at least. A filter on a value the row misses decides nothing, so it leaves the row in.
     */
    static String within(Validated v, EntityLeftOutSql entity) {
        return passes(v, v.m().where(), entity) + " AND " + anyOf(plain(v.m()).map(m -> passes(v, m, entity)).toList());
    }

    /**
     * #2720: {@link #within} for a row missing the value of {@code column} (SQL) alone: it matters to the measures that
     * read it, each within its own filters; what {@code spec.where}, the groups or a period read, every measure reads.
     */
    static String withinReading(Validated v, String column, EntityLeftOutSql entity) {
        MetricManifest m = v.m();
        return passes(v, m.where(), entity) + " AND " + anyOf(plain(m).map(measure -> {
            Set<String> read = new LinkedHashSet<>();
            sharedColumns(m, read);
            readColumns(measure, read);
            return "(" + oneOf(column, entity.dependencies(entityColumns(m, read))) + " AND " + passes(v, measure, entity) + ")";
        }).toList());
    }

    /** The measures over the rows: a formula is over them. */
    private static Stream<Measure> plain(MetricManifest m) {
        return m.measures().values().stream().filter(x -> !(x instanceof Measure.Formula));
    }

    private static String passes(Validated v, Measure measure, EntityLeftOutSql entity) {
        return measure instanceof Measure.Filtered f ? passes(v, f.where(), entity) : "true";
    }

    private static String passes(Validated v, List<ViewFilter> filters, EntityLeftOutSql entity) {
        return filters.isEmpty() ? "true"
            : filters.stream().map(f -> undecided(v, f, entity)).collect(Collectors.joining(" AND ", "(", ")"));
    }

    private static String anyOf(List<String> conditions) {
        return conditions.isEmpty() ? "true" : "(" + String.join(" OR ", conditions) + ")";
    }

    private static String oneOf(String column, Set<String> names) {
        return column + " = ANY(ARRAY[" + names.stream().map(SqlIdentifiers::quoteLiteral).collect(Collectors.joining(", "))
            + "]::text[])";
    }

    private static String undecided(Validated v, ViewFilter f, EntityLeftOutSql entity) {
        return "((" + inlined(List.of(f), v.e()).getFirst() + ") OR " + entity.anyLost(dated(v.m(), f.column()).toList()) + ")";
    }

    /** The entity columns a measure reads; a formula reads measures, which are read on their own. */
    private static void readColumns(Measure measure, Set<String> read) {
        switch (measure) {
            case Measure.CountRows c -> { }
            case Measure.CountColumn c -> read.add(c.column());
            case Measure.CountDistinct c -> read.add(c.column());
            case Measure.Aggregate a -> MetricValidator.leaves(a.expr()).forEach(leaf -> {
                if (leaf instanceof Column c) read.add(c.name());
            });
            case Measure.Formula f -> { }
            case Measure.Filtered f -> {
                readColumns(f.measure(), read);
                f.where().forEach(w -> read.add(w.column()));
            }
        }
    }

    /** One expression, rendered. Formulas are expanded before this, so a {@link MeasureRef} here is a bug. */
    public static String sql(MetricExpr e) {
        return sql(e, name -> {
            throw new IllegalStateException("a measure reference reached the renderer unexpanded");
        });
    }

    /**
     * One expression, rendered, each {@link MeasureRef} as {@code measure} renders its name: a metric's formula over its
     * measures, an Entity's over its row's columns (#2300).
     */
    public static String sql(MetricExpr e, UnaryOperator<String> measure) {
        return switch (e) {
            case Column c -> quoteIdent(c.name());
            case MeasureRef r -> measure.apply(r.name());
            case Literal n -> n.value().toPlainString();
            case Neg n -> "-" + operand(n.e(), measure);
            // the one division rule: decimal, and a zero divisor is a null, never an error
            case Binary b when b.op() == '/' ->
                "(" + sql(b.l(), measure) + ")::numeric / nullif((" + sql(b.r(), measure) + ")::numeric, 0)";
            case Binary b -> operand(b.l(), measure) + " " + b.op() + " " + operand(b.r(), measure);
            case Call c when c.fn().equals("least") || c.fn().equals("greatest") -> emptyWhenAnyIs(c, measure);
            case Call c -> c.fn() + "(" + arguments(c, measure) + ")";
        };
    }

    /**
     * {@code least} or {@code greatest}, empty when one operand is (#2342): PostgreSQL's skip a NULL, so
     * {@code greatest(x, 0)} would write 0 where {@code x} is unknown. Each operand is rendered twice, once to test it.
     */
    private static String emptyWhenAnyIs(Call c, UnaryOperator<String> measure) {
        String anyEmpty = String.join(" OR ", c.args().stream().map(a -> "(" + sql(a, measure) + ") IS NULL").toList());
        return "(CASE WHEN " + anyEmpty + " THEN NULL ELSE " + c.fn() + "(" + arguments(c, measure) + ") END)";
    }

    /** A nested operation keeps its place under its parent. */
    private static String operand(MetricExpr e, UnaryOperator<String> measure) {
        String sql = sql(e, measure);
        return e instanceof Binary || e instanceof Neg ? "(" + sql + ")" : sql;
    }

    /** {@code round} casts its first argument to numeric, so the two-argument form exists for a double too. */
    private static String arguments(Call c, UnaryOperator<String> measure) {
        List<String> rendered = new ArrayList<>();
        for (int i = 0; i < c.args().size(); i++) {
            String arg = sql(c.args().get(i), measure);
            rendered.add(i == 0 && c.fn().equals("round") ? "(" + arg + ")::numeric" : arg);
        }
        return String.join(", ", rendered);
    }
}
