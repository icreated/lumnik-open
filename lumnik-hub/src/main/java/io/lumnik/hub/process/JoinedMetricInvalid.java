package io.lumnik.hub.process;

import io.lumnik.common.security.ScopeGrants;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.view.ViewFilter;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * #2870: a row Process on an Entity that joins an invalid metric. The columns joined from it are empty until somebody repairs
 * it, and nothing else says so: the Process would list as observing. An empty column makes its line unknown, so a condition
 * that reads one is never met.
 */
record JoinedMetricInvalid(boolean decidesNothing, String reason) {

    /** Of {@code p} on {@code entity}, {@code invalid} being the tenant's invalid metrics by name; its conditions' first. */
    static Optional<JoinedMetricInvalid> of(StoredProcess p, EntityManifest entity, Map<String, StoredMetric> invalid) {
        if (entity.metricJoins().stream().noneMatch(j -> invalid.containsKey(j.metric()))) return Optional.empty();
        ProcessConsumer.Rule rule = ProcessConsumer.Rule.of(p);
        Map<String, List<String>> read = rule.readSources();
        Optional<StoredMetric> held = metric(entity, read.getOrDefault("spec.hold", List.of()), invalid);
        boolean decidesNothing = held.isPresent() || neverMet(rule, line -> metric(entity,
            WatchFingerprint.columnsRead(List.of(line)), invalid).isPresent());
        return rule.lines().stream().map(when -> metric(entity, WatchFingerprint.columnsRead(when), invalid))
            .flatMap(Optional::stream).findFirst().or(() -> held)
            .or(() -> metric(entity, read.values().stream().flatMap(List::stream).toList(), invalid))
            .map(m -> new JoinedMetricInvalid(decidesNothing, said(m)));
    }

    /**
     * Whether no row can decide, a line {@code empty} says being unknown for each. The bands are read in order, up to the
     * first that is not false ({@link BandTable#rank}): one all of whose lines are unknown hides those after it, one with
     * another line may be false and let them be read. Past them all, a table still decides for a row that leaves its bands.
     */
    private static boolean neverMet(ProcessConsumer.Rule rule, Predicate<ViewFilter> empty) {
        for (List<ViewFilter> when : rule.lines()) {
            if (when.stream().allMatch(empty)) return true;
            if (when.stream().noneMatch(empty)) return false;
        }
        return !rule.table().declared();
    }

    private static Optional<StoredMetric> metric(EntityManifest entity, List<String> read, Map<String, StoredMetric> invalid) {
        return entity.dependencies(read).stream().map(entity::metricOf).flatMap(Optional::stream).filter(invalid::containsKey)
            .findFirst().map(invalid::get);
    }

    /** A bound caller learns no name of a scope it does not hold, as its Entity's own apply says none. */
    private static String said(StoredMetric m) {
        return ScopeGrants.allows(m.scope()) ? "metric " + m.name() + ", joined by its entity, is invalid: " + m.invalidReason()
            : "a metric its entity joins is invalid";
    }
}
