package io.lumnik.hub.metric;

import java.util.List;

/**
 * One statistic of an {@code over_time} series (#2248): each type carries everything about itself — its SQL over the
 * completed series' value column, the suffix of its column, its SQL type and the line that describes it. The series
 * builder ({@code OverTimeSql}) never knows which statistics exist: a new one is one more type here, and only a preset
 * exposed by the grammar adds a line to the parser.
 */
public sealed interface SeriesStatistic
    permits SeriesStatistic.Mean, SeriesStatistic.StddevPop, SeriesStatistic.NegativePeriods,
    SeriesStatistic.ActivePeriods, SeriesStatistic.ActiveMean, SeriesStatistic.ActiveStddevPop {

    /** The column's suffix: an entry {@code demande} publishes {@code demande_<suffix>}. */
    String suffix();

    /** The aggregate over the series' value column {@code value} (one row per period, zeros included). */
    String sql(String value);

    /** The column's SQL type, as the published view casts it back. */
    default String sqlType() {
        return "numeric";
    }

    /** What the column holds, in a sentence. */
    String describe();

    /** How a reader reads it: a value computed over the series, by default. */
    default OverTimeColumns.Role role() {
        return OverTimeColumns.Role.STATISTIC;
    }

    /** Whether it is in the unit of the measure the series follows: a mean and a spread are, a count of periods not. */
    default boolean inMeasureUnit() {
        return true;
    }

    /** The filter of an active period, one with a value above 0 (#2332): the one definition the active statistics read. */
    private static String active(String value) {
        return "FILTER (WHERE " + value + " > 0)";
    }

    /** The statistics every entry publishes. */
    static List<SeriesStatistic> socle() {
        return List.of(new Mean(), new StddevPop());
    }

    /** The mean of the series. */
    record Mean() implements SeriesStatistic {
        public String suffix() { return "mean"; }

        public String sql(String value) { return "avg(" + value + ")"; }

        public String describe() { return "the mean per period over the series"; }
    }

    /** The population standard deviation: the window's periods are the whole population, not a sample. */
    record StddevPop() implements SeriesStatistic {
        public String suffix() { return "stddev"; }

        public String sql(String value) { return "stddev_pop(" + value + ")"; }

        public String describe() { return "the population standard deviation per period over the series"; }
    }

    /**
     * The periods of the series with a value below 0 (#2249): what keeps a preset from classing a net demand. Only a
     * preset that needs it publishes it; it says why a class is empty, so it is a proof.
     */
    record NegativePeriods() implements SeriesStatistic {
        public String suffix() { return "negative_periods"; }

        public String sql(String value) { return "count(*) FILTER (WHERE " + value + " < 0)"; }

        public String sqlType() { return "integer"; }

        public String describe() { return "the periods with a negative value in this group's series"; }

        public OverTimeColumns.Role role() { return OverTimeColumns.Role.PROOF; }

        public boolean inMeasureUnit() { return false; }
    }

    /**
     * The periods of the series with a value above 0, its active periods (#2332): how often the group sells. Under two,
     * the sizes have no spread to read, so it says why a class is empty: a proof.
     */
    record ActivePeriods() implements SeriesStatistic {
        public String suffix() { return "active_periods"; }

        public String sql(String value) { return "count(*) " + active(value); }

        public String sqlType() { return "integer"; }

        public String describe() { return "the periods with a value above 0 in this group's series"; }

        public OverTimeColumns.Role role() { return OverTimeColumns.Role.PROOF; }

        public boolean inMeasureUnit() { return false; }
    }

    /** The mean of the active periods (#2332): how much the group sells when it sells. */
    record ActiveMean() implements SeriesStatistic {
        public String suffix() { return "active_mean"; }

        public String sql(String value) { return "avg(" + value + ") " + active(value); }

        public String describe() { return "the mean per period over the periods with a value above 0"; }
    }

    /** The population standard deviation of the active periods (#2332): how much what the group sells varies. */
    record ActiveStddevPop() implements SeriesStatistic {
        public String suffix() { return "active_stddev"; }

        public String sql(String value) { return "stddev_pop(" + value + ") " + active(value); }

        public String describe() {
            return "the population standard deviation per period over the periods with a value above 0";
        }
    }
}
