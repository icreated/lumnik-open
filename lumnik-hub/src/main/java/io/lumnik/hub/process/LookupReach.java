package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.sql.ManagedIndex.Spec;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * One way a change in a lookup table reaches the fused rows of an Entity (#1834): a {@code joins:} entry, seen from one of
 * the Entity's sources. A lookup row's key selects the rows of the source whose {@code from} value meets it, and each of
 * those rows is the match key of a fused row to evaluate.
 *
 * <p>The keys are written by {@link EntityViewCompiler}, the functions the view itself joins by: a reader that
 * compared another way would reach rows the view does not fuse, and miss rows it does. {@link #fromKey} is also the
 * expression of the index the hub manages for the reverse read ({@link #index}), so the planner can use it.
 *
 * @param target which reach this is, stable across events: the work rows are unique on it (one lookup event can match
 *               several joins of an Entity, and a join can be read from several sources)
 * @param lookupTable the lookup, schema-qualified as an event names it
 * @param sourceTable the source's bare table name
 * @param matchKeys the source's match key, column by column, as the view groups it
 * @param fromKey the source's join key, as the view compares it
 * @param toKey the lookup's join key, as the view compares it
 * @param keyType the SQL type {@link #toKey}'s value is bound as ({@code text}, {@code date}, {@code timestamptz})
 */
record LookupReach(String target, String lookupTable, String sourceTable, List<String> matchKeys, String fromKey,
                   String toKey, String keyType) implements Reach {

    /** Every reach of an Entity: each join from each source that maps the join's {@code from} and the whole match key. */
    static List<LookupReach> of(EntityManifest m, EntityViewCompiler.Sources catalog) {
        List<LookupReach> out = new ArrayList<>();
        if (m.resolution() != null) return out;
        for (EntityManifest.Source s : m.sources()) {
            if (m.match().stream().anyMatch(c -> EntityViewCompiler.sourceColumn(m, s, c) == null)) continue;   // fuses nothing
            List<String> matchKeys = EntityViewCompiler.matchKeyExpressions(m, catalog, s.table());
            for (EntityManifest.Join j : m.watchedJoins()) {   // #2439: a span's readings reach rows as a lookup does
                String from = EntityViewCompiler.sourceColumn(m, s, j.from());
                if (from == null) continue;
                if (out.stream().anyMatch(r -> r.target().equals(target(m, s, j)))) continue;   // a span over a joined table
                out.add(new LookupReach(target(m, s, j), EntityViewCompiler.SCHEMA + "." + j.table(), s.table(), matchKeys,
                    EntityViewCompiler.lookupFromKey(m, catalog, j, s.table(), from, ""),
                    EntityViewCompiler.lookupToKey(m, catalog, j), EntityViewCompiler.lookupKeyType(m, catalog, j)));
            }
        }
        return out;
    }

    private static String target(EntityManifest m, EntityManifest.Source s, EntityManifest.Join j) {
        return m.name() + ":" + s.table() + ":" + j.table() + ":" + j.from() + ">" + j.to();
    }

    /** What a reach through another Entity's source adds to its join's target ({@link #throughEntities}). */
    static final String THROUGH = "<";

    /** Another Entity whose view a join reads, with the catalog of its sources. */
    record Joined(EntityManifest entity, EntityViewCompiler.Sources catalog) {}

    /**
     * #2438: the reaches of the joins that read ANOTHER Entity's view. A change in a table that Entity fuses is a change of
     * its view's row: each of its sources is a lookup, whose key is that Entity's match key read off the source as its
     * view groups it, compared as the join compares its {@code to}. Only a join by that Entity's whole match key names the
     * rows a change reaches ({@link #notThrough}); any other join of a view reaches nothing here.
     *
     * @param joined the Entity behind a join's view ({@code connector.v_…}), or empty
     */
    static List<LookupReach> throughEntities(EntityManifest m, EntityViewCompiler.Sources catalog,
                                             Function<String, Optional<Joined>> joined) {
        List<LookupReach> out = new ArrayList<>();
        if (m.resolution() != null) return out;
        for (EntityManifest.Join j : m.joins()) {
            String view = EntityViewCompiler.SCHEMA + "." + j.table();
            if (EntityViewCompiler.entityNameFromView(view) == null) continue;
            Joined other = joined.apply(view).orElse(null);
            if (other == null || notThrough(other.entity(), j).isPresent()) continue;
            for (EntityManifest.Source s : m.sources()) {
                if (m.match().stream().anyMatch(c -> EntityViewCompiler.sourceColumn(m, s, c) == null)) continue;
                String from = EntityViewCompiler.sourceColumn(m, s, j.from());
                if (from == null) continue;
                List<String> matchKeys = EntityViewCompiler.matchKeyExpressions(m, catalog, s.table());
                String fromKey = EntityViewCompiler.lookupFromKey(m, catalog, j, s.table(), from, "");
                List<EntityManifest.Source> otherSources = other.entity().sources();
                for (int listing = 0; listing < otherSources.size(); listing++) {
                    EntityManifest.Source s2 = otherSources.get(listing);
                    if (EntityViewCompiler.sourceColumn(other.entity(), s2, j.to()) == null) continue;   // fuses nothing
                    String key = EntityViewCompiler.matchKeyExpressions(other.entity(), other.catalog(), s2).get(0);
                    // a table the other Entity lists twice has a key per listing: one work target each
                    out.add(new LookupReach(target(m, s, j) + THROUGH + listing + ":" + s2.table(),
                        EntityViewCompiler.SCHEMA + "." + s2.table(),
                        s.table(), matchKeys, fromKey, EntityViewCompiler.joinedToKey(m, catalog, j, key),
                        EntityViewCompiler.lookupKeyType(m, catalog, j)));
                }
            }
        }
        return out;
    }

    /**
     * Why a join of {@code other}'s view cannot be watched through, or empty: {@code other} is a {@code match:} Entity and the
     * join reads it by its whole match key — the one value a change of its row carries. The reason follows the view's name.
     */
    static Optional<String> notThrough(EntityManifest other, EntityManifest.Join j) {
        if (!EntityProcessTargets.servable(other)) return Optional.of(", the view of a resolution: Entity, whose rows a change does not name");
        if (!other.match().equals(List.of(j.to()))) {
            return Optional.of(" by " + j.to() + ", which is not the match key of Entity " + other.name() + " ("
                + String.join(", ", other.match()) + "): a change of " + other.name() + " would not name the rows it reaches"
                + (other.match().size() == 1 ? " — join it by " + other.match().get(0) : ""));
        }
        return Optional.empty();
    }

    /** The index that serves the reverse read: the tenant, then the join key — the one predicate the read has. */
    @Override
    public Spec index() {
        return new Spec(EntityViewCompiler.SCHEMA, sourceTable, List.of("tenant_id", fromKey));
    }

    /** By {@link #fromKey} under an explicit tenant, on the admin pool; binds the tenant, then the key. */
    @Override
    public String fromWhere() {
        StringBuilder sql = new StringBuilder(" FROM ").append(EntityViewCompiler.SCHEMA).append('.').append(quoteIdent(sourceTable))
            .append(" WHERE tenant_id = ? AND ").append(fromKey).append(" = ?::").append(keyType);
        for (String k : matchKeys) sql.append(" AND (").append(k).append(") IS NOT NULL");
        return sql.toString();
    }

    @Override
    public int bind(PreparedStatement ps, long tenant, String key) throws SQLException {
        ps.setLong(1, tenant);
        ps.setString(2, key);
        return 3;
    }
}
