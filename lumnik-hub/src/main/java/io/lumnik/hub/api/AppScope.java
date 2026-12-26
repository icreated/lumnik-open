package io.lumnik.hub.api;

import io.lumnik.common.security.ScopeGrants;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.Optional;

/**
 * The open app's scope, {@code ?scope=} on a door the app reads: an app shows its own scope's things, whatever else the
 * caller holds (#2220). Absent, the door answers for every scope the caller holds, which stays the door's to judge.
 */
public final class AppScope {

    private AppScope() {}

    /** The scope asked for; malformed, blank or repeated is a {@code 400}, one the caller lacks the uniform {@code 403}. */
    public static Optional<String> of(MultivaluedMap<String, String> query) {
        String scope = ApiErrors.orBadRequest(() -> ApiErrors.once(query, "scope"));
        if (scope == null) return Optional.empty();
        if (!ScopeGrants.IDENTIFIER.matcher(scope).matches())
            throw new WebApplicationException(ApiErrors.badRequest("scope must be a lowercase identifier"));
        if (!ScopeGrants.allows(scope)) throw new WebApplicationException(ApiErrors.scopeNotGranted());
        return Optional.of(scope);
    }
}
