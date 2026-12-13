package io.lumnik.hub.lux;

import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.tenant.ManifestOwner;

import java.util.Optional;

/** Whether a metric can carry a vital: one materialised row, one measure. First failing rule wins. */
public final class VitalFit {

    private VitalFit() {}

    /**
     * The one fitness rule, the apply door's and every Lux read's: why a vital of {@code owner} ({@code null}: shared)
     * over {@code measure} cannot read {@code metric} as it stands, {@code manifest} its manifest as this hub reads it
     * ({@link #readable}); empty when it fits. The metric is valid (an invalid one has no view to read), the vital's
     * owner reads it (a shared vital, a shared metric), its manifest reads, and its shape carries one measure.
     */
    public static Optional<String> unfit(StoredMetric metric, Long owner, Optional<MetricManifest> manifest,
                                         String measure) {
        if (!"valid".equals(metric.status())) return Optional.of("spec.metric: the metric is invalid");
        if (owner == null ? metric.owner() != null : !ManifestOwner.reads(owner, metric.owner()))
            return Optional.of("spec.metric: no such metric");
        if (manifest.isEmpty()) return Optional.of("spec.metric: the metric is invalid");
        return unfit(manifest.get(), measure);
    }

    /** The shape part of {@link #unfit(StoredMetric, Long, Optional, String)}: the refusal, or empty when it fits. */
    static Optional<String> unfit(MetricManifest metric, String measure) {
        if (!metric.materialize()) return Optional.of("spec.metric: the metric is not materialised");
        if (!metric.by().isEmpty() || metric.grain() != null)
            return Optional.of("spec.metric: the metric has groups (by); a vital reads one row");
        if (metric.periods().declared()) return notOneMeasure("periods");
        if (metric.overTime().declared()) return notOneMeasure("over_time");
        if (metric.across().declared()) return notOneMeasure("across");
        if (metric.durations().declared()) return notOneMeasure("durations");
        if (!metric.measures().containsKey(measure)) return Optional.of("spec.measure: not a measure of the metric");
        return Optional.empty();
    }

    /** {@code yaml}, a metric's manifest, as this hub reads it now; empty when it no longer does. */
    static Optional<MetricManifest> readable(String yaml) {
        try {
            return Optional.of(MetricManifestParser.INSTANCE.parse(yaml));
        } catch (IllegalArgumentException unreadable) {
            return Optional.empty();
        }
    }

    private static Optional<String> notOneMeasure(String key) {
        return Optional.of("spec.metric: the metric has " + key + "; a vital reads one measure");
    }
}
