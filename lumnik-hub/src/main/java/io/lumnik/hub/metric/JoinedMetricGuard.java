package io.lumnik.hub.metric;

import io.lumnik.hub.entity.EntityFormulaSql;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.entity.MetricJoiners.Joiner;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * #2288: a metric an Entity joins keeps what the join reads. Its delete is refused; a re-apply is refused when
 * {@link MetricJoiners#mismatch} finds the joining Entity no longer fits it, when it changes the nature of a column the
 * join maps (a measure, or a role in a periods entry, #2304), when it changes the family of a column the join reads,
 * when it closes a cycle, or when it leaves a formula of the Entity over units that do not hold (#2300) — each naming
 * the Entity. Anything else (a {@code where}, a new measure) is a new definition version the join reads as it is.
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
            // each refusal says what to change: the join, or a formula's units, which the Entity or the metric declares
            broken(c, tenant, store, m, previous, joiner, after).map(why -> why + " — change the entity's join first")
                .or(() -> formulasBroken(c, tenant, joiner)
                    .map(why -> why + " — change the entity's formula or the metric's unit first"))
                .ifPresent(why -> {
                    throw new MetricJoinedException("metric '" + m.name() + "' is joined by entity " + joiner.entity()
                        + ": " + why);
                });
        }
    }

    /**
     * #2300: the joining Entity's formulas, as the joiner read it, over the units of what it joins, this metric's from
     * the citation its compilation just wrote on this transaction, the other joins' as stored; empty when they hold.
     * A joiner none of whose formulas reads a column this metric brings is not asked: its units cannot have changed.
     */
    private static Optional<String> formulasBroken(Connection c, long tenant, Joiner joiner) {
        EntityManifest entity = joiner.manifest();
        Set<String> read = entity.withFormulaOperands(entity.formulas().keySet());
        if (joiner.join().map().values().stream().noneMatch(read::contains)) return Optional.empty();
        return EntityFormulaSql.unitsBroken(c, tenant, joiner.manifest());
    }

    private static Optional<String> broken(Connection c, long tenant, MetricStore store, MetricManifest m,
                                           Optional<MetricManifest> previous, Joiner joiner, Map<String, String> after) {
        Optional<String> unfit = MetricJoiners.mismatch(m, after, joiner.scopes(), joiner.join());
        if (unfit.isPresent()) return unfit;
        Optional<String> renatured = previous.flatMap(was -> natureChanged(joiner.join(), was, m));
        if (renatured.isPresent()) return renatured;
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

    /**
     * #2304: a column {@code join} maps that would change nature from {@code was} to {@code is} — a measure becoming a
     * column of a periods entry, one becoming a measure, or another role or entry — read from each definition's periods
     * ({@link MetricJoiners#windowColumns}), never from its name. Whether the Entity's rows read it as a window, and so
     * whether a row Process reading it must roll, would change under them.
     */
    private static Optional<String> natureChanged(EntityManifest.MetricJoin join, MetricManifest was, MetricManifest is) {
        Map<String, PeriodColumn> before = MetricJoiners.windowColumns(join, was);
        Map<String, PeriodColumn> after = MetricJoiners.windowColumns(join, is);
        for (Map.Entry<String, String> mapped : join.map().entrySet()) {
            String from = nature(before.get(mapped.getValue()));
            String to = nature(after.get(mapped.getValue()));
            if (!from.equals(to)) return Optional.of("'" + mapped.getKey() + "' would change from " + from + " to " + to);
        }
        return Optional.empty();
    }

    /** A mapped column's nature, in words: a measure, or its role in one periods entry. */
    private static String nature(PeriodColumn column) {
        if (column == null) return "a measure";
        String role = switch (column.role()) {
            case CURRENT -> "the current side";
            case PREVIOUS -> "the previous side";
            case FORMULA -> "a formula";
            case BOUND -> "the bound " + column.field();
            case DAYS -> "the days";
            case COVERAGE -> "the coverage";
        };
        return role + " of the periods entry " + column.entry();
    }
}
