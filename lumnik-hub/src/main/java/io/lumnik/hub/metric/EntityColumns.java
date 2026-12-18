package io.lumnik.hub.metric;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What an entity really has, for {@link MetricValidator}: the catalogue types of {@code v_<entity>}, the declared
 * domains of its stored manifest, its scopes, its match columns and its business zone, as
 * {@link EntityManifest#sqlZone(String)} names it (a null or blank zone is UTC, a padded one is stripped). Built from
 * the database by the caller; this record holds no connection. {@code pgTypes} holds the canonical columns a metric
 * reads; {@code viewColumns} every column of the view, its formulas (#2300), joined (#2288) and reserved ones too, the
 * names a duration (#2330) must not take: the pgTypes' alone when the caller gives none. {@code units} holds each
 * canonical column's declared unit (#2476), as {@code columns.<name>.unit} writes it; a column without one is absent.
 * {@code vocabulary}: the units a metric over it reads — its owner's (#2541), the catalogue when none is given — in
 * which its measures' are read. {@code entityVocabulary}: the Entity's owner's, in which {@code units} were read and a
 * filter on its rows names a unit — a shared Entity's, the catalogue only, whoever reads it.
 */
public record EntityColumns(String entity, Set<String> scopes, Map<String, String> pgTypes,
                            Map<String, List<String>> domains, Set<String> matchColumns, String zone,
                            Set<String> viewColumns, Map<String, UnitRef> units, Vocabulary vocabulary,
                            Vocabulary entityVocabulary) {

    public EntityColumns {
        scopes = scopes == null ? Set.of() : Set.copyOf(scopes);
        pgTypes = pgTypes == null ? Map.of() : Map.copyOf(pgTypes);
        domains = domains == null ? Map.of() : Map.copyOf(domains);
        matchColumns = matchColumns == null ? Set.of() : Set.copyOf(matchColumns);
        zone = EntityManifest.sqlZone(zone);
        Set<String> all = new HashSet<>(pgTypes.keySet());
        if (viewColumns != null) all.addAll(viewColumns);
        viewColumns = Set.copyOf(all);
        units = units == null ? Map.of() : Map.copyOf(units);
        vocabulary = vocabulary == null ? Vocabulary.CATALOGUE : vocabulary;
        entityVocabulary = entityVocabulary == null ? Vocabulary.CATALOGUE : entityVocabulary;
    }

    /** An entity whose columns declare no unit. */
    public EntityColumns(String entity, Set<String> scopes, Map<String, String> pgTypes,
                         Map<String, List<String>> domains, Set<String> matchColumns, String zone,
                         Set<String> viewColumns) {
        this(entity, scopes, pgTypes, domains, matchColumns, zone, viewColumns, null, null, null);
    }

    /** An entity whose view has its canonical columns only. */
    public EntityColumns(String entity, Set<String> scopes, Map<String, String> pgTypes,
                         Map<String, List<String>> domains, Set<String> matchColumns, String zone) {
        this(entity, scopes, pgTypes, domains, matchColumns, zone, null, null, null, null);
    }

    /** The entity with each duration of the metric (#2330) read as an {@code integer} column of its rows. */
    public EntityColumns withDurations(Durations durations) {
        if (!durations.declared()) return this;
        Map<String, String> typed = new HashMap<>(pgTypes);
        durations.entries().keySet().forEach(name -> typed.put(name, "integer"));
        return new EntityColumns(entity, scopes, typed, domains, matchColumns, zone, viewColumns, units, vocabulary,
            entityVocabulary);
    }
}
