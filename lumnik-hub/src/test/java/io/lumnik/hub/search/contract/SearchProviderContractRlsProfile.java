package io.lumnik.hub.search.contract;

import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.List;
import java.util.Map;

/**
 * {@link SearchProviderContractIT}'s own profile (#674): the first test in this codebase to need
 * real OIDC/JWT auth AND real RLS enforcement together over full HTTP — every other consumer of
 * either needs only one of the two (grep confirms no existing {@code @TestProfile} combines them).
 *
 * <p>Composes rather than duplicates: {@link NoBypassOidcProfile} is already documented as
 * "Public: used across packages" for its {@code token(...)} minting, so delegating to its own
 * {@code getConfigOverrides()} here reuses the exact OIDC issuer/audience/public-key it configures —
 * the same values {@link RestHubSearchContractDriver}'s minted tokens are signed against — without
 * copying the embedded test RSA keypair. The RLS half is NOT composed the same way: {@code
 * RlsEnforcedProfile}/{@code RlsEnforcedPgResource} (io.lumnik.hub.connector.rls) back ~15 other ITs
 * and their schema-grant allowlist predates the #705 {@code search_pg} module, so this suite gets its
 * own small, local {@link SearchProviderContractRlsPgResource} instead of widening shared infra for a
 * need only this package has.
 */
public class SearchProviderContractRlsProfile implements QuarkusTestProfile {

    @Override
    public List<TestResourceEntry> testResources() {
        // The backend is here, not class-restricted on the two classes, so they share one application (#1072).
        return List.of(new TestResourceEntry(SearchProviderContractRlsPgResource.class),
            new TestResourceEntry(SearchBackendContainerResource.class));
    }

    @Override
    public Map<String, String> getConfigOverrides() {
        return new NoBypassOidcProfile().getConfigOverrides();
    }
}
