package io.lumnik.identity;

import io.lumnik.common.domain.TenantedEntity;
import io.lumnik.common.tenant.CurrentTenantHolder;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import org.jboss.logging.Logger;

/**
 * The path guard shared by every identity resource: resolve by id, or 404 — and for a tenanted
 * aggregate, a foreign tenant is indistinguishable from absence (same message, same status), so a
 * caller can never probe another tenant's id space.
 */
public final class Require {

    private static final Logger LOG = Logger.getLogger(Require.class);

    private Require() {}

    /** The row must exist. */
    public static <T> T found(PanacheRepository<T> repo, Long id, String label) {
        return repo.findByIdOptional(id).orElseThrow(() -> notFound(label, id));
    }

    /**
     * The row must exist AND belong to {@code tenantId}; a mismatch 404s exactly like absence.
     *
     * <p>The tenant is IN THE QUERY, not a check after the fetch. Fetch-then-check —
     * {@code findByIdOptional(id)} then {@code getTenantId().equals(tenantId)} — resolves another
     * tenant's row into the JVM before refusing it: an existence oracle, and the timing of the
     * refusal differs from a true absence. This asks the database the whole question at once, so a
     * foreign row is never materialised and the two cases are indistinguishable from outside. It is
     * also the layer that does not depend on RLS: Hibernate's tenantFilter never applies to a
     * by-id lookup and is off inside a transaction, so on the admin/owner-superuser harness this
     * predicate is the ONLY thing that answers 404 rather than 200.
     */
    public static <T extends TenantedEntity> T owned(PanacheRepository<T> repo, Long id,
                                                     Long tenantId, String label) {
        return repo.find("id = ?1 AND tenantId = ?2", id, tenantId)
                   .firstResultOptional()
                   .orElseThrow(() -> notFound(label, id));
    }

    /**
     * The tenant NAMED IN THE URL must be the caller's own.
     *
     * <p>{@code /api/tenants/{tenantId}/…} carries a tenant in the path, and nothing compared it to
     * the one in the token. Nothing leaked — RLS scopes every tenanted table to
     * {@code app.current_tenant} — but the path parameter was not a filter, it was a fiction:
     * {@code UserResource.listAll} checks only that the tenant EXISTS and then runs a query with no
     * tenant predicate, so an admin of tenant 2 asking for tenant 1's users received their OWN,
     * with a 200, under someone else's URL. A write got further still and failed as a database
     * error, because the RLS policy's WITH CHECK — not the application — was what said no.
     *
     * <p>Called BEFORE any lookup, so an unknown tenant and one the caller does not own answer
     * alike; otherwise the surface doubles as a directory of which tenants exist. A resource whose
     * URL names the tenant does not call it itself: it carries {@link TenantInPath}, whose filter
     * calls it ahead of every door. A door that takes the tenant from its query or body (the hub's
     * hook doors) still calls it, since no filter reads a body.
     *
     * <p><b>No caller tenant passes:</b> {@code TenantContextFilter.bindTenant} aborts with 401
     * when a token carries no {@code tenant_id}, so a request WITH a token always has one here.
     * Null is a caller without one: a background or in-process caller, the identity module's own
     * HTTP tests (which mint no token), and a request reaching a hub with no JWT bean at all —
     * {@code TenantContextFilter.fromJwt} then returns without binding a tenant. In each, RLS
     * remains the confinement. Whether that last case should be refused here is an open question
     * (the hub's {@code IntegrationResource} and {@code ScimTokenResource} refuse a null caller).
     */
    public static void callerOwnsTenant(Long urlTenantId) {
        Long caller = CurrentTenantHolder.get();
        if (caller == null) return;
        if (!caller.equals(urlTenantId)) {
            LOG.warnf("Access denied: tenant not granted, tenant=%d, asked=%d", caller, urlTenantId);
            throw new ForbiddenException("tenant not granted");
        }
    }

    private static NotFoundException notFound(String label, Long id) {
        return new NotFoundException(label + " not found: " + id);
    }
}
