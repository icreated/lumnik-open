package io.lumnik.common.tenant;

import io.lumnik.common.security.CurrentRolesHolder;
import jakarta.ws.rs.container.ContainerRequestContext;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Who a request runs as, computed once by the filter that authenticates it and bound around each phase that reads it:
 * the filters after it ({@link #runFor}) and the door's own method ({@link CallerBound}). Each part is a
 * {@code ScopedValue} (#2572): bound for the span of the work, nothing set, nothing to clear.
 *
 * <p>One tenant (#2572): what the pool interceptor binds RLS to, and what Hibernate's {@code tenantFilter}, the audit
 * and the hooks read ({@link CurrentTenantHolder}).
 *
 * @param tenant the tenant, {@code null} when there is none
 * @param user   the user, {@code null} when there is none: a machine caller, or one not resolved yet
 * @param roles  the roles, never {@code null}
 * @param via    what a caller that is no user comes through ({@code scim}), written into the audit trail;
 *               {@code null} for a user
 */
public record Caller(Long tenant, Long user, Set<String> roles, String via) {

    /** The request property the authenticating filter puts the caller under. */
    public static final String PROPERTY = "io.lumnik.caller";

    /** The user, read by {@code TenantContextFilter.currentUser()}; here so that a binding from any module binds it. */
    public static final ScopedValue<Long> USER = ScopedValue.newInstance();

    /** What a machine caller comes through, read by {@code TenantContextFilter.currentVia()}. */
    public static final ScopedValue<String> VIA = ScopedValue.newInstance();

    public Caller {
        roles = Set.copyOf(roles);
    }

    /** A user's caller. */
    public Caller(Long tenant, Long user, Set<String> roles) {
        this(tenant, user, roles, null);
    }

    /** The caller a filter claimed for this request, if one did. */
    public static Optional<Caller> of(ContainerRequestContext ctx) {
        return ctx.getProperty(PROPERTY) instanceof Caller caller ? Optional.of(caller) : Optional.empty();
    }

    /**
     * Runs a filter's {@code work} as the caller the request carries, or as the thread stands when no filter claimed
     * it. A filter that reads the tenant, the user or the roles, even through a helper, runs its body through here.
     */
    public static void runFor(ContainerRequestContext ctx, Runnable work) {
        of(ctx).ifPresentOrElse(caller -> caller.run(work), work);
    }

    /** This caller with {@code user}. */
    public Caller withUser(Long user) {
        return new Caller(tenant, user, roles, via);
    }

    /** Runs {@code work} as this caller; the outer bindings are back when it returns, an exception included. */
    public <T> T call(Callable<T> work) throws Exception {
        return bindings().call(work::call);
    }

    /** {@link #call}, for work that returns nothing. */
    public void run(Runnable work) {
        bindings().run(work);
    }

    private ScopedValue.Carrier bindings() {
        return ScopedValue.where(CurrentTenantHolder.TENANT, tenant)
            .where(USER, user)
            .where(CurrentRolesHolder.ROLES, roles)
            .where(VIA, via);
    }
}
