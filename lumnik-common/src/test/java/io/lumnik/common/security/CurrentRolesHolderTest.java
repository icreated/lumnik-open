package io.lumnik.common.security;

import io.lumnik.common.tenant.Caller;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The authenticated user's roles — the cross-module mirror of {@code CurrentTenantHolder}: bound by the request's
 * {@link Caller}, readable from modules (lumnik-rag) that cannot see the hub at compile time.
 */
class CurrentRolesHolderTest {

    @Test
    void emptyByDefaultNeverNull() {
        assertThat(CurrentRolesHolder.get()).isEmpty();
    }

    @Test
    void aCallersRolesReadBackForItsSpanOnly() {
        new Caller(null, null, Set.of("lm_user", "scope:achat")).run(() ->
            assertThat(CurrentRolesHolder.get()).containsExactlyInAnyOrder("lm_user", "scope:achat"));

        assertThat(CurrentRolesHolder.get()).as("nothing outlives the caller").isEmpty();
    }

    @Test
    void aNestedCallersRolesThenTheOuterOnes() {
        new Caller(null, null, Set.of("lm_user")).run(() -> {
            new Caller(null, null, Set.of()).run(() -> assertThat(CurrentRolesHolder.get()).isEmpty());
            assertThat(CurrentRolesHolder.get()).containsExactly("lm_user");
        });
    }
}
