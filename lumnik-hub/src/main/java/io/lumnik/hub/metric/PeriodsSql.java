package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricCompiler.MetricSelect;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * The two windows of one {@code periods} entry, in the compute view (#2304, spec 2026-12-07 « The cut »). Closed: it
 * knows the cut, the windows and the zero-fill, never how a measure is written: that is
 * {@link MetricCompiler#windowSql}'s.
 *
 * <p>Both windows are cut at one coverage, the one a build sets ({@link OverTimeSql#SETTING}, NULL outside a build),
 * never {@code now()}. The cut is the start of the coverage's day in the entity's zone; from it on everything is date
 * arithmetic, so a clock change never moves a bound, and the day in progress is in no window. A row's day is its
 * {@code on} column's in the same zone. With {@code to_date}, the current window runs from the start of the period
 * holding the cut to the cut, {@code n} days capped at the previous period's length, and the previous window is the
 * previous period's first {@code n} days; with {@code complete}, the current window is the {@code span} complete
 * periods before the one holding the cut, the previous window the {@code span} before them. A week starts on Monday; a
 * quarter steps by three months, PostgreSQL having no quarter interval.
 *
 * <p>Two CTEs, numbered by the entry's index so two entries never collide, their internal columns starting with
 * {@code _}, which no output name does:
 * <ol>
 *   <li>{@code pe<i>_bounds}: the coverage {@code _cov}, the current window {@code [_cs, _ce)}, the previous one
 *   {@code [_ps, _pe)} and the current window's days {@code _days}, every one NULL without a coverage;</li>
 *   <li>{@code pe<i>_v}: per group ({@code _k}, the keys as {@link OverTimeSql} joins them), each measure {@code j} over
 *   the current window ({@code _c<j>}) and the previous one ({@code _p<j>}), under the metric's {@code where} and the
 *   measure's own filters; it reads the rows of either window only, each row's day ({@code _day}) computed once.</li>
 * </ol>
 */
final class PeriodsSql {

    private PeriodsSql() {}

    /** The CTE definitions (each {@code name AS (…)}), in order. */
    static List<String> ctes(MetricSelect select, Periods.Entry e, int index, Validated validated) {
        EntityColumns entity = validated.e();
        String p = "pe" + index;
        String b = "pb" + index;
        String bounds = bounds(e, entity.zone());

        // a row's day, computed once (_day, beside the view's columns), then compared by each window and the WHERE
        String day = "(" + MetricCompiler.grainExpression(new Grain("day", e.on()), entity) + ")::date";
        String current = "_day >= " + b + "._cs AND _day < " + b + "._ce";
        String previous = "_day >= " + b + "._ps AND _day < " + b + "._pe";
        List<String> keys = select.dimensions();
        List<String> values = new ArrayList<>();
        values.add(OverTimeSql.key(keys, null) + " AS _k");
        for (int j = 0; j < e.measures().size(); j++) {
            String measure = e.measures().get(j);
            values.add(MetricCompiler.windowSql(validated, measure, current) + " AS _c" + j);
            values.add(MetricCompiler.windowSql(validated, measure, previous) + " AS _p" + j);
        }
        List<String> where = new ArrayList<>(select.whereSql());
        where.add("(" + current + " OR " + previous + ")");
        StringBuilder v = new StringBuilder("SELECT ").append(String.join(", ", values)).append(" FROM (SELECT *, ")
            .append(day).append(" AS _day FROM ").append(select.fromView()).append(") t CROSS JOIN ").append(p)
            .append("_bounds ").append(b).append(" WHERE ").append(String.join(" AND ", where));
        if (!keys.isEmpty()) v.append(" GROUP BY ").append(String.join(", ", keys));

        return List.of(p + "_bounds AS (" + bounds + ")", p + "_v AS (" + v + ")");
    }

    /**
     * The entry's bounds as one row: {@code SELECT _cov, _cs, _ce, _ps, _pe, _days} (see the class comment), at the
     * coverage a build sets. The compute view's {@code pe<i>_bounds} CTE is this select; the build reads it alone to
     * store each entry's window with its generation, never deriving it from a point.
     */
    static String bounds(Periods.Entry e, String zone) {
        String unit = quoteLiteral(e.period());
        String step = "interval " + quoteLiteral(e.period().equals("quarter") ? "3 months" : "1 " + e.period());

        String coverage = OverTimeSql.coverage();
        String local = coverage + " AT TIME ZONE " + quoteLiteral(zone);
        String start = "date_trunc(" + unit + ", " + local + ")";   // the period holding the cut, as a local timestamp
        return switch (e.compare()) {
            case TO_DATE -> "SELECT _cov, _p AS _cs, _p + _n AS _ce, _q AS _ps, _q + _n AS _pe, _n AS _days FROM ("
                + "SELECT _cov, _p, _q, least(_cut - _p, _p - _q) AS _n FROM (SELECT " + coverage + " AS _cov, ("
                + local + ")::date AS _cut, " + start + "::date AS _p, (" + start + " - " + step + ")::date AS _q) c) n";
            case COMPLETE -> "SELECT _cov, _cs, _ce, _ps, _cs AS _pe, _ce - _cs AS _days FROM (SELECT " + coverage
                + " AS _cov, (" + start + " - " + step + " * " + e.span() + ")::date AS _cs, " + start + "::date AS _ce, ("
                + start + " - " + step + " * " + 2 * e.span() + ")::date AS _ps) c";
        };
    }

    /**
     * The entry's sides and proofs as select items over the base joined to {@code pe<i>_v pv<i>} and
     * {@code pe<i>_bounds pb<i>} ({@link #join}), each cast to the type the validator declares for it
     * ({@link Validated#periodColumn}): each measure's current then previous reading, the four bounds, the days, the coverage. A side is
     * null when the current window has no day (no coverage, or the first day of a period), 0 for a group with no row in
     * either window, its value otherwise. Not the formulas: {@link #formulas} reads these by name.
     */
    static List<String> columns(Periods.Entry e, int index, Validated v) {
        String pv = "pv" + index;
        String b = "pb" + index;
        List<String> columns = new ArrayList<>();
        for (int j = 0; j < e.measures().size(); j++) {
            String measure = e.measures().get(j);
            columns.add(column(e, measure + "_current", side(pv, b, "_c" + j), v));
            columns.add(column(e, measure + "_previous", side(pv, b, "_p" + j), v));
        }
        columns.add(column(e, "current_start", b + "._cs", v));
        columns.add(column(e, "current_end", b + "._ce", v));
        columns.add(column(e, "previous_start", b + "._ps", v));
        columns.add(column(e, "previous_end", b + "._pe", v));
        columns.add(column(e, "days", b + "._days", v));
        columns.add(column(e, "coverage_as_of", b + "._cov", v));
        return List.copyOf(columns);
    }

    private static String side(String v, String b, String value) {
        return "CASE WHEN " + b + "._days > 0 THEN CASE WHEN " + v + "._k IS NULL THEN 0 ELSE " + v + "." + value
            + " END END";
    }

    /**
     * The entry's formulas as select items over the base with its sides ({@link #columns}), in declared order: each from
     * its tree, a side read by its column, an earlier formula inlined in parentheses, as a metric's formula inlines a
     * measure; null when the current window has no day, whatever the formula. Each is held to
     * {@link MetricCompiler#MAX_SQL}, the refusal naming it.
     */
    static List<String> formulas(Periods.Entry e, Validated v) {
        String days = quoteIdent(OverTimeColumns.name(e.name(), "days"));
        Map<String, String> done = new HashMap<>();
        List<String> columns = new ArrayList<>();
        e.formulas().forEach((name, f) -> {
            String sql = MetricCompiler.sql(f.expr(), ref -> done.containsKey(ref)
                ? "(" + done.get(ref) + ")" : quoteIdent(OverTimeColumns.name(e.name(), ref)));
            if (sql.length() > MetricCompiler.MAX_SQL)
                throw new IllegalArgumentException(MetricManifestParser.SPEC_PERIODS + "." + e.name() + ".formulas."
                    + name + ": the formula expands past 64 KiB of SQL; reference fewer formulas");
            done.put(name, sql);
            columns.add(column(e, name, "CASE WHEN " + days + " > 0 THEN " + sql + " END", v));
        });
        return List.copyOf(columns);
    }

    /** {@code sql} as the entry's column {@code suffix}, cast to the type the validator declares for it. */
    private static String column(Periods.Entry e, String suffix, String sql, Validated v) {
        String name = OverTimeColumns.name(e.name(), suffix);
        PeriodColumn declared = v.periodColumn(name)
            .orElseThrow(() -> new IllegalStateException("the periods entry " + e.name() + " has no column " + name));
        return "(" + sql + ")::" + declared.sqlType() + " AS " + quoteIdent(name);
    }

    /**
     * The base's joins for entry {@code index}, on the groups' one value: {@code keys} are the base's own, qualified by
     * its name; a NULL key is a group like any other.
     */
    static String join(int index, List<String> keys) {
        String p = "pe" + index;
        return " LEFT JOIN " + p + "_v pv" + index + " ON pv" + index + "._k = " + OverTimeSql.key(keys, null)
            + " CROSS JOIN " + p + "_bounds pb" + index;
    }
}
