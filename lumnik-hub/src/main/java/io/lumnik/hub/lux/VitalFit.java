package io.lumnik.hub.lux;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.metric.Durations;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.unit.UnitsStore;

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
                                         String measure, String unit, String appliedOver, Vocabulary units) {
        if (!"valid".equals(metric.status())) return Optional.of("spec.metric: the metric is invalid");
        if (owner == null ? metric.owner() != null : !ManifestOwner.reads(owner, metric.owner()))
            return Optional.of("spec.metric: no such metric");
        if (manifest.isEmpty()) return Optional.of("spec.metric: the metric is invalid");
        return unfit(manifest.get(), measure, unit, appliedOver, units, UnitsStore.ofSource(metric.owner(), units));
    }

    /**
     * The shape part of {@link #unfit(StoredMetric, Long, Optional, String, String, String, Vocabulary)}: the refusal,
     * or empty when it fits. {@code unit} is the vital's {@code spec.unit}; {@code appliedOver} the unit its measure
     * held when it was applied — {@code ""} none, {@code null} not recorded (before V150), which skips the
     * moved-measure check. {@code unit} is read in {@code units}, the vital's owner's (#2541); the measure's, held then
     * and now, in {@code measures}, its metric's owner's.
     */
    static Optional<String> unfit(MetricManifest metric, String measure, String unit, String appliedOver,
                                  Vocabulary units, Vocabulary measures) {
        if (!metric.materialize()) return Optional.of("spec.metric: the metric is not materialised");
        if (!metric.by().isEmpty() || metric.grain() != null)
            return Optional.of("spec.metric: the metric has groups (by); a vital reads one row");
        // periods and over_time also cut a result at a coverage, which moves with no content changing (#2578)
        if (metric.periods().declared()) return notOneMeasure("periods");
        if (metric.overTime().declared()) return notOneMeasure("over_time");
        if (metric.across().declared()) return notOneMeasure("across");
        // #2578: a duration is a number of each row, which only the rows move; read or not, open: coverage is refused
        for (Durations.Duration d : metric.durations().entries().values()) {
            if (d.open() == Durations.Open.COVERAGE) return Optional.of("spec.metric: the metric's spec.durations."
                + d.name() + ".open is coverage: its result is cut at the sources' coverage, which a vital does not "
                + "read yet");
        }
        if (!metric.measures().containsKey(measure)) return Optional.of("spec.measure: not a measure of the metric");
        // #2489: a vital has no rows: a unit read from each one means nothing here (a stored one reads, and does not fit)
        if (unit != null && UnitRef.of(unit) instanceof UnitRef.PerRow)
            return Optional.of("spec.unit: a vital reads one figure, in one unit — never one read from each row");
        // #2483: thresholds written in a known unit the measure does not hold are compared with a number in another one
        String held = metric.measures().get(measure).unit();
        if (unit != null && held != null
            && UnitWarnings.knownApart(UnitRef.of(unit, units), UnitRef.of(held, measures)))
            return Optional.of("spec.unit: the vital reads " + unit + ", and the measure holds " + held
                + "; the hub converts no threshold");
        // #2483: a vital's thresholds were written in the unit its measure held then (appliedOver, "" none, null not
        // recorded): a measure that moved since — kg to t — would read them in another unit, with spec.unit or without
        if (appliedOver != null && !UnitRef.same(appliedOver.isEmpty() ? null : appliedOver, held, measures))
            return Optional.of("spec.measure: the measure held " + (appliedOver.isEmpty() ? "no unit" : appliedOver)
                + " when the vital was applied, and holds " + (held == null ? "no unit" : held)
                + " now; apply the vital again");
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
