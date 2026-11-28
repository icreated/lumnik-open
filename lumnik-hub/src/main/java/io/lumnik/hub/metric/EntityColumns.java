package io.lumnik.hub.metric;

import io.lumnik.hub.entity.EntityManifest;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What an entity really has, for {@link MetricValidator}: the catalogue types of {@code v_<entity>}, the declared
 * domains of its stored manifest, its scopes, its match columns and its business zone, as
 * {@link EntityManifest#sqlZone(String)} names it (a null or blank zone is UTC, a padded one is stripped). Built from
 * the database by the caller; this record holds no connection.
 */
public record EntityColumns(String entity, Set<String> scopes, Map<String, String> pgTypes,
                            Map<String, List<String>> domains, Set<String> matchColumns, String zone) {

    public EntityColumns {
        scopes = scopes == null ? Set.of() : Set.copyOf(scopes);
        pgTypes = pgTypes == null ? Map.of() : Map.copyOf(pgTypes);
        domains = domains == null ? Map.of() : Map.copyOf(domains);
        matchColumns = matchColumns == null ? Set.of() : Set.copyOf(matchColumns);
        zone = EntityManifest.sqlZone(zone);
    }
}
