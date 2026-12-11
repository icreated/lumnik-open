package io.lumnik.hub.metric;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Optional;
import java.util.SequencedMap;

/**
 * {@code spec.durations} (#2330): named whole numbers of days between two dates of a row of the entity, virtual
 * columns of the rows the metric computes over. Whether {@code from} and {@code to} are dates of the entity, the
 * names collide with nothing and {@code open: coverage} has a materialised metric is the validator's to check.
 */
public record Durations(SequencedMap<String, Duration> entries) {

    /** No {@code spec.durations}. */
    public static final Durations NONE = new Durations(new LinkedHashMap<>());

    /** What an empty {@code to} means: the day of the sources' coverage, or an empty duration. */
    public enum Open {
        COVERAGE, EMPTY;

        /** Its name in a manifest and a citation: lower case. */
        public String stored() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** The mode a manifest or a citation names; null for null or a name this hub does not know. */
        public static Open ofStored(String name) {
            if (name == null) return null;
            for (Open o : values()) if (o.stored().equals(name)) return o;
            return null;
        }
    }

    /** One duration: its {@code name}, the {@code from} and {@code to} columns, and what an open line means. */
    public record Duration(String name, String from, String to, Open open) {

        public Duration {
            MetricManifestParser.durationsName(name);
            String path = MetricManifestParser.SPEC_DURATIONS + "." + name;
            MetricManifestParser.column(from, path + ".from");
            MetricManifestParser.column(to, path + ".to");
            if (open == null) throw new IllegalArgumentException(path + ".open is required");
        }
    }

    public Durations {
        LinkedHashMap<String, Duration> declared =
            entries == null ? new LinkedHashMap<>() : new LinkedHashMap<>(entries);
        MetricManifestParser.durationsCount(declared.size());
        declared.forEach((name, d) -> {
            String path = MetricManifestParser.SPEC_DURATIONS + "." + name;
            if (d == null) throw new IllegalArgumentException(path + " is required");
            if (!d.name().equals(name))
                throw new IllegalArgumentException(path + ": the entry is named '" + d.name() + "'");
        });
        entries = Collections.unmodifiableSequencedMap(declared);
    }

    /** Whether the metric declares any duration. */
    public boolean declared() {
        return !entries.isEmpty();
    }

    /** The duration of this name, when the metric declares it. */
    public Optional<Duration> of(String name) {
        return Optional.ofNullable(entries.get(name));
    }
}
