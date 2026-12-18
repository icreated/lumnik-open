package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.ask.LeakGuard;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.unit.ReadUnits;

import java.util.List;

/**
 * #2523: the units of a view's columns, read now, as the rows are — an Entity's as its read states them, a metric's from
 * its newest citation. Never from the card: a change rebuilds it after its request, and a card from before #2509 carries
 * none. Any other table's columns hold none.
 */
final class ViewUnits {

    private ViewUnits() {}

    static ReadUnits of(AgroalDataSource adminDs, EntityRegistry registry, long tenant, ResolvedView rv) {
        List<String> columns = rv.columns().stream().map(ResolvedView.Column::name).toList();
        String entity = EntityViewCompiler.entityNameFromView(rv.table());
        if (entity != null) {
            EntityManifest m = registry.find(tenant, entity);
            if (m == null) return ReadUnits.NONE;
            return Jdbc.transaction(adminDs, "ViewUnits.entity", c -> {
                return ReadUnits.of(c, tenant, m).only(columns);   // a block: an expression matches both bodies
            });
        }
        String metric = MetricCompiler.metricNameFromView(LeakGuard.withSchema(rv.table()));
        if (metric == null) return ReadUnits.NONE;
        return Jdbc.transaction(adminDs, "ViewUnits.metric", c -> {
            // its citation in its owner's units (#2542)
            return MetricStore.latestCited(c, tenant, metric).map(cited -> ReadUnits.of(cited.citation(), columns,
                cited.owner())).orElse(ReadUnits.NONE);
        });
    }
}
