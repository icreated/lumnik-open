package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.DataAsOfHeldBy;
import io.lumnik.hub.api.connector.ConnectorScope;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.HeldBy.Metric;
import io.lumnik.hub.metric.HeldBy.Seen;
import io.lumnik.hub.metric.HeldBy.Stream;
import io.lumnik.hub.tenant.TenantContextFilter;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * What a caller is told of the source holding a « data as of » (#2400), every door's {@code dataAsOfHeldBy}. Named only
 * to a caller who may read that source through its own doors, judged when the answer is served:
 * <ul>
 *   <li>a connector as the connector doors judge it: they are the integrator's ({@code PlatformApiAuthFilter} and
 *       {@code @RequiresPermission("lm_integrator")}), then {@link ConnectorScope#holds} on its tags as they are now;</li>
 *   <li>a joined metric as the metric doors do: the tenant reads it, and {@link MetricsResource#inScope}.</li>
 * </ul>
 * Null — the field absent, the line « (oldest source) » — for any other caller, and for a connector, an endpoint or a
 * metric gone since: never a scope's name, never a hint.
 */
@ApplicationScoped
public class HeldByNames {

    private static final Logger LOG = Logger.getLogger(HeldByNames.class);
    private static final ObjectMapper JSON = Mappers.reading().build();
    /** The connector doors' role: every one of them is under {@code /api/platform/*} or carries it. */
    private static final String CONNECTOR_DOORS = "lm_integrator";

    /** Every door is open in dev-bypass ({@code PermissionInterceptor}, {@code PlatformApiAuthFilter}): so is this. */
    @ConfigProperty(name = "lumnik.security.dev-bypass", defaultValue = "false") boolean devBypass;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject MetricStore metrics;
    @Inject EntityRegistry entities;

    /**
     * {@code heldBy}'s identity, in a fixed order: {@code {"connector": "<id>", "endpoint": "<id>"}} (no endpoint for a
     * writer whose runs carry none) or {@code {"metric": "<id>"}}; null for none. What a generation stores
     * ({@link #stored}) and a decision freezes in its evidence: ids, never a name a reader of another scope would see.
     */
    public static Map<String, String> ids(HeldBy heldBy) {
        if (heldBy == null) return null;
        Map<String, String> ids = new LinkedHashMap<>();
        switch (heldBy) {
            case Stream s -> {
                ids.put("connector", s.connector().toString());
                if (s.endpoint() != null) ids.put("endpoint", s.endpoint().toString());
            }
            case Metric m -> ids.put("metric", m.id().toString());
        }
        return ids;
    }

    /** {@link #ids} as {@code core.metric_generation.as_of_held_by} stores it; null for none. */
    public static String stored(HeldBy heldBy) {
        Map<String, String> ids = ids(heldBy);
        try {
            return ids == null ? null : JSON.writeValueAsString(ids);
        } catch (Exception e) {
            throw new IllegalStateException("a source's ids did not write as JSON", e);
        }
    }

    /** {@link #stored}'s text read back; null for none, or a text the hub did not write: never a guess. */
    public static HeldBy parse(String stored) {
        if (stored == null) return null;
        try {
            return parse(JSON.readTree(stored));
        } catch (Exception e) {
            return null;
        }
    }

    /** {@link #ids}'s object read back (a generation's column, a decision's evidence); null for anything else. */
    public static HeldBy parse(JsonNode node) {
        if (node == null) return null;
        try {
            if (node.path("connector").isTextual()) {
                JsonNode endpoint = node.path("endpoint");
                return new Stream(UUID.fromString(node.get("connector").asText()),
                    endpoint.isTextual() ? UUID.fromString(endpoint.asText()) : null);
            }
            return node.path("metric").isTextual() ? new Metric(UUID.fromString(node.get("metric").asText())) : null;
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }

    /**
     * {@link #shown(Connection, long, HeldBy)}, reading on a connection of its own only when the judgement needs a
     * read: a stream its probe read ({@link Seen}) is judged as it stands. Never fails an answer: absent instead.
     */
    public DataAsOfHeldBy shown(long tenant, HeldBy heldBy) {
        if (heldBy == null) return null;
        if (!readsToJudge(heldBy)) return shown(null, tenant, heldBy);
        try (Connection c = adminDs.getConnection()) {
            return shown(c, tenant, heldBy);
        } catch (SQLException e) {
            LOG.debugf(e, "data as of: its source left unnamed");
            return null;
        }
    }

    /**
     * {@code heldBy} as the caller may be told it, reading on {@code c} (the admin pool: the tenant is each query's own
     * predicate) only what its probe did not; null when the caller may not be told, or the source is gone. One read at
     * most: a connector and its endpoint by id, or a metric by id — a metric deleted since is gone, whatever now
     * holds its name.
     */
    public DataAsOfHeldBy shown(Connection c, long tenant, HeldBy heldBy) {
        try {
            return switch (heldBy) {
                case null -> null;
                case Stream s -> {
                    if (!integrator()) yield null;
                    Seen seen = s.seen() != null ? s.seen() : seen(c, tenant, s);
                    yield seen == null || !ConnectorScope.holds(seen.tags()) ? null
                        : DataAsOfHeldBy.stream(seen.connector(), seen.endpoint());
                }
                case Metric m -> metrics.findById(c, tenant, m.id()).filter(MetricsResource::inScope)
                    .map(found -> DataAsOfHeldBy.metric(found.name())).orElse(null);
            };
        } catch (RuntimeException e) {
            LOG.debugf(e, "data as of: its source left unnamed");
            return null;
        }
    }

    /** The live writers of tables, with their tags. Bound: the tables ({@code schema.name}), the tenant. */
    private static final String WRITERS = "SELECT q.t, c.tags FROM unnest(?::text[]) q(t) JOIN connector.dynamic_table dt "
        + "ON dt.table_schema = split_part(q.t, '.', 1) AND dt.table_name = split_part(q.t, '.', 2) AND dt.tenant_id = ? "
        + "JOIN connector.connector c ON c.id = dt.connector_id AND c.tenant_id = dt.tenant_id AND c.deleted_at IS NULL";

    /**
     * #2720: {@code leftOut} as the caller may be told it: how many, always; of which table, to an integrator who may know
     * it, by Lux's rule ({@code LuxVisibility}): one holding a live writer of it, or a scope of the Entity whose view it
     * is; any table when it is bound to no scope.
     */
    public List<LeftOut> shown(long tenant, List<LeftOut> leftOut) {
        boolean integrator = integrator();
        if (integrator && ScopeGrants.granted().isEmpty()) return leftOut;
        List<String> tables = !integrator ? List.of() : leftOut.stream().map(LeftOut::table).filter(Objects::nonNull).toList();
        Set<String> known = new HashSet<>();
        for (String table : tables) {
            String view = EntityViewCompiler.entityNameFromView(table);
            EntityManifest entity = view == null ? null : entities.find(tenant, view);
            if (entity != null && ScopeGrants.allowsAny(entity.scopes())) known.add(table);
        }
        record Writer(String table, boolean held) {}
        if (!tables.isEmpty()) Jdbc.query(adminDs, "HeldByNames.writers", WRITERS, ps -> {
            Jdbc.textArray(ps, 1, tables);
            ps.setLong(2, tenant);
        }, rs -> new Writer(rs.getString(1), ConnectorScope.holds(tags(rs.getArray(2))))).stream().filter(Writer::held)
            .forEach(w -> known.add(w.table()));
        return leftOut.stream().map(l -> l.table() == null || known.contains(l.table()) ? l : l.unnamed()).toList();
    }

    private boolean readsToJudge(HeldBy heldBy) {
        return switch (heldBy) {
            case Stream s -> integrator() && s.seen() == null;
            case Metric m -> true;
        };
    }

    /** Whether the caller passes the connector doors' role. */
    private boolean integrator() {
        return devBypass || TenantContextFilter.currentRoles().contains(CONNECTOR_DOORS);
    }

    /** The live connector of the tenant and its live endpoint, by id; null when either is gone. */
    private static Seen seen(Connection c, long tenant, Stream s) {
        return Jdbc.queryOne(c, "HeldByNames.connector", "SELECT c.name, c.tags, e.name FROM connector.connector c "
            + "LEFT JOIN connector.connector_endpoint e ON e.id = ? AND e.connector_id = c.id AND e.tenant_id = c.tenant_id "
            + "AND e.deleted_at IS NULL WHERE c.id = ? AND c.tenant_id = ? AND c.deleted_at IS NULL", ps -> {
                ps.setObject(1, s.endpoint(), Types.OTHER);   // null for a writer with no endpoint: matches none
                ps.setObject(2, s.connector());
                ps.setLong(3, tenant);
            }, rs -> s.endpoint() != null && rs.getString(3) == null ? null
                : new Seen(rs.getString(1), rs.getString(3), tags(rs.getArray(2))))
            .orElse(null);
    }

    /** A {@code text[]} column as a list; empty for none. */
    public static List<String> tags(Array array) throws SQLException {
        return array == null ? List.of() : Arrays.asList((String[]) array.getArray());
    }
}
