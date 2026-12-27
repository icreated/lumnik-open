package io.lumnik.hub.webhook;

import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.Query;
import java.util.List;

@ApplicationScoped
public class WebhookEndpointRepository implements PanacheRepository<WebhookEndpoint> {
    /** Every live, enabled endpoint of one tenant — the consumer matches event types against them. */
    public List<WebhookEndpoint> findEnabled(Long tenantId) {
        return list("tenantId = ?1 AND enabled = true AND archivedAt IS NULL AND deletedAt IS NULL",
                    tenantId);
    }

    /**
     * {@link #findLiveById}'s tenant-scoped twin, for the doors that take the id from the request:
     * live AND ours, in one predicate. A bare {@code findById} cannot carry the tenant — Hibernate
     * never filters by-id lookups, and RLS is the only thing behind it — so the doors that update,
     * delete, replay through or test an endpoint by a path id resolve it through a predicate here
     * or through {@code Require.owned}, never through {@code findById}.
     */
    public WebhookEndpoint findLiveForTenant(Long id, Long tenantId) {
        return find("id = ?1 AND tenantId = ?2 AND archivedAt IS NULL AND deletedAt IS NULL",
                    id, tenantId).firstResult();
    }

    /** Whether this tenant has an endpoint by this id — 0 or 1, without hydrating the row. */
    public long countForTenant(Long id, Long tenantId) {
        return count("id = ?1 AND tenantId = ?2", id, tenantId);
    }

    /**
     * The live endpoint holding this name for a tenant, or null — the create and rename door's
     * pre-check.
     *
     * <p>The predicate is {@code deletedAt IS NULL} and NOT the {@code archivedAt IS NULL} the
     * readers above add, because this one does not answer "can it be used"; it answers "is the name
     * taken", and that question belongs to uq_webhook_endpoint_name (V46), whose predicate is
     * exactly this. The two must agree or the door refuses a set the index does not, and vice
     * versa. (No door archives a WebhookEndpoint today; V46 records why the predicate must not grow
     * to archived_at if one ever does.)
     */
    public WebhookEndpoint findLiveByName(Long tenantId, String name) {
        return find("tenantId = ?1 AND name = ?2 AND deletedAt IS NULL", tenantId, name).firstResult();
    }

    /** Every live endpoint of one tenant, newest rule first — the list door's whole query. */
    public List<WebhookEndpoint> listLiveForTenant(Long tenantId) {
        return list("tenantId = ?1 AND archivedAt IS NULL AND deletedAt IS NULL ORDER BY name",
                    tenantId);
    }

    /**
     * The retry path's counterpart to {@link #findEnabled}: the same liveness rule, by id.
     *
     * <p>A plain {@code findById} filters nothing, and {@code softDelete()} stamps only
     * {@code deletedAt} — {@code enabled} stays true, so {@link WebhookEndpoint#matches} still
     * passed and a delivery already in flight kept being retried to an integration the customer
     * had deleted. Deletion has to stop the retries too, not just the first attempt.
     */
    public WebhookEndpoint findLiveById(Long id) {
        return find("id = ?1 AND archivedAt IS NULL AND deletedAt IS NULL", id).firstResult();
    }

    /**
     * A delivery timed out: the third in a row rests the target one minute, and each one after a rest twice as long as
     * that rest, ten at most (#2742). The seconds it rests, null when it does not. SQL, not the entity: an integrator
     * editing the integration meanwhile must not collide with it.
     */
    Integer timedOut(long id) {
        return silent(id, 0);
    }

    /**
     * It could not be reached: no name, no connection. Nothing of a target that answers otherwise; one that was resting
     * still does not answer, and rests again.
     */
    Integer notReached(long id) {
        return silent(id, WebhookDeliveryRepository.TIMEOUTS_BEFORE_REST);
    }

    private Integer silent(long id, int after) {
        List<?> rest = getEntityManager().createNativeQuery("UPDATE core.webhook_endpoint SET "
                + "timeouts_in_a_row = timeouts_in_a_row + 1, "
                + "rest_seconds = " + NEXT_REST + ", "
                + "resting_until = CASE WHEN " + NEXT_REST + " > 0 THEN now() + (" + NEXT_REST + ") * INTERVAL '1 second' END "
                + "WHERE id = :id AND timeouts_in_a_row >= :after RETURNING rest_seconds")
            .setParameter("id", id).setParameter("after", after).getResultList();
        int seconds = rest.isEmpty() ? 0 : ((Number) rest.getFirst()).intValue();
        return seconds == 0 ? null : seconds;
    }

    /**
     * Keeps the target for one POST a person asked, for {@code seconds} at most: its queue is claimed no further, on any
     * instance. What to {@link #letGo} it with, null while another person has it.
     */
    String keep(long id, int seconds) {
        return kept(id, seconds, "asked_until IS NULL OR asked_until < now()", null);
    }

    /** {@link #keep} for {@code seconds} more, by who has it; null when the time ran out and another took it. */
    String keepOn(long id, int seconds, String kept) {
        return kept(id, seconds, "CAST(asked_until AS text) = :kept", kept);
    }

    private String kept(long id, int seconds, String condition, String kept) {
        Query keep = getEntityManager().createNativeQuery("UPDATE core.webhook_endpoint SET asked_until = clock_timestamp() + (:seconds * INTERVAL '1 second') "
                + "WHERE id = :id AND (" + condition + ") RETURNING CAST(asked_until AS text)")
            .setParameter("seconds", seconds).setParameter("id", id);
        if (kept != null) keep.setParameter("kept", kept);
        List<?> until = keep.getResultList();
        return until.isEmpty() ? null : (String) until.getFirst();
    }

    /**
     * Whether it was still kept with {@code kept}, its time not run out: past it the queue may have gone on, though nobody
     * took it since. Judged once the row is held, a claim it waited for being over.
     */
    boolean letGo(long id, String kept) {
        List<?> inTime = getEntityManager().createNativeQuery("UPDATE core.webhook_endpoint SET asked_until = NULL "
                + "WHERE id = :id AND CAST(asked_until AS text) = :kept RETURNING old.asked_until > clock_timestamp()")
            .setParameter("id", id).setParameter("kept", kept).getResultList();
        return !inTime.isEmpty() && (Boolean) inTime.getFirst();
    }

    private static final String NEXT_REST = "CASE WHEN timeouts_in_a_row + 1 < " + WebhookDeliveryRepository.TIMEOUTS_BEFORE_REST
        + " THEN 0 WHEN rest_seconds = 0 THEN 60 ELSE LEAST(rest_seconds * 2, 600) END";

    /** The target answered, whatever it said, or is another one now: nothing held against it. Whether there was something. */
    boolean answered(long id) {
        return getEntityManager().createNativeQuery("UPDATE core.webhook_endpoint SET timeouts_in_a_row = 0, rest_seconds = 0, "
                + "resting_until = NULL WHERE id = :id AND timeouts_in_a_row > 0")
            .setParameter("id", id).executeUpdate() > 0;
    }
}
