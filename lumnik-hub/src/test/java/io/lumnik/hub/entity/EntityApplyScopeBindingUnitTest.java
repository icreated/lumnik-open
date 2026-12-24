package io.lumnik.hub.entity;

import io.lumnik.common.tenant.Caller;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The scope boundary on the kind:Entity write door. {@code EntityReadResource} already binds
 * reads with {@code allowsAny(m.scopes())}; apply did not, so a bound admin could fuse data into a
 * scope they cannot read back.
 *
 * <p>Asserted with NO collaborators wired beyond the parser: the refusal must land before the
 * compiler writes a view on the BYPASSRLS admin datasource.
 */
class EntityApplyScopeBindingUnitTest {

    private static final String CLIENTS_ENTITY = """
        kind: Entity
        name: Customer
        scopes: [clients]
        match: [id]
        sources:
          - table: t_cust_src
            map:
              ROW_ID: id
              NAME: name
        """;

    private static Caller bindTo(String... scopes) {
        var roles = new HashSet<>(Set.of("lm_admin"));
        for (String s : scopes) roles.add("scope:" + s);
        return new Caller(1L, null, roles);
    }

    private static EntityApplyResource resource() {
        return resource(Optional.empty());
    }

    /** @param storedScopes what {@code connector.entity_manifest} already holds under this name. */
    private static EntityApplyResource resource(Optional<List<String>> storedScopes) {
        EntityApplyResource res = new EntityApplyResource();
        res.parser = new EntityManifestParser();
        res.registry = new EntityRegistry() {
            @Override public Optional<Stored> storedHubwide(String name) {
                return storedScopes.map(scopes -> new Stored("kind: Entity", scopes, 1L));   // the caller's own
            }
        };
        return res;
    }

    @SuppressWarnings("unchecked")
    private static String errorOf(WebApplicationException e) {
        return String.valueOf(((Map<String, Object>) e.getResponse().getEntity()).get("error"));
    }

    @Test
    void apply_into_a_foreign_scope_is_refused_before_any_view_is_written() {
        Caller caller = bindTo("magasin");

        assertThatThrownBy(() -> caller.call(() -> resource().apply(CLIENTS_ENTITY)))
            .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                assertThat(e.getResponse().getStatus()).isEqualTo(403);
                assertThat(errorOf(e)).isEqualTo("scope not granted");
            });
    }

    @Test
    void a_scopeless_entity_is_refused_for_a_bound_user() {
        // The same rule EntityReadResource already applies: a scopeless resource is invisible to a
        // bound user, so a bound admin must not be able to create one either.
        Caller caller = bindTo("clients");

        assertThatThrownBy(() -> caller.call(() -> resource()
            .apply(CLIENTS_ENTITY.replace("scopes: [clients]\n", ""))))
            .isInstanceOfSatisfying(WebApplicationException.class,
                e -> assertThat(e.getResponse().getStatus()).isEqualTo(403));
    }

    @Test
    void apply_into_a_partly_held_scope_list_is_refused() {
        // granted = {clients}, manifest = [clients, magasin]. An overlap is enough to READ a
        // resource, never enough to CREATE one: applying this would make the fused entity askable
        // in 'magasin', a scope this user does not hold. Scope escalation by partial overlap.
        Caller caller = bindTo("clients");

        assertThatThrownBy(() -> caller.call(() -> resource()
            .apply(CLIENTS_ENTITY.replace("scopes: [clients]", "scopes: [clients, magasin]"))))
            .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                assertThat(e.getResponse().getStatus()).isEqualTo(403);
                assertThat(errorOf(e)).isEqualTo("scope not granted");
            });
    }

    @Test
    void apply_into_every_held_scope_passes_the_gate() {
        Caller caller = bindTo("clients", "magasin");

        assertThatThrownBy(() -> caller.call(() -> resource()
            .apply(CLIENTS_ENTITY.replace("scopes: [clients]", "scopes: [clients, magasin]"))))
            .as("holding both, the gate lets it through to the unwired compiler")
            .isInstanceOf(NullPointerException.class);
    }

    @Test
    void apply_into_a_granted_scope_passes_the_gate() {
        Caller caller = bindTo("clients");
        // Past the gate it reaches the compiler, which is not wired here — an NPE means the gate
        // let it through, which is exactly what this row asserts.
        assertThatThrownBy(() -> caller.call(() -> resource().apply(CLIENTS_ENTITY)))
            .isInstanceOf(NullPointerException.class);
    }

    @Test
    void an_unscoped_user_is_untouched() {
        Caller caller = new Caller(1L, null, Set.of("lm_admin"));

        assertThatThrownBy(() -> caller.call(() -> resource().apply(CLIENTS_ENTITY)))
            .isInstanceOf(NullPointerException.class);
    }

    // ---- the STORED scopes: an apply may not re-home what the caller does not hold (#509) ----

    @Test
    void apply_may_not_rehome_an_entity_that_lives_in_scopes_the_caller_does_not_hold() {
        // Holding magasin passes the incoming check. `customer` is already fused for clients, and
        // EntityViewCompiler.apply conflicts on (name) setting scopes = EXCLUDED.scopes: the clients
        // entity would be re-homed into magasin and its view recompiled under someone else's scope.
        Caller caller = bindTo("magasin");

        assertThatThrownBy(() -> caller.call(() -> resource(Optional.of(List.of("clients")))
            .apply(CLIENTS_ENTITY.replace("scopes: [clients]", "scopes: [magasin]"))))
            .isInstanceOfSatisfying(WebApplicationException.class, e -> {
                assertThat(e.getResponse().getStatus()).isEqualTo(403);
                assertThat(errorOf(e)).isEqualTo("scope not granted");
            });
    }

    @Test
    void apply_may_not_narrow_an_entity_out_of_a_scope_the_caller_does_not_hold() {
        // The subtler half: the incoming list is a SUBSET the caller fully holds, so allowsAll
        // passes on it. The stored row says [clients, magasin]; re-applying as [clients] drops
        // magasin, and the entity vanishes from a scope this user was never granted.
        Caller caller = bindTo("clients");

        assertThatThrownBy(() -> caller.call(() -> resource(Optional.of(List.of("clients", "magasin")))
            .apply(CLIENTS_ENTITY)))
            .isInstanceOfSatisfying(WebApplicationException.class,
                e -> assertThat(e.getResponse().getStatus()).isEqualTo(403));
    }

    @Test
    void apply_updates_an_entity_of_scopes_the_caller_does_hold() {
        Caller caller = bindTo("clients");

        assertThatThrownBy(() -> caller.call(() -> resource(Optional.of(List.of("clients"))).apply(CLIENTS_ENTITY)))
            .as("its own entity: past both gates, into the unwired compiler")
            .isInstanceOf(NullPointerException.class);
    }

    @Test
    void apply_of_a_free_name_is_not_refused() {
        Caller caller = bindTo("magasin");

        assertThatThrownBy(() -> caller.call(() -> resource()
            .apply(CLIENTS_ENTITY.replace("scopes: [clients]", "scopes: [magasin]"))))
            .as("nothing is stored under this name — creating it is not re-homing")
            .isInstanceOf(NullPointerException.class);
    }
}
