package io.lumnik.common.tenant;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TenantContextTest {

    @Test
    void runAsSystem_setsAndClearsFlag() {
        assertFalse(TenantContext.isSystemMode(), "default state must be non-system");

        TenantContext.runAsSystem(() -> {
            assertTrue(TenantContext.isSystemMode(), "flag must be true inside runAsSystem");
        });

        assertFalse(TenantContext.isSystemMode(), "flag must be cleared after runAsSystem");
    }

    @Test
    void runAsSystem_clearsFlagEvenOnException() {
        try {
            TenantContext.runAsSystem(() -> { throw new RuntimeException("boom"); });
        } catch (RuntimeException _) {
            // expected
        }
        assertFalse(TenantContext.isSystemMode(), "flag must be cleared after exception");
    }

    @Test
    void runAsSystem_nestedCallsRestorePreviousState() {
        TenantContext.runAsSystem(() -> {
            assertTrue(TenantContext.isSystemMode());
            TenantContext.runAsSystem(() -> {
                assertTrue(TenantContext.isSystemMode());
            });
            assertTrue(TenantContext.isSystemMode(), "outer scope still in system mode");
        });
        assertFalse(TenantContext.isSystemMode());
    }

    @Test
    void callAsSystem_returnsTheValueAndWrapsACheckedException() {
        assertEquals("ok", TenantContext.callAsSystem(() -> TenantContext.isSystemMode() ? "ok" : "not system"));

        Exception checked = new Exception("checked");
        RuntimeException thrown = assertThrows(RuntimeException.class,
            () -> TenantContext.callAsSystem(() -> { throw checked; }));
        assertSame(checked, thrown.getCause());
        assertFalse(TenantContext.isSystemMode(), "flag must be cleared after a checked exception");
    }

    @Test
    void runAsSystem_isNotInheritedByAThreadStartedInside() throws InterruptedException {
        AtomicBoolean seen = new AtomicBoolean(true);
        TenantContext.runAsSystem(() -> {
            Thread child = Thread.ofVirtual().start(() -> seen.set(TenantContext.isSystemMode()));
            try {
                child.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertFalse(seen.get(), "a thread started inside runs outside system mode, as with the ThreadLocal before");
    }

    @Test
    void runAs_bindsTheTenantThenPutsBackWhatWasThere() {
        TenantContext.runAs(7L, () -> assertEquals(7L, CurrentTenantHolder.get()));
        assertNull(CurrentTenantHolder.get(), "no tenant before, none after");

        TenantContext.runAs(3L, () -> {
            TenantContext.runAs(7L, () -> assertEquals(7L, CurrentTenantHolder.get()));
            assertEquals(3L, CurrentTenantHolder.get(), "the outer tenant is back");
        });
    }

    @Test
    void runAs_putsBackWhatWasThereEvenOnException() {
        TenantContext.runAs(3L, () -> {
            RuntimeException boom = new RuntimeException("boom");
            RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> TenantContext.runAs(7L, () -> { throw boom; }));
            assertSame(boom, thrown, "a runtime exception goes out as itself");
            assertEquals(3L, CurrentTenantHolder.get());
        });
    }

    @Test
    void callAs_null_binds_no_tenant_inside_an_outer_one() {
        TenantContext.runAs(3L, () -> {
            assertNull(TenantContext.callAs(null, CurrentTenantHolder::get), "null binds none, as clear() did");
            assertEquals(3L, CurrentTenantHolder.get());
        });
    }
}
