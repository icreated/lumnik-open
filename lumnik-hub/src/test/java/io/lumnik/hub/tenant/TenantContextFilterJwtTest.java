package io.lumnik.hub.tenant;

import jakarta.enterprise.inject.Instance;
import jakarta.json.Json;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.jboss.logging.MDC;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import io.lumnik.hub.security.RefusalLog;
import io.lumnik.common.security.CurrentRolesHolder;
import io.lumnik.common.tenant.Caller;
import io.lumnik.common.tenant.CurrentTenantHolder;

/** Unit test of the filter's JWT routing: short-circuit on user_id, external resolution otherwise, 401 on gaps. */
class TenantContextFilterJwtTest {

  private final RequestCaller requestCaller = new RequestCaller();

  /** The user of the caller the filter claimed the request for; {@code null} when it claimed none. */
  private Long claimedUser() {
    return requestCaller.get().map(Caller::user).orElse(null);
  }

  private TenantContextFilter newFilter(JsonWebToken token, ExternalIdentityResolver resolver) {
    TenantContextFilter f = new TenantContextFilter();
    f.refusals = new RefusalLog();
    f.devBypass = false;
    f.requestCaller = requestCaller;
    f.subjectClaim = "sub";
    @SuppressWarnings("unchecked")
    Instance<JsonWebToken> inst = mock(Instance.class);
    when(inst.isUnsatisfied()).thenReturn(false);
    when(inst.get()).thenReturn(token);
    f.jwtInstance = inst;
    f.externalIdentities = instanceOf(resolver);
    // Default: the user row is unknown to the hub — the filter must pass it through (back-compat).
    // (Mockito's boolean default is false = not deactivated.)
    f.loginGuard = mock(UserLoginGuard.class);
    return f;
  }

  /** Wrap a resolver as the CDI Instance the filter injects; null = an edition that ships none. */
  private static Instance<ExternalIdentityResolver> instanceOf(ExternalIdentityResolver resolver) {
    @SuppressWarnings("unchecked")
    Instance<ExternalIdentityResolver> inst = mock(Instance.class);
    when(inst.isUnsatisfied()).thenReturn(resolver == null);
    if (resolver != null) when(inst.get()).thenReturn(resolver);
    return inst;
  }

  @AfterEach
  void clear() {
    // The unit tests invoke only the REQUEST filter (which puts the MDC), not the response filter
    // that removes it — so remove it here, or it follows the next test on this thread. The caller
    // itself is never left on the thread: there is nothing else to clear.
    MDC.clear();
  }

  @Test
  void user_id_present_short_circuits_no_resolver() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(99L);
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, resolver).filter(ctx);

    verifyNoInteractions(resolver);
    assertThat(claimedUser()).isEqualTo(99L);
    verify(ctx, never()).abortWith(any());
  }

  /** #2869: a paused tenant is refused before its user is resolved, so a first login creates no account in it. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void a_paused_tenant_is_denied_403_whoever_asks(boolean known) {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(known ? 99L : null);
    when(t.getGroups()).thenReturn(Set.of("lm_user"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);
    TenantContextFilter f = newFilter(t, resolver);
    f.pausedTenants = mock(PausedTenants.class);
    when(f.pausedTenants.isPaused(7L)).thenReturn(true);

    f.filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(403);
    assertThat(cap.getValue().getEntity()).isEqualTo(Map.of("error", "tenant is deactivated"));
    assertThat(claimedUser()).isNull();
    verifyNoInteractions(resolver);
  }

  @Test
  void user_id_of_deactivated_user_is_denied_403() {
    // The SCIM promise: archiving a user denies the very next request — even a still-valid
    // token carrying user_id (the claim the shipped realm emits) must not bypass the check.
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(99L);
    when(t.getGroups()).thenReturn(Set.of("lm_user"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    TenantContextFilter f = newFilter(t, mock(ExternalIdentityResolver.class));
    when(f.loginGuard.isDeactivated(99L)).thenReturn(true);

    f.filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(403);
    assertThat(cap.getValue().getEntity())
        .as("same refusal shape as the JIT path")
        .isEqualTo(Map.of("error", "user is deactivated"));
    assertThat(requestCaller.get()).as("no user context may survive a denied login").isEmpty();
    assertThat(TenantContextFilter.currentUser()).isNull();
  }

  @Test
  void user_id_of_active_user_passes() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(99L);
    when(t.getGroups()).thenReturn(Set.of("lm_user"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    TenantContextFilter f = newFilter(t, mock(ExternalIdentityResolver.class));
    when(f.loginGuard.isDeactivated(99L)).thenReturn(false);

    f.filter(ctx);

    verify(ctx, never()).abortWith(any());
    assertThat(claimedUser()).isEqualTo(99L);
  }

  /** What the bindings read when the user is resolved: the tenant, the user, the roles. */
  private static List<Object> holders() {
    return List.of(String.valueOf(CurrentTenantHolder.get()), String.valueOf(TenantContextFilter.currentUser()),
        CurrentRolesHolder.get());
  }

  /**
   * The deactivation guard runs as the claimed tenant and roles: under enforced RLS an archived user's row is visible
   * only to its tenant (UserDeactivationGuardRlsIT pins the guard; this pins that the filter binds the tenant for it).
   */
  @Test
  void the_deactivation_guard_runs_as_the_claimed_tenant_and_roles_then_nothing_stays() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(99L);
    when(t.getGroups()).thenReturn(Set.of("lm_user"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);
    TenantContextFilter f = newFilter(t, mock(ExternalIdentityResolver.class));
    AtomicReference<List<Object>> seen = new AtomicReference<>();
    when(f.loginGuard.isDeactivated(99L)).thenAnswer(call -> {
      seen.set(holders());
      return false;
    });

    f.filter(ctx);

    assertThat(seen.get()).containsExactly("7", "null", Set.of("lm_user"));
    assertThat(holders()).as("bound for the guard's span alone").containsExactly("null", "null", Set.of());
  }

  /** A JIT-created user is written as its tenant: RLS, and the audit of the new row, read it. */
  @Test
  void an_external_identity_is_resolved_as_the_claimed_tenant() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn("sub-XYZ");
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    AtomicReference<List<Object>> seen = new AtomicReference<>();
    when(resolver.findOrCreate(anyString(), anyString(), any(), any())).thenAnswer(call -> {
      seen.set(holders());
      return 555L;
    });

    newFilter(t, resolver).filter(mock(ContainerRequestContext.class));

    assertThat(seen.get()).containsExactly("7", "null", Set.of("lm_integrator"));
    assertThat(claimedUser()).isEqualTo(555L);
  }

  @Test
  void roles_flow_into_the_cross_module_holder_around_each_phase_and_never_stay_on_the_thread() {
    // lumnik-rag cannot see this filter at compile time — the roles must land in the
    // common CurrentRolesHolder (mirror of CurrentTenantHolder): the claimed caller binds them
    // around each phase (#2572), and nothing is left on the pooled thread between them.
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(99L);
    when(t.getGroups()).thenReturn(Set.of("lm_user", "scope:achat"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    TenantContextFilter f = newFilter(t, mock(ExternalIdentityResolver.class));
    f.filter(ctx);

    assertThat(CurrentRolesHolder.get()).as("no leak onto the pooled thread").isEmpty();
    requestCaller.get().orElseThrow().run(() -> assertThat(CurrentRolesHolder.get())
        .containsExactlyInAnyOrder("lm_user", "scope:achat"));
    assertThat(CurrentRolesHolder.get()).as("the binding puts back what was there").isEmpty();

    f.filter(ctx, mock(ContainerResponseContext.class));
    assertThat(CurrentRolesHolder.get()).isEmpty();
  }

  @Test
  void no_user_id_triggers_resolver_and_uses_the_returned_pk() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn("sub-XYZ");
    when(t.getClaim("name")).thenReturn("Xavier");
    when(t.getClaim("email")).thenReturn("x@y.test");
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    when(resolver.findOrCreate("https://idp.test", "sub-XYZ", "Xavier", "x@y.test")).thenReturn(555L);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, resolver).filter(ctx);

    assertThat(claimedUser()).isEqualTo(555L);
    verify(ctx, never()).abortWith(any());
  }

  @Test
  void missing_tenant_id_aborts_401() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(null);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, mock(ExternalIdentityResolver.class)).filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
  }

  @Test
  void missing_subject_aborts_401() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn(null);
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of());
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, mock(ExternalIdentityResolver.class)).filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
  }

  @Test
  void configurable_subject_claim_is_honoured() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("cohab_id")).thenReturn("COHAB-123");
    when(t.getClaim("name")).thenReturn("Cee");
    when(t.getClaim("email")).thenReturn(null);
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    when(resolver.findOrCreate("https://idp.test", "COHAB-123", "Cee", null)).thenReturn(777L);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    TenantContextFilter f = newFilter(t, resolver);
    f.subjectClaim = "cohab_id";
    f.filter(ctx);

    assertThat(claimedUser()).isEqualTo(777L);
  }

  @Test
  void provisioner_failure_propagates_fail_closed() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn("sub-ERR");
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    when(resolver.findOrCreate(anyString(), anyString(), any(), any()))
        .thenThrow(new IllegalStateException("db down"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    // The provisioner failure must propagate (request fails closed with 500) — never
    // swallowed into a 200 with no user — AND the tenant/user context must be cleared so it
    // can't leak (RLS-critical) into the next request on this pooled thread.
    assertThatThrownBy(() -> newFilter(t, resolver).filter(ctx)).isInstanceOf(IllegalStateException.class);
    assertThat(requestCaller.get()).as("nobody to run as on failure").isEmpty();
    assertThat(TenantContextFilter.currentUser()).as("no user set on failure").isNull();
    assertThat(TenantContextFilter.current()).as("tenant thread-local cleared on failure").isNull();
    assertThat(CurrentTenantHolder.get())
        .as("RLS holder cleared on failure").isNull();
  }

  @Test
  void oversized_subject_aborts_401() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn("s".repeat(256));   // > the User.idp_subject/login 255 limit
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, resolver).filter(ctx);

    verifyNoInteractions(resolver);   // never reaches the provisioner (no oversized-key INSERT → no 500)
    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
  }

  @Test
  void non_integer_tenant_id_aborts_401_not_truncated() {
    // A fractional JSON number must be rejected, not truncated to an int (1.9 → 1 could land
    // the user in the wrong tenant).
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(Json.createValue(new BigDecimal("1.9")));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, resolver).filter(ctx);

    verifyNoInteractions(resolver);
    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
  }

  @Test
  void smallrye_jakarta_json_claim_types_are_parsed() {
    // Real Keycloak claims arrive as jakarta.json values (JsonNumber/JsonString), NOT
    // java Long/String. tenant_id (JsonNumber) must parse (no 401) and a custom subject
    // (JsonString) must be unquoted.
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(Json.createValue(7));
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("cohab_id")).thenReturn(Json.createValue("COHAB-9"));
    when(t.getClaim("name")).thenReturn(null);
    when(t.getClaim("email")).thenReturn(null);
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    when(resolver.findOrCreate("https://idp.test", "COHAB-9", "COHAB-9", null)).thenReturn(888L);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    TenantContextFilter f = newFilter(t, resolver);
    f.subjectClaim = "cohab_id";
    f.filter(ctx);

    assertThat(claimedUser()).isEqualTo(888L);
    verify(ctx, never()).abortWith(any());
  }

  @Test
  void pre_authenticated_request_preserves_tenant_and_skips_jwt() {
    // An AUTHENTICATION-priority filter (e.g. the pro SCIM one) already authenticated this
    // request, set the tenant, and said so via the request property. TenantContextFilter must
    // NOT clear the tenant (clearing → null tenant → RLS sees nothing for the operation) and
    // must not run its own JWT path.
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);
    when(ctx.getProperty(TenantContextFilter.PRE_AUTHENTICATED)).thenReturn(Boolean.TRUE);

    TenantContextFilter f = new TenantContextFilter();
    f.refusals = new RefusalLog();
    f.devBypass = false;
    f.requestCaller = requestCaller;   // no JWT instance: reaching the JWT path would throw
    f.filter(ctx);

    assertThat(requestCaller.get()).as("the authenticator's claim is not this filter's to make").isEmpty();
    verify(ctx, never()).abortWith(any());
  }

  @Test
  void pre_authenticated_flag_must_be_true_not_merely_present() {
    // The skip is licensed by an authenticator saying "this request is MINE" — Boolean.TRUE,
    // not mere presence. Any other value must leave this filter owning the request: it claims it.
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);
    when(ctx.getProperty(TenantContextFilter.PRE_AUTHENTICATED)).thenReturn(Boolean.FALSE);

    TenantContextFilter f = new TenantContextFilter();
    f.refusals = new RefusalLog();
    f.devBypass = true;   // the owning path in its simplest form (no headers → no tenant)
    f.requestCaller = requestCaller;
    f.filter(ctx);

    assertThat(requestCaller.get()).as("a non-TRUE flag must not skip context ownership").isPresent();
  }

  @Test
  void null_from_resolver_aborts_401_fail_closed() {
    // The resolver contract returns a boxed Long; a broken pro implementation returning null
    // must not produce a user-less authenticated request — refuse at the seam.
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn("sub-NULL");
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    when(resolver.findOrCreate(anyString(), anyString(), any(), any())).thenReturn(null);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, resolver).filter(ctx);

    assertThat(requestCaller.get()).as("nobody to run as on a null resolution").isEmpty();
    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
  }

  @Test
  void no_resolver_and_no_user_id_aborts_401_fail_closed() {
    // Open edition: no ExternalIdentityResolver bean on the classpath. A JWT without a user_id
    // claim then has no way to become a user — refuse (401), never a silent user-less request.
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn("sub-XYZ");
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, null).filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
  }

  @Test
  void no_resolver_with_user_id_claim_still_authenticates() {
    // Open edition happy path: our realm emits user_id — external resolution is never needed.
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(99L);
    when(t.getGroups()).thenReturn(Set.of("lm_integrator"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, null).filter(ctx);

    assertThat(claimedUser()).isEqualTo(99L);
    verify(ctx, never()).abortWith(any());
  }

  @Test
  void deactivated_identity_aborts_403() {
    // A known external identity that SCIM deactivated must be denied at login (403), not 500/200.
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn("sub-GONE");
    when(t.getIssuer()).thenReturn("https://idp.test");
    when(t.getGroups()).thenReturn(Set.of());
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    when(resolver.findOrCreate(anyString(), anyString(), any(), any()))
        .thenThrow(new DeactivatedUserException("https://idp.test", "sub-GONE"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, resolver).filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(403);
  }

  /** #2849: refused with what is sure, the login is taken, and what an administrator does if the hub's address changed. */
  @Test
  void a_taken_login_aborts_403_and_says_why() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(null);
    when(t.getClaim("sub")).thenReturn("sub-MOVED");
    when(t.getIssuer()).thenReturn("https://hub.test/realms/lumnik");
    when(t.getGroups()).thenReturn(Set.of());
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    when(resolver.findOrCreate(anyString(), anyString(), any(), any()))
        .thenThrow(new LoginTakenException(null));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, resolver).filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(403);
    assertThat(cap.getValue().getEntity().toString()).contains("another account of this tenant already has this login",
        "If the hub's sign-in address changed", "docs/security/byo-idp.md");
  }

  // ── code-review of #1615: one id rule on the production path too — positive, whole ──

  /** A plain-Number fractional claim (what some providers and the harness mint) is refused like a JsonNumber one. */
  @Test
  void plain_double_tenant_id_aborts_401_not_truncated() {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(1.9d);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, mock(ExternalIdentityResolver.class)).filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
    assertThat(requestCaller.get()).as("nobody to run as on a refused request").isEmpty();
  }

  /** 0 is the system sentinel and a negative id is no tenant: a token claiming either is refused at the door. */
  @ParameterizedTest
  @ValueSource(longs = {0L, -5L})
  void non_positive_tenant_id_aborts_401(long tenant) {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(tenant);
    when(t.getClaim("user_id")).thenReturn(99L);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, mock(ExternalIdentityResolver.class)).filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
    assertThat(requestCaller.get()).as("nobody to run as on a refused request").isEmpty();
  }

  /** Copilot on #1616: an invalid user_id is refused — read as absent, it fell back to external identity resolution. */
  @ParameterizedTest
  @ValueSource(strings = {"0", "-5", "1.9", "acme"})
  void present_but_invalid_user_id_aborts_401_without_resolution(String userId) {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(userId);
    when(t.getGroups()).thenReturn(Set.of("lm_user"));
    // A token the resolver WOULD accept: read as absent, the invalid user_id would authenticate as user 5.
    when(t.getIssuer()).thenReturn("https://idp.example");
    when(t.getClaim("sub")).thenReturn("subject-1");
    ExternalIdentityResolver resolver = mock(ExternalIdentityResolver.class);
    when(resolver.findOrCreate(any(), any(), any(), any())).thenReturn(5L);
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, resolver).filter(ctx);

    verifyNoInteractions(resolver);
    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
    assertThat(requestCaller.get()).as("nobody to run as on a refused request").isEmpty();
  }

  /** An invalid acting_as_tenant is refused — ignored, a superadmin would believe they act for a tenant they don't. */
  @ParameterizedTest
  @ValueSource(longs = {0L, -3L})
  void present_but_invalid_acting_as_tenant_aborts_401(long actingAs) {
    JsonWebToken t = mock(JsonWebToken.class);
    when(t.getClaim("tenant_id")).thenReturn(7L);
    when(t.getClaim("user_id")).thenReturn(99L);
    when(t.getClaim("acting_as_tenant")).thenReturn(actingAs);
    when(t.getGroups()).thenReturn(Set.of("lm_superadmin"));
    ContainerRequestContext ctx = mock(ContainerRequestContext.class);

    newFilter(t, mock(ExternalIdentityResolver.class)).filter(ctx);

    ArgumentCaptor<Response> cap = ArgumentCaptor.forClass(Response.class);
    verify(ctx).abortWith(cap.capture());
    assertThat(cap.getValue().getStatus()).isEqualTo(401);
  }
}
