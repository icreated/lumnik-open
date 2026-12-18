package io.lumnik.hub.unit;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.StoredCitation;

import java.sql.Connection;
import java.util.Map;
import java.util.Optional;

/**
 * #2515: the units of an Entity's columns as a tenant reads them: those it declares, and each column it joins from a
 * metric in the unit of its measure
 * ({@link UnitWarnings#unitsOf(EntityManifest, java.util.function.Function, Vocabulary)}). What a row Process compares
 * and an Export delivers (#2516). #2541: read in its owner's units ({@link #vocabulary}), whoever reads it.
 */
public final class EntityUnits {

    private EntityUnits() {}

    /**
     * The units {@code entity}'s text is read in (#2541): its owner's — a shared Entity's, the catalogue only (#2526) —
     * never its reader's. Its columns' units, its formulas', and the unit a filter on its rows names for a column read
     * per row: the rows are the Entity's.
     */
    public static Vocabulary vocabulary(Connection c, EntityManifest entity) {
        return UnitsStore.vocabulary(c, EntityViewCompiler.owner(c, entity.name()));
    }

    /** Each joined metric in the definition {@code tenant} reads now; every unit in {@code vocabulary}, its own. */
    public static Map<String, UnitRef> of(Connection c, long tenant, EntityManifest entity, Vocabulary vocabulary) {
        return UnitWarnings.unitsOf(entity, metric -> MetricStore.latestCitation(c, tenant, metric), vocabulary);
    }

    /**
     * {@link #of}, {@code metric} read in {@code citation} — the definition its apply replaces: what the columns held
     * before it.
     */
    public static Map<String, UnitRef> before(Connection c, long tenant, EntityManifest entity, String metric,
                                              StoredCitation citation, Vocabulary vocabulary) {
        return UnitWarnings.unitsOf(entity, name -> name.equals(metric) ? Optional.of(citation)
            : MetricStore.latestCitation(c, tenant, name), vocabulary);
    }
}
