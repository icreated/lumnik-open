package io.lumnik.hub.webhook;

import io.lumnik.hub.tenant.PausedTenants;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import io.quarkus.panache.common.Sort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.Query;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@ApplicationScoped
public class WebhookDeliveryRepository implements PanacheRepository<WebhookDelivery> {


    /**
     * The predicate of the three admin reads: a first delivery is recorded as a pending row
     * ({@code attempts = 0}) before it is POSTed (#944), and a row never attempted is not an output yet.
     */
    private static final String WAS_ATTEMPTED = "attempts > 0";

    /** The delivery-ordering column every query here sorts on. */
    private static final String ATTEMPTED_AT = "attemptedAt";

    public List<WebhookDelivery> recentForEndpoint(Long endpointId, int limit) {
        return find("endpointId = ?1 AND " + WAS_ATTEMPTED, Sort.descending(ATTEMPTED_AT), endpointId)
            .page(0, Math.min(Math.max(limit, 1), 500)).list();
    }

    public List<WebhookDelivery> recentFailedForEndpoint(Long endpointId, int limit) {
        // Key off succeeded (authoritative since V24): deliver() treats anything outside 2xx
        // as failed, so a 3xx — status < 400 — is still a failure and must appear here.
        return find("endpointId = ?1 AND succeeded = false AND " + WAS_ATTEMPTED,
            Sort.descending(ATTEMPTED_AT), endpointId)
            .page(0, Math.min(Math.max(limit, 1), 500)).list();
    }

    /**
     * One delivery of one tenant by id, or {@code null} — the tenant IN THE QUERY.
     * {@code WebhookDelivery} maps {@code tenantId} itself rather than through {@code TenantedEntity}
     * (it has no audit/org columns — it is a ledger row), so it carries the predicate here rather
     * than inheriting it or going through {@code Require.owned}. Replaces
     * fetch-then-{@code Objects.equals(getTenantId())} at the two replay doors, so another tenant's
     * delivery is never materialised to be refused.
     */
    public WebhookDelivery findForTenant(Long id, Long tenantId) {
        return find("id = ?1 AND tenantId = ?2", id, tenantId).firstResult();
    }

    /** Every integration's deliveries for one tenant, FAILURES FIRST then newest — the order is
     *  the server's promise to the :outputs screen, which renders it and never re-derives it. */
    public List<WebhookDelivery> recentForTenant(long tenantId, int limit) {
        return find("tenantId = ?1 AND " + WAS_ATTEMPTED,
                Sort.ascending("succeeded").and(ATTEMPTED_AT, Sort.Direction.Descending), tenantId)
            .page(0, Math.min(Math.max(limit, 1), 500)).list();
    }

    /** A delivery is sent at most this many times. */
    static final int MOST_ATTEMPTS = 3;
    /** Timeouts in a row after which a target rests. */
    static final int TIMEOUTS_BEFORE_REST = 3;

    /** An integration to send to, and its tenant. */
    public record Target(long tenant, long endpoint) {}

    private static final String UNSENT = "succeeded = FALSE AND attempts < " + MOST_ATTEMPTS;
    private static final String FREE = "(claimed_until IS NULL OR claimed_until < now())";

    /**
     * How many days a delivery is kept, sent or waiting ({@link WebhookDeliveryRetentionPurger}); 0 or less, for ever. The
     * purge passes once a night: what is past its age is not sent before it.
     */
    @ConfigProperty(name = "lumnik.webhooks.delivery-retention-days", defaultValue = "90")
    int keptDays;

    /** A century: past it, for ever is what is meant, and PostgreSQL has no date that far back. */
    private static final int MOST_DAYS = 36_500;

    int keptDays() {   // a method: a field read on the injected proxy is the proxy's own, 0
        return keptDays > MOST_DAYS ? 0 : keptDays;
    }

    /** Its age for the retention: the time its tenant was paused does not count (#2869). */
    private static final String AGED_FROM = PausedTenants.since("attempted_at", "tenant_id");
    private static final String KEPT = "(:kept <= 0 OR " + AGED_FROM + " >= now() - (:kept * INTERVAL '1 day'))";

    /** What waits for an integration: how many deliveries, since when the oldest, and when that one is dropped, null for never. */
    record Queue(long waiting, OffsetDateTime since, OffsetDateTime droppedAt) {
        static final Queue EMPTY = new Queue(0, null, null);
    }

    /** The queues of {@code endpoints}, those that have one. */
    Map<Long, Queue> queues(Collection<Long> endpoints) {
        if (endpoints.isEmpty()) return Map.of();
        Map<Long, Queue> queues = new HashMap<>();
        for (Object row : getEntityManager().createNativeQuery("SELECT endpoint_id, count(*), min(attempted_at), min(" + AGED_FROM
                + ") FROM core.webhook_delivery WHERE endpoint_id IN (:endpoints) AND " + UNSENT + " AND " + KEPT + " GROUP BY endpoint_id", Object[].class)
                .setParameter("endpoints", endpoints).setParameter("kept", keptDays()).getResultList()) {
            Object[] r = (Object[]) row;
            queues.put(((Number) r[0]).longValue(),
                new Queue(((Number) r[1]).longValue(), ((Instant) r[2]).atOffset(ZoneOffset.UTC),
                    keptDays() <= 0 ? null : ((Instant) r[3]).atOffset(ZoneOffset.UTC).plusDays(keptDays())));
        }
        return queues;
    }

    /** Every target with a delivery to send, first or again, resting ones included: their lane judges. None of a paused tenant (#2869). */
    List<Target> waiting() {
        // one step of the index for each target, not each of the thousands of rows one may have waiting
        String first = "SELECT tenant_id, endpoint_id FROM core.webhook_delivery WHERE " + UNSENT;
        List<?> rows = getEntityManager().createNativeQuery("WITH RECURSIVE target AS ((" + first + " ORDER BY endpoint_id, id LIMIT 1) "
            + "UNION ALL SELECT later.* FROM target, LATERAL (" + first + " AND endpoint_id > target.endpoint_id "
            + "ORDER BY endpoint_id, id LIMIT 1) later) SELECT tenant_id, endpoint_id FROM target WHERE "
            + PausedTenants.active("tenant_id")).getResultList();
        return rows.stream().map(Object[].class::cast)
            .map(r -> new Target(((Number) r[0]).longValue(), ((Number) r[1]).longValue())).toList();
    }

    /** @param probe its target rested, and this delivery alone tries it */
    record Claimed(WebhookDelivery delivery, boolean probe) {
        /** None yet: a person's test or replay has the target, for a moment. */
        static final Claimed A_PERSON_FIRST = new Claimed(null, false);
    }

    private static final String IN_FLIGHT = "SELECT 1 FROM core.webhook_delivery other WHERE other.endpoint_id = :endpoint "
        + "AND other.succeeded = FALSE AND other.attempts < " + MOST_ATTEMPTS + " AND other.claimed_until IS NOT NULL AND other.claimed_until >= now()";

    /** Whether a delivery of the target's queue is being sent, by any instance. */
    boolean inFlight(long endpointId) {
        return !getEntityManager().createNativeQuery(IN_FLIGHT + " LIMIT 1").setParameter("endpoint", endpointId).getResultList().isEmpty();
    }

    /**
     * Claims the target's next delivery for {@code leaseSeconds}, by id above {@code afterId}: one never sent, or with
     * {@code retries} a failed one too. Null when there is none, when the target rests, or while another of its
     * deliveries is claimed: one at a time, on every instance. Of a target whose rest is over, the oldest whatever it is.
     * An integration switched off keeps what waits: sent when it is switched on again, unless past its age by then. So does
     * a paused tenant (#2869), asked here too: a lane at work when the pause comes ends with the delivery it is sending.
     *
     * <p>The endpoint's row is locked first, so two claims for one target take turns, and the second statement sees what
     * the first claim wrote. {@code NO KEY}: an event being recorded for the target does not wait for it. An EXPIRED claim
     * is claimed again: a hub that dies mid-delivery must not strand its row.
     */
    Claimed claimNext(long endpointId, long afterId, boolean retries, int leaseSeconds) {
        List<?> target = getEntityManager().createNativeQuery("SELECT timeouts_in_a_row >= " + TIMEOUTS_BEFORE_REST
                + ", COALESCE(resting_until > now(), FALSE) OR (NOT enabled AND deleted_at IS NULL) OR NOT "
                + PausedTenants.active("tenant_id") + ", COALESCE(asked_until > now(), FALSE) FROM core.webhook_endpoint WHERE id = :endpoint FOR NO KEY UPDATE")
            .setParameter("endpoint", endpointId).getResultList();
        boolean probe = false;
        if (!target.isEmpty()) {   // gone: its deliveries are given up by the caller
            Object[] state = (Object[]) target.getFirst();
            if ((Boolean) state[1]) return null;
            if ((Boolean) state[2]) return Claimed.A_PERSON_FIRST;
            probe = (Boolean) state[0];
        }
        Query next = getEntityManager().createNativeQuery("UPDATE core.webhook_delivery "
                + "SET claimed_until = now() + (:lease * INTERVAL '1 second') WHERE id = ("
                + "SELECT id FROM core.webhook_delivery WHERE endpoint_id = :endpoint AND " + UNSENT + " AND " + FREE + " AND " + KEPT
                + (probe ? "" : " AND id > :after" + (retries ? "" : " AND attempts = 0"))
                + " AND NOT EXISTS (" + IN_FLIGHT + ") "
                + "ORDER BY id LIMIT 1) RETURNING id")
            .setParameter("lease", leaseSeconds)
            .setParameter("kept", keptDays())
            .setParameter("endpoint", endpointId);
        if (!probe) next.setParameter("after", afterId);
        List<?> claimed = next.getResultList();
        return claimed.isEmpty() ? null : new Claimed(findById(((Number) claimed.getFirst()).longValue()), probe);
    }
}
