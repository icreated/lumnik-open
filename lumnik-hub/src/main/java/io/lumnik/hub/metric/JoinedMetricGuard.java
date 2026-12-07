package io.lumnik.hub.metric;

import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.entity.MetricJoiners.Joiner;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * #2288: a metric an Entity joins keeps what the join reads. Its delete is refused; a re-apply is refused when
 * {@link MetricJoiners#mismatch} finds the joining Entity no longer fits it, when it changes the family of a column the
 * join reads, or when it closes a cycle — each naming the Entity. Anything else (a {@code where}, a new measure) is a new
 * definition version the join reads as it is.
 */
final class JoinedMetricGuard {

    private JoinedMetricGuard() {
    }

    private static Optional<String> changed(String column, String was, String is) {
        String from = PointKey.family(was);
        String to = PointKey.family(is);
        return from == null || Objects.equals(from, to) ? Optional.empty()
            : Optional.of("'" + column + "' would change type (" + from + " to " + to + ")");
    }

    static void refuseDelete(Connection c, String name, Long owner) {
        List<Joiner> joiners = MetricJoiners.of(c, name, owner);
        if (!joiners.isEmpty())
            throw new MetricJoinedException("metric '" + name + "' is joined by entity "
                + String.join(", ", joiners.stream().map(Joiner::entity).toList()) + ": remove the join first");
    }

    /**
     * After {@code m} compiled, on its transaction: what each Entity joining it reads still holds, against what the
     * Entity's own view reads, and {@code previous}, its definition as it was (empty when it is the same).
     */
    static void requireKept(Connection c, long tenant, MetricStore store, MetricManifest m, Optional<MetricManifest> previous,
                            List<Joiner> joiners) {
        if (joiners.isEmpty()) return;
        Map<String, String> after = EntityViewCompiler.columnTypesOf(c, MetricCompiler.computeViewName(m.name()));
        for (Joiner joiner : joiners) {
            broken(c, tenant, store, m, previous, joiner, after).ifPresent(why -> {
                throw new MetricJoinedException("metric '" + m.name() + "' is joined by entity " + joiner.entity() + ": "
                    + why + " — change the entity's join first");
            });
        }
    }

    private static Optional<String> broken(Connection c, long tenant, MetricStore store, MetricManifest m,
                                           Optional<MetricManifest> previous, Joiner joiner, Map<String, String> after) {
        Optional<String> unfit = MetricJoiners.mismatch(m, after, joiner.scopes(), joiner.join());
        if (unfit.isPresent()) return unfit;
        // a measure as the joining Entity's view reads it, which exists whatever became of the metric's own views
        Map<String, String> read = EntityViewCompiler.columnTypesOf(c, EntityViewCompiler.viewName(joiner.entity()));
        for (Map.Entry<String, String> e : joiner.join().map().entrySet()) {
            Optional<String> changed = changed(e.getKey(), read.get(e.getValue()), after.get(e.getKey()));
            if (changed.isPresent()) return changed;
        }
        for (Map.Entry<String, String> on : joiner.join().on().entrySet()) {
            Optional<String> differ = MetricJoiners.kindsDiffer(on.getKey(), after.get(on.getKey()), on.getValue(),
                read.get(on.getValue()));
            if (differ.isPresent()) return differ;
        }
        if (previous.isPresent()) {
            Set<String> wasZero = MetricJoiners.zeroWhenAbsent(previous.get());
            Set<String> isZero = MetricJoiners.zeroWhenAbsent(m);
            for (String measure : joiner.join().map().keySet()) {
                if (wasZero.contains(measure) != isZero.contains(measure))
                    return Optional.of("'" + measure + "' would read a missing group as "
                        + (isZero.contains(measure) ? "0" : "unknown") + ", where the entity's view reads it as "
                        + (wasZero.contains(measure) ? "0" : "unknown"));
            }
        }
        return MetricJoiners.cycle(c, tenant, store, joiner.entity(), m.name(), m.entity())
            .map(path -> "it would close a cycle — " + path);
    }
}
