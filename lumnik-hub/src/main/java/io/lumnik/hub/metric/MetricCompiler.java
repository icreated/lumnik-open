package io.lumnik.hub.metric;

import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.AcrossColumns.AcrossColumn;
import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.AcrossMeasure.Rank;
import io.lumnik.hub.metric.AcrossMeasure.Share;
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
import io.lumnik.hub.sql.HubRelations;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.view.FilterSql;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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
     * step.
     */
    static final int MAX_SQL = 64 * 1024;

    /** The column every metric view ends with: how many disputed rows each group counts. Never on a card. */
    public static final String DISPUTED_COLUMN = "_disputed";

    private static final String GRANT_TAG = "$lumnik_metric$";
    private static final String DISPUTED = quoteIdent(DISPUTED_COLUMN);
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
            + " AND g.definition_version = " + version + " AND g.current"));
        statements.addAll(EntityViewCompiler.grantStatements(view, GRANT_TAG));
        return List.copyOf(statements);
    }

    /**
     * What a build runs, its two parameters the generation's id and its tenant: one point per row of the compute view,
     * its dimensions and grain as their text, each value column ({@link #valueColumns}) as the JSON of its own value (a
     * number keeps every digit, a {@code real} its shortest exact form, a class label is a string), a null staying a
     * JSON null; and the key an Entity joining it looks the point up by ({@link PointKey}, #2288), from its {@code by}
     * columns as the compute view types them ({@code types}).
     */
    public static String pointsInsert(Validated v, Map<String, String> types) {
        MetricManifest m = v.m();
        String joinKey = m.by().isEmpty() ? "NULL" : PointKey.digest(m.by().stream()
            .map(key -> PointKey.canonical(quoteIdent(key), typeOf(types, key))).toList());
        String groupKey = String.join(", ", groupKeys(m).stream()
            .map(key -> quoteLiteral(key) + ", " + quoteIdent(key) + "::text").toList());
        String values = String.join(", ", valueColumns(v).stream()
            .map(value -> quoteLiteral(value) + ", to_jsonb(" + quoteIdent(value) + ")").toList());
        return "INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, disputed, join_key) "
            + "SELECT ?, ?, jsonb_build_object(" + groupKey + "), jsonb_build_object(" + values + "), " + DISPUTED + ", "
            + joinKey + " FROM " + computeViewName(m.name());
    }

    /**
     * What a point stores in {@code measures}, in view order: the measures, then every {@code across} column. A
     * materialised metric's published view casts each back to its compute view's type.
     */
    static List<String> valueColumns(Validated v) {
        List<String> columns = new ArrayList<>(v.m().measures().keySet());
        for (AcrossColumn c : v.across()) columns.add(c.column());
        for (OverTimeColumn c : v.overTime()) columns.add(c.column());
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
            cited.put("expression", definition(measure));
            cited.put("definition", measureDefinition(v, measure));
            if (measure instanceof Measure.Formula f) cited.put("reads", reads(f));
            measures.add(cited);
        });
        Map<String, Object> citation = new LinkedHashMap<>();
        citation.put("title", m.title());
        if (m.description() != null) citation.put("description", m.description());
        if (m.grain() != null) citation.put("grain", cited(m.grain(), v.e().zone()));
        citation.put("grouped", !m.by().isEmpty() || m.grain() != null);
        citation.put("measures", measures);
        if (m.across().declared()) citation.put("across", acrossCitation(v));
        if (m.overTime().declared()) citation.put("overTime", overTimeCitation(v));
        return citation;
    }

    /** The measures a formula names, in its order, each once (#2303): what a decision unfolds it with. */
    private static List<String> reads(Measure.Formula f) {
        return MetricValidator.leaves(f.expr()).stream().filter(MeasureRef.class::isInstance)
            .map(leaf -> ((MeasureRef) leaf).name()).distinct().toList();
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
     * preset's rule after {@code ; } (#2249).
     */
    static String overTimeDefinition(OverTime.Entry e, String zone) {
        String unit = e.period().unit();
        String window = e.horizon() == 1 ? "the complete " + unit : "the " + e.horizon() + " complete " + unit + "s";
        String series = "series of " + e.of() + " by " + unit + " of " + e.period().column() + " (" + zone + "): "
            + window + " before the sources' coverage, from the group's first " + unit + ", a " + unit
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
     * A measure's definition: its expression, then the rows it is taken over. The one text the Ask cites and a watch
     * compares (#2211), so the two can never drift apart.
     */
    static String measureDefinition(Validated v, Measure measure) {
        return definition(measure) + over(v.m(), v.e());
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
     * {@code " and "} — or a quote; then in quotes, a quote doubled. So two different metrics never read the same
     * definition, which a watch compares (#2211): {@code filter (a=1) where b=2)} is not {@code filter (a='1) where b=2)')}.
     */
    private static String writtenValue(String value) {
        boolean bare = value.indexOf(')') < 0 && value.indexOf(',') < 0 && value.indexOf('\'') < 0
            && !value.contains(" and ");
        return bare ? value : "'" + value.replace("'", "''") + "'";
    }

    /** The rows a measure is taken over: {@code where} as written, the dimensions, the grain in its zone. */
    private static String over(MetricManifest m, EntityColumns e) {
        StringBuilder sb = new StringBuilder();
        if (!m.where().isEmpty()) sb.append(" where ").append(written(m.where()));
        if (!m.by().isEmpty()) sb.append(", by ").append(String.join(", ", m.by()));
        if (m.grain() != null)
            sb.append(", by ").append(m.grain().unit()).append(" of ").append(m.grain().column())
                .append(", ").append(e.zone());
        return sb.toString();
    }

    /** An expression as a reader writes it; a nested operation keeps its parentheses. */
    private static String written(MetricExpr e) {
        return switch (e) {
            case Column c -> c.name();
            case MeasureRef r -> r.name();
            case Literal n -> n.value().toPlainString();
            case Neg n -> "-" + writtenOperand(n.e());
            case Binary b -> writtenOperand(b.l()) + " " + b.op() + " " + writtenOperand(b.r());
            case Call c -> c.fn() + "(" + String.join(", ", c.args().stream().map(MetricCompiler::written).toList()) + ")";
        };
    }

    private static String writtenOperand(MetricExpr e) {
        return e instanceof Binary || e instanceof Neg ? "(" + written(e) + ")" : written(e);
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
        return new MetricSelect(dimensions, grainSql, measureSql(m, e), disputedSql(m, e), EntityViewCompiler.viewName(m.entity()),
            inlined(m.where(), e), groupBy);
    }

    /** Filters as SQL, each typed by its entity column: the metric's {@code where} and a measure's own. */
    private static List<String> inlined(List<ViewFilter> filters, EntityColumns e) {
        return filters.stream().map(f -> FilterSql.inlined(f, e.pgTypes().get(f.column()))).toList();
    }

    /**
     * The view's SELECT: {@link #select}'s when the metric declares neither {@code across} nor {@code over_time}.
     * Otherwise that SELECT is {@code g}, one row per group, {@code go} when {@link #overTime} adds its series to it, and
     * window functions place each group among its peers (#2161), partitioned by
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
        if (!across && !overTime) return grouped;
        StringBuilder with = new StringBuilder("WITH g AS (").append(grouped).append(")");
        if (overTime) overTime(v, select, with);
        String base = overTime ? "go" : "g";
        String sql = across ? across(v, with, base) : with.append(" SELECT ")
            .append(String.join(", ", plainColumns(v))).append(" FROM ").append(base).toString();
        if (sql.length() > MAX_SQL)
            throw new IllegalArgumentException(across && overTime
                ? "spec.across and spec.over_time: the metric and its across and over_time entries expand past 64 KiB "
                    + "of SQL; declare fewer entries or reference fewer measures"
                : across
                ? "spec.across: the metric and its across entries expand past 64 KiB of SQL; declare fewer entries "
                    + "or reference fewer measures"
                : "spec.over_time: the metric and its over_time entries expand past 64 KiB of SQL; declare fewer "
                    + "entries or reference fewer measures");
        return sql;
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

    /** A metric's columns with no across: the keys, then the values ({@link #valueColumns}), then {@code _disputed}. */
    private static List<String> plainColumns(Validated v) {
        List<String> select = new ArrayList<>();
        for (String key : groupKeys(v.m())) select.add(quoteIdent(key));
        for (String value : valueColumns(v)) select.add(quoteIdent(value));
        select.add(DISPUTED);
        return select;
    }

    /**
     * {@link #sql} over {@code base} ({@code g}, or {@code go} with the over_time columns): each entry's values, named
     * by its own columns of {@link Validated#across} in their view order.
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
            List<String> values = switch (entry) {
                case Share s -> {
                    String total = "sum(" + of + ")" + population;
                    yield List.of("CASE WHEN " + total + " > 0 THEN 100 * " + of + "::numeric / " + total
                        + "::numeric END", total);
                }
                case Rank r -> List.of("CASE WHEN " + of + " IS NOT NULL THEN rank()"
                    + window(within, "ORDER BY " + of + " DESC NULLS LAST") + " END", "count(" + of + ")" + population);
                case Cut c -> cut(c, within, weights, priors, classes);
            };
            List<AcrossColumn> columns = v.across().stream().filter(column -> column.entry().equals(name)).toList();
            if (values.size() != columns.size())
                throw new IllegalStateException("the across entry " + name + " compiles " + values.size()
                    + " values for " + columns.size() + " columns");
            for (int i = 0; i < values.size(); i++)
                select.add(values.get(i) + " AS " + quoteIdent(columns.get(i).column()));
        });
        for (OverTimeColumn c : v.overTime()) select.add(quoteIdent(c.column()));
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
     * {@code go} with over_time) is {@link #sql}'s alone (#2249).
     */
    private static List<String> cut(Cut c, List<String> within, List<String> weights, List<String> priors,
                                    List<String> classes) {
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
        return List.of(label, before,
            classified + "count(*)" + byClass + " END",
            classified + "100 * count(*)" + byClass + "::numeric / count(" + w + ")" + population + " END",
            shared + "100 * " + weight + byClass + " / " + weight + population + " END",
            "count(" + w + ")" + population,
            "count(*)" + population + " - count(" + w + ")" + population);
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
        String type = e.pgTypes().get(grain.column());
        String unit = quoteLiteral(grain.unit());
        String column = quoteIdent(grain.column());
        String zone = quoteLiteral(e.zone());
        if (ColumnKind.ofType(type) == ColumnKind.DATE)
            return "date_trunc(" + unit + ", " + column + "::timestamp)::date";
        String t = PRECISION.matcher(type.toLowerCase(Locale.ROOT)).replaceAll("");
        boolean zoned = t.startsWith("timestamptz") || t.startsWith("timestamp with time zone");
        String instant = zoned ? column : "(" + column + " AT TIME ZONE 'UTC')";
        return "date_trunc(" + unit + ", " + instant + " AT TIME ZONE " + zone + ")";
    }

    /** Each measure's SQL; a formula is expanded inline from the SQL of the measures it names, never by alias. */
    private static LinkedHashMap<String, String> measureSql(MetricManifest m, EntityColumns e) {
        Map<String, String> done = new HashMap<>();
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (String name : m.measures().keySet()) out.put(name, measureSql(m, e, name, done));
        return out;
    }

    private static String measureSql(MetricManifest m, EntityColumns e, String name, Map<String, String> done) {
        String known = done.get(name);
        if (known != null) return known;
        String sql = switch (m.measures().get(name)) {
            case Measure.Formula f -> sql(f.expr(), ref ->
                m.measures().get(ref) instanceof Measure.Formula
                    ? "(" + measureSql(m, e, ref, done) + ")" : measureSql(m, e, ref, done));
            case Measure.Filtered f -> filteredSql(f, e);
            case Measure.Plain p -> aggregateSql(p);
        };
        if (sql.length() > MAX_SQL)
            throw new IllegalArgumentException("spec.measures." + name
                + ": the formula expands past 64 KiB of SQL; reference fewer measures");
        done.put(name, sql);
        return sql;
    }

    /**
     * A measure over the group's rows that pass its own filters (#2299), {@code spec.where}'s SQL. Over no such row a
     * count is 0 and so is a sum, written: PostgreSQL's sum over nothing is null; a sum of matched empty values stays
     * null; an average, a min or a max over nothing stays null.
     */
    private static String filteredSql(Measure.Filtered f, EntityColumns e) {
        String filter = " FILTER (WHERE " + String.join(" AND ", inlined(f.where(), e)) + ")";
        String aggregate = aggregateSql(f.measure()) + filter;
        return f.measure() instanceof Measure.Aggregate a && a.fn().equals("sum")
            ? "CASE WHEN count(*)" + filter + " = 0 THEN 0 ELSE " + aggregate + " END"
            : aggregate;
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

    /** Rows whose {@code _conflicts} names a column the metric reads (measured, filtered or grouped) and that is not a match key. */
    private static String disputedSql(MetricManifest m, EntityColumns e) {
        Set<String> read = new LinkedHashSet<>();
        m.measures().values().forEach(measure -> readColumns(measure, read));
        m.where().forEach(f -> read.add(f.column()));
        read.addAll(m.by());
        if (m.grain() != null) read.add(m.grain().column());
        read.removeAll(e.matchColumns());
        if (read.isEmpty()) return "0::bigint AS " + DISPUTED;
        return "count(*) FILTER (WHERE " + quoteIdent("_conflicts") + " ?| ARRAY["
            + String.join(", ", read.stream().map(SqlIdentifiers::quoteLiteral).toList()) + "]) AS " + DISPUTED;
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

    private static String sql(MetricExpr e, UnaryOperator<String> measure) {
        return switch (e) {
            case Column c -> quoteIdent(c.name());
            case MeasureRef r -> measure.apply(r.name());
            case Literal n -> n.value().toPlainString();
            case Neg n -> "-" + operand(n.e(), measure);
            // the one division rule: decimal, and a zero divisor is a null, never an error
            case Binary b when b.op() == '/' ->
                "(" + sql(b.l(), measure) + ")::numeric / nullif((" + sql(b.r(), measure) + ")::numeric, 0)";
            case Binary b -> operand(b.l(), measure) + " " + b.op() + " " + operand(b.r(), measure);
            case Call c -> c.fn() + "(" + arguments(c, measure) + ")";
        };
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
