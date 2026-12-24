package io.lumnik.common.tenant;

/**
 * The tenant: what the pool interceptor sets {@code app.current_tenant} from at connection acquire, and what
 * Hibernate's {@code tenantFilter}, the audit and the hooks read (one tenant, #2572). A {@code ScopedValue}, bound for
 * the span of a call by {@link TenantContext#callAs}, a {@link Caller} or the hub's {@code TenantScope}, and by nothing
 * else: there is no setter, and nothing outlives the call on a pooled thread.
 */
public final class CurrentTenantHolder {

    /** Bound only by the binding helpers ({@code CallerInventoryTest} holds where a context is bound). */
    public static final ScopedValue<Long> TENANT = ScopedValue.newInstance();

    private CurrentTenantHolder() {}

    /** The tenant, {@code null} when none is bound. */
    public static Long get() {
        return TENANT.isBound() ? TENANT.get() : null;
    }
}
