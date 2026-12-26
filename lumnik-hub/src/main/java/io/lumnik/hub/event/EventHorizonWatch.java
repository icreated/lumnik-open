package io.lumnik.hub.event;

import io.lumnik.common.tenant.TenantContext;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Says when events wait (#1570).
 *
 * <p>Every outbox reader — the webhook, email and process consumers and the live tail — reads a row
 * only once its transaction is decided ({@link EventOutboxRow#DECIDED}): older than the oldest
 * transaction still open. That is what keeps a late commit from being skipped. Its price is a wait:
 * while an older transaction stays open, newer events are held — every tenant's, since the horizon
 * is the database server's, not a tenant's: transaction ids are cluster-wide, so a write left open
 * in another database on the same PostgreSQL server holds them too. A session left idle in
 * transaction would hold them without a word; this check writes the word.
 */
@ApplicationScoped
public class EventHorizonWatch {

    private static final Logger LOG = Logger.getLogger(EventHorizonWatch.class);

    /** How long an event may wait before the hub says so. A normal open transaction lasts seconds. */
    static final Duration PATIENCE = Duration.ofMinutes(2);

    /**
     * Each consumer's lag in seconds (#2691): the age of the first event it may read and has not, 0 when there is none.
     * A cursor given by another cluster stands above every new event (#2277), so nothing is ever after it: its lag is
     * the age of the first event written since it last moved.
     */
    private static final String LAG =
        "SELECT c.consumer_name, greatest(extract(epoch FROM now() - n.created_at), 0) "
        + "FROM core.event_consumer c LEFT JOIN LATERAL ("
        + "(SELECT created_at FROM core.event_outbox WHERE " + EventOutboxRow.DECIDED
        + " AND (xact_id, id) > (c.last_xact_id, c.last_event_id) ORDER BY xact_id, id LIMIT 1) UNION ALL "
        + "(SELECT created_at FROM core.event_outbox WHERE c.last_xact_id >= " + EventOutboxRow.NEXT_XACT
        + " AND created_at > c.updated_at ORDER BY created_at LIMIT 1)) n ON true";

    @Inject EntityManager em;
    @Inject EventGauges gauges;

    @Scheduled(every = "60s", delayed = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        try {
            TenantContext.runAsSystem(this::check);
        } catch (RuntimeException e) {
            gauges.unknown();
            throw e;
        }
    }

    /**
     * How many committed events have waited longer than {@link #PATIENCE}; a warning when any has. What it read goes to
     * the {@link EventGauges} too.
     */
    @Transactional
    public long check() {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        // #2277: an id from another cluster is no open session's: it never gets decided until a start renumbers it
        Object[] counts = (Object[]) em.createNativeQuery(
                "SELECT count(*) FILTER (WHERE NOT (" + EventOutboxRow.DECIDED + ") AND xact_id < "
                + EventOutboxRow.NEXT_XACT + " AND created_at < now() - make_interval(secs => :secs)), "
                + "count(*) FILTER (WHERE xact_id >= " + EventOutboxRow.NEXT_XACT + ") FROM core.event_outbox "
                // both counts are undecided rows: the decided-cursor index reads only those
                + "WHERE NOT (" + EventOutboxRow.DECIDED + ")")
            .setParameter("secs", PATIENCE.toSeconds())
            .getSingleResult();
        long waiting = ((Number) counts[0]).longValue();
        long elsewhere = ((Number) counts[1]).longValue();
        if (elsewhere > 0) {
            LOG.warnf("%d event(s) carry a transaction id from another PostgreSQL cluster: the database was restored "
                      + "while the hub ran. No consumer reaches them or anything written after them until the hub "
                      + "restarts and renumbers them.", elsewhere);
        }
        if (waiting > 0) {
            LOG.warnf("%d event(s) have waited more than %d minutes for an older database transaction to end. "
                      + "Webhooks, emails, processes and the live event tail deliver them when it ends — "
                      + "look for a database session left idle in transaction.",
                      waiting, PATIENCE.toMinutes());
        }
        gauges.known(lagSeconds(), waiting, elsewhere);
        return waiting;
    }

    private Map<String, Double> lagSeconds() {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(LAG).getResultList();
        return rows.stream().collect(Collectors.toMap(r -> (String) r[0], r -> ((Number) r[1]).doubleValue()));
    }
}
