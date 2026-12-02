package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricManifest.Grain;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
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
     * One entry: its {@code name} (the prefix of its columns), the measure it reads ({@code of}), the {@code period}
     * the series is cut in (the grain grammar), its {@code horizon}, the number of complete periods it covers, and its
     * {@code preset} (#2249), null when it has none.
     */
    public record Entry(String name, String of, Grain period, int horizon, SeriesPreset preset) {

        public Entry(String name, String of, Grain period, int horizon) {
            this(name, of, period, horizon, null);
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
