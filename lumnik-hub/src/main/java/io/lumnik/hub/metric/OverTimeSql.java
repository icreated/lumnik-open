package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricCompiler.MetricSelect;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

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
 *   one with no row 0, one whose rows hold no value NULL (#2710) — a NULL bound makes no period, so no coverage means no
 *   series;</li>
 *   <li>{@code ot<i>_stats}: the statistics per group, NULL when a period is, the series' first period and its count.</li>
 * </ol>
 *
 * <p>With a season (#2333), a sixth, {@code ot<i>_periods}, comes before {@code _bounds}: the newest {@code horizon}
 * complete periods in season, computed once. {@code _bounds} then takes its newest and its oldest, so {@code _last} is
 * the last complete period in season, not the last before the coverage; {@code _series} joins each group to those
 * periods from its first.
 */
public final class OverTimeSql {

    /** The transaction-local setting a build sets to the coverage it read; absent outside a build. */
    public static final String SETTING = "lumnik.metric_coverage_as_of";

    /**
     * A period's value, {@code r} its rows when it has any: none is 0, rows that hold no value are not known to be. A
     * measure's own filter is in {@code _v} already: over rows of which none passes, a sum is written 0
     * ({@code MetricCompiler.filteredSql}), so a NULL here is always a row that counts, its amount missing.
     */
    private static final String VALUE = "CASE WHEN r._k IS NULL THEN 0 ELSE r._v END";

    private OverTimeSql() {}

    /**
     * The coverage a build set ({@link #SETTING}) as a {@code timestamptz}, in SQL: absent, NULL; reset on a pooled
     * connection after a build's transaction, {@code ''} — both mean no coverage. The one definition every window
     * reads, {@link PeriodsSql}'s too.
     */
    static String coverage() {
        return "NULLIF(current_setting(" + quoteLiteral(SETTING) + ", true), '')::timestamptz";
    }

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

        String coverage = coverage();
        String coveragePeriod = "date_trunc(" + quoteLiteral(unit) + ", " + coverage + " AT TIME ZONE "
            + quoteLiteral(entity.zone()) + ")::date";
        // a group with no dated row has no first period, and no series (an ungrouped metric with no row neither)
        String first = "SELECT _k, min(_p) AS _first FROM " + p + "_rows GROUP BY _k HAVING min(_p) IS NOT NULL";

        List<String> ctes = new ArrayList<>(List.of(p + "_rows AS (" + rows + ")"));
        String series;
        if (e.season() == null) {
            // unchanged since #2248: every group walks the window from its first period
            ctes.add(p + "_bounds AS (SELECT " + coverage + " AS _cov, (" + coveragePeriod + " - " + step
                + ")::date AS _last, (" + coveragePeriod + " - " + step + " * " + e.horizon() + ")::date AS _start)");
            series = "SELECT f._k, s._p::date AS _p, " + VALUE + " AS _v FROM " + p + "_first f CROSS JOIN "
                + p + "_bounds b CROSS JOIN LATERAL generate_series(greatest(f._first, b._start)::timestamp, "
                + "b._last::timestamp, " + step + ") AS s(_p) LEFT JOIN " + p + "_rows r ON r._k = f._k AND r._p = "
                + "s._p::date";
        } else {
            // #2333: the newest horizon complete periods in season, once for every group, among enough candidates to
            // hold them whatever the season; each group joins those from its first period
            ctes.add(p + "_periods AS (SELECT g._p::date AS _p FROM generate_series((" + coveragePeriod + " - " + step
                + " * " + candidates(e) + ")::timestamp, (" + coveragePeriod + " - " + step + ")::timestamp, " + step
                + ") AS g(_p) WHERE " + inSeason(e, "g._p::date") + " ORDER BY 1 DESC LIMIT " + e.horizon() + ")");
            ctes.add(p + "_bounds AS (SELECT " + coverage + " AS _cov, max(_p) AS _last, min(_p) AS _start FROM " + p
                + "_periods)");
            series = "SELECT f._k, s._p, " + VALUE + " AS _v FROM " + p + "_first f JOIN " + p + "_periods s ON "
                + "s._p >= f._first LEFT JOIN " + p + "_rows r ON r._k = f._k AND r._p = s._p";
        }

        List<String> stats = new ArrayList<>();
        // over a period unknown, none is known: read on the others, a mean or a class would say a rhythm nobody saw
        for (SeriesStatistic s : statistics)
            stats.add("CASE WHEN count(*) = count(_v) THEN " + s.sql("_v") + " END AS _" + s.suffix());
        stats.add("min(_p) AS _start");
        stats.add("count(*) AS _n");
        String statsSql = "SELECT _k, " + String.join(", ", stats) + " FROM " + p + "_series GROUP BY _k";

        ctes.add(p + "_first AS (" + first + ")");
        ctes.add(p + "_series AS (" + series + ")");
        ctes.add(p + "_stats AS (" + statsSql + ")");
        return List.copyOf(ctes);
    }

    /**
     * Whether the period starting on {@code period} (a date) is in the entry's season (#2333): a day and a month by
     * their month, a week by the month of its Thursday.
     */
    static String inSeason(OverTime.Entry e, String period) {
        String day = switch (e.period().unit()) {
            case "week" -> "(" + period + " + " + OverTime.Season.WEEK_TO_THURSDAY + ")";
            case "day", "month" -> period;
            default -> throw new IllegalStateException("a " + e.period().unit() + " is never inside a season");
        };
        return "extract(month from " + day + ")::int IN (" + e.season().months().stream().map(String::valueOf)
            .collect(Collectors.joining(", ")) + ")";
    }

    /**
     * How many periods back {@code _bounds} looks for the entry's newest {@code horizon} periods in season: a season of
     * m months holds at least 4m weeks, 28m days or m months a year, so that many years, and one more for the year
     * the coverage cuts.
     */
    static int candidates(OverTime.Entry e) {
        int months = e.season().months().size();
        return switch (e.period().unit()) {
            case "week" -> (Math.ceilDiv(e.horizon(), 4 * months) + 1) * 53;
            case "day" -> (Math.ceilDiv(e.horizon(), 28 * months) + 1) * 366;
            case "month" -> (Math.ceilDiv(e.horizon(), months) + 1) * 12;
            default -> throw new IllegalStateException("a " + e.period().unit() + " is never inside a season");
        };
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
    static String key(List<String> keys, String alias) {
        return "jsonb_build_array(" + String.join(", ", keys.stream().map(k -> alias == null ? k : alias + "." + k)
            .toList()) + ")";
    }
}
