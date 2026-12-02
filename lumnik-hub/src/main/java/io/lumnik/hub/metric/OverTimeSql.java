package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricCompiler.MetricSelect;

import java.util.ArrayList;
import java.util.List;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * The series of one {@code over_time} entry, in the compute view (#2248, spec 2026-12-01 §6, §7). Closed: it knows the
 * window, the coverage, a group's start and the zero-fill, never which statistics exist — those are
 * {@link SeriesStatistic}s, each its own SQL.
 *
 * <p>A group is joined by one value, {@code _k}, its keys as a JSON array: a NULL key is a value there, and the joins
 * hash on it. {@code IS NOT DISTINCT FROM} on each key can be neither hashed nor merged, and a catalogue of 20 000
 * groups passed the build's time budget with it (#2248 review).
 *
 * <p>Five CTEs, numbered by the entry's index so two entries never collide, their internal columns starting with
 * {@code _}, which no output name does:
 * <ol>
 *   <li>{@code ot<i>_rows}: the measure per group and period, every row of the entity (the metric's {@code where}
 *   applied), any date — a group's first row may lie before the window; a row with no date is in no period;</li>
 *   <li>{@code ot<i>_bounds}: the coverage the build set ({@link #SETTING}, NULL outside a build), and from it, in the
 *   entity's zone and on dates (so a clock change never splits a week), the last complete period before the one that
 *   holds it, and the window's first period;</li>
 *   <li>{@code ot<i>_first}: each group's first period ever;</li>
 *   <li>{@code ot<i>_series}: each group's periods from its first (never before the window) to the last complete one,
 *   an empty one 0 — a NULL bound makes no period, so no coverage means no series;</li>
 *   <li>{@code ot<i>_stats}: the statistics per group, the series' first period and its count.</li>
 * </ol>
 */
public final class OverTimeSql {

    /** The transaction-local setting a build sets to the coverage it read; absent outside a build. */
    public static final String SETTING = "lumnik.metric_coverage_as_of";

    private OverTimeSql() {}

    /** The CTE definitions (each {@code name AS (…)}), in order. */
    static List<String> ctes(MetricSelect select, OverTime.Entry e, int index, List<SeriesStatistic> statistics,
                             EntityColumns entity) {
        String p = "ot" + index;
        String unit = e.period().unit();
        String step = "interval " + quoteLiteral("1 " + unit);
        String period = "(" + MetricCompiler.grainExpression(e.period(), entity) + ")::date";
        List<String> keys = select.dimensions();
        String keysComma = keys.isEmpty() ? "" : String.join(", ", keys) + ", ";
        String measure = select.measureSql().get(e.of());

        StringBuilder rows = new StringBuilder("SELECT ").append(key(keys, null)).append(" AS _k, ").append(period)
            .append(" AS _p, ").append(measure).append(" AS _v FROM ").append(select.fromView());
        if (!select.whereSql().isEmpty()) rows.append(" WHERE ").append(String.join(" AND ", select.whereSql()));
        rows.append(" GROUP BY ").append(keysComma).append(period);

        // absent: NULL; reset on a pooled connection after a build's transaction: '' — both mean no coverage
        String coverage = "NULLIF(current_setting(" + quoteLiteral(SETTING) + ", true), '')::timestamptz";
        String coveragePeriod = "date_trunc(" + quoteLiteral(unit) + ", " + coverage + " AT TIME ZONE "
            + quoteLiteral(entity.zone()) + ")::date";
        String bounds = "SELECT " + coverage + " AS _cov, (" + coveragePeriod + " - " + step + ")::date AS _last, ("
            + coveragePeriod + " - " + step + " * " + e.horizon() + ")::date AS _start";

        // a group with no dated row has no first period, and no series (an ungrouped metric with no row neither)
        String first = "SELECT _k, min(_p) AS _first FROM " + p + "_rows GROUP BY _k HAVING min(_p) IS NOT NULL";

        String series = "SELECT f._k, s._p::date AS _p, coalesce(r._v, 0) AS _v FROM " + p + "_first f CROSS JOIN "
            + p + "_bounds b CROSS JOIN LATERAL generate_series(greatest(f._first, b._start)::timestamp, "
            + "b._last::timestamp, " + step + ") AS s(_p) LEFT JOIN " + p + "_rows r ON r._k = f._k AND r._p = s._p::date";

        List<String> stats = new ArrayList<>();
        for (SeriesStatistic s : statistics) stats.add(s.sql("_v") + " AS _" + s.suffix());
        stats.add("min(_p) AS _start");
        stats.add("count(*) AS _n");
        String statsSql = "SELECT _k, " + String.join(", ", stats) + " FROM " + p + "_series GROUP BY _k";

        return List.of(p + "_rows AS (" + rows + ")", p + "_bounds AS (" + bounds + ")",
            p + "_first AS (" + first + ")", p + "_series AS (" + series + ")", p + "_stats AS (" + statsSql + ")");
    }

    /**
     * The entry's output columns as select items over {@code g} joined to {@code ot<i>_stats s<i>} and
     * {@code ot<i>_bounds b<i>} ({@link #join}): its preset's columns (#2249), each its SQL over the statistics, then
     * the statistics in their order, then the proofs. A group with no series has null statistics and, when there is a
     * coverage, a count of 0. Which presets exist, this never knows.
     */
    static List<String> columns(OverTime.Entry e, int index, List<SeriesStatistic> statistics) {
        String s = "s" + index;
        String b = "b" + index;
        List<String> columns = new ArrayList<>();
        if (e.preset() != null) {
            SeriesPreset.Stats stats = new SeriesPreset.Stats() {
                public String of(SeriesStatistic statistic) {
                    return s + "._" + statistic.suffix();
                }

                public String periods() {
                    return s + "._n";
                }
            };
            for (SeriesPreset.Output o : e.preset().outputs())
                columns.add("(" + o.sql().apply(stats) + ")::" + o.sqlType() + " AS "
                    + quoteIdent(OverTimeColumns.name(e, o.suffix())));
        }
        for (SeriesStatistic st : statistics)
            columns.add(s + "._" + st.suffix() + "::" + st.sqlType() + " AS "
                + quoteIdent(OverTimeColumns.name(e, st.suffix())));
        columns.add(s + "._start AS " + quoteIdent(e.name() + "_period_start"));
        columns.add(b + "._last AS " + quoteIdent(e.name() + "_period_end"));
        columns.add("(CASE WHEN " + b + "._last IS NULL THEN NULL ELSE coalesce(" + s + "._n, 0) END)::integer AS "
            + quoteIdent(e.name() + "_period_count"));
        columns.add(b + "._cov AS " + quoteIdent(e.name() + "_coverage_as_of"));
        return List.copyOf(columns);
    }

    /** {@code g}'s joins for entry {@code index}, on the groups' one value: a NULL key is a group like any other. */
    static String join(int index, List<String> keys) {
        String p = "ot" + index;
        return " LEFT JOIN " + p + "_stats s" + index + " ON s" + index + "._k = " + key(keys, "g")
            + " CROSS JOIN " + p + "_bounds b" + index;
    }

    /**
     * A group's one value: its keys (each read from {@code alias} when given) as a JSON array, a NULL key a JSON null.
     * Two groups' arrays are equal exactly when their keys are: the same columns in the same order, each to its JSON
     * form, a number compared by value as the keys are.
     */
    private static String key(List<String> keys, String alias) {
        return "jsonb_build_array(" + String.join(", ", keys.stream().map(k -> alias == null ? k : alias + "." + k)
            .toList()) + ")";
    }
}
