package io.lumnik.common.security;

import java.util.Set;

/**
 * The authenticated user's roles — the cross-module mirror of {@link io.lumnik.common.tenant.CurrentTenantHolder}:
 * bound by the request's {@link io.lumnik.common.tenant.Caller}, readable from modules that cannot see the hub at
 * compile time. A {@code ScopedValue} (#2572): there is no setter.
 */
public final class CurrentRolesHolder {

    /** Bound only by a {@link io.lumnik.common.tenant.Caller}, with a copy of its roles. */
    public static final ScopedValue<Set<String>> ROLES = ScopedValue.newInstance();

    private CurrentRolesHolder() {}

    /** Never null — an unauthenticated/unbound context reads as no roles. */
    public static Set<String> get() {
        return ROLES.isBound() ? ROLES.get() : Set.of();
    }
}
