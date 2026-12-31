package io.lumnik.hub.connector.delivery;

import io.lumnik.hub.tenant.PausedTenants;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.csv.CsvFileConnectorType;
import io.lumnik.hub.connector.mapping.Zones;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Keeps one observation per endpoint of a connector expecting a delivery (#2274), through apply, enable, disable and
 * delete. It derives the transition from the facts — the expectation's fingerprint, the enabled flags and the delivery
 * epochs the doors move in their own transaction — against the stored row, so it is idempotent: the doors call it right
 * after their commit to be prompt, and every sweep calls it again, which is the guarantee.
 */
@ApplicationScoped
public class DeliveryObservations {

    private static final Logger LOG = Logger.getLogger(DeliveryObservations.class);
    private static final String LABEL = "DeliveryObservations.reconcile";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject TransactionSynchronizationRegistry txSync;

    static final String TENANT_PAUSED = "the tenant is paused";

    private record ConnectorFacts(String type, boolean enabled, String expects, long epoch, boolean active, Instant resumed) {}

    private record EndpointFacts(UUID id, boolean enabled, long epoch) {}

    /**
     * Reconciles the connector once the caller's transaction has committed — the admin connection reads only what is
     * committed. Fail-soft: a failure is logged, and the next sweep reconciles anyway.
     */
    public void reconcileAfterCommit(long tenant, UUID connectorId) {
        if (txSync.getTransactionKey() == null) {
            reconcileSoftly(tenant, connectorId);
            return;
        }
        txSync.registerInterposedSynchronization(new Synchronization() {
            @Override public void beforeCompletion() { /* nothing to flush */ }
            @Override public void afterCompletion(int status) {
                if (status == Status.STATUS_COMMITTED) reconcileSoftly(tenant, connectorId);
            }
        });
    }

    private void reconcileSoftly(long tenant, UUID connectorId) {
        try {
            reconcile(tenant, connectorId, Instant.now());
        } catch (RuntimeException e) {
            LOG.warnf(e, "expected delivery: connector %s not reconciled after its write — the next sweep will",
                connectorId);
        }
    }

    void reconcile(long tenant, UUID connectorId, Instant now) {
        Jdbc.transaction(adminDs, LABEL, c -> {
            Optional<ConnectorFacts> conn = Jdbc.queryOne(c, LABEL, "SELECT type_id, enabled, config->'expects', "
                    + "delivery_epoch, " + PausedTenants.active("connector.connector.tenant_id") + ", "
                    + PausedTenants.resumed("connector.connector.tenant_id") + " AS resumed_at FROM connector.connector WHERE id = ? AND tenant_id = ?",
                ps -> {
                    ps.setObject(1, connectorId);
                    ps.setLong(2, tenant);
                },
                rs -> new ConnectorFacts(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getLong(4), rs.getBoolean(5),
                    Jdbc.instant(rs, "resumed_at")));
            Optional<Expects> expects = conn.filter(f -> CsvFileConnectorType.TYPE_ID.equals(f.type()))
                .flatMap(f -> Expects.stored(f.expects()));
            if (expects.isEmpty()) {
                DeliveryObservationStore.deleteOthers(c, tenant, connectorId, List.of());
                return;
            }
            // a soft-deleted endpoint is gone: its observation goes with it
            List<EndpointFacts> endpoints = Jdbc.query(c, LABEL, "SELECT id, enabled, delivery_epoch FROM "
                    + "connector.connector_endpoint WHERE connector_id = ? AND tenant_id = ? AND deleted_at IS NULL",
                ps -> {
                    ps.setObject(1, connectorId);
                    ps.setLong(2, tenant);
                },
                rs -> new EndpointFacts(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getLong(3)));
            DeliveryObservationStore.deleteOthers(c, tenant, connectorId, endpoints.stream().map(EndpointFacts::id).toList());
            for (EndpointFacts ep : endpoints) reconcile(c, tenant, connectorId, conn.get(), ep, expects.get(), now);
        });
    }

    private void reconcile(Connection c, long tenant, UUID connectorId, ConnectorFacts conn, EndpointFacts ep,
                           Expects expects, Instant now) {
        Optional<DeliveryObservationStore.Stored> stored = DeliveryObservationStore.lock(c, connectorId, ep.id());
        String reason = !conn.active() ? TENANT_PAUSED : !conn.enabled() ? "the connector is disabled" : !ep.enabled() ? "the endpoint is disabled" : null;
        if (stored.isPresent() && reconciled(stored.get(), reason == null, expects, conn.epoch(), ep.epoch(), conn.resumed())) return;
        Observation before = stored.map(DeliveryObservationStore.Stored::observation).orElse(Observation.NONE);
        // a streak opened under this very expectation: a pause keeps it, a resume gives it back — a miss judged before
        // the pause is still one after (#2574); a changed expectation drops it, as it does while running, and carries only
        // the deadline and the floor of its miss: what the new baseline needs a file for (#2718)
        boolean streak = before.holdsStreak(expects.fingerprint());
        Observation next;
        if (reason != null) {
            next = streak ? before.suspended(reason) : new Observation(DeliveryState.SUSPENDED, reason,
                expects.fingerprint(), null, before.lastJudged(), null, before.consumedAt(), before.streakSince(),
                before.streakFloor(), null);
        } else {
            // #2869: seen now, the tenant came back before: a deadline since its return is judged, one of the pause is not
            boolean back = conn.resumed() != null && (before.state() == DeliveryState.SUSPENDED ? TENANT_PAUSED.equals(before.reason())
                : before.baselineAt() != null && before.baselineAt().isBefore(conn.resumed()));
            Instant at = back ? conn.resumed() : now;
            Instant passed = expects.lastDeadlineAtOrBefore(at);
            next = streak ? before.resumed(at, passed) : new Observation(DeliveryState.HEALTHY, null,
                expects.fingerprint(), at, passed, DeliveryObservationStore.lastRunAtOrBefore(c, ep.id(), at),
                before.consumedAt(), before.streakSince(), before.floorOfBaseline(expects, passed), null);
            // its file may be there already, read and not judged: credited here, the next file is the next deadline's
            if (!streak) next = next.credited(expects, DeliveryObservationStore.lastFile(c, connectorId, ep.id()));
        }
        DeliveryObservationStore.save(c, tenant, connectorId, ep.id(), next, conn.epoch(), ep.epoch());
    }

    /**
     * Whether {@code stored} is what a reconcile with these facts leaves as it is: the same epochs, and suspended while
     * the connector or the endpoint is disabled, else observing under this very expectation. The one rule the reconcile
     * keeps and the judge trusts (#2284): a judgment acts, and says where an endpoint stands, only when it holds.
     */
    static boolean reconciled(DeliveryObservationStore.Stored stored, boolean enabled, Expects expects,
                              long connectorEpoch, long endpointEpoch, Instant resumed) {
        if (stored.connectorEpoch() != connectorEpoch || stored.endpointEpoch() != endpointEpoch) return false;
        Observation o = stored.observation();
        // a pause begun and ended between two looks (#2869): the baseline is of before it
        if (enabled && resumed != null && o.baselineAt() != null && o.baselineAt().isBefore(resumed)) return false;
        return enabled ? o.state() != DeliveryState.SUSPENDED && expects.fingerprint().equals(o.fingerprint())
            : o.state() == DeliveryState.SUSPENDED;
    }

    private static final String COLUMNS = "SELECT e.name, o.state, o.reason, "
        + DeliveryObservationStore.LAST_FILE_OF_ENDPOINT + ", o.last_judged, o.streak_since, o.baseline_at, e.id, "
        + "o.connector_id, o.streak_floor FROM connector.delivery_observation o "
        + "JOIN connector.connector_endpoint e ON e.id = o.endpoint_id ";

    private static final String ROWS = COLUMNS + "WHERE o.connector_id = ? AND o.tenant_id = ? ORDER BY e.name";

    /** {@link #ROWS} of every connector of the uuid array bound first. */
    private static final String ROWS_OF_MANY = COLUMNS + "WHERE o.connector_id = ANY(?) AND o.tenant_id = ? "
        + "ORDER BY o.connector_id, e.name";

    /** One stored row with the {@code UNCHECKED} verdict (#2359) already derived into its state, reason and streak. */
    private record Row(UUID endpointId, String name, String state, String reason, Instant lastFile, Instant streakSince,
                       Instant lastJudged, boolean unchecked) {

        /** The deadline judged next; null when it has passed already, still to judge. */
        Instant nextDeadline(Expects e, Instant now) {
            Instant next = lastJudged == null ? null : e.firstDeadlineAfter(lastJudged);
            return unchecked && next != null && !next.isAfter(now) ? null : next;
        }
    }

    private static Row row(ResultSet rs, Expects expects, Instant now) throws SQLException {
        return row(rs, DeliveryState.valueOf(rs.getString(2)), expects, now);
    }

    /** {@link #row(ResultSet, Expects, Instant)} of a row whose stored state is {@code stored}. */
    private static Row row(ResultSet rs, DeliveryState stored, Expects expects, Instant now) throws SQLException {
        // what a suspension keeps for the resume (#2574) is not said while suspended: nothing is judged, no streak runs
        boolean suspended = stored == DeliveryState.SUSPENDED;
        Instant judged = suspended ? null : Jdbc.instant(rs, 5);
        Instant streak = suspended ? null : Jdbc.instant(rs, 6);
        Instant lastFile = Jdbc.instant(rs, 4);
        Instant unchecked = new Observation(stored, null, null, Jdbc.instant(rs, 7), judged, null, null, streak,
            Jdbc.instant(rs, 10), null).uncheckedSince(expects, now, () -> lastFile);
        UUID id = rs.getObject(8, UUID.class);
        return unchecked != null
            ? new Row(id, rs.getString(1), SourceDelivery.UNCHECKED, null, lastFile, unchecked, judged, true)
            : new Row(id, rs.getString(1), rs.getString(2), rs.getString(3), lastFile,
                stored == DeliveryState.MISSED ? streak : null, judged, false);
    }

    /**
     * Where each endpoint's expected delivery stands; null when the connector expects none ({@code stored}). A deadline
     * passed that no completed run has judged is said {@code UNCHECKED} since that deadline, with no next deadline; so
     * is the last one before a baseline when no file read meets it, with the next deadline, which will be judged.
     */
    public List<EndpointDelivery> of(long tenant, UUID connectorId, Object stored) {
        Optional<Expects> expects = Expects.stored(stored);
        if (expects.isEmpty()) return null;
        Instant now = Instant.now();
        List<EndpointDelivery> out = Jdbc.query(adminDs, "DeliveryObservations.of", ROWS, ps -> {
                    ps.setObject(1, connectorId);
                    ps.setLong(2, tenant);
                }, rs -> {
                    Row r = row(rs, expects.get(), now);
                    return new EndpointDelivery(r.name(), r.state(), r.reason(), r.lastFile(), r.nextDeadline(expects.get(), now),
                        r.streakSince());
                });
        return out.isEmpty() ? null : out;
    }

    /** {@link #facts(Connection, long, Map)} of one connector. */
    public List<DeliveryFact> facts(Connection c, long tenant, UUID connectorId, Object stored) {
        return facts(c, tenant, Collections.singletonMap(connectorId, stored));
    }

    /**
     * The same rows and the same {@code UNCHECKED} derivation as {@link #of}, on the caller's connection, with the last
     * judged deadline and the expectation's zone ({@link Zones#name}: {@code UTC} when none is declared, never left for
     * a reader to guess), for every connector of {@code expectsByConnector} (its
     * stored {@code expects}): one query whatever their number, one {@code now}, each row derived with its own
     * connector's expectation. SELECT only (#2336). A connector that expects nothing gives no row. A stored state this
     * hub knows none of is {@code UNREADABLE}, nothing derived from it: never read as delivered.
     */
    public List<DeliveryFact> facts(Connection c, long tenant, Map<UUID, Object> expectsByConnector) {
        Map<UUID, Expects> declared = new HashMap<>();
        expectsByConnector.forEach((id, stored) -> Expects.stored(stored).ifPresent(e -> declared.put(id, e)));
        if (declared.isEmpty()) return List.of();
        Instant now = Instant.now();
        return Jdbc.query(c, "DeliveryObservations.facts", ROWS_OF_MANY, ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("uuid", declared.keySet().toArray()));
                ps.setLong(2, tenant);
            }, rs -> {
                UUID connector = rs.getObject(9, UUID.class);
                Expects e = declared.get(connector);
                Optional<DeliveryState> stored = DeliveryState.stored(rs.getString(2));
                if (stored.isEmpty()) {
                    return new DeliveryFact(connector, rs.getObject(8, UUID.class), rs.getString(1),
                        DeliveryFact.State.UNREADABLE, null, null, Jdbc.instant(rs, 5), Zones.name(e.zone()));
                }
                Row r = row(rs, stored.get(), e, now);
                return new DeliveryFact(connector, r.endpointId(), r.name(),
                    r.unchecked() ? DeliveryFact.State.UNCHECKED : DeliveryFact.State.of(stored.get()), r.reason(),
                    r.streakSince(), r.lastJudged(), Zones.name(e.zone()));
            });
    }
}
