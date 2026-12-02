package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.format.ColumnFormatterRegistry;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricStore.StoredMetric;

import java.util.Optional;
import java.util.Set;

/**
 * The checks an Export of a metric holds against the metric as it is now (#2242, spec 2026-12-01 §5): it exists in the
 * tenant, it is materialised, the Export's scope is its scope, and every column the Export reads is a column of its
 * view other than {@code _disputed}. The apply door asks them before storing the Export; the drainer asks them again
 * when it takes a delivery, since a metric re-applied meanwhile may have lost a column.
 */
public final class MetricSource {

    private MetricSource() {}

    /** The first problem, worded as the apply door's 400, or the shape the snapshot reads and writes. */
    public static ExportDefinitionCheck.Verdict resolve(ExportManifest manifest, Optional<StoredMetric> metric,
                                                        Set<String> viewColumns, ColumnFormatterRegistry formatters) {
        Optional<String> problem = problem(manifest, metric, viewColumns);
        if (problem.isPresent()) return new ExportDefinitionCheck.Problem(problem.get());
        try {
            return new ExportDefinitionCheck.Holds(SnapshotShape.of(manifest, formatters.compile(manifest)));
        } catch (IllegalArgumentException e) {
            return new ExportDefinitionCheck.Problem(e.getMessage());
        }
    }

    /**
     * The first way the metric fails the Export, in the one order every reader asks (#2243): existence, then scope — a
     * caller of another scope learns nothing more of the metric than that it is not its scope's — then
     * {@code materialize}, then the columns and the filter's columns. {@link #problem} words it for the apply door and
     * the drainer, {@link #waiting} for {@code lm export list}.
     */
    sealed interface Gap {
        record Missing(String metric) implements Gap {}

        record OtherScope(String scope, String metric) implements Gap {}

        record NotMaterialised(String metric) implements Gap {}

        /** {@code filterIndex} is the {@code spec.filter} entry naming {@code column}, or -1 for {@code spec.columns}. */
        record NoColumn(String metric, String column, int filterIndex) implements Gap {}
    }

    private static Optional<Gap> gap(ExportManifest manifest, Optional<StoredMetric> found, Set<String> viewColumns) {
        Optional<Gap> scoped = scopeGap(manifest.metric(), manifest.scope(), found);
        if (scoped.isPresent()) return scoped;
        StoredMetric metric = found.orElseThrow();
        if (!metric.materialize()) return Optional.of(new Gap.NotMaterialised(metric.name()));
        for (String col : manifest.columns())
            if (!readable(col, viewColumns)) return Optional.of(new Gap.NoColumn(metric.name(), col, -1));
        for (int i = 0; i < manifest.filter().size(); i++) {
            String col = manifest.filter().get(i).column();
            if (!readable(col, viewColumns)) return Optional.of(new Gap.NoColumn(metric.name(), col, i));
        }
        return Optional.empty();
    }

    private static Optional<Gap> scopeGap(String name, String scope, Optional<StoredMetric> found) {
        if (found.isEmpty()) return Optional.of(new Gap.Missing(name));
        if (!found.get().scope().equals(scope)) return Optional.of(new Gap.OtherScope(scope, found.get().name()));
        return Optional.empty();
    }

    /** A gap as the apply door's 400 and the drainer's {@code definition} reason say it. */
    private static String sentence(Gap gap) {
        return switch (gap) {
            case Gap.Missing g -> "spec.source.metric: no metric named '" + g.metric() + "'";
            case Gap.OtherScope g -> "spec.scope '" + g.scope() + "' is not the scope of metric '" + g.metric() + "'";
            case Gap.NotMaterialised g ->
                "spec.source.metric: metric " + g.metric() + " is not materialised (materialize: true)";
            case Gap.NoColumn g -> (g.filterIndex() < 0 ? "spec.columns" : "spec.filter[" + g.filterIndex() + "].column")
                + ": '" + g.column() + "' is not a column of metric '" + g.metric() + "'";
        };
    }

    private static Optional<String> problem(ExportManifest manifest, Optional<StoredMetric> found,
                                            Set<String> viewColumns) {
        return gap(manifest, found, viewColumns).map(MetricSource::sentence);
    }

    /**
     * Whether a metric named {@code name} exists for an Export of {@code scope}, and is of that scope (#2243): what
     * {@code export-metrics} asks when a publication reserves a delivery, worded as {@link #problem} words it.
     */
    public static Optional<String> scopeProblem(String name, String scope, Optional<StoredMetric> found) {
        return scopeGap(name, scope, found).map(MetricSource::sentence);
    }

    /**
     * What {@code lm export list} says of an Export subscribed to its metric's publication (#2243, spec §7): why a
     * publication cannot be delivered, the first that applies; empty when it can. {@code computed} is whether the metric
     * has a current result, asked last.
     */
    public static Optional<String> waiting(ExportManifest manifest, Optional<StoredMetric> found,
                                           Set<String> viewColumns, boolean computed) {
        Optional<String> gap = gap(manifest, found, viewColumns).map(g -> switch (g) {
            case Gap.Missing m -> "metric " + m.metric() + " does not exist";
            case Gap.OtherScope o -> "scope " + o.scope() + " is not metric " + o.metric() + "'s";
            case Gap.NotMaterialised n -> "metric " + n.metric() + " is not materialised";
            case Gap.NoColumn c -> "metric " + c.metric() + " has no column " + c.column();
        });
        if (gap.isPresent() || computed) return gap;
        return Optional.of("metric " + manifest.metric() + " is not computed yet");
    }

    private static boolean readable(String column, Set<String> viewColumns) {
        return viewColumns.contains(column) && !MetricCompiler.DISPUTED_COLUMN.equals(column);
    }

    /** The columns of the metric's view as the catalog has them now: empty when the view does not exist. */
    public static Set<String> viewColumns(AgroalDataSource ds, String metric) {
        return Jdbc.transaction(ds, "MetricSource.viewColumns",
            (Jdbc.TxFunction<Set<String>>) c -> Set.copyOf(EntityViewCompiler.columnTypesOf(c, MetricCompiler.viewName(metric)).keySet()));
    }
}
