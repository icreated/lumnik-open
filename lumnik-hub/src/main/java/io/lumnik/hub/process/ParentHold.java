package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;

import org.jboss.logging.Logger;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * #2425: whether a parent Process holds a child's decision for its row. The parent's row is the one of its Entity whose
 * match key is the child row's {@code key} value, read as the tenant reads it; the parent's rule judges it at the child's
 * instant, each reading past its validity unknown (#2419). It holds while that row is in one of its bands: a {@code when},
 * or any band of a table. Nothing holds when the parent is gone or disabled, of another scope than the child's, when the child row has no key, when the
 * parent has no row for it, when its verdict is unknown, or when it cannot be judged (its view gone, its key of another
 * type) — the child decides: one fault, never no obligation at all.
 */
final class ParentHold {

    private ParentHold() {}

    private static final Logger LOG = Logger.getLogger(ParentHold.class);

    static boolean holds(Connection c, long tenant, ProcessManifestStore.StoredProcess child, Map<String, Object> row,
                         Instant at, RowEntryWriter.Rows rows, DecideBatch batch) {
        HeldBy h = child.heldBy();
        if (h == null) return false;
        try {
            return judged(c, tenant, h, child.scope(), row, at, rows, batch);
        } catch (RuntimeException e) {
            // the parent's view gone, its key of another type, its Entity unreadable: it holds nothing, the child decides
            LOG.warnf(e, "process held_by: %s could not be judged", h.process());
            return false;
        }
    }

    private static boolean judged(Connection c, long tenant, HeldBy h, String scope, Map<String, Object> row, Instant at,
                                  RowEntryWriter.Rows rows, DecideBatch batch) {
        Object key = row.get(h.key());
        if (key == null) return false;
        Optional<ProcessManifestStore.StoredProcess> parent = batch.process(c, tenant, h.process());
        // a parent applied again under another scope is no parent here (#2452 review): it holds nothing, and nothing it
        // judges is seen from this scope
        if (parent.isEmpty() || !parent.get().enabled() || parent.get().onTable() == null
                || !parent.get().scope().equals(scope)) return false;
        String view = parent.get().onTable();
        if (!batch.carried(c, tenant, scope, view)) return false;   // its Entity left the scope: it judges nothing (#2729)
        String entity = EntityViewCompiler.entityNameFromView(view);
        Optional<EntityManifest> m = entity == null ? Optional.empty() : batch.entity(c, tenant, entity);
        if (m.isEmpty() || m.get().match() == null || m.get().match().size() != 1) return false;
        List<Map<String, Object>> read = batch.parentRow(view, MessageTemplate.text(key),
            () -> rows.rowsWhere(view, m.get().match().get(0), MessageTemplate.text(key), 1));
        if (read.isEmpty()) return false;
        ProcessConsumer.Rule rule = batch.rule(parent.get());
        Integer rank = rule.observe(batch.validity(c, tenant, view).masked(read.get(0), at), at).rank();
        return rank != null && rank < rule.table().bands().size();
    }
}
