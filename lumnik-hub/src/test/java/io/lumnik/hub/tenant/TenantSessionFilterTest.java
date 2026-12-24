package io.lumnik.hub.tenant;

import io.lumnik.common.tenant.Caller;
import io.lumnik.common.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.hibernate.Filter;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Hibernate {@code tenantFilter} is enabled for the tenant of the caller the request carries (#2572). */
class TenantSessionFilterTest {

  private final Session session = mock(Session.class);
  private final Filter hibernateFilter = mock(Filter.class);

  private TenantSessionFilter filter() {
    TenantSessionFilter f = new TenantSessionFilter();
    f.em = mock(EntityManager.class);
    when(f.em.unwrap(Session.class)).thenReturn(session);
    when(session.enableFilter("tenantFilter")).thenReturn(hibernateFilter);
    return f;
  }

  private static ContainerRequestContext carrying(Caller caller) {
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);
    when(ctx.getProperty(Caller.PROPERTY)).thenReturn(caller);
    return ctx;
  }

  @Test
  void the_filter_is_enabled_for_the_claimed_callers_tenant() {
    filter().filter(carrying(new Caller(7L, 42L, Set.of("lm_user"))));

    verify(hibernateFilter).setParameter("tenantId", 7L);
  }

  @Test
  void a_scim_caller_enables_it_for_its_tenant() {
    filter().filter(carrying(new Caller(5L, null, Set.of(), "scim")));   // one tenant (#2572): SCIM's too

    verify(hibernateFilter).setParameter("tenantId", 5L);
  }

  @Test
  void a_caller_with_no_tenant_enables_nothing() {
    filter().filter(carrying(new Caller(null, null, Set.of("lm_admin"))));   // dev-bypass with no header

    verify(session, never()).enableFilter(anyString());
  }

  @Test
  void system_mode_enables_nothing() {
    TenantContext.runAsSystem(() -> filter().filter(carrying(new Caller(7L, 42L, Set.of()))));

    verify(session, never()).enableFilter(anyString());
  }
}
