package io.lumnik.hub.scheduler;

import io.lumnik.common.tenant.CurrentTenantHolder;
import org.jboss.logging.MDC;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * Utility for scheduler jobs that need to run work per-tenant.
 *
 * Pattern:
 *   for (Long tenantId : activeTenantIds) {
 *       TenantScope.run(tenantId, () -> doWorkForTenant(tenantId));
 *   }
 *
 * Binds the tenant for the span of the work — the one tenant RLS (the GUC via TenantConnectionInterceptor), the
 * Hibernate filter, the audit and the hooks read ({@link CurrentTenantHolder}, #2572) — and names it in the log
 * context. When the work returns, the outer binding is back, and so is the log context as it was.
 */
public final class TenantScope {

    private static final String MDC_TENANT_ID = "tenantId";

    private TenantScope() {}

    public static void run(Long tenantId, Runnable work) {
        Object previous = MDC.get(MDC_TENANT_ID);
        try {
            MDC.put(MDC_TENANT_ID, tenantId);
            ScopedValue.where(CurrentTenantHolder.TENANT, tenantId).run(work);
        } finally {
            restoreMdc(previous);
        }
    }

    /** {@link #call} for work that throws nothing — the shape a read has. */
    public static <T> T get(Long tenantId, Supplier<T> work) {
        Object previous = MDC.get(MDC_TENANT_ID);
        try {
            MDC.put(MDC_TENANT_ID, tenantId);
            return ScopedValue.where(CurrentTenantHolder.TENANT, tenantId).call(work::get);
        } finally {
            restoreMdc(previous);
        }
    }

    public static <T> T call(Long tenantId, Callable<T> work) throws Exception {
        Object previous = MDC.get(MDC_TENANT_ID);
        try {
            MDC.put(MDC_TENANT_ID, tenantId);
            return ScopedValue.where(CurrentTenantHolder.TENANT, tenantId).call(work::call);
        } finally {
            restoreMdc(previous);
        }
    }

    /**
     * The MDC is JBoss logging's own, not a binding: put back by hand, to what it was. Not from the tenant bound
     * outside, which a caller with no log context (an outbox event) would have left on the thread.
     */
    private static void restoreMdc(Object previous) {
        if (previous != null) MDC.put(MDC_TENANT_ID, previous); else MDC.remove(MDC_TENANT_ID);
    }
}
