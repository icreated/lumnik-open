package io.lumnik.common.tenant;

import io.lumnik.common.security.CurrentRolesHolder;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CallerTest {

    /** What the bindings read now: the tenant, the user, the roles, what a machine caller comes through. */
    private static List<Object> holders() {
        return List.of(String.valueOf(CurrentTenantHolder.get()), bound(Caller.USER), CurrentRolesHolder.get(),
            bound(Caller.VIA));
    }

    private static String bound(ScopedValue<?> value) {
        return value.isBound() ? String.valueOf(value.get()) : "unbound";
    }

    @Test
    void nothing_is_bound_outside_a_caller() {
        assertThat(holders()).containsExactly("null", "unbound", Set.of(), "unbound");
    }

    @Test
    void a_caller_is_bound_for_the_span_of_the_work_then_the_outer_one_is_back() throws Exception {
        Caller outer = new Caller(3L, null, Set.of("lm_user"));

        List<List<Object>> seen = outer.call(() -> List.of(
            holders(),
            new Caller(7L, 42L, Set.of("lm_integrator")).call(CallerTest::holders),
            holders()));

        assertThat(seen.get(0)).containsExactly("3", "null", Set.of("lm_user"), "null");
        assertThat(seen.get(1)).containsExactly("7", "42", Set.of("lm_integrator"), "null");
        assertThat(seen.get(2)).as("the outer caller is back").isEqualTo(seen.get(0));
        assertThat(holders()).as("and nothing after").containsExactly("null", "unbound", Set.of(), "unbound");
    }

    @Test
    void a_scim_caller_binds_its_tenant_and_what_it_comes_through() {
        new Caller(3L, 42L, Set.of("lm_user")).run(() -> {
            new Caller(5L, null, Set.of(), "scim").run(() ->
                assertThat(holders()).containsExactly("5", "null", Set.of(), "scim"));

            assertThat(holders()).as("the outer caller is back").containsExactly("3", "42", Set.of("lm_user"), "null");
        });
    }

    @Test
    void the_outer_binding_is_back_even_when_the_work_throws() {
        IllegalStateException boom = new IllegalStateException("boom");

        TenantContext.runAs(3L, () -> {
            assertThatThrownBy(() -> new Caller(7L, 42L, Set.of()).run(() -> {
                throw boom;
            })).isSameAs(boom);

            assertThat(holders()).containsExactly("3", "unbound", Set.of(), "unbound");
        });
    }

    @Test
    void a_checked_exception_of_the_work_goes_out_as_itself() {
        Exception checked = new Exception("checked");

        assertThatThrownBy(() -> new Caller(7L, null, Set.of()).call(() -> {
            throw checked;
        })).isSameAs(checked);
    }

    @Test
    void a_filter_runs_as_the_caller_its_request_carries_or_as_the_thread_stands() {
        ContainerRequestContext claimed = mock(ContainerRequestContext.class);
        when(claimed.getProperty(Caller.PROPERTY)).thenReturn(new Caller(7L, 42L, Set.of()));
        ContainerRequestContext unclaimed = mock(ContainerRequestContext.class);
        AtomicReference<Long> seen = new AtomicReference<>();

        Caller.runFor(claimed, () -> seen.set(CurrentTenantHolder.get()));
        assertThat(seen.get()).isEqualTo(7L);

        TenantContext.runAs(3L, () -> Caller.runFor(unclaimed, () -> seen.set(CurrentTenantHolder.get())));
        assertThat(seen.get()).as("no caller claimed: the thread as it stands").isEqualTo(3L);
    }

    @Test
    void the_roles_are_a_copy_and_a_user_is_added_without_touching_the_rest() {
        Set<String> roles = new HashSet<>(Set.of("lm_user"));
        Caller caller = new Caller(7L, null, roles);
        roles.add("lm_superadmin");

        assertThat(caller.roles()).containsExactly("lm_user");
        assertThat(caller.withUser(42L)).isEqualTo(new Caller(7L, 42L, Set.of("lm_user")));
    }

    @Test
    void a_thread_started_inside_inherits_no_caller() throws Exception {
        AtomicReference<List<Object>> seen = new AtomicReference<>();

        new Caller(7L, 42L, Set.of("lm_user")).call(() -> {
            Thread child = Thread.ofVirtual().start(() -> seen.set(holders()));
            child.join();
            return null;
        });

        assertThat(seen.get()).as("as with the ThreadLocals before: a hand-off binds its own")
            .containsExactly("null", "unbound", Set.of(), "unbound");
    }
}
