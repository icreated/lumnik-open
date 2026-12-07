package io.lumnik.hub.connector.delivery;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.csv.CsvFileConnectorType;
import io.lumnik.hub.connector.delivery.DeliveryReplay.Opened;
import io.lumnik.hub.connector.delivery.DeliveryReplay.Result;
import io.lumnik.hub.connector.mapping.Zones;
import io.lumnik.hub.event.OutboxKey;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Brings one connector's expected deliveries up to date (#2274, #2284): reconciles its observations, then judges each
 * endpoint in its own admin transaction under the observation's row lock — replays the runs since the last one
 * replayed, publishes a {@code decision.freshness} per streak that started, saves the observation — and says where each
 * endpoint stands from that same snapshot. The delivery sweep calls it for every connector; a Workflow sweep for the
 * writers of the table it judges. Whoever judges first, a streak publishes one decision: a run already replayed is not
 * judged twice, and the outbox dedup key holds the rest.
 */
@ApplicationScoped
public class DeliveryJudgment {

    private static final Logger LOG = Logger.getLogger(DeliveryJudgment.class);
    private static final String LABEL = "DeliveryJudgment";

    private static final String EMIT_SQL = "INSERT INTO core.event_outbox "
        + "(tenant_id, event_type, source, entity, entity_key, payload, dedup_key, occurred_at, created_at) "
        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, NOW(), NOW()) "
        + "ON CONFLICT (tenant_id, dedup_key) WHERE dedup_key IS NOT NULL DO NOTHING";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject DeliveryObservations observations;

    /** What one judgment says: the decisions it opened, the endpoint as it stands (null when it expects nothing), and
     *  whether the facts it judged under were the ones the observation was reconciled with. */
    record Judgment(int opened, SourceDelivery delivery, boolean current, boolean more) {
        static final Judgment NOTHING = new Judgment(0, null, true, false);
        static final Judgment STALE = new Judgment(0, null, false, false);
    }

    /**
     * The connector brought up to date. {@code endpoints}, sorted by name, is empty when it expects nothing;
     * {@code complete} is false when an endpoint could not be judged — its facts moved again after one more reconcile,
     * or its judgment threw (logged; the others are still judged); {@code opened} counts the decisions published.
     */
    public record Judged(List<SourceDelivery> endpoints, boolean complete, int opened) {}

    private record Observed(UUID id, String endpoint, String connector) {}

    public Judged bringUpToDate(long tenant, UUID connector, Instant now) {
        observations.reconcile(tenant, connector, now);
        List<Observed> endpoints = Jdbc.query(adminDs, LABEL, "SELECT o.endpoint_id, e.name, c.name "
                + "FROM connector.delivery_observation o JOIN connector.connector_endpoint e ON e.id = o.endpoint_id "
                + "JOIN connector.connector c ON c.id = o.connector_id "
                + "WHERE o.connector_id = ? AND o.tenant_id = ? ORDER BY e.name",
            ps -> {
                ps.setObject(1, connector);
                ps.setLong(2, tenant);
            },
            rs -> new Observed(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)));
        List<SourceDelivery> said = new ArrayList<>();
        boolean complete = true;
        int opened = 0;
        for (Observed o : endpoints) {
            try {
                Judgment j = judgeAll(tenant, connector, o.id(), now);
                if (!j.current()) {   // an apply between the reconcile and the judgment: once more, from the new facts
                    observations.reconcile(tenant, connector, now);
                    j = judgeAll(tenant, connector, o.id(), now);
                }
                if (!j.current()) {
                    complete = false;
                    LOG.warnf("expected delivery: endpoint %s of connector %s kept moving while judged — the next pass "
                        + "will", o.endpoint(), o.connector());
                    continue;
                }
                opened += j.opened();
                if (j.delivery() != null) said.add(j.delivery());
            } catch (RuntimeException e) {
                complete = false;
                LOG.warnf(e, "expected delivery: endpoint %s of connector %s not judged this pass — the next one will",
                    o.endpoint(), o.connector());
            }
        }
        return new Judged(List.copyOf(said), complete, opened);
    }

    /** Every run there is, a page per transaction: a verdict is never said from a page the next would contradict. */
    private Judgment judgeAll(long tenant, UUID connector, UUID endpoint, Instant now) {
        int opened = 0;
        Judgment j;
        do {
            Jdbc.TxFunction<Judgment> judged = c -> judge(c, tenant, connector, endpoint, now);
            j = Jdbc.transaction(adminDs, LABEL, judged);
            opened += j.opened();
        } while (j.current() && j.more());
        return new Judgment(opened, j.delivery(), j.current(), false);
    }

    /** The connector's and the endpoint's facts an observation was reconciled with, read under their row lock. */
    private record Facts(String connectorName, String type, boolean enabled, String expects, long connectorEpoch,
                         String endpointName, boolean endpointEnabled, long endpointEpoch) {}

    /**
     * One endpoint: replay, publish, save — returns the decisions published. The connector's and the endpoint's rows are
     * taken in share first (#2280 review), then the observation: a door's write still in flight waits for this
     * judgment, one committed before is seen. The judge acts only when those facts are exactly the ones the
     * observation was reconciled with; otherwise the reconcile's next pass comes first, and the judgment is not
     * current. Whatever it says of the endpoint (#2284) is read from those same locked facts and that observation —
     * the state, its streak, the zone of the {@code Expects} the observation holds — never reread after.
     */
    Judgment judge(Connection c, long tenant, UUID connector, UUID endpoint) {
        return judge(c, tenant, connector, endpoint, null);
    }

    /** As above; {@code now}, when given, tells a deadline no completed run has judged yet from a delivery. */
    Judgment judge(Connection c, long tenant, UUID connector, UUID endpoint, Instant now) {
        Optional<Facts> facts = Jdbc.queryOne(c, LABEL, "SELECT c.name, c.type_id, c.enabled, c.config->'expects', "
                + "c.delivery_epoch, e.name, e.enabled, e.delivery_epoch FROM connector.connector c "
                + "JOIN connector.connector_endpoint e ON e.connector_id = c.id "
                + "WHERE c.id = ? AND c.tenant_id = ? AND e.id = ? AND e.deleted_at IS NULL FOR SHARE OF c, e",
            ps -> {
                ps.setObject(1, connector);
                ps.setLong(2, tenant);
                ps.setObject(3, endpoint);
            },
            rs -> new Facts(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getString(4), rs.getLong(5),
                rs.getString(6), rs.getBoolean(7), rs.getLong(8)));
        if (facts.isEmpty()) return Judgment.NOTHING;   // the endpoint is gone: it expects nothing
        Facts f = facts.get();
        Optional<Expects> declared = CsvFileConnectorType.TYPE_ID.equals(f.type()) ? Expects.stored(f.expects())
            : Optional.empty();
        Optional<DeliveryObservationStore.Stored> stored = DeliveryObservationStore.lock(c, connector, endpoint);
        if (stored.isEmpty()) return declared.isEmpty() ? Judgment.NOTHING : Judgment.STALE;
        if (declared.isEmpty() || !DeliveryObservations.reconciled(stored.get(), f.enabled() && f.endpointEnabled(),
                declared.get(), f.connectorEpoch(), f.endpointEpoch())) {
            return Judgment.STALE;
        }
        Observation before = stored.get().observation();
        Expects e = declared.get();
        if (before.state() == DeliveryState.SUSPENDED) {
            return new Judgment(0, said(f.endpointName(), before, e, now), true, false);
        }
        String connectorName = f.connectorName();
        String endpointName = f.endpointName();
        List<RunFact> runs = DeliveryObservationStore.after(c, endpoint, before.replayedTo());
        // nothing new since the last pass: nothing to judge, nothing to write — the observation as it stands
        if (runs.isEmpty()) return new Judgment(0, said(endpointName, before, e, now), true, false);
        Result r = DeliveryReplay.replay(e, before, DeliveryObservationStore.earlier(c, endpoint, before), runs);
        Observation after = r.after();
        for (Opened opened : r.opened()) {
            String key = FreshnessDecision.dedupKey(connectorName, endpointName, opened.occurrence());
            Instant lastFile = DeliveryObservationStore.lastFile(c, endpoint, opened.proof().ref(), opened.occurrence());
            Jdbc.update(c, LABEL, EMIT_SQL, ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, FreshnessDecision.eventType(connectorName));
                ps.setString(3, "connector:" + connectorName);
                ps.setString(4, connectorName);
                ps.setString(5, OutboxKey.bounded(endpointName));
                ps.setString(6, FreshnessDecision.payload(e, connectorName, endpointName, opened, lastFile));
                ps.setString(7, OutboxKey.bounded(key));
            });
            // only the open streak's key stays: a streak this replay opened and also closed leaves none behind
            if (after.state() == DeliveryState.MISSED && opened.occurrence().equals(after.streakSince())) {
                after = after.withDecisionKey(OutboxKey.bounded(key));
            }
        }
        if (!after.equals(before)) {
            DeliveryObservationStore.save(c, tenant, connector, endpoint, after,
                stored.get().connectorEpoch(), stored.get().endpointEpoch());
        }
        // another page only when this one was replayed to its last run: the replay stops at a run still open, and
        // the next page would be this very page again (#2284 review)
        boolean more = runs.size() == DeliveryObservationStore.PAGE
            && runs.get(runs.size() - 1).ref().equals(after.replayedTo());
        return new Judgment(r.opened().size(), said(endpointName, after, e, now), true, more);
    }

    /**
     * An observation as a decision cites it: the state, and for a missed one its streak and its zone. A healthy one
     * whose last judged deadline is older than the last one passed at {@code now} is {@code UNCHECKED} (#2284 review):
     * a deadline is judged by the first Completed run that starts after it, and none has yet (a run still open, failed or
     * partial judges nothing) — never « delivered » for a deadline no completed run has judged.
     */
    private static SourceDelivery said(String endpoint, Observation o, Expects e, Instant now) {
        if (o.state() == DeliveryState.MISSED) {
            return new SourceDelivery(endpoint, o.state().name(), o.reason(), o.streakSince(), Zones.name(e.zone()));
        }
        if (o.state() == DeliveryState.HEALTHY && now != null) {
            Instant judged = o.lastJudged() != null ? o.lastJudged() : o.baselineAt();
            Instant passed = e.lastDeadlineAtOrBefore(now);
            if (judged != null && passed != null && passed.isAfter(judged)) {
                return new SourceDelivery(endpoint, SourceDelivery.UNCHECKED, null, e.firstDeadlineAfter(judged),
                    Zones.name(e.zone()));
            }
        }
        return new SourceDelivery(endpoint, o.state().name(), o.reason(), null, null);
    }
}
