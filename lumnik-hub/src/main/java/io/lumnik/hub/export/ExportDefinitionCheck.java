package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.format.ColumnFormatterRegistry;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.view.ColumnKind;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The export's cross-checks against its entity — does the entity exist, is spec.scope one of its
 * declared scopes, is every spec.columns[i] and spec.filter[i].column one of its columns (canonical, or
 * joined from a metric, #2288: its run records the result it read), does every format step compile, does every
 * column's receiver's unit convert from the one it holds, a number (#2508). One rule shared by the apply door (400)
 * and every run (Failed / definition), so an entity changed after apply fails the run with the very sentence
 * apply would have refused it with.
 */
public final class ExportDefinitionCheck {

    private ExportDefinitionCheck() {}

    /** What a definition resolves to: the first problem, or the shape a snapshot reads and writes. */
    public sealed interface Verdict {}

    /** Worded as the apply door's 400. */
    public record Problem(String sentence) implements Verdict {}

    public record Holds(SnapshotShape shape) implements Verdict {}

    /** The units an Export reads (#2541): its Entity's owner's — the catalogue for a shared one — and its own. */
    public record Vocabularies(Vocabulary source, Vocabulary own) {}

    /**
     * {@code kinds}: the kinds of the entity view's columns ({@link #kinds}), what a column converted into its
     * receiver's unit must be a number of. {@code units} are read only when a column says its receiver's unit: a run
     * asks this each time.
     */
    public static Verdict resolve(ExportManifest manifest, EntityManifest entity, Map<String, ColumnKind> kinds,
                                  ColumnFormatterRegistry formatters, Supplier<Vocabularies> units) {
        Optional<String> problem = problem(manifest, entity);
        if (problem.isPresent()) return new Problem(problem.get());
        try {
            Map<String, Conversion> conversions = manifest.output().stream().noneMatch(c -> c.unit() != null) ? Map.of()
                : conversions(manifest, entity, units.get());
            ExportUnits.requireNumbers(manifest, conversions, kinds, "the view of entity " + entity.name());
            return new Holds(SnapshotShape.of(manifest, formatters.compile(manifest), conversions));
        } catch (IllegalArgumentException e) {
            return new Problem(e.getMessage());
        }
    }

    private static Map<String, Conversion> conversions(ExportManifest manifest, EntityManifest entity,
                                                       Vocabularies units) {
        return ExportUnits.conversions(manifest, UnitWarnings.unitsOf(entity, units.source()), joined(entity),
            units.source(), units.own());
    }

    /**
     * The kinds of {@code entity}'s view columns, read on {@code ds} — only when a column of {@code manifest} says its
     * receiver's unit (#2508), the one rule reading them; empty otherwise, or with no entity.
     */
    public static Map<String, ColumnKind> kinds(AgroalDataSource ds, ExportManifest manifest, EntityManifest entity) {
        if (entity == null || manifest.output().stream().noneMatch(c -> c.unit() != null)) return Map.of();
        return Jdbc.transaction(ds, "ExportDefinitionCheck.kinds",
            (Jdbc.TxFunction<Map<String, ColumnKind>>) c -> EntityViewCompiler.viewColumnKinds(c, entity.name()));
    }

    /** Each column {@code entity} joins from a metric (#2288), with what it is: an Export reads no unit there. */
    private static Map<String, String> joined(EntityManifest entity) {
        Map<String, String> joined = new HashMap<>();
        for (EntityManifest.MetricJoin j : entity.metricJoins())
            j.map().values().forEach(column -> joined.put(column, "joined from metric " + j.metric()));
        return joined;
    }

    private static Optional<String> problem(ExportManifest manifest, EntityManifest entity) {
        if (entity == null) {
            return Optional.of("spec.source.entity: no entity named '" + manifest.entity() + "'");
        }
        if (!entity.scopes().contains(manifest.scope())) {
            return Optional.of("spec.scope '" + manifest.scope()
                + "' is not one of the declared scopes of entity '" + entity.name() + "': "
                + entity.scopes());
        }
        List<String> entityColumns = entity.viewColumns();
        for (String col : manifest.columns()) {
            if (!entityColumns.contains(col)) {
                return Optional.of("spec.columns: '" + col + "' is not a column of entity '"
                    + entity.name() + "'");
            }
        }
        for (int i = 0; i < manifest.filter().size(); i++) {
            String col = manifest.filter().get(i).column();
            if (!entityColumns.contains(col)) {
                return Optional.of("spec.filter[" + i + "].column: '" + col
                    + "' is not a column of entity '" + entity.name() + "'");
            }
        }
        return Optional.empty();
    }
}
