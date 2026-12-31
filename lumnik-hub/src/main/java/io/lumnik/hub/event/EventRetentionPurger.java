package io.lumnik.hub.event;

import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.tenant.PausedTenants;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Purges events every consumer has passed AND older than the retention window.
 * Never purges under a lagging consumer; no registered consumer = no purge. An event a consumer keeps for a tenant that
 * was paused ({@code core.event_held}, #2869) is behind its cursor and not read yet: it stays, however old.
 */
@ApplicationScoped
public class EventRetentionPurger {

    private static final Logger LOG = Logger.getLogger(EventRetentionPurger.class);
    private static final long STALE_CURSOR_LAG_WARN = 500_000;

    /** The SQL condition: no consumer still has to read the event {@code id} (SQL expressions). */
    private static String notHeld(String id, String tenant) {
        return "NOT EXISTS (SELECT 1 FROM core.event_held h WHERE h.event_id = " + id + " AND h.tenant_id = " + tenant + ")";
    }

    /**
     * A decision is an obligation (#2294): an open one is never purged, however old. An acked one goes with its ack, in
     * this one statement: the acks the retention has passed (below the floor, older than the window, as any row), then
     * the decisions they close, each by its primary key. The acks are found by idx_event_outbox_acks, so this statement
     * costs the acks that age out, never the open decisions. An ack is newer than its decision, so the pair has passed
     * both.
     * One of the two still to be read keeps both: a decision left without its ack would open again.
     * An ack whose decision is gone goes alone. Only a key the inbox writes, {@code ack:<id>}, is read as an id: another
     * cannot fail the purge. An id is any positive bigint, up to 19 digits, written as the inbox writes it and matches it:
     * no leading zero. A padded, longer or larger key reads as no id, and its ack goes alone. PostgreSQL does not promise to cut an AND short, so nested CASEs keep the order: the shape, then
     * the bound, then the cast. Answers the rows deleted, acks and decisions together.
     */
    static final String DELETE_ACKED = """
        WITH acks AS (
            DELETE FROM core.event_outbox a
            WHERE a.event_type = '{ackType}'
              AND (a.xact_id, a.id) <= (:floorXact, :floor) AND a.created_at < NOW() - make_interval(days => :days)
              AND {purgeable} AND {notHeld}
              AND NOT EXISTS (SELECT 1 FROM core.event_held h WHERE '{ackKey}' || h.event_id = a.dedup_key AND h.tenant_id = a.tenant_id)
            RETURNING a.tenant_id,
                      CASE WHEN a.dedup_key ~ '^{ackKey}[1-9][0-9]{0,18}$'
                           THEN CASE WHEN substr(a.dedup_key, length('{ackKey}') + 1)::numeric <= 9223372036854775807
                                     THEN substr(a.dedup_key, length('{ackKey}') + 1)::bigint END END AS decision_id
        ), decisions AS (
            DELETE FROM core.event_outbox d USING acks
            WHERE d.id = acks.decision_id AND d.tenant_id = acks.tenant_id AND d.event_type LIKE '{decision}%'
            RETURNING 1
        )
        SELECT (SELECT count(*) FROM acks) + (SELECT count(*) FROM decisions)
        """.replace("{ackType}", DecisionOutbox.ACK_TYPE).replace("{ackKey}", DecisionOutbox.ACK_KEY)
        .replace("{decision}", DecisionOutbox.DECISION_PREFIX)
        .replace("{purgeable}", PausedTenants.purgeable("a.tenant_id", ":days")).replace("{notHeld}", notHeld("a.id", "a.tenant_id"));

    /**
     * Every other row the retention has passed: no decision (an open one stays, an acked one went with its ack), no ack.
     * It walks the whole aged range, so it still reads the open decisions in that range, without a probe each, only to
     * leave them: unlike {@link #DELETE_ACKED}, its cost grows with the open decisions that have aged.
     */
    static final String DELETE_AGED = """
        DELETE FROM core.event_outbox o
        WHERE (xact_id, id) <= (:floorXact, :floor) AND created_at < NOW() - make_interval(days => :days)
          AND event_type NOT LIKE '{decision}%' AND event_type <> '{ackType}' AND {purgeable} AND {notHeld}
        """.replace("{ackType}", DecisionOutbox.ACK_TYPE).replace("{decision}", DecisionOutbox.DECISION_PREFIX)
        .replace("{purgeable}", PausedTenants.purgeable("o.tenant_id", ":days")).replace("{notHeld}", notHeld("o.id", "o.tenant_id"));

    @Inject EntityManager em;

    @ConfigProperty(name = "lumnik.events.retention-days", defaultValue = "30")
    int retentionDays;

    /**
     * How many events come after a cursor, counted no further than {@code atMost}. Counted, never two ids subtracted: the
     * ids jump after a restore (#2845), and one unread event would read as millions.
     */
    long unread(long xact, long id, long atMost) {
        return ((Number) em.createNativeQuery("SELECT count(*) FROM (SELECT 1 FROM core.event_outbox "
                + "WHERE (xact_id, id) > (:xact, :id) LIMIT :atMost) q")
            .setParameter("xact", xact).setParameter("id", id).setParameter("atMost", atMost).getSingleResult()).longValue();
    }

    @Scheduled(cron = "0 30 4 * * ?", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        TenantContext.runAsSystem(this::purge);
    }

    @Transactional
    public void purge() {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        // The slowest cursor in the order consumers read (xact_id, id) — V85, #1570. MIN(last_event_id)
        // alone could stand past a row the slowest consumer has not read yet: a lower id from a later
        // transaction, read after the higher ids of an earlier one.
        @SuppressWarnings("unchecked")
        List<Object[]> slowest = em.createNativeQuery(
            "SELECT last_xact_id, last_event_id FROM core.event_consumer ORDER BY last_xact_id, last_event_id LIMIT 1")
            .getResultList();
        // No row: no consumer registered. (0, 0) is valid: a consumer exists but hasn't consumed yet.
        if (slowest.isEmpty()) return;
        long floorXact = ((Number) slowest.get(0)[0]).longValue();
        Number floor = (Number) slowest.get(0)[1];

        if (unread(floorXact, floor.longValue(), STALE_CURSOR_LAG_WARN + 1) > STALE_CURSOR_LAG_WARN) {
            LOG.warnf("EventRetentionPurger: more than %d events come after the slowest cursor, at event %d — "
                      + "retention is pinned to the slowest consumer cursor. Only if that consumer "
                      + "has been decommissioned (not merely lagging — e.g. a node that is down), "
                      + "drop its abandoned cursor to let retention advance: "
                      + "DELETE FROM core.event_consumer WHERE consumer_name = '<decommissioned>'. "
                      + "Deleting a live consumer's cursor makes it permanently miss every event "
                      + "purged below the new floor.",
                      STALE_CURSOR_LAG_WARN, floor.longValue());
        }

        int purged = ((Number) em.createNativeQuery(DELETE_ACKED)
            .setParameter("floorXact", floorXact)
            .setParameter("floor", floor.longValue())
            .setParameter("days", retentionDays)
            .getSingleResult()).intValue()
            + em.createNativeQuery(DELETE_AGED)
            .setParameter("floorXact", floorXact)
            .setParameter("floor", floor.longValue())
            .setParameter("days", retentionDays)
            .executeUpdate();
        // A letter goes with the retention, replayed or not (#1837): an open one has had that long to be looked at, and a
        // consumer without a replay (e-mail) closes none, so its letters would otherwise stay for ever. Two statements,
        // one per partial index.
        int closed = em.createNativeQuery(
            "DELETE FROM core.event_dead_letter WHERE replayed_at < NOW() - make_interval(days => :days)")
            .setParameter("days", retentionDays)
            .executeUpdate()
            + em.createNativeQuery(
            "DELETE FROM core.event_dead_letter WHERE replayed_at IS NULL AND failed_at < NOW() - make_interval(days => :days) "
                + "AND " + PausedTenants.purgeable("tenant_id", ":days"))
            .setParameter("days", retentionDays)
            .executeUpdate();
        if (closed > 0) LOG.infof("EventRetentionPurger: purged %d dead letter(s)", closed);
        // A mail's delivery carries its rendered body (#1848): kept for the same window, once resolved — sent, or given up.
        int sent = em.createNativeQuery("""
            DELETE FROM core.notification_delivery
            WHERE (succeeded OR attempts >= 3) AND created_at < NOW() - make_interval(days => :days)
              AND (claimed_until IS NULL OR claimed_until < NOW()) AND\s""" + PausedTenants.purgeable("tenant_id", ":days"))
            .setParameter("days", retentionDays)
            .executeUpdate();
        if (sent > 0) LOG.infof("EventRetentionPurger: purged %d e-mail delivery row(s)", sent);
        if (purged > 0) LOG.infof("EventRetentionPurger: purged %d event(s) (floor=%d, retention=%dd)",
                                  purged, floor.longValue(), retentionDays);
    }
}
