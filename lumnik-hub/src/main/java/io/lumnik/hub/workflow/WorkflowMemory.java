package io.lumnik.hub.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.manifest.ManifestKeys;

import java.sql.Connection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What a Workflow remembers of its documents, and whose memory it is (#2743): the observations, the moves, the due
 * alerts and the undeclared values already reported. They are keyed by the Workflow's name, which outlives what it
 * names, so two things keep them true:
 *
 * <ul>
 * <li>an apply clears what is no longer about its documents ({@link #resetBy}, {@link #clear});
 * <li>a background pass writes only while the manifest it read is still the one declared: {@code guard_id} (V156) is new
 * when the Workflow is new and whenever its manifest changes. It asks {@link #watched} first, in the transaction of its
 * write. The guard is wider than the memory: another scope or alias keeps the memory, but not the pass that read the
 * old ones.
 * </ul>
 */
final class WorkflowMemory {

    /** What an apply does to the memory held under its name. */
    enum Reset {
        /** The same documents, read the same way. */
        NONE,
        /** Another due date's column on the same documents: the alerts already told were about the other one. */
        DUE_ALERTS,
        /** Other documents: nothing remembered is about them. */
        ALL,
        /** A name not held yet: whatever is left under it is nobody's. */
        NEW
    }

    private static final String DUE_ALERTS = "core.workflow_due_alert";
    static final String UNDECLARED = "core.workflow_undeclared_value";
    private static final List<String> LEDGERS =
        List.of("core.workflow_observation", "core.workflow_transition", DUE_ALERTS, UNDECLARED);

    private WorkflowMemory() {}

    /**
     * Applies and removals of one name take turns, until the caller's transaction ends; asked before anything is read. A
     * row lock is not enough: a name not held yet has no row, and two first applies would both find it free, the second
     * then clearing what was seen since the first.
     */
    static void takeTurn(Connection c, long tenant, String workflow) {
        Jdbc.advisoryXactLock(c, "WorkflowMemory.takeTurn", "workflow-apply:" + tenant + ":" + workflow);
    }

    /** The stored row, as an apply compares it: read, never validated. */
    private record Stored(String table, String column, String yaml) {}

    /**
     * What applying {@code m} must reset, asked in its turn ({@link #takeTurn}), the stored row locked until the caller's
     * transaction ends: no sweep writes between this answer and the commit. The stored text is not validated again: a manifest the parser has come to
     * refuse is applied again on its owner's own documents, and keeps their memory. One that is no YAML at all resets all.
     */
    static Reset resetBy(Connection c, long tenant, WorkflowManifest m) {
        Optional<Stored> stored = Jdbc.queryOne(c, "WorkflowMemory.resetBy", "SELECT on_table, on_column, yaml_text "
            + "FROM core.workflow_manifest WHERE tenant_id = ? AND name = ? FOR UPDATE", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, m.name());
            }, rs -> new Stored(rs.getString(1), rs.getString(2), rs.getString(3)));
        if (stored.isEmpty()) return Reset.NEW;
        Stored before = stored.get();
        JsonNode spec;
        try {
            spec = new WorkflowManifestParser().readTree(before.yaml()).path("spec");
        } catch (IllegalArgumentException unreadable) {
            return Reset.ALL;
        }
        if (!before.table().equals(m.table()) || !before.column().equals(m.column())
            || !Objects.equals(ManifestKeys.text(spec.path("on"), "key"), m.key())) return Reset.ALL;
        String due = m.due() == null ? null : m.due().column();
        return Objects.equals(ManifestKeys.text(spec.path("due"), "column"), due) ? Reset.NONE : Reset.DUE_ALERTS;
    }

    /** What the apply says of {@code cleared} rows, empty when nothing its reader knew of is gone. */
    static Optional<String> said(Reset reset, int cleared) {
        if (cleared == 0) return Optional.empty();
        return switch (reset) {
            case NONE, NEW -> Optional.empty();
            case DUE_ALERTS -> Optional.of("the due date's column changed: a document already told late on the other one "
                + "is told again if it is late on this one");
            case ALL -> Optional.of("the table, the status column or the key changed: every document is observed from now, "
                + "and what was remembered of the others is cleared");
        };
    }

    /** Clears what {@code reset} names, on the transaction that writes the manifest and its new guard: the rows cleared. */
    static int clear(Connection c, long tenant, String workflow, Reset reset) {
        return switch (reset) {
            case NONE -> 0;
            case DUE_ALERTS -> clear(c, tenant, workflow, DUE_ALERTS);
            case ALL, NEW -> LEDGERS.stream().mapToInt(ledger -> clear(c, tenant, workflow, ledger)).sum();
        };
    }

    static int clear(Connection c, long tenant, String workflow, String ledger) {
        return Jdbc.update(c, "WorkflowMemory.clear(" + ledger + ")",
            "DELETE FROM " + ledger + " WHERE tenant_id = ? AND workflow_name = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, workflow);
            });
    }

    /**
     * Whether the manifest read with {@code guard} is still the one declared, and enabled, held so until the caller's
     * transaction ends: a removal, a disable or an apply waits for it, then finds the rows it wrote.
     */
    static boolean watched(Connection c, long tenant, String workflow, UUID guard) {
        return held(c, tenant, workflow, guard, " AND enabled");
    }

    /** {@link #watched}, for a disabled Workflow too: an apply reports on it all the same. */
    static boolean declared(Connection c, long tenant, String workflow, UUID guard) {
        return held(c, tenant, workflow, guard, "");
    }

    private static boolean held(Connection c, long tenant, String workflow, UUID guard, String and) {
        return Jdbc.exists(c, "WorkflowMemory.held", "SELECT 1 FROM core.workflow_manifest "
            + "WHERE tenant_id = ? AND name = ? AND guard_id = ?" + and + " FOR SHARE", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, workflow);
                ps.setObject(3, guard);
            });
    }
}
