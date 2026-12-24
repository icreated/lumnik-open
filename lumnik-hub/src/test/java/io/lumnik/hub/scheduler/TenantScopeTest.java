package io.lumnik.hub.scheduler;

import io.lumnik.common.tenant.CurrentTenantHolder;
import io.lumnik.common.tenant.TenantContext;
import org.jboss.logging.MDC;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The tenant for the span of the work, named in the log context; then both are as they were (#2572). */
class TenantScopeTest {

  @AfterEach
  void clear() {
    MDC.remove("tenantId");   // JBoss logging's own: a test that puts it removes it
  }

  @Test
  void the_tenant_is_bound_for_the_work_then_the_outer_one_is_back() {
    TenantContext.runAs(5L, () -> {
      TenantScope.run(9L, () -> assertThat(CurrentTenantHolder.get()).isEqualTo(9L));

      assertThat(CurrentTenantHolder.get()).isEqualTo(5L);
    });
  }

  /**
   * The log context comes back as it was, not from the tenant bound outside: an outbox event binds its tenant and puts
   * no log context, and a scope opened in it must not leave one on the scheduler's thread.
   */
  @Test
  void the_log_context_is_put_back_as_it_was_not_from_the_outer_tenant() {
    TenantContext.runAs(5L, () -> {
      TenantScope.run(9L, () -> assertThat(MDC.get("tenantId")).isEqualTo(9L));

      assertThat(MDC.get("tenantId")).as("none before, none after").isNull();
    });

    MDC.put("tenantId", 3L);
    TenantScope.run(9L, () -> assertThat(MDC.get("tenantId")).isEqualTo(9L));
    assertThat(MDC.get("tenantId")).isEqualTo(3L);
  }

  @Test
  void a_value_and_an_exception_go_out_as_they_are() {
    assertThat(TenantScope.get(9L, CurrentTenantHolder::get)).isEqualTo(9L);

    Exception checked = new Exception("checked");
    assertThatThrownBy(() -> TenantScope.call(9L, () -> {
      throw checked;
    })).isSameAs(checked);
    assertThat(CurrentTenantHolder.get()).isNull();
  }
}
