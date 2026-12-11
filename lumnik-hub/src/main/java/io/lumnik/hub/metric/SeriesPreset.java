package io.lumnik.hub.metric;

import io.lumnik.hub.metric.OverTimeColumns.Role;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Function;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * A reading of an {@code over_time} series that a grammar word names, {@code preset: <name>} (#2249, spec §8): the
 * statistics it needs beyond the socle's, and the columns it adds, each its SQL over the entry's statistics. The
 * series builder never knows which presets exist: a new one is one more type here and its line in the parser's
 * switch.
 */
public sealed interface SeriesPreset permits SeriesPreset.Xyz, SeriesPreset.SyntetosBoylan {

    /** Its word in a manifest. */
    String name();

    /** The statistics it reads beyond the socle's. */
    List<SeriesStatistic> statistics();

    /** The fewest periods a series needs for it to say anything: an entry's horizon may not be below. */
    int minimumPeriods();

    /** Its class column's labels, in order; empty when it adds none. */
    List<String> labels();

    /**
     * The suffixes of the entry's columns that say why a group has no class (a proof or a statistic), so a reader
     * shows them beside an empty class without knowing which they are.
     */
    List<String> explainsUnclassified();

    /** Its columns, in view order, before the entry's statistics. */
    List<Output> outputs();

    /** Its rule, in words, after the entry's own. */
    String describe();

    /**
     * One column: its suffix (empty: the entry's own name), its role, its SQL type, what it holds in a sentence of its
     * own (the entry's rule names the measure), and its SQL over the entry's statistics. None is in the measure's unit.
     */
    record Output(String suffix, Role role, String sqlType, String meaning, Function<Stats, String> sql) {}

    /**
     * One bound of a preset, {@code at} its path: present, with at most {@link MetricManifestParser#MAX_BOUND_DECIMALS}
     * decimals — checked on its scale before anything compares or writes it ({@code 1E+100000000} is a few bytes and a
     * hundred million digits in plain text) — and in ]0, 100[. Each preset adds its own rule over the pair.
     */
    private static void bound(BigDecimal b, String at) {
        if (b == null) throw new IllegalArgumentException(at + " is required");
        if (b.stripTrailingZeros().scale() > MetricManifestParser.MAX_BOUND_DECIMALS)
            throw new IllegalArgumentException(at + " takes at most " + MetricManifestParser.MAX_BOUND_DECIMALS
                + " decimals");
        if (b.signum() <= 0 || b.compareTo(BigDecimal.valueOf(100)) >= 0)
            throw new IllegalArgumentException(at + " must lie between 0 and 100, both excluded");
    }

    /** How an output reads the entry's statistics: each one's value, and the number of periods of the series. */
    interface Stats {
        String of(SeriesStatistic statistic);

        String periods();
    }

    /**
     * XYZ: how regular a group's demand is, by its coefficient of variation, the spread over the mean. X under the first
     * bound, Y under the second, Z from it. No class when the data allows none: fewer periods than
     * {@link #MINIMUM_PERIODS} (an article seen last week would be X with a spread of 0), a mean of 0 or less, or a
     * negative period (the cv of a net demand can be computed; its letter would claim more than the data says).
     */
    record Xyz(List<BigDecimal> bounds) implements SeriesPreset {

        public static final List<BigDecimal> BOUNDS = List.of(new BigDecimal("0.5"), BigDecimal.ONE);
        public static final List<String> LABELS = List.of("X", "Y", "Z");
        public static final int MINIMUM_PERIODS = 8;

        public Xyz {
            bounds = bounds(bounds, MetricManifestParser.SPEC_OVER_TIME + ".bounds");
        }

        public String name() {
            return "xyz";
        }

        public List<SeriesStatistic> statistics() {
            return List.of(new SeriesStatistic.NegativePeriods());
        }

        public int minimumPeriods() {
            return MINIMUM_PERIODS;
        }

        public List<String> labels() {
            return LABELS;
        }

        /** A negative period, or too few: the two rules a reader cannot see in the mean. */
        public List<String> explainsUnclassified() {
            return List.of(new SeriesStatistic.NegativePeriods().suffix(), OverTimeColumns.PERIOD_COUNT);
        }

        public List<Output> outputs() {
            return List.of(
                new Output("", Role.CLASS, "text", "the regularity of this group's demand: " + LABELS.get(0) + ", "
                    + LABELS.get(1) + " or " + LABELS.get(2) + ", empty when its series allows no class",
                    this::classSql),
                new Output("cv", Role.STATISTIC, "numeric", "the coefficient of variation of this group's series: its "
                    + "spread over its mean, to " + MetricManifestParser.MAX_BOUND_DECIMALS + " decimals",
                    s -> "CASE WHEN " + s.of(new SeriesStatistic.Mean()) + " > 0 THEN " + cv(s) + " END"));
        }

        public String describe() {
            return "class " + LABELS.get(0) + " when its cv (stddev / mean, to " + MetricManifestParser.MAX_BOUND_DECIMALS
                + " decimals) is under " + bounds.get(0).toPlainString()
                + ", " + LABELS.get(1) + " under " + bounds.get(1).toPlainString() + ", " + LABELS.get(2) + " from "
                + bounds.get(1).toPlainString() + "; no class under " + MINIMUM_PERIODS + " periods, with a mean of 0 or "
                + "less, or a negative period";
        }

        private String classSql(Stats s) {
            return "CASE WHEN " + s.periods() + " >= " + MINIMUM_PERIODS + " AND " + s.of(new SeriesStatistic.Mean())
                + " > 0 AND " + s.of(new SeriesStatistic.NegativePeriods()) + " = 0 THEN "
                + MetricCompiler.classOf(bounds, LABELS, cv(s)) + " END";
        }

        /**
         * The cv as shown and as classed: rounded to the bounds' {@link MetricManifestParser#MAX_BOUND_DECIMALS}
         * decimals, so the noise of a square root never splits one demand shape between two classes (√16 is
         * 3.9999999999999968 for one value and 4.00000000000000003173 for another). Rounded as numeric, as
         * {@code MetricCompiler} rounds: PostgreSQL has no two-argument {@code round} of a double.
         */
        private static String cv(Stats s) {
            return "round((" + s.of(new SeriesStatistic.StddevPop()) + " / " + s.of(new SeriesStatistic.Mean())
                + ")::numeric, " + MetricManifestParser.MAX_BOUND_DECIMALS + ")";
        }

        /**
         * Two cv bounds, X's then Y's: the rule of the YAML and of a record. Each is a {@link SeriesPreset#bound} and
         * is above the one before. Stored without trailing zeros: {@code 1.0} is {@code 1}.
         */
        static List<BigDecimal> bounds(List<BigDecimal> bounds, String path) {
            if (bounds == null || bounds.size() != 2)
                throw new IllegalArgumentException(path + " must hold two cv bounds, X's then Y's (as [0.5, 1])");
            BigDecimal previous = null;
            for (int i = 0; i < bounds.size(); i++) {
                BigDecimal b = bounds.get(i);
                String at = path + "[" + i + "]";
                bound(b, at);
                if (previous != null && b.compareTo(previous) <= 0)
                    throw new IllegalArgumentException(at + " must be greater than the one before: strictly increasing");
                previous = b;
            }
            return bounds.stream().map(MetricManifestParser::plain).toList();
        }
    }

    /**
     * Syntetos–Boylan (#2332): how often a group sells and how much what it sells varies, so the rare references
     * XYZ puts in one Z part into two stock policies. The adi, the periods of the series over its active periods (those
     * above 0), says how often; the cv², the squared spread over the mean of the active periods, how much they vary. An
     * adi under the first bound and a cv² under the second: smooth; a cv² from it: erratic; an adi from the first bound:
     * intermittent, or lumpy with the cv² from the second. The bounds are the published cut-offs, 1.32 and 0.49
     * (Syntetos, Boylan and Croston, 2005). No class when the data allows none: fewer periods than
     * {@link #MINIMUM_PERIODS}, fewer than two active periods (one size has no spread), or a negative period.
     */
    record SyntetosBoylan(List<BigDecimal> bounds) implements SeriesPreset {

        public static final List<BigDecimal> BOUNDS = List.of(new BigDecimal("1.32"), new BigDecimal("0.49"));
        public static final List<String> LABELS = List.of("smooth", "erratic", "intermittent", "lumpy");
        public static final int MINIMUM_PERIODS = 8;
        private static final SeriesStatistic ACTIVE = new SeriesStatistic.ActivePeriods();
        private static final SeriesStatistic ACTIVE_MEAN = new SeriesStatistic.ActiveMean();
        private static final SeriesStatistic ACTIVE_STDDEV = new SeriesStatistic.ActiveStddevPop();
        private static final SeriesStatistic NEGATIVE = new SeriesStatistic.NegativePeriods();

        public SyntetosBoylan {
            bounds = bounds(bounds, MetricManifestParser.SPEC_OVER_TIME + ".bounds");
        }

        public String name() {
            return "sb";
        }

        public List<SeriesStatistic> statistics() {
            return List.of(NEGATIVE, ACTIVE, ACTIVE_MEAN, ACTIVE_STDDEV);
        }

        public int minimumPeriods() {
            return MINIMUM_PERIODS;
        }

        public List<String> labels() {
            return LABELS;
        }

        /** A negative period, too few active periods, or too few periods: what a reader cannot see in the adi. */
        public List<String> explainsUnclassified() {
            return List.of(NEGATIVE.suffix(), ACTIVE.suffix(), OverTimeColumns.PERIOD_COUNT);
        }

        public List<Output> outputs() {
            return List.of(
                new Output("", Role.CLASS, "text", "how this group's demand comes: " + String.join(", ", LABELS)
                    + ", empty when its series allows no class", this::classSql),
                new Output("adi", Role.STATISTIC, "numeric", "the average interval between this group's sales: the "
                    + "periods of its series over its active periods, to " + MetricManifestParser.MAX_BOUND_DECIMALS
                    + " decimals", s -> "CASE WHEN " + s.of(ACTIVE) + " > 0 THEN " + adi(s) + " END"),
                new Output("cv2", Role.STATISTIC, "numeric", "the squared coefficient of variation of this group's "
                    + "active periods: their spread over their mean, squared, to "
                    + MetricManifestParser.MAX_BOUND_DECIMALS + " decimals",
                    s -> "CASE WHEN " + s.of(ACTIVE_MEAN) + " > 0 THEN " + cv2(s) + " END"));
        }

        public String describe() {
            String adi = bounds.get(0).toPlainString();
            String cv2 = bounds.get(1).toPlainString();
            return "class by its adi (periods / active periods) and the cv2 of its active periods ((stddev / mean)²), "
                + "each to " + MetricManifestParser.MAX_BOUND_DECIMALS + " decimals: " + LABELS.get(0) + " with an adi "
                + "under " + adi + " and a cv2 under " + cv2 + ", " + LABELS.get(1) + " with an adi under " + adi
                + " and a cv2 from " + cv2 + ", " + LABELS.get(2) + " with an adi from " + adi + " and a cv2 under " + cv2
                + ", " + LABELS.get(3) + " with an adi from " + adi + " and a cv2 from " + cv2 + "; no class under "
                + MINIMUM_PERIODS + " periods, under 2 active periods, or with a negative period";
        }

        /** One WHEN per class, in the order of the table: the adi and the cv2 each under their bound or from it. */
        private String classSql(Stats s) {
            String adiUnder = adi(s) + " < " + bounds.get(0).toPlainString();
            String cv2Under = cv2(s) + " < " + bounds.get(1).toPlainString();
            return "CASE WHEN " + s.periods() + " >= " + MINIMUM_PERIODS + " AND " + s.of(ACTIVE) + " >= 2 AND "
                + s.of(NEGATIVE) + " = 0 THEN CASE WHEN " + adiUnder + " AND " + cv2Under + " THEN "
                + quoteLiteral(LABELS.get(0)) + " WHEN " + adiUnder + " THEN " + quoteLiteral(LABELS.get(1)) + " WHEN "
                + cv2Under + " THEN " + quoteLiteral(LABELS.get(2)) + " ELSE " + quoteLiteral(LABELS.get(3)) + " END END";
        }

        /** The adi as shown and as classed, rounded as {@link Xyz}'s cv is; a numeric division, never a count's. */
        private static String adi(Stats s) {
            return "round(" + s.periods() + "::numeric / " + s.of(ACTIVE) + ", " + MetricManifestParser.MAX_BOUND_DECIMALS
                + ")";
        }

        /** The cv² as shown and as classed: squared, then rounded, so a bound is compared to the value a reader sees. */
        private static String cv2(Stats s) {
            return "round(power(" + s.of(ACTIVE_STDDEV) + " / " + s.of(ACTIVE_MEAN) + ", 2)::numeric, "
                + MetricManifestParser.MAX_BOUND_DECIMALS + ")";
        }

        /**
         * Two bounds, the adi's then the cv²'s, each a {@link SeriesPreset#bound}. The adi's lies above 1: every series'
         * adi is at least 1, so a bound of 1 or less would class nothing smooth nor erratic. They measure two things, so
         * neither is ordered against the other. Stored without trailing zeros.
         */
        static List<BigDecimal> bounds(List<BigDecimal> bounds, String path) {
            if (bounds == null || bounds.size() != 2)
                throw new IllegalArgumentException(path + " must hold two bounds, the adi's then the cv2's (as [1.32, "
                    + "0.49])");
            for (int i = 0; i < bounds.size(); i++) {
                String at = path + "[" + i + "]";
                bound(bounds.get(i), at);
                if (i == 0 && bounds.get(i).compareTo(BigDecimal.ONE) <= 0)
                    throw new IllegalArgumentException(at + " is an adi, at least 1 for every series: it must lie "
                        + "between 1 and 100, both excluded");
            }
            return bounds.stream().map(MetricManifestParser::plain).toList();
        }
    }
}
