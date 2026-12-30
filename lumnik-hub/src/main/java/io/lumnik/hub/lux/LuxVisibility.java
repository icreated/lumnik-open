package io.lumnik.hub.lux;

import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.connector.ConnectorScope;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.lux.AttestationPaths.Bounded;
import io.lumnik.hub.metric.HeldByNames;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * What a caller is told of an attestation path (#2336), judged when the answer is served — the rule {@link HeldByNames}
 * keeps for a « data as of » (#2400): never a scope's name, never a hint. A reason counts whatever its component. Its
 * path stops after the last node of the longest prefix the caller may know; when that is not the whole path, the reason
 * keeps its code, its state, {@code since} and what it counts (#2720, as the metric's own door says it) only — no component, no zone, no judgment of the hidden source, no date of its exports (#2840). Every
 * doubtful reason is narrowed so before the reasons are ordered and cut ({@link #bound}): neither the order nor the cut
 * reads a name the caller is not told. Who may know a node:
 * <ul>
 *   <li>{@code vital:}, always: the caller reads the rule;</li>
 *   <li>{@code metric:}, its scope, as the metric doors ({@code ScopeGrants.allows});</li>
 *   <li>{@code entity:}, one of its scopes, as the entity read doors ({@code ScopeGrants.allowsAny});</li>
 *   <li>the stream a reason names ({@code endpoint:} or {@code connector:}), the tags of the connector the reader found
 *       it by ({@link TrustReason#writer}), as the connector doors ({@link ConnectorScope#holds}) — the Lux door is
 *       theirs, the integrator's. Never its id cut at a {@code /}: a connector's name may hold one, and an endpoint's,
 *       so {@code endpoint:a/b/c} may be connector {@code a/b}'s;</li>
 *   <li>{@code table:}, a live writer of it the caller may know, each writer by its whole name;</li>
 *   <li>any other kind, never.</li>
 * </ul>
 * An unbound caller reads every scope of its tenant: told everything, asked nothing. One instance per answer, on the
 * answer's admin connection: the writers of the tables and the tags of the connectors the doubtful reasons name are
 * read together ({@link #read}), a metric's scope and an entity's scopes looked up once each.
 */
final class LuxVisibility {

    private static final String VITAL = "vital:";
    private static final String METRIC = "metric:";
    private static final String ENTITY = "entity:";
    private static final String TABLE = "table:";
    private static final String CONNECTOR = "connector:";

    /**
     * The live writers of the tenant's tables, with their tags. Bound: the schemas and the names, side by side, then
     * the tenant.
     */
    private static final String WRITERS = "SELECT q.s, q.n, c.name, c.tags FROM unnest(?::text[], ?::text[]) q(s, n) "
        + "JOIN connector.dynamic_table dt ON dt.tenant_id = ? AND dt.table_schema = q.s AND dt.table_name = q.n "
        + "JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = dt.tenant_id AND c.deleted_at IS NULL";

    /** The tenant's live connectors of these ids or whole names, with their tags. Bound: tenant, ids, names. */
    private static final String CONNECTORS = "SELECT id, name, tags FROM connector.connector WHERE tenant_id = ? "
        + "AND deleted_at IS NULL AND (id = ANY (?::uuid[]) OR name = ANY (?::text[]))";

    private final Connection admin;
    private final long tenant;
    private final MetricStore metrics;
    private final EntityRegistry entities;
    private final boolean unbound = ScopeGrants.granted().isEmpty();
    /** The metrics of this answer by name, found before: shared with the caller, so none is looked up twice. */
    private final Map<String, Optional<StoredMetric>> found;
    /** By node: whether the caller may know it — a {@code connector:} node by its connector's whole name. */
    private final Map<String, Boolean> known = new HashMap<>();
    /** By connector id: whether the caller holds the writer of a reason's stream. */
    private final Map<UUID, Boolean> held = new HashMap<>();
    /** By {@code table:} node: its live writers, as {@code connector:} nodes. */
    private final Map<String, List<String>> writers = new HashMap<>();

    LuxVisibility(Connection admin, long tenant, MetricStore metrics, EntityRegistry entities,
                  Map<String, Optional<StoredMetric>> found) {
        this.admin = admin;
        this.tenant = tenant;
        this.metrics = metrics;
        this.entities = entities;
        this.found = found;
    }

    /**
     * The doubtful {@code reasons} as this caller may be told them, then bounded: worst first, at most
     * {@link AttestationPaths#MAX_REASONS}.
     */
    Bounded bound(List<TrustReason> reasons) {
        if (unbound) return bound(reasons, r -> r);
        read(reasons);
        return bound(reasons, this::redact);
    }

    /** {@code accepted}, which lowers nothing (#2720), as this caller may be told it: every one, in its order. */
    List<TrustReason> told(List<TrustReason> accepted) {
        if (unbound) return accepted;
        read(accepted);
        return accepted.stream().map(this::redact).toList();
    }

    private TrustReason redact(TrustReason r) {
        return redact(r, node -> knows(r, node), t -> writers.getOrDefault(t, List.of()));
    }

    /**
     * Reads at once, for a bound caller, what judging the doubtful {@code reasons} asks and was not read yet: the live
     * writers of every table they name, with their tags, then the tags of every connector they name — a reason's
     * stream by its writer's id, any other {@code connector:} node by its whole name. Two statements at most, whatever
     * the number of reasons: an answer reads every rule's reasons in one call.
     */
    void read(Collection<TrustReason> reasons) {
        if (unbound) return;
        Set<String> tables = new HashSet<>();
        Set<UUID> ids = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (TrustReason r : reasons) {
            if (r.writer() != null && !held.containsKey(r.writer())) ids.add(r.writer());
            for (String node : r.path()) {
                if (node.startsWith(TABLE) && !writers.containsKey(node)) tables.add(node);
                boolean stream = r.writer() != null && node.equals(r.component());
                if (node.startsWith(CONNECTOR) && !stream) names.add(node);
            }
        }
        readWriters(tables);
        names.removeIf(known::containsKey);   // a table's writer is read with its table
        if (ids.isEmpty() && names.isEmpty()) return;
        List<String> bare = names.stream().map(n -> n.substring(CONNECTOR.length())).toList();
        record Connector(UUID id, String name, boolean held) {}
        List<Connector> rows = Jdbc.query(admin, "LuxVisibility.connectors", CONNECTORS, ps -> {
            ps.setLong(1, tenant);
            ps.setArray(2, ps.getConnection().createArrayOf("uuid", ids.toArray()));
            ps.setArray(3, ps.getConnection().createArrayOf("text", bare.toArray()));
        }, rs -> new Connector(rs.getObject(1, UUID.class), rs.getString(2), holds(rs, 3)));
        ids.forEach(id -> held.put(id, false));
        names.forEach(n -> known.put(n, false));
        for (Connector c : rows) {
            if (ids.contains(c.id())) held.put(c.id(), c.held());
            if (names.contains(CONNECTOR + c.name())) known.put(CONNECTOR + c.name(), c.held());
        }
    }

    /** Whether the caller may know {@code node} of {@code r}'s path: the stream {@code r} names, by its writer. */
    private boolean knows(TrustReason r, String node) {
        if (r.writer() != null && node.equals(r.component())) return held.getOrDefault(r.writer(), false);
        return known.computeIfAbsent(node, this::judge);
    }

    /**
     * Every doubtful reason redacted, then bounded ({@link AttestationPaths#bound}): the order and the cut read only what
     * the caller is told, so neither moves with a hidden name. A healthy reason is never shown, never looked up.
     */
    static Bounded bound(List<TrustReason> reasons, UnaryOperator<TrustReason> redact) {
        return AttestationPaths.bound(reasons.stream().filter(r -> r.state() != TrustState.ATTESTED).map(redact).toList());
    }

    /**
     * The pure rule: {@code r} cut after the longest prefix of its path {@code knows} accepts, a {@code table:} node
     * known when one of {@code writersOf} it is. Its state kept, it still counts; as it is when every node is known.
     */
    static TrustReason redact(TrustReason r, Predicate<String> knows, Function<String, List<String>> writersOf) {
        int kept = 0;
        for (String node : r.path()) {
            boolean seen = node.startsWith(TABLE) ? writersOf.apply(node).stream().anyMatch(knows) : knows.test(node);
            if (!seen) break;
            kept++;
        }
        if (kept == r.path().size()) return r;
        return new TrustReason(r.code(), r.state(), null, null, r.since(), null, null,
            List.copyOf(r.path().subList(0, kept)), r.column(), r.count(), null, null);
    }

    /**
     * Whether the caller may know {@code node}, a {@code vital:}, {@code metric:} or {@code entity:} one. A
     * {@code connector:} node is read with its reasons ({@link #read}); an {@code endpoint:} node is only ever a
     * reason's stream, never parsed for its connector.
     */
    private boolean judge(String node) {
        if (node.startsWith(VITAL)) return true;
        if (node.startsWith(METRIC)) {
            return found.computeIfAbsent(node.substring(METRIC.length()), name -> metrics.find(admin, tenant, name))
                .map(m -> ScopeGrants.allows(m.scope())).orElse(false);
        }
        if (node.startsWith(ENTITY)) {
            EntityManifest e = entities.find(tenant, node.substring(ENTITY.length()));
            return e != null && ScopeGrants.allowsAny(e.scopes());
        }
        return false;
    }

    /**
     * The live writers of each of {@code tables} ({@code table:<schema>.<name>}), as {@code connector:} nodes, read in
     * one statement; each writer's holding kept by its name.
     */
    private void readWriters(Collection<String> tables) {
        List<String> schemas = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (String table : tables) {
            writers.put(table, new ArrayList<>());
            String qualified = table.substring(TABLE.length());
            int dot = qualified.indexOf('.');
            if (dot < 1) continue;
            schemas.add(qualified.substring(0, dot));
            names.add(qualified.substring(dot + 1));
        }
        if (schemas.isEmpty()) return;
        record Writer(String table, String name, boolean held) {}
        for (Writer w : Jdbc.query(admin, "LuxVisibility.writers", WRITERS, ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("text", schemas.toArray()));
                ps.setArray(2, ps.getConnection().createArrayOf("text", names.toArray()));
                ps.setLong(3, tenant);
            }, rs -> new Writer(TABLE + rs.getString(1) + "." + rs.getString(2), rs.getString(3), holds(rs, 4)))) {
            known.putIfAbsent(CONNECTOR + w.name(), w.held());
            writers.get(w.table()).add(CONNECTOR + w.name());
        }
    }

    /** Whether the caller holds every tag of the connector whose tags are column {@code column} of {@code rs}. */
    private static boolean holds(ResultSet rs, int column) throws SQLException {
        return ConnectorScope.holds(HeldByNames.tags(rs.getArray(column)));
    }
}
