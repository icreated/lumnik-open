package io.lumnik.hub.lux;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.metric.Measure;
import io.lumnik.hub.metric.MetricManifest;
import io.quarkus.agroal.DataSource;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The stored vitals, {@code core.vital_manifest}. A tenant reads its own and the shared ones ({@link ManifestOwner#READS}).
 * Direct SQL over the admin datasource, the {@code MetricStore} shape. A vital has no scope of its own: the writes ask
 * the caller's grants of its metric's current scope, in the write itself ({@link #held}); {@link #visible} is the rule
 * the reads share, {@link #refusal} the answer the doors give when it says no.
 */
@ApplicationScoped
public class VitalStore {

    private static final String COLUMNS = "name, metric, yaml_text, owner_tenant_id, revision, applied_at, measure_unit";

    /** The scope of the metric the stored vital reads, by its own column, held by the caller ({@link #held}). */
    private static final String HELD = held("core.vital_manifest.metric");

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** Each vital's manifest as this hub reads it, parsed once per stored text whatever the number of reads. */
    private final ParsedManifests<Optional<VitalManifest>> manifests = new ParsedManifests<>(VitalStore::manifest);

    /**
     * A stored vital: {@code manifest} null when this hub no longer reads its stored text — a hub that read it
     * differently applied it — then only its name, its metric, its owner, its revision and when it was applied are
     * known, and it fits no metric until it is applied again. {@code measureUnit} is the unit its measure held when it was
     * applied (#2483): {@code ""} none, {@code null} not recorded (applied before V150, until {@link #recordMeasureUnits}).
     */
    public record StoredVital(String name, String metric, VitalManifest manifest, String yaml, Long owner,
                              long revision, Instant appliedAt, String measureUnit) {

        /** Whether this hub reads its manifest. */
        public boolean valid() {
            return manifest != null;
        }
    }

    /** What {@link #upsert} did: its outcome, and the revision it took when it wrote (0 otherwise). */
    public record Upserted(ScopeGuardedUpsert outcome, long revision) {}

    /** What {@link #delete} did. */
    public enum Deleted { DELETED, ABSENT, HELD_OUT_OF_SCOPE }

    public Optional<StoredVital> find(long tenant, String name) {
        return Jdbc.queryOne(adminDs, "VitalStore.find", "SELECT " + COLUMNS + " FROM core.vital_manifest "
            + "WHERE name = ? AND " + ManifestOwner.READS, ps -> {
                ps.setString(1, name);
                ps.setLong(2, tenant);
            }, this::stored);
    }

    /** What this tenant reads, by name. */
    public List<StoredVital> list(long tenant) {
        return Jdbc.query(adminDs, "VitalStore.list", "SELECT " + COLUMNS + " FROM core.vital_manifest WHERE "
            + ManifestOwner.READS + " ORDER BY name", ps -> ps.setLong(1, tenant), this::stored);
    }

    /**
     * Writes the vital under its name, as a new revision each time, in one statement that asks {@code callerScopes}
     * ({@code null} = unbound), as the metric's own upsert does, the scope of the metric the vital now reads — a fresh
     * name and a re-applied one alike — and, for a name already stored, the scope of the metric it read until now: a
     * re-scope of either between the door's reads and this write cannot slip through. Another owner's name is
     * {@code NameTaken}, a scope the caller does not hold {@code NameHeldOutOfScope}; neither writes. It records
     * {@code measureUnit}, the unit its measure holds now ({@link #recordedUnit}, #2483); {@code null}, not recorded, turns
     * the moved-measure check off until the next start.
     */
    public Upserted upsert(VitalManifest v, String yaml, long tenant, Long appliedBy, Set<String> callerScopes,
                           String measureUnit) {
        Long owner = ManifestOwner.of(tenant);
        Optional<Long> revision = Jdbc.queryOne(adminDs, "VitalStore.upsert",
            "INSERT INTO core.vital_manifest (name, yaml_text, metric, owner_tenant_id, applied_by, measure_unit) "
            + "SELECT v.name, v.yaml_text, v.metric, v.owner_tenant_id, v.applied_by, v.measure_unit "
            + "FROM (VALUES (?, ?, ?, ?::bigint, ?::bigint, ?)) "
            + "v (name, yaml_text, metric, owner_tenant_id, applied_by, measure_unit) "
            + "WHERE " + held("v.metric") + " "
            + "ON CONFLICT (name) DO UPDATE SET yaml_text = EXCLUDED.yaml_text, metric = EXCLUDED.metric, "
            + "revision = nextval('core.vital_manifest_revision_seq'), applied_at = now(), "
            + "applied_by = EXCLUDED.applied_by, measure_unit = EXCLUDED.measure_unit "
            + "WHERE core.vital_manifest.owner_tenant_id IS NOT DISTINCT FROM EXCLUDED.owner_tenant_id AND " + HELD
            + " RETURNING revision", ps -> {
                ps.setString(1, v.name());
                ps.setString(2, yaml);
                ps.setString(3, v.metric());
                ManifestOwner.bind(ps, 4, owner);
                ps.setObject(5, appliedBy, Types.BIGINT);
                ps.setString(6, measureUnit);   // #2483: what its thresholds were written in; null: not recorded
                bindHeld(ps, 7, tenant, callerScopes);   // the metric it now reads
                bindHeld(ps, 10, tenant, callerScopes);   // the one the stored vital reads
            }, rs -> rs.getLong(1));
        if (revision.isPresent()) return new Upserted(new ScopeGuardedUpsert.Applied(), revision.get());
        boolean taken = Jdbc.exists(adminDs, "VitalStore.upsert owner",
            "SELECT 1 FROM core.vital_manifest WHERE name = ? AND " + ManifestOwner.OWNED_ELSEWHERE, ps -> {
                ps.setString(1, v.name());
                ManifestOwner.bind(ps, 2, owner);
            });
        return new Upserted(taken ? new ScopeGuardedUpsert.NameTaken() : new ScopeGuardedUpsert.NameHeldOutOfScope(), 0);
    }

    /** Drops the vital this tenant owns, if the caller holds its metric's scope ({@link #upsert}'s guard). */
    public Deleted delete(long tenant, String name, Set<String> callerScopes) {
        Long owner = ManifestOwner.of(tenant);
        int rows = Jdbc.update(adminDs, "VitalStore.delete", "DELETE FROM core.vital_manifest WHERE name = ? AND "
            + ManifestOwner.OWNED_BY + " AND " + HELD, ps -> {
                ps.setString(1, name);
                ManifestOwner.bind(ps, 2, owner);
                bindHeld(ps, 3, tenant, callerScopes);
            });
        if (rows > 0) return Deleted.DELETED;
        boolean owned = Jdbc.exists(adminDs, "VitalStore.delete owner",
            "SELECT 1 FROM core.vital_manifest WHERE name = ? AND " + ManifestOwner.OWNED_BY, ps -> {
                ps.setString(1, name);
                ManifestOwner.bind(ps, 2, owner);
            });
        return owned ? Deleted.HELD_OUT_OF_SCOPE : Deleted.ABSENT;
    }

    /**
     * The current scope of the metric {@code metric} (an SQL expression) names, as the tenant reads it, held by the
     * caller's grants ({@code ?::text[] IS NULL}: unbound). A metric gone, or one the tenant does not read, holds no
     * scope: a bound caller never writes over it. Three placeholders: grants, tenant, grants ({@link #bindHeld}).
     */
    private static String held(String metric) {
        return "(?::text[] IS NULL OR (SELECT m.scope FROM core.metric_manifest m WHERE m.name = " + metric + " AND "
            + ManifestOwner.READS.replace("owner_tenant_id", "m.owner_tenant_id") + ") = ANY (?::text[]))";
    }

    private static void bindHeld(PreparedStatement ps, int first, long tenant, Set<String> callerScopes)
            throws SQLException {
        if (callerScopes == null) {
            ps.setNull(first, Types.ARRAY);
            ps.setNull(first + 2, Types.ARRAY);
        } else {
            ps.setArray(first, ps.getConnection().createArrayOf("text", callerScopes.toArray()));
            ps.setArray(first + 2, ps.getConnection().createArrayOf("text", callerScopes.toArray()));
        }
        ps.setLong(first + 1, tenant);
    }

    /**
     * The rule both doors and the Lux read share: a vital follows its metric's current scope. A metric that is gone
     * leaves the vital scopeless: an unbound caller still reads it, a bound one never.
     */
    public static boolean visible(Optional<StoredMetric> metric) {
        return metric.isPresent() ? ScopeGrants.allows(metric.get().scope()) : ScopeGrants.granted().isEmpty();
    }

    /** {@link #visible(Optional)}, kept to {@code app}, the open app's scope, when one is asked. */
    static boolean visible(Optional<StoredMetric> metric, Optional<String> app) {
        return visible(metric) && (app.isEmpty() || metric.map(StoredMetric::scope).equals(app));
    }

    /**
     * Why the caller may not read vital {@code name}, {@code vital} as the tenant reads it, its metric found by
     * {@code metricOf}; empty when it may. In the order that hides the next: none is a {@code 404}; one it may not see
     * ({@link #visible}) is the uniform {@code 403} while its metric stands, and as absent as none once its metric is
     * gone — a scopeless vital is invisible to a bound caller, not forbidden to it.
     */
    public static Optional<Response> refusal(String name, Optional<StoredVital> vital,
                                             Function<StoredVital, Optional<StoredMetric>> metricOf) {
        if (vital.isEmpty()) return Optional.of(notFound(name));
        Optional<StoredMetric> metric = metricOf.apply(vital.get());
        if (visible(metric)) return Optional.empty();
        return Optional.of(metric.isPresent() ? ApiErrors.scopeNotGranted() : notFound(name));
    }

    /** The answer for a vital {@code name} the tenant does not read. */
    static Response notFound(String name) {
        return ApiErrors.notFound("vital " + name + " not found");
    }

    /** {@code yaml}, a stored vital's text, as this hub reads it now; empty when it no longer does. */
    private static Optional<VitalManifest> manifest(String yaml) {
        try {
            return Optional.of(VitalManifestParser.INSTANCE.parse(yaml));
        } catch (IllegalArgumentException unreadable) {
            return Optional.empty();
        }
    }

    private StoredVital stored(ResultSet rs) throws SQLException {
        String name = rs.getString(1);
        String yaml = rs.getString(3);
        long owner = rs.getLong(4);
        Long ownerOrShared = rs.wasNull() ? null : owner;
        return new StoredVital(name, rs.getString(2), manifests.of(name, yaml).orElse(null), yaml, ownerOrShared,
            rs.getLong(5), rs.getTimestamp(6).toInstant(), rs.getString(7));
    }

    /**
     * #2483: records, for every vital applied before V150, the unit its measure holds now — the best known of the one
     * its thresholds were written in; from then on a move of the measure's unit makes it no longer fit. A vital whose
     * metric or measure this hub no longer reads stays unrecorded: it fits nothing already. Idempotent, at each start.
     */
    void recordMeasureUnits(@Observes @Priority(100) StartupEvent start) {   // after the migrations (priority 2)
        recordMeasureUnits();
    }

    /** {@link #recordMeasureUnits(StartupEvent)}, what it recorded: the names, in order. */
    List<String> recordMeasureUnits() {
        record Unrecorded(String name, String yaml, String metricYaml) {}
        List<Unrecorded> rows = Jdbc.query(adminDs, "VitalStore.unrecorded", "SELECT v.name, v.yaml_text, m.yaml_text "
            + "FROM core.vital_manifest v JOIN core.metric_manifest m ON m.name = v.metric "
            + "WHERE v.measure_unit IS NULL ORDER BY v.name", ps -> {},
            rs -> new Unrecorded(rs.getString(1), rs.getString(2), rs.getString(3)));
        // one transaction: the backfill is whole or not done, and runs again at the next start (#2489)
        return Jdbc.transaction(adminDs, "VitalStore.recordMeasureUnits", c -> {
            List<String> recorded = new ArrayList<>();
            for (Unrecorded u : rows) {
                Optional<VitalManifest> vital = manifest(u.yaml());
                Optional<MetricManifest> metric = VitalFit.readable(u.metricYaml());
                if (vital.isEmpty() || metric.isEmpty()) continue;
                Measure measure = metric.get().measures().get(vital.get().measure());
                if (measure == null) continue;
                Jdbc.update(c, "VitalStore.recordMeasureUnit", "UPDATE core.vital_manifest SET measure_unit = ? "
                    + "WHERE name = ? AND measure_unit IS NULL", ps -> {
                        ps.setString(1, recordedUnit(measure.unit()));
                        ps.setString(2, u.name());
                    });
                recorded.add(u.name());
            }
            return recorded;
        });
    }

    /** A measure's unit as {@code core.vital_manifest.measure_unit} records it: {@code ""} for none (#2483). */
    public static String recordedUnit(String measureUnit) {
        return measureUnit == null ? "" : measureUnit;
    }
}
