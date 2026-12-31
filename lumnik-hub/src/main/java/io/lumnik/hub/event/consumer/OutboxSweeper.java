package io.lumnik.hub.event.consumer;

import io.lumnik.hub.tenant.PausedTenants;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.event.EventDeadLetters;
import io.lumnik.hub.event.EventOutboxRow;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Query;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Shared sweep mechanics for outbox cursor consumers: RLS sentinel, per-tenant
 * switch, pessimistic lock on the cursor row (serializes concurrent sweeps of
 * the same consumer), unconditional cursor advance.
 *
 * Must run in system mode (wrap in {@link io.lumnik.common.tenant.TenantContext#runAsSystem}):
 * sweep reads across all tenants via the '0' sentinel and fails closed otherwise.
 *
 * Processors MUST NOT rely on throwing for retry: a processor exception is
 * logged, kept in {@code core.event_dead_letter} (#1837) and the cursor still advances (no head-of-line
 * blocking). The dead letter is what an integrator replays; a consumer that needs redelivery on its own
 * schedule owns its retry state (e.g. webhook_delivery).
 *
 * A consumer tick {@link #drain drains} the log: batch after batch, each in its own
 * transaction, while they come back full and the tick's budget lasts.
 *
 * Each event is processed in a transaction of its own, inside the batch's: the batch
 * transaction holds only the cursor, so one event's failed database statement costs that
 * event and never the batch (#943).
 *
 * A processor that calls the outside world (an HTTP POST) must not do it inside the batch
 * transaction, which holds the cursor's pessimistic lock and a pooled connection: it is a
 * {@link BatchProcessor}, recording the work in {@code accept} and doing it in {@code afterCommit}.
 */
@ApplicationScoped
public class OutboxSweeper {

    private static final Logger LOG = Logger.getLogger(OutboxSweeper.class);

    /**
     * Wall-clock budget of one consumer tick: no new batch starts once it is spent (the batch in
     * flight always finishes). Shorter than the consumers' 5 s schedule, so a tick normally ends
     * before the next one is due; one that overruns makes the scheduler skip the next tick —
     * every consumer tick is {@code concurrentExecution = SKIP} — never run it alongside.
     */
    private static final Duration TICK_BUDGET = Duration.ofSeconds(4);

    @Inject EntityManager em;
    @Inject EventDeadLetters deadLetters;

    /**
     * One consumer tick. {@code perBatch} supplies a fresh processor for every batch, so a
     * consumer can keep what it reads per event (its tenants' subscriptions) for exactly one batch.
     */
    public void drain(String consumerName, int batchSize, Supplier<? extends BatchProcessor> perBatch) {
        drain(consumerName, batchSize, TICK_BUDGET, perBatch);
    }

    void drain(String consumerName, int batchSize, Duration budget, Supplier<? extends BatchProcessor> perBatch) {
        long deadline = System.nanoTime() + budget.toNanos();
        int swept;
        do {
            // A NEW transaction per batch, never one around the loop: neither the transaction
            // timeout nor a rollback ever spans more than one batch. Explicit, rather than relying
            // on sweep's @Transactional being intercepted on a self-call. A batch that throws ends
            // the tick — it is not retried within it.
            BatchProcessor processor = perBatch.get();
            swept = QuarkusTransaction.requiringNew().call(() -> sweep(consumerName, batchSize, processor));
            // Only a batch that committed gets here: what it recorded (and its cursor) is durable.
            processor.afterCommit();
        } while (swept == batchSize && System.nanoTime() - deadline < 0);
    }

    /**
     * One batch, in one transaction. Returns how many events it read: a full batch means more may
     * wait. A consumer tick calls {@link #drain}, never this alone (one batch per tick was #900's
     * ceiling); tests call it to sweep exactly one batch.
     */
    @Transactional
    public int sweep(String consumerName, int batchSize, Consumer<EventOutboxRow> processor) {
        // Fail closed: sweep sets the cross-tenant sentinel '0' directly, bypassing the
        // interceptor's spoofing guard. It must only ever run from genuine system mode, so a
        // tenant-request caller (REST/CDI) that forgot runAsSystem can't escalate to all tenants.
        if (!TenantContext.isSystemMode()) {
            throw new IllegalStateException(
                "OutboxSweeper.sweep must run in system mode — wrap the call in TenantContext.runAsSystem");
        }
        // Sentinel '0' = system mode for the cross-tenant pick (event_outbox policy, V4/V21).
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();

        EventConsumerPosition pos =
            em.find(EventConsumerPosition.class, consumerName, LockModeType.PESSIMISTIC_WRITE);
        if (pos == null) {
            // Race-safe first creation: two concurrent first-sweeps must not collide on the PK.
            em.createNativeQuery(
                "INSERT INTO core.event_consumer (consumer_name) VALUES (:name) ON CONFLICT (consumer_name) DO NOTHING")
              .setParameter("name", consumerName)
              .executeUpdate();
            pos = em.find(EventConsumerPosition.class, consumerName, LockModeType.PESSIMISTIC_WRITE);
        }

        boolean waits = processor instanceof BatchProcessor b && b.waitsForAPausedTenant();
        // what a tenant that is back left waiting goes before anything newer of its own, and holds no other tenant up
        int back = waits ? released(consumerName, batchSize, processor) : 0;

        // Only what is decided, in (xact_id, id) order (#1570): an id cursor alone moved past a lower id
        // a long transaction committed later, and the event was never read — no webhook, no email, no
        // decision. Below the horizon no row can still appear, so nothing behind the cursor is lost.
        // The price: a row waits while an older transaction is open (EventHorizonWatch says so).
        @SuppressWarnings("unchecked")
        List<EventOutboxRow> batch = em.createNativeQuery(
                "SELECT * FROM core.event_outbox WHERE " + EventOutboxRow.DECIDED
                + " AND (xact_id, id) > (:xact, :id) ORDER BY xact_id, id", EventOutboxRow.class)
            .setParameter("xact", pos.getLastXactId())
            .setParameter("id", pos.getLastEventId())
            .setMaxResults(batchSize)
            .getResultList();

        for (EventOutboxRow row : batch) {
            // one it does not want has nothing to do, nothing to open
            boolean wanted = !(processor instanceof BatchProcessor b) || b.wants(row);
            if (wanted && waits && waiting(consumerName, row.getTenantId())) hold(consumerName, row);
            else if (wanted) process(consumerName, processor, row);
            pos.advanceTo(row.getXactId(), row.getId());
        }
        return Math.max(batch.size(), back);
    }

    /**
     * Whether the tenant's events wait: it is paused, or back with some still waiting, its newer ones after them. Asked for
     * each event: the pause may come between two of a batch.
     */
    private boolean waiting(String consumerName, long tenant) {
        return ask("SELECT NOT " + PausedTenants.active("t.id") + " OR EXISTS (SELECT 1 FROM core.event_held h "
            + "WHERE h.consumer_name = :name AND h.tenant_id = t.id) FROM (SELECT CAST(:tenant AS bigint) AS id) t",
            q -> q.setParameter("name", consumerName).setParameter("tenant", tenant));
    }

    /** A yes or no that reads nothing this transaction wrote through the entity manager: the position is not flushed for it. */
    private boolean ask(String sql, UnaryOperator<Query> bind) {
        return (Boolean) bind.apply(em.createNativeQuery(sql, Boolean.class).setFlushMode(FlushModeType.COMMIT)).getSingleResult();
    }

    private void hold(String consumerName, EventOutboxRow row) {
        em.createNativeQuery("INSERT INTO core.event_held (consumer_name, tenant_id, event_id) VALUES (:name, :tenant, :id) "
                + "ON CONFLICT DO NOTHING")
            .setParameter("name", consumerName).setParameter("tenant", row.getTenantId()).setParameter("id", row.getId())
            .executeUpdate();
    }

    /** Reads again, in their order, the events kept for tenants that are back (#2869); how many. */
    private int released(String consumerName, int batchSize, Consumer<EventOutboxRow> processor) {
        @SuppressWarnings("unchecked")
        List<EventOutboxRow> back = em.createNativeQuery("SELECT o.* FROM core.event_held h JOIN core.event_outbox o ON o.id = h.event_id "
                + "WHERE h.consumer_name = :name AND " + PausedTenants.active("h.tenant_id") + " ORDER BY o.xact_id, o.id", EventOutboxRow.class)
            .setParameter("name", consumerName).setMaxResults(batchSize).getResultList();
        for (EventOutboxRow row : back) {
            if (ask("SELECT NOT " + PausedTenants.active("t.id") + " FROM (SELECT CAST(:tenant AS bigint) AS id) t",
                q -> q.setParameter("tenant", row.getTenantId()))) continue;   // paused again since the list was read
            process(consumerName, processor, row);
            em.createNativeQuery("DELETE FROM core.event_held WHERE consumer_name = :name AND tenant_id = :tenant AND event_id = :id")
                .setParameter("name", consumerName).setParameter("tenant", row.getTenantId()).setParameter("id", row.getId())
                .executeUpdate();
        }
        return back.size();
    }

    /** One event, in a transaction of its own; one that fails is kept as a dead letter. */
    private void process(String consumerName, Consumer<EventOutboxRow> processor, EventOutboxRow row) {
        // The event's tenant, bound from before its transaction opens until its dead letter is kept. A sweep runs
        // in system mode, where the pool interceptor sets '0' at acquire whatever tenant is bound: binding it
        // before the transaction changes no statement.
        TenantContext.runAs(row.getTenantId(), () -> {
            try {
                // The event's database work runs in a transaction of its own (#943): a failed
                // statement aborts a PostgreSQL transaction, and on the batch's own one that would
                // roll the cursor back with it and replay the batch every tick, forever.
                QuarkusTransaction.requiringNew().run(() -> {
                    em.createNativeQuery("SET LOCAL app.current_tenant = '" + row.getTenantId() + "'")
                      .executeUpdate();
                    processor.accept(row);
                });
            } catch (RuntimeException e) {
                LOG.errorf(e, "Consumer %s failed on event %d (%s) — kept as a dead letter, advancing past it",
                           consumerName, row.getId(), row.getEventType());
                // In the batch's transaction, which also moves the cursor: if this write fails the batch fails and
                // the next tick reads the event again, so a failure is never both unkept and passed.
                deadLetters.record(consumerName, row.getId(), EventDeadLetters.WHOLE_EVENT, e);
            }
        });
    }
}
