package io.lumnik.hub.process;

import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;

import java.sql.Connection;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Whether each scope still carries what its Processes read, held until the deciding transaction ends (#2761,
 * {@link TableScope#held}): a move that commits between the answer and the decision would leave the decision in a scope
 * without the table. Taken for a whole batch before any watch is locked, in one order: an Entity's apply takes the
 * Entity's row first and the watches after, so a batch that did the reverse would wait on it in a circle.
 */
final class HeldScopes {

    private final Map<List<String>, Boolean> held = new HashMap<>();

    /** The scopes of {@code processes}: each one's table, its members' view (#2426), its parent's table (#2425). */
    static HeldScopes of(Connection c, long tenant, Collection<StoredProcess> processes) {
        TreeSet<List<String>> asked = new TreeSet<>(Comparator.<List<String>, String>comparing(List::getFirst)
            .thenComparing(List::getLast));
        for (StoredProcess p : processes) {
            asked.add(List.of(p.onTable(), p.scope()));
            if (p.members() != null) asked.add(List.of(p.members().view(), p.scope()));
            if (p.heldBy() != null)
                ProcessManifestStore.byName(c, tenant, p.heldBy().process()).map(StoredProcess::onTable)
                    .ifPresent(table -> asked.add(List.of(table, p.scope())));
        }
        HeldScopes scopes = new HeldScopes();
        asked.forEach(a -> scopes.carries(c, tenant, a.getLast(), a.getFirst()));
        return scopes;
    }

    /** Asked now for a table no Process of the batch named: a Process or a parent applied again meanwhile. */
    boolean carries(Connection c, long tenant, String scope, String table) {
        return held.computeIfAbsent(List.of(table, scope), _ -> TableScope.held(c, tenant, scope, table));
    }
}
