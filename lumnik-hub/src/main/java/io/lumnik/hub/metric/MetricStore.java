package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.tenant.ManifestOwner;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The stored metrics, {@code core.metric_manifest}. A tenant reads its own and the shared ones
 * ({@link ManifestOwner#READS}); the entity lifecycle reads and marks them by name on its own transaction.
 */
@ApplicationScoped
public class MetricStore {

    private static final String COLUMNS =
        "name, entity, scope, owner_tenant_id, status, invalid_reason, definition_version, yaml_text, materialize";

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    public record StoredMetric(String name, String entity, String scope, Long owner, String status, String invalidReason,
                               int definitionVersion, String yaml, boolean materialize) {}

    public Optional<StoredMetric> find(long tenant, String name) {
        return Jdbc.queryOne(adminDs, "MetricStore.find", FIND, findBinder(tenant, name), MetricStore::stored);
    }

    /** {@link #find} on the caller's connection: a Process's fit is read in its evaluation's transaction (#2212). */
    public Optional<StoredMetric> find(Connection c, long tenant, String name) {
        return Jdbc.queryOne(c, "MetricStore.find", FIND, findBinder(tenant, name), MetricStore::stored);
    }

    /** Each materialised metric the tenant reads that is invalid, by name: nothing computes it until somebody repairs it. */
    public static Map<String, StoredMetric> invalid(Connection c, long tenant) {
        return Jdbc.query(c, "MetricStore.invalid", "SELECT " + COLUMNS + " FROM core.metric_manifest WHERE materialize AND "
            + "status = 'invalid' AND " + ManifestOwner.READS, ps -> ps.setLong(1, tenant), MetricStore::stored).stream()
            .collect(Collectors.toMap(StoredMetric::name, Function.identity()));
    }

    /** Why {@code metric} has no result {@code tenant} can read: invalid, with its reason, or not computed yet (#2870). */
    public static String withoutResult(Connection c, long tenant, String metric) {
        return "metric " + metric + Jdbc.queryOne(c, "MetricStore.withoutResult", FIND, findBinder(tenant, metric), MetricStore::stored)
            .filter(m -> "invalid".equals(m.status()))
            .map(m -> " is invalid: " + m.invalidReason()).orElse(" has no result yet");
    }

    /**
     * Holds the metric the tenant reads under {@code name} until the caller's transaction ends (#2761): its next apply,
     * which may move it to another scope, waits, and one in flight is waited for. Before any watch is locked: an apply
     * takes its own row first.
     */
    public static void hold(Connection c, long tenant, String name) {
        Jdbc.query(c, "MetricStore.hold", "SELECT 1 FROM core.metric_manifest WHERE name = ? AND " + ManifestOwner.READS
            + " FOR SHARE", findBinder(tenant, name), rs -> 1);
    }

    private static final String FIND = "SELECT " + COLUMNS + " FROM core.metric_manifest WHERE name = ? AND "
        + ManifestOwner.READS;

    /**
     * {@link #find} of several names in one statement (#2336: every metric a Lux answer reads), by name; a name this
     * tenant does not read is absent.
     */
    public Map<String, StoredMetric> findAll(long tenant, Collection<String> names) {
        Map<String, StoredMetric> found = new HashMap<>();
        Jdbc.query(adminDs, "MetricStore.findAll", "SELECT " + COLUMNS + " FROM core.metric_manifest "
            + "WHERE name = ANY (?::text[]) AND " + ManifestOwner.READS, ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("text", names.toArray()));
                ps.setLong(2, tenant);
            }, MetricStore::stored).forEach(m -> found.put(m.name(), m));
        return found;
    }

    /**
     * The metric of this id the tenant reads, on the caller's connection (#2400): what a source frozen by its id is
     * now. Empty once it is deleted, whatever metric holds its name since.
     */
    public Optional<StoredMetric> findById(Connection c, long tenant, UUID id) {
        return Jdbc.queryOne(c, "MetricStore.findById", "SELECT " + COLUMNS + " FROM core.metric_manifest WHERE id = ? "
            + "AND " + ManifestOwner.READS, ps -> {
                ps.setObject(1, id);
                ps.setLong(2, tenant);
            }, MetricStore::stored);
    }

    private static Jdbc.Binder findBinder(long tenant, String name) {
        return ps -> {
            ps.setString(1, name);
            ps.setLong(2, tenant);
        };
    }

    /**
     * One metric of {@link #list}, with the title its current version cites and that citation's JSON ({@link #definition}
     * of its current version); both null when that definition is missing.
     */
    public record ListedMetric(StoredMetric metric, String title, String citation) {}

    /**
     * This tenant's metrics, by name; {@code scopes} empty is an unscoped reader, one present keeps those scopes. Each
     * title is the one its current definition cites, owned as its row is, never parsed from its YAML: a row the parser
     * now refuses still lists.
     */
    public List<ListedMetric> list(long tenant, Optional<Set<String>> scopes) {
        // the lateral exposes the citation only: the row's columns, unqualified, keep their names (READS, COLUMNS)
        return Jdbc.query(adminDs, "MetricStore.list", "SELECT " + COLUMNS + ", d.citation->>'title', d.citation::text "
            + "FROM core.metric_manifest m LEFT JOIN LATERAL (SELECT citation FROM core.metric_definition d "
            + "WHERE d.name = m.name AND d.version = m.definition_version "
            + "AND d.owner_tenant_id IS NOT DISTINCT FROM m.owner_tenant_id) d ON true "
            + "WHERE " + ManifestOwner.READS + " AND (?::text[] IS NULL OR scope = ANY (?::text[])) ORDER BY name", ps -> {
                ps.setLong(1, tenant);
                ScopeGuardedUpsert.bindGrants(ps, 2, scopes.orElse(null));
            }, rs -> new ListedMetric(stored(rs), rs.getString(10), rs.getString(11)));
    }

    /**
     * Which of {@code names} this tenant lists ({@link #list}'s rows, by name only, no citation read): its own and the
     * shared ones, in {@code scopes} when present.
     */
    public Set<String> listed(long tenant, Optional<Set<String>> scopes, Collection<String> names) {
        return Set.copyOf(Jdbc.query(adminDs, "MetricStore.listed", "SELECT name FROM core.metric_manifest "
            + "WHERE name = ANY (?::text[]) AND " + ManifestOwner.READS
            + " AND (?::text[] IS NULL OR scope = ANY (?::text[]))", ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("text", names.toArray()));
                ps.setLong(2, tenant);
                ScopeGuardedUpsert.bindGrants(ps, 3, scopes.orElse(null));
            }, rs -> rs.getString(1)));
    }

    /**
     * Every metric over this entity, whoever owns it, in name order: the order their locks are taken in. Byte order
     * ({@code COLLATE "C"}), whatever the database's collation, so the Ask's {@code MetricReads.lock}, which sorts the
     * names in Java, takes them in the same order.
     */
    public List<StoredMetric> overEntity(Connection c, String entity) {
        return Jdbc.query(c, "MetricStore.overEntity", "SELECT " + COLUMNS + " FROM core.metric_manifest "
            + "WHERE lower(entity) = lower(?) ORDER BY name COLLATE \"C\"", ps -> ps.setString(1, entity),
            MetricStore::stored);
    }

    /** Invalid, with its reason; the version stays, an invalidation compiles nothing. */
    public void markInvalid(Connection c, String name, String reason) {
        Jdbc.update(c, "MetricStore.markInvalid", "UPDATE core.metric_manifest SET status = 'invalid', "
            + "invalid_reason = ?, updated_at = now() WHERE name = ?", ps -> {
                ps.setString(1, reason);
                ps.setString(2, name);
            });
    }

    /** Valid again, at the version just compiled. */
    public void markValid(Connection c, String name, int version) {
        Jdbc.update(c, "MetricStore.markValid", "UPDATE core.metric_manifest SET status = 'valid', "
            + "invalid_reason = NULL, definition_version = ?, updated_at = now() WHERE name = ?", ps -> {
                ps.setInt(1, version);
                ps.setString(2, name);
            });
    }

    /**
     * The citation JSON of one compilation, for a reader of the metric as it stands: the definition must have the
     * owner of the name's current row, and that row must be one this tenant reads. A name's history outlives a delete
     * and passes to no other owner: another tenant applying the name reads its own versions only. Read on its own
     * connection: the rows are append-only, no race.
     */
    public Optional<String> definition(long tenant, String name, int version) {
        return Jdbc.queryOne(adminDs, "MetricStore.definition", DEFINITION, ps -> bindDefinition(ps, tenant, name, version),
            rs -> rs.getString(1));
    }

    /** {@link #definition(long, String, int)} on the caller's connection: a decision reads it in its evaluation. */
    public static Optional<String> definition(Connection c, long tenant, String name, int version) {
        return Jdbc.queryOne(c, "MetricStore.definition", DEFINITION, ps -> bindDefinition(ps, tenant, name, version),
            rs -> rs.getString(1));
    }

    private static void bindDefinition(PreparedStatement ps, long tenant, String name, int version) throws SQLException {
        ps.setString(1, name);
        ps.setInt(2, version);
        ps.setLong(3, tenant);
    }

    private static final String DEFINITION = "SELECT d.citation::text FROM core.metric_definition d WHERE d.name = ? "
        + "AND d.version = ? AND EXISTS (SELECT 1 FROM core.metric_manifest WHERE name = d.name AND owner_tenant_id IS "
        + "NOT DISTINCT FROM d.owner_tenant_id AND " + ManifestOwner.READS + ")";

    /** Whether a row holds the name now, whoever owns it: false once it is deleted. */
    public boolean held(String name) {
        return Jdbc.exists(adminDs, "MetricStore.held", "SELECT 1 FROM core.metric_manifest WHERE name = ?",
            ps -> ps.setString(1, name));
    }

    /** One compilation's citation JSON, with its version. */
    public record Definition(int version, String citation) {}

    /** A metric's newest citation this tenant reads, and its owner: whose units it is written in (#2542). */
    public record Cited(StoredCitation citation, Long owner) {}

    /** The newest {@link #definition} this tenant reads of the name, as {@link #definition} owns it; empty when none. */
    public Optional<Definition> latestDefinition(long tenant, String name) {
        return Jdbc.queryOne(adminDs, "MetricStore.latestDefinition", LATEST_DEFINITION,
            ps -> bindLatest(ps, tenant, name), rs -> new Definition(rs.getInt(1), rs.getString(2)));
    }

    /** {@link #latestCitation(Connection, long, String)}, with its owner (#2542). */
    public static Optional<Cited> latestCited(Connection c, long tenant, String name) {
        return Jdbc.queryOne(c, "MetricStore.latestCited", LATEST_DEFINITION, ps -> bindLatest(ps, tenant, name),
            rs -> new Cited(StoredCitation.parse(name, rs.getString(2)), rs.getObject(3, Long.class)));
    }

    /** {@link #latestCitation(Connection, long, String)} in a read of its own. */
    public Optional<StoredCitation> latestCitation(long tenant, String name) {
        return latestDefinition(tenant, name).map(d -> StoredCitation.parse(name, d.citation()));
    }

    /**
     * The citation of the newest definition this tenant reads of the name, on the caller's connection (a card built
     * from it reads one); empty when there is none.
     */
    public static Optional<StoredCitation> latestCitation(Connection c, long tenant, String name) {
        return latestCited(c, tenant, name).map(Cited::citation);
    }

    /** The citation of {@link #definition(Connection, long, String, int)}, read; empty when there is none. */
    public static Optional<StoredCitation> citationAt(Connection c, long tenant, String name, int version) {
        return definition(c, tenant, name, version).map(json -> StoredCitation.parse(name, json));
    }

    private static void bindLatest(PreparedStatement ps, long tenant, String name) throws SQLException {
        ps.setString(1, name);
        ps.setLong(2, tenant);
    }

    private static final String LATEST_DEFINITION = "SELECT d.version, d.citation::text, d.owner_tenant_id "
        + "FROM core.metric_definition d "
        + "WHERE d.name = ? AND EXISTS (SELECT 1 FROM core.metric_manifest WHERE name = d.name AND owner_tenant_id IS NOT "
        + "DISTINCT FROM d.owner_tenant_id AND " + ManifestOwner.READS + ") ORDER BY d.version DESC LIMIT 1";

    private static StoredMetric stored(ResultSet rs) throws SQLException {
        return new StoredMetric(rs.getString(1), rs.getString(2), rs.getString(3), rs.getObject(4, Long.class),
            rs.getString(5), rs.getString(6), rs.getInt(7), rs.getString(8), rs.getBoolean(9));
    }
}
