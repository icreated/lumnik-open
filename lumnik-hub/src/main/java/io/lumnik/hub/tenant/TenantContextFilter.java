package io.lumnik.hub.tenant;

import io.lumnik.common.security.CurrentRolesHolder;
import io.lumnik.common.tenant.Caller;
import io.lumnik.common.tenant.CurrentTenantHolder;
import io.lumnik.common.text.Text;
import io.lumnik.hub.security.RefusalLog;
import io.lumnik.hub.api.ApiErrors;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.json.JsonNumber;
import jakarta.json.JsonString;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.ext.Provider;
import java.math.BigDecimal;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.jboss.logging.Logger;
import org.jboss.logging.MDC;

import java.util.Optional;
import java.util.Set;

/**
 * Computes who every inbound request runs as, its {@link Caller}, and claims the request for it ({@link RequestCaller}):
 * the later filters and the door's method run as it, each bound around its own work. Nothing is left set on the
 * request's thread (#2572).
 * Dev mode (lumnik.security.dev-bypass=true): reads X-Tenant-ID / X-User-ID headers.
 * Staging/prod: extracts tenant_id + user_id claims from the Bearer JWT (Keycloak).
 */
@Priority(Priorities.AUTHORIZATION)
@Provider
@ApplicationScoped
public class TenantContextFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOG = Logger.getLogger(TenantContextFilter.class);

    /**
     * Request property set by an AUTHENTICATION-priority filter (e.g. the pro SCIM one) that has
     * already authenticated the request and set the tenant itself. This filter then leaves the
     * context alone. A property, not a path match: the skip only ever happens for a request an
     * authenticator actually claimed, so no second matcher exists to drift into an auth hole.
     * Checked as {@code Boolean.TRUE} — presence alone does not skip.
     */
    public static final String PRE_AUTHENTICATED = "io.lumnik.auth.pre-authenticated";
    // Roles live in the cross-module CurrentRolesHolder (lumnik-common) — single source of
    // truth, readable from modules (lumnik-rag) that cannot see this filter at compile time.

    private static final String MDC_TENANT_ID = "tenantId";
    private static final String MDC_USER_ID = "userId";
    private static final String MDC_IMPERSONATED_TENANT = "impersonatedTenant";

    private static final String TENANT_HEADER = "X-Tenant-ID";
    private static final String USER_HEADER = "X-User-ID";
    private static final String IMPERSONATE_HEADER = "X-Impersonate-Tenant";

    @ConfigProperty(name = "lumnik.security.dev-bypass", defaultValue = "false")
    boolean devBypass;

    @Inject
    Instance<JsonWebToken> jwtInstance;

    @Inject RefusalLog refusals;

    /** The Act-1 seam: the JIT implementation ships with the closed side; absent → 401 on
     *  user_id-less JWTs (fail closed). */
    @Inject
    Instance<ExternalIdentityResolver> externalIdentities;

    @ConfigProperty(name = "lumnik.oidc.subject-claim", defaultValue = "sub")
    String subjectClaim;

    @Inject
    UserLoginGuard loginGuard;

    @Inject
    PausedTenants pausedTenants;

    @Inject
    RequestCaller requestCaller;

    @Override
    public void filter(ContainerRequestContext ctx) {
        clearMdc();   // hygiene: never inherit a prior request's log context on this pooled thread

        // An earlier AUTHENTICATION-priority filter (SCIM in the pro edition) already
        // authenticated this request and claimed its caller. Skip our JWT/header path: it is not
        // ours to claim. Boolean.TRUE, not mere presence: anything else leaves us owning.
        if (Boolean.TRUE.equals(ctx.getProperty(PRE_AUTHENTICATED))) return;

        try {
            Caller caller = devBypass ? fromHeaders(ctx) : fromJwt(ctx);
            if (caller == null) return;   // refused (the abort is set), or no token: nobody to run as

            requestCaller.claim(ctx, caller);
            if (caller.tenant() != null) MDC.put(MDC_TENANT_ID, caller.tenant());
            if (caller.user()   != null) MDC.put(MDC_USER_ID,   caller.user());
        } catch (RuntimeException e) {
            // If resolution throws (e.g. JIT hits a DB outage), the response filter may not run
            // on this path — clear the log context so it can't follow the pooled thread.
            clearMdc();
            throw e;
        }
    }

    /** Clear the request's log context. The caller itself is never left on the thread: each phase binds it. */
    private static void clearMdc() {
        MDC.remove(MDC_TENANT_ID);
        MDC.remove(MDC_USER_ID);
        MDC.remove(MDC_IMPERSONATED_TENANT);
    }

    @Override
    public void filter(ContainerRequestContext req, ContainerResponseContext res) {
        clearMdc();
    }

    // ── Static accessors ────────────────────────────────────────────────────

    public static Long current()     { return CurrentTenantHolder.get(); }
    public static Long currentUser() { return Caller.USER.isBound() ? Caller.USER.get() : null; }
    /** What a machine caller comes through ({@code scim}), {@code null} for a user or no caller. */
    public static String currentVia() { return Caller.VIA.isBound() ? Caller.VIA.get() : null; }
    public static Set<String> currentRoles() {
        return CurrentRolesHolder.get();
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    /**
     * Dev-bypass identity from headers (#1615): each present header must be a positive id, the rule the JWT path
     * applies to its claims; anything else is refused by its name, before any role. Absent headers pass: dev-bypass
     * callers reach tenant-less endpoints by sending none. {@code null} when refused.
     */
    private Caller fromHeaders(ContainerRequestContext ctx) {
        Long tenant;
        Long user;
        Long actingAs;
        try {
            tenant = headerId(ctx, TENANT_HEADER);
            user = headerId(ctx, USER_HEADER);
            actingAs = headerId(ctx, IMPERSONATE_HEADER);
        } catch (MalformedIdHeader refused) {
            LOG.warnf("dev-bypass request refused: %s", refused.getMessage());   // the header's name, never its value
            ctx.abortWith(ApiErrors.badRequest(refused.getMessage()));
            return null;
        }
        // No role check, unlike the JWT path's acting_as_tenant: every dev-bypass request is lm_superadmin below.
        if (actingAs != null) {
            MDC.put(MDC_IMPERSONATED_TENANT, actingAs);
            tenant = actingAs;
        }

        // Dev: grant all roles to simplify local development
        Caller caller = new Caller(tenant, user, Set.of("lm_admin", "lm_user", "lm_superadmin"));
        return paused(ctx, caller) ? null : caller;
    }

    /**
     * A dev-bypass header as a positive id, {@code null} when absent; anything else is a {@link MalformedIdHeader}.
     * 0 included: it is the system sentinel, never an identity a request may claim — a caller with no tenant sends
     * no header.
     */
    private static Long headerId(ContainerRequestContext ctx, String header) {
        String raw = ctx.getHeaderString(header);
        if (raw == null) return null;
        try {
            long id = Long.parseLong(raw.strip());
            if (id > 0) return id;
        } catch (NumberFormatException notANumber) {
            // refused below, like a non-positive id
        }
        throw new MalformedIdHeader(header + " must be a positive integer");
    }

    /** A present dev-bypass identity header out of its rule; the message names the header, never its value. */
    private static final class MalformedIdHeader extends RuntimeException {
        MalformedIdHeader(String message) {
            super(message, null, false, false);   // no stack: a refused request, not a fault
        }
    }

    /**
     * The four parts of a request's caller, in the order they must happen: the tenant (RLS must see
     * it before any transaction runs), the roles, the user, then impersonation — which applies AFTER
     * the user is resolved so it never redirects JIT creation into the impersonated tenant. The user
     * is resolved as the tenant and the roles, bound for that span alone. {@code null} when refused,
     * or when no token is there to read.
     *
     * <p>A paused tenant (#2869) is asked before the user is resolved: a first login creates no account in it.
     *
     * <p>Each step answers "may the request continue?". Every refusal below is pinned:
     * TenantContextFilterJwtTest covers seven of them, TenantImpersonationAuthIT the eighth.
     */
    private Caller fromJwt(ContainerRequestContext ctx) {
        if (jwtInstance.isUnsatisfied()) return null;
        JsonWebToken token = jwtInstance.get();

        Optional<Long> tenant = parseLongClaim(token, "tenant_id");
        if (tenant.isEmpty()) {
            abort(ctx, "missing or invalid tenant_id claim");
            return null;
        }
        Set<String> groups = token.getGroups();
        Caller claimed = new Caller(tenant.get(), null, groups != null ? groups : Set.of());
        if (paused(ctx, claimed)) return null;
        Optional<Long> user;
        try {
            user = claimed.call(() -> resolveUser(ctx, token));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("resolving the user threw a checked exception", e);
        }
        return user.map(claimed::withUser).map(caller -> applyImpersonation(ctx, token, caller)).orElse(null);
    }

    /**
     * Two mutually exclusive paths: the realm emits user_id, or an external identity is resolved. An ABSENT user_id
     * picks the resolver; a present but invalid one is refused — read as absent, it fell back to resolution (#1616).
     * Empty when refused.
     */
    private Optional<Long> resolveUser(ContainerRequestContext ctx, JsonWebToken token) {
        if (token.getClaim("user_id") == null) return resolveExternalIdentity(ctx, token);
        Optional<Long> userId = parseLongClaim(token, "user_id");
        if (userId.isEmpty()) {
            abort(ctx, "invalid user_id claim");
            return Optional.empty();
        }
        return userFromClaim(ctx, userId.get());
    }

    /**
     * The shipped realm emits user_id, so this path — not the resolver below — is what a still-valid
     * token of a SCIM-archived user rides in on. Mirror the resolver's guard: a row that exists but
     * is no longer login-active is denied on this very request. An id with no row passes through
     * unchanged (back-compat: the hub does not own every IdP's user table). Costs one PK SELECT per
     * request, as the resolver path already does. The guard bean is transactional — a bare read here
     * would lose the SET LOCAL tenant GUC and never see the row under enforced RLS
     * (UserDeactivationGuardRlsIT).
     */
    private Optional<Long> userFromClaim(ContainerRequestContext ctx, Long userId) {
        if (loginGuard != null && loginGuard.isDeactivated(userId)) {
            LOG.warn("login denied: user is deactivated");
            LOG.debugf("  (user_id=%d)", userId);
            denyDeactivated(ctx);
            return Optional.empty();
        }
        return Optional.of(userId);           // back-compat: our realm / any IdP that emits it
    }

    private Optional<Long> resolveExternalIdentity(ContainerRequestContext ctx, JsonWebToken token) {
        String issuer = token.getIssuer();
        String subject = stringClaim(token, subjectClaim, null);
        if (subject == null || Text.blank(issuer)) {
            abort(ctx, "missing subject/issuer claim");
            return Optional.empty();
        }
        // The key (issuer, subject) maps to NOT-NULL varchar(255) columns and cannot be truncated
        // without changing identity — reject an oversized one (fail closed) rather than let it
        // become a 500 at persist. (Profile name/email are clamped in the provisioner.)
        if (subject.length() > 255 || issuer.length() > 255) {
            abort(ctx, "subject/issuer claim too long");
            return Optional.empty();
        }
        if (externalIdentities.isUnsatisfied()) {
            // Open edition: no resolver ships. Refuse honestly rather than continue user-less.
            abort(ctx, "no external identity resolution in this edition (user_id claim required)");
            return Optional.empty();
        }
        String name  = stringClaim(token, "name", subject);
        String email = stringClaim(token, "email", null);
        try {
            Long resolved = externalIdentities.get().findOrCreate(issuer, subject, name, email);
            if (resolved == null) {
                // A broken resolver must not yield a user-less authenticated request.
                abort(ctx, "external identity resolution returned no user");
                return Optional.empty();
            }
            return Optional.of(resolved);
        } catch (DeactivatedUserException e) {
            // Generic message — do NOT log the external subject/issuer (PII) at WARN; the 403
            // already communicates the denial to the caller. Details at DEBUG only.
            LOG.warn("login denied: external identity is deactivated");
            LOG.debug(e.getMessage());
            denyDeactivated(ctx);
            return Optional.empty();
        } catch (LoginTakenException e) {
            denyLoginTaken(ctx);
            return Optional.empty();
        }
    }

    /** Another account holds this login (#2849): said with what an administrator does when the hub's address changed. */
    private void denyLoginTaken(ContainerRequestContext ctx) {
        String why = "another account of this tenant already has this login. If the hub's sign-in address changed, an "
            + "administrator must move the accounts to the new one (docs/security/byo-idp.md, Keep the same public address)";
        refusals.claims(why);
        ctx.abortWith(ApiErrors.forbidden(why));
    }

    /**
     * Impersonation (admin acting_as_tenant). ImpersonationResource already requires lm_superadmin
     * to START an impersonation, but this filter is what actually switches the RLS tenant on every
     * subsequent request — it must require the same role, or enforcement would rest entirely on the
     * IdP never minting the claim otherwise. {@code null} when refused.
     */
    private Caller applyImpersonation(ContainerRequestContext ctx, JsonWebToken token, Caller caller) {
        if (token.getClaim("acting_as_tenant") == null) return caller;
        Optional<Long> actingAsTenant = parseLongClaim(token, "acting_as_tenant");
        if (actingAsTenant.isEmpty()) {
            // Refused, not ignored: a superadmin would act in their own tenant believing they act for another (#1616).
            abort(ctx, "invalid acting_as_tenant claim");
            return null;
        }
        if (!caller.roles().contains("lm_superadmin")) {
            LOG.warn("acting_as_tenant claim rejected: bearer lacks lm_superadmin");
            ctx.abortWith(ApiErrors.forbidden("lm_superadmin required to impersonate a tenant"));
            return null;
        }
        Long v = actingAsTenant.get();
        MDC.put(MDC_IMPERSONATED_TENANT, v);
        Caller acting = new Caller(v, caller.user(), caller.roles());
        return paused(ctx, acting) ? null : acting;
    }

    /** Refuses every caller of a paused tenant (#2869), one acting for it included, a token issued before the pause too. */
    private boolean paused(ContainerRequestContext ctx, Caller caller) {
        if (pausedTenants == null || caller.tenant() == null
            || !pausedTenants.isPaused(caller.tenant())) return false;
        ctx.abortWith(ApiErrors.forbidden(PausedTenants.REFUSAL));
        return true;
    }

    /** The same 403 for both deactivation paths — the caller cannot tell which one denied it, by design. */
    private static void denyDeactivated(ContainerRequestContext ctx) {
        ctx.abortWith(ApiErrors.forbidden("user is deactivated"));
    }

    private static String stringClaim(JsonWebToken token, String claim, String fallback) {
        Object raw = token.getClaim(claim);
        if (raw == null) return fallback;
        // A custom claim (e.g. cohab_id) arrives as a JsonString — getString() avoids the
        // surrounding quotes that String.valueOf would keep.
        String s = (raw instanceof JsonString js) ? js.getString() : String.valueOf(raw);
        s = s.strip();
        return s.isBlank() ? fallback : s;
    }

    private void abort(ContainerRequestContext ctx, String msg) {
        refusals.claims(msg);
        ctx.abortWith(ApiErrors.unauthorized(msg));
    }

    /**
     * Read an id claim: a positive whole number, or empty — absent or invalid alike; each caller that must tell them
     * apart checks the claim's presence first and refuses an invalid one with a 401. SmallRye JWT returns custom claims as jakarta.json values (JsonNumber/JsonString), NOT
     * java.lang.Number/String — so a Keycloak `tenant_id: 1` arrives as a JsonNumber; the plain Number/String the
     * test harness mints are handled too. A fractional number (1.9) is REJECTED, not truncated — silent truncation
     * could land a user in the wrong tenant — and so is 0 (the system sentinel) or a negative id (#1615). The log
     * names the claim; its value goes to DEBUG only.
     */
    private Optional<Long> parseLongClaim(JsonWebToken token, String claim) {
        Optional<Long> id = idClaim(token, claim);
        if (id.isEmpty() && token.getClaim(claim) != null) {
            LOG.warnf("Invalid %s claim: not a positive integer", claim);   // the name, never the value
            LOG.debugf("  (%s=%s)", claim, token.getClaim(claim));
        }
        return id;
    }

    /** {@link #parseLongClaim}'s reading, without a word: the platform gate's, which names the caller it refuses. */
    public static Optional<Long> idClaim(JsonWebToken token, String claim) {
        Object raw = token.getClaim(claim);
        if (raw == null) return Optional.empty();
        return wholeNumber(raw instanceof JsonNumber jn ? jn.bigDecimalValue() : raw).filter(id -> id > 0);
    }

    /** A whole number from a claim value — a Number with no fraction, or a string of digits; empty otherwise. */
    private static Optional<Long> wholeNumber(Object v) {
        try {
            if (v instanceof Number n) return Optional.of(new BigDecimal(n.toString()).longValueExact());
            String s = (v instanceof JsonString js) ? js.getString() : String.valueOf(v);
            return s.isBlank() ? Optional.empty() : Optional.of(Long.parseLong(s.strip()));
        } catch (ArithmeticException | NumberFormatException notWhole) {
            return Optional.empty();
        }
    }
}
