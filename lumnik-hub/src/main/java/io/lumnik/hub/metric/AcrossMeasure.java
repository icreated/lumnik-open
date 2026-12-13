package io.lumnik.hub.metric;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * What one {@code spec.across} entry computes: a group's position among its peers, read from one measure of the
 * metric (#2161). A preset is expanded before it gets here, so nothing downstream tells it from the explicit form.
 */
public sealed interface AcrossMeasure {

    /** The measure it reads, by name. Whether that measure exists and is a number is the validator's to check. */
    String of();

    /** {@code share: m}: {@code 100 × m ÷ the population's total}. */
    record Share(String of) implements AcrossMeasure {
        public Share {
            MetricManifestParser.measureRef(of, "spec.across.share");
        }
    }

    /** {@code rank: m}: 1 is the largest, tie peers share a rank. */
    record Rank(String of) implements AcrossMeasure {
        public Rank {
            MetricManifestParser.measureRef(of, "spec.across.rank");
        }
    }

    /**
     * {@code pareto: m} (WEIGHT) or {@code quantile: m} (HEADCOUNT), each with {@code bounds, labels}: a label by the
     * prior mass on {@code axis}; bounds in percentage points. {@code preset} is the preset it was written as
     * ({@code abc}), null for the explicit form: only a refusal reads it, to name what the integrator wrote (#2392). It
     * is no part of the cut's meaning, so a preset still equals its explicit form.
     */
    record Cut(String of, Axis axis, List<BigDecimal> bounds, List<String> labels, String preset)
        implements AcrossMeasure {
        public Cut {
            if (axis == null) throw new IllegalArgumentException("spec.across.axis is required");
            MetricManifestParser.measureRef(of, "spec.across." + axis.key());
            bounds = MetricManifestParser.bounds(bounds, "spec.across.bounds");
            labels = MetricManifestParser.labels(labels, bounds.size(), "spec.across.labels");
        }

        /** The explicit form. */
        public Cut(String of, Axis axis, List<BigDecimal> bounds, List<String> labels) {
            this(of, axis, bounds, labels, null);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Cut c && of.equals(c.of) && axis == c.axis && bounds.equals(c.bounds)
                && labels.equals(c.labels);
        }

        @Override
        public int hashCode() {
            return Objects.hash(of, axis, bounds, labels);
        }
    }

    /**
     * The coordinate a cut reads: WEIGHT the value of the groups before (pareto, the population {@code m > 0}),
     * HEADCOUNT their number (quantile, the population {@code m} not null, #2191).
     */
    enum Axis {
        WEIGHT("pareto"), HEADCOUNT("quantile");

        private final String key;

        Axis(String key) {
            this.key = key;
        }

        /** The manifest key that declares a cut on this axis. */
        public String key() {
            return key;
        }

        /** The axis a manifest key declares a cut on; null when the key declares none. */
        static Axis byKey(String key) {
            for (Axis a : values()) if (a.key.equals(key)) return a;
            return null;
        }
    }
}
