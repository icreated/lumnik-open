package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import io.lumnik.hub.metric.StoredCitation;

import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * What one decide batch of row decisions ({@link RowEntryWriter#decide}) reads once, whatever number of its decisions
 * read it: each stored Entity by name, each metric's citation by its definition version (#2304), the windows its rows
 * hold by their text, the date of the data beneath each table or Entity view (#2411), and how long an Entity's readings
 * stay attested (#2419). Keyed by what names it, so no
 * entry is ever read for another; made for one batch, and let go with it.
 */
final class DecideBatch {

    private record Version(String metric, int version) {}

    private final Map<String, Optional<EntityManifest>> entities = new HashMap<>();
    private final Map<Version, Optional<StoredCitation>> citations = new HashMap<>();
    private final Map<String, Optional<Dated>> dates = new HashMap<>();
    private final HeldScopes scopes;
    private final Map<String, Validity> validities = new HashMap<>();
    private final Map<String, Optional<ProcessManifestStore.StoredProcess>> processes = new HashMap<>();
    private final Map<ProcessManifestStore.StoredProcess, ProcessConsumer.Rule> rules = new HashMap<>();
    private final Map<List<String>, List<Map<String, Object>>> parentRows = new HashMap<>();
    final JoinedWindows.Memo windows = new JoinedWindows.Memo();

    /** {@code scopes}: what the batch's Processes read, held before their watches. */
    DecideBatch(HeldScopes scopes) {
        this.scopes = scopes;
    }

    /** The stored Entity {@code name}, as the tenant reads it. */
    Optional<EntityManifest> entity(Connection c, long tenant, String name) {
        return entities.computeIfAbsent(name, n -> MetricJoiners.storedEntity(c, tenant, n));
    }

    /** Whether {@code scope} still carries {@code view} (#2729): what a decision reads beside its own row, too. */
    boolean carried(Connection c, long tenant, String scope, String view) {
        return scopes.carries(c, tenant, scope, view);
    }

    /** The Process {@code name} of the tenant, enabled or not (#2425): a parent holding a child's decisions. */
    Optional<ProcessManifestStore.StoredProcess> process(Connection c, long tenant, String name) {
        return processes.computeIfAbsent(name, n -> ProcessManifestStore.byName(c, tenant, n));
    }

    /** A parent's row by its key, read once per batch (#2425): the zones of one dark site read their site once. */
    List<Map<String, Object>> parentRow(String view, String key, Supplier<List<Map<String, Object>>> read) {
        return parentRows.computeIfAbsent(List.of(view, key), k -> read.get());
    }

    /** {@code p}'s rule, parsed once per batch. */
    ProcessConsumer.Rule rule(ProcessManifestStore.StoredProcess p) {
        return rules.computeIfAbsent(p, ProcessConsumer.Rule::of);
    }

    /** The citation of {@code metric} at definition {@code version}. */
    Optional<StoredCitation> citation(Connection c, long tenant, String metric, int version) {
        return citations.computeIfAbsent(new Version(metric, version),
            v -> MetricStore.citationAt(c, tenant, metric, version));
    }

    /**
     * How long the readings of the Entity whose view is {@code relation} stay attested (#2419); none on a table. A stored
     * Entity this hub cannot read fails closed ({@link MetricJoiners#readableEntity}), as the baseline does: its
     * readings are never judged by a validity it does not know.
     */
    Validity validity(Connection c, long tenant, String relation) {
        return validities.computeIfAbsent(relation, r -> {
            String entity = EntityViewCompiler.entityNameFromView(r);
            return Validity.of(entity == null ? null : MetricJoiners.readableEntity(c, tenant, entity).orElse(null));
        });
    }

    /** The date of the data beneath {@code relation}, as {@code read} dates it the first time it is asked. */
    Optional<Dated> date(String relation, Supplier<Optional<Dated>> read) {
        return dates.computeIfAbsent(relation, r -> read.get());
    }
}
