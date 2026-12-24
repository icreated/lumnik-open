package io.lumnik.common.tenant;

import java.util.concurrent.Callable;

public final class TenantContext {

    /**
     * Bound for the span of a system call, and only then (#2572): the binding ends with its scope, an exception
     * included, so nothing is cleared and nothing outlives the call on a pooled thread.
     */
    private static final ScopedValue<Boolean> SYSTEM_MODE = ScopedValue.newInstance();

    private TenantContext() {}

    public static boolean isSystemMode() {
        return SYSTEM_MODE.isBound();
    }

    public static void runAsSystem(Runnable work) {
        if (isSystemMode()) {
            work.run();
            return;
        }
        ScopedValue.where(SYSTEM_MODE, Boolean.TRUE).run(work);
    }

    public static <T> T callAsSystem(Callable<T> callable) {
        try {
            return isSystemMode() ? callable.call() : ScopedValue.where(SYSTEM_MODE, Boolean.TRUE).call(callable::call);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** {@link #callAs}, for work that returns nothing. */
    public static void runAs(Long tenantId, Runnable work) {
        callAs(tenantId, () -> {
            work.run();
            return null;
        });
    }

    /** Runs {@code callable} with the tenant bound to {@code tenantId} ({@code null}: none), then the outer one is back. */
    public static <T> T callAs(Long tenantId, Callable<T> callable) {
        try {
            return ScopedValue.where(CurrentTenantHolder.TENANT, tenantId).call(callable::call);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
