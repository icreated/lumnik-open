package io.lumnik.hub.search;

import io.lumnik.hub.entity.EntityManifest;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The cross-manifest half of #669's allowlist: a SearchIndex may only name canonical columns of the
 * Entity it references. Asked at apply, and again whenever that Entity is re-applied — a column the
 * entity no longer has turns the SearchIndex invalid instead of silently projecting nothing. A column joined from a
 * metric is not indexed yet (#2288).
 */
final class SearchIndexDefinitionCheck {

    private SearchIndexDefinitionCheck() {}

    /** The first problem, addressed by manifest path, or empty when the SearchIndex is valid over {@code entity}. */
    static Optional<String> problem(SearchIndexManifest index, EntityManifest entity) {
        Set<String> canonical = new HashSet<>(entity.canonicalColumns());
        List<SearchIndexManifest.Field> fields = index.fields();
        for (int i = 0; i < fields.size(); i++) {
            String name = fields.get(i).name();
            // #2288: a metric's new generation marks nothing to project again, so its value would go stale in the index
            Optional<String> metric = entity.metricOf(name);
            if (metric.isPresent())
                return Optional.of("spec.fields[" + i + "].name: '" + name + "' is joined from metric " + metric.get()
                    + ": a SearchIndex does not index a metric's columns yet — its new generation would not reach it");
            if (!canonical.contains(name))
                return Optional.of("spec.fields[" + i + "].name: '" + name
                    + "' is not a canonical column of entity '" + entity.name() + "'");
        }
        return Optional.empty();
    }
}
