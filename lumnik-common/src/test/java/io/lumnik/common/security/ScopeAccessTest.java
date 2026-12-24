package io.lumnik.common.security;

import io.lumnik.common.tenant.Caller;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The scope access boundary. Grant = Keycloak realm role {@code scope:<tag>}.
 * Opt-in semantics (ratified 2026-07-07): a user with zero {@code scope:*} roles is
 * unscoped — tenant-wide, behavior unchanged; a user with at least one is scope-bound —
 * only the granted scopes, {@code all}/blank rewritten to the granted set.
 */
class ScopeAccessTest {

    // ── unscoped user (no scope:* roles) — today's behavior, untouched ──────

    @Test
    void unscopedUserHasNoBoundSet() {
        new Caller(null, null, Set.of("lm_user", "lm_admin")).run(() ->
            assertThat(ScopeAccess.granted()).isEmpty());
    }

    @Test
    void unscopedUserQueryPassesThroughUnchanged() {
        new Caller(null, null, Set.of("lm_user")).run(() -> {
            var specific = ScopeAccess.forQuery("achat");
            assertThat(specific.allowed()).isTrue();
            assertThat(specific.tags()).containsExactly("achat");

            var all = ScopeAccess.forQuery("all");
            assertThat(all.allowed()).isTrue();
            assertThat(all.tags()).as("all stays unfiltered for an unscoped user").isEmpty();

            var blank = ScopeAccess.forQuery(null);
            assertThat(blank.allowed()).isTrue();
            assertThat(blank.tags()).isEmpty();
        });
    }

    @Test
    void unscopedUserMayAskAnyScopeIncludingDefault() {
        new Caller(null, null, Set.of("lm_user")).run(() -> {
            assertThat(ScopeAccess.mayAsk("stock")).isTrue();
            assertThat(ScopeAccess.mayAsk(null)).as("unscoped keeps the 'system' default").isTrue();
        });
    }

    // ── scope-bound user (≥1 scope:* role) ──────────────────────────────────

    @Test
    void boundUserSeesTheGrantedSetPrefixStripped() {
        new Caller(null, null, Set.of("lm_user", "scope:achat", "scope:compta")).run(() ->
            assertThat(ScopeAccess.granted()).contains(Set.of("achat", "compta")));
    }

    @Test
    void boundUserAllowedScopePasses() {
        new Caller(null, null, Set.of("lm_user", "scope:achat", "scope:compta")).run(() -> {
            var d = ScopeAccess.forQuery("achat");
            assertThat(d.allowed()).isTrue();
            assertThat(d.tags()).containsExactly("achat");
        });
    }

    @Test
    void boundUserForbiddenScopeIsDenied() {
        new Caller(null, null, Set.of("lm_user", "scope:achat", "scope:compta")).run(() -> {
            assertThat(ScopeAccess.forQuery("stock").allowed()).isFalse();
            assertThat(ScopeAccess.mayAsk("stock")).isFalse();
        });
    }

    @Test
    void boundUserAllAndBlankRewriteToTheGrantedSet() {
        new Caller(null, null, Set.of("lm_user", "scope:achat", "scope:compta")).run(() -> {
            var all = ScopeAccess.forQuery("all");
            assertThat(all.allowed()).isTrue();
            assertThat(all.tags()).containsExactlyInAnyOrder("achat", "compta");

            var blank = ScopeAccess.forQuery("  ");
            assertThat(blank.allowed()).isTrue();
            assertThat(blank.tags()).containsExactlyInAnyOrder("achat", "compta");
        });
    }

    @Test
    void boundUserMustNameAScopeForAnalyticAsk() {
        new Caller(null, null, Set.of("lm_user", "scope:achat")).run(() -> {
            assertThat(ScopeAccess.mayAsk(null)).as("no silent fall-through to 'system'").isFalse();
            assertThat(ScopeAccess.mayAsk("all")).isFalse();
            assertThat(ScopeAccess.mayAsk("achat")).isTrue();
        });
    }

    @Test
    void whitespaceInTheRequestedScopeIsNormalized() {
        // Client-controlled input: "achat " must not 403 a user who holds scope:achat,
        // and " all" must be recognized as all — not treated as a scope named " all".
        new Caller(null, null, Set.of("lm_user", "scope:achat", "scope:compta")).run(() -> {
            var padded = ScopeAccess.forQuery("achat ");
            assertThat(padded.allowed()).isTrue();
            assertThat(padded.tags()).containsExactly("achat");

            var paddedAll = ScopeAccess.forQuery(" all");
            assertThat(paddedAll.allowed()).isTrue();
            assertThat(paddedAll.tags()).containsExactlyInAnyOrder("achat", "compta");

            assertThat(ScopeAccess.mayAsk(" achat")).isTrue();
        });

        new Caller(null, null, Set.of("lm_user")).run(() -> {
            var unscoped = ScopeAccess.forQuery(" clients ");
            assertThat(unscoped.tags()).as("never filter on a tag that cannot match")
                .containsExactly("clients");
        });
    }

}
