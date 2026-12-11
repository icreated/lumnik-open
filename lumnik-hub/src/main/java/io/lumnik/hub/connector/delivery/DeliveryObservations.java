package io.lumnik.hub.connector.delivery;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.csv.CsvFileConnectorType;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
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

    private record ConnectorFacts(String type, boolean enabled, String expects, long epoch) {}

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
                    + "delivery_epoch FROM connector.connector WHERE id = ? AND tenant_id = ?",
                ps -> {
                    ps.setObject(1, connectorId);
                    ps.setLong(2, tenant);
                },
                rs -> new ConnectorFacts(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getLong(4)));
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
        Instant consumed = stored.map(s -> s.observation().consumedAt()).orElse(null);
        String reason = !conn.enabled() ? "the connector is disabled" : !ep.enabled() ? "the endpoint is disabled" : null;
        if (stored.isPresent() && reconciled(stored.get(), reason == null, expects, conn.epoch(), ep.epoch())) return;
        Observation next;
        if (reason != null) {
            next = new Observation(DeliveryState.SUSPENDED, reason, expects.fingerprint(), null, null, null, consumed,
                null, null, null);
        } else {
            next = new Observation(DeliveryState.HEALTHY, null, expects.fingerprint(), now,
                expects.lastDeadlineAtOrBefore(now), DeliveryObservationStore.lastRunAtOrBefore(c, ep.id(), now),
                consumed, null, null, null);
        }
        DeliveryObservationStore.save(c, tenant, connectorId, ep.id(), next, conn.epoch(), ep.epoch());
    }

    /**
     * Whether {@code stored} is what a reconcile with these facts leaves as it is: the same epochs, and suspended while
     * the connector or the endpoint is disabled, else observing under this very expectation. The one rule the reconcile
     * keeps and the judge trusts (#2284): a judgment acts, and says where an endpoint stands, only when it holds.
     */
    static boolean reconciled(DeliveryObservationStore.Stored stored, boolean enabled, Expects expects,
                              long connectorEpoch, long endpointEpoch) {
        if (stored.connectorEpoch() != connectorEpoch || stored.endpointEpoch() != endpointEpoch) return false;
        Observation o = stored.observation();
        return enabled ? o.state() != DeliveryState.SUSPENDED && expects.fingerprint().equals(o.fingerprint())
            : o.state() == DeliveryState.SUSPENDED;
    }

    /**
     * The first deadline no completed run has judged yet, when a {@code HEALTHY} observation has one passed at
     * {@code now} (#2284 review, #2359): a deadline is judged by the first Completed run that starts after it, and none
     * has yet (a run still open, failed or cancelled judges nothing; a Partial one credits only the files it read,
     * #2374) — never « delivered » for it. Null otherwise. The one rule a decision's sources and
     * {@code lm connector get} both say {@link SourceDelivery#UNCHECKED} by.
     */
    static Instant uncheckedSince(DeliveryState state, Instant lastJudged, Instant baselineAt, Expects e, Instant now) {
        if (state != DeliveryState.HEALTHY || now == null) return null;
        Instant judged = lastJudged != null ? lastJudged : baselineAt;
        Instant passed = e.lastDeadlineAtOrBefore(now);
        return judged != null && passed != null && passed.isAfter(judged) ? e.firstDeadlineAfter(judged) : null;
    }

    /**
     * Where each endpoint's expected delivery stands; null when the connector expects none ({@code stored}). A deadline
     * passed that no completed run has judged is said {@code UNCHECKED} since that deadline, with no next deadline.
     */
    public List<EndpointDelivery> of(long tenant, UUID connectorId, Object stored) {
        Optional<Expects> expects = Expects.stored(stored);
        if (expects.isEmpty()) return null;
        Instant now = Instant.now();
        List<EndpointDelivery> out = Jdbc.query(adminDs, "DeliveryObservations.of", "SELECT e.name, o.state, o.reason, "
                + DeliveryObservationStore.LAST_FILE_OF_ENDPOINT + ", o.last_judged, o.streak_since, o.baseline_at "
                + "FROM connector.delivery_observation o JOIN connector.connector_endpoint e ON e.id = o.endpoint_id "
                + "WHERE o.connector_id = ? AND o.tenant_id = ? ORDER BY e.name", ps -> {
                    ps.setObject(1, connectorId);
                    ps.setLong(2, tenant);
                }, rs -> {
                    Instant judged = Jdbc.instant(rs, 5);
                    Instant unchecked = uncheckedSince(DeliveryState.valueOf(rs.getString(2)), judged,
                        Jdbc.instant(rs, 7), expects.get(), now);
                    if (unchecked != null) {
                        return new EndpointDelivery(rs.getString(1), SourceDelivery.UNCHECKED, null, Jdbc.instant(rs, 4),
                            null, unchecked);
                    }
                    return new EndpointDelivery(rs.getString(1), rs.getString(2), rs.getString(3), Jdbc.instant(rs, 4),
                        judged == null ? null : expects.get().firstDeadlineAfter(judged), Jdbc.instant(rs, 6));
                });
        return out.isEmpty() ? null : out;
    }
}
