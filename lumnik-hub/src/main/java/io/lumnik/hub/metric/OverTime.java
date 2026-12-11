package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricManifest.Grain;

import java.time.Month;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedMap;
import java.util.stream.Stream;

/**
 * {@code spec.over_time} (#2248): entries that read one measure of the metric over a completed series of periods and
 * publish what that series says on each group's own row. The period is never a key of the result. Whether the measure,
 * the period column and the metric's {@code materialize} allow it is the validator's to check.
 */
public record OverTime(SequencedMap<String, Entry> entries) {

    /** No {@code spec.over_time}. */
    public static final OverTime NONE = new OverTime(new LinkedHashMap<>());

    /**
     * The months of each year an entry reads (#2333), {@code from} to {@code to}, both included; {@code from > to}
     * wraps the year (November to February). Never the twelve months: that is no season. A day is in season by its
     * month, a week by the month of its Thursday, a month by itself; a year never is.
     */
    public record Season(int from, int to) {

        /** The days a week's Monday is moved by to reach its Thursday, the day that places it in a month. */
        static final int WEEK_TO_THURSDAY = 3;

        /** The one rule a season holds, whoever builds it; the parser prefixes its path to the message. */
        public Season {
            if (from < 1 || from > 12 || to < 1 || to > 12)
                throw new IllegalArgumentException("must run between two months, each from 1 to 12");
            if (Math.floorMod(to - from, 12) == 11)
                throw new IllegalArgumentException("covers the twelve months: that is no season, declare none");
        }

        /** Its months in season order, {@code from} first. */
        public List<Integer> months() {
            List<Integer> months = new ArrayList<>();
            for (int m = from; ; m = m % 12 + 1) {
                months.add(m);
                if (m == to) return List.copyOf(months);
            }
        }

        /** {@code March to August}, or {@code July} for one month. */
        public String describe() {
            return from == to ? name(from) : name(from) + " to " + name(to);
        }

        /**
         * How a period of {@code unit} is placed in a month, in words: said for a week only, the one it is not plain
         * for; {@link #WEEK_TO_THURSDAY} is the same rule in days.
         */
        public static String placement(String unit) {
            return "week".equals(unit) ? " (a week in the month of its Thursday)" : "";
        }

        /** As a citation carries it, in order: the citation is stored and compared. */
        public Map<String, Object> cited() {
            Map<String, Object> cited = new LinkedHashMap<>();
            cited.put("from", from);
            cited.put("to", to);
            return cited;
        }

        private static String name(int month) {
            return Month.of(month).getDisplayName(TextStyle.FULL, Locale.ENGLISH);
        }
    }

    /**
     * One entry: its {@code name} (the prefix of its columns), the measure it reads ({@code of}), the {@code period}
     * the series is cut in (the grain grammar), its {@code horizon}, the number of complete periods it covers (in
     * season, with a season), its {@code preset} (#2249) and its {@code season} (#2333), each null when it has none.
     */
    public record Entry(String name, String of, Grain period, int horizon, SeriesPreset preset, Season season) {

        public Entry(String name, String of, Grain period, int horizon) {
            this(name, of, period, horizon, null, null);
        }

        public Entry(String name, String of, Grain period, int horizon, SeriesPreset preset) {
            this(name, of, period, horizon, preset, null);
        }

        public Entry {
            MetricManifestParser.overTimeName(name);
            String path = MetricManifestParser.SPEC_OVER_TIME + "." + name;
            MetricManifestParser.measureRef(of, path + ".of");
            if (period == null) throw new IllegalArgumentException(path + ".period is required");
            MetricManifestParser.grainUnit(period.unit(), path + ".period");
            MetricManifestParser.column(period.column(), path + ".period." + period.unit());
            MetricManifestParser.horizon(horizon, path + ".horizon");
            if (preset != null && horizon < preset.minimumPeriods())
                throw new IllegalArgumentException(path + ".horizon: preset " + preset.name() + " classes a series of "
                    + "at least " + preset.minimumPeriods() + " periods; a horizon of " + horizon
                    + " never gives a class");
            if (season != null && "year".equals(period.unit()))
                throw new IllegalArgumentException(path + ".season: a year is never inside a season");
        }

        /** The statistics it publishes: the socle's, then those its preset needs. */
        public List<SeriesStatistic> statistics() {
            return preset == null ? SeriesStatistic.socle()
                : Stream.concat(SeriesStatistic.socle().stream(), preset.statistics().stream()).toList();
        }
    }

    public OverTime {
        LinkedHashMap<String, Entry> declared = entries == null ? new LinkedHashMap<>() : new LinkedHashMap<>(entries);
        MetricManifestParser.overTimeCount(declared.size());
        declared.forEach((name, e) -> {
            if (e == null || !e.name().equals(name))
                throw new IllegalArgumentException(MetricManifestParser.SPEC_OVER_TIME + "." + name + " is required");
        });
        entries = Collections.unmodifiableSequencedMap(declared);
    }

    /** Whether the metric declares any {@code over_time} entry. */
    public boolean declared() {
        return !entries.isEmpty();
    }
}
