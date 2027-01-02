package io.lumnik.hub.health;

import io.lumnik.extraction.spi.search.SearchAvailability;
import io.lumnik.hub.ask.ReadonlyHardening;
import io.lumnik.hub.entity.StoredViewUpgrade;
import io.lumnik.hub.manifest.ModuleManifest;
import io.lumnik.hub.manifest.ModuleManifestRegistryFixture;
import io.lumnik.hub.manifest.ModuleStatus;
import io.lumnik.hub.search.SearchCapability;
import io.lumnik.hub.search.SearchGate;
import io.lumnik.hub.security.StoredKeys;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PlatformHealthMappingTest {

    private static ModuleManifest m(String id, List<String> depends) {
        return ModuleManifestRegistryFixture.manifest(id, depends, null, null);
    }

    @Test
    void an_active_module_is_ok_without_a_reason() {
        var h = PlatformHealthResource.health(new ModuleStatus(m("rag", null), null));
        assertThat(h.status()).isEqualTo("ok");
        assertThat(h.reason()).isNull();
    }

    @Test
    void an_inactive_module_says_so_and_why() {
        var h = PlatformHealthResource.health(new ModuleStatus(m("rag", null), "disabled"));
        assertThat(h.status()).isEqualTo("inactive");
        assertThat(h.reason()).isEqualTo("disabled");
    }

    @Test
    void analytic_ask_says_absent_switched_off_or_not_hardened_before_ok() {
        var rag = new ModuleStatus(m("rag", null), null);
        assertThat(PlatformHealthResource.ask(null, List::of))
            .isEqualTo(new PlatformHealthResource.AskHealth("not_installed", null));
        assertThat(PlatformHealthResource.ask(new ModuleStatus(m("rag", null), "disabled:lumnik.ai.enabled"), List::of))
            .isEqualTo(new PlatformHealthResource.AskHealth("inactive", "disabled:lumnik.ai.enabled"));
        assertThat(PlatformHealthResource.ask(rag, List::of)).isEqualTo(new PlatformHealthResource.AskHealth("ok", null));
        assertThat(PlatformHealthResource.ask(rag, () -> List.of("set_config(text,text,boolean)")))
            .as("the reason names the state; the privileges stay in the log")
            .isEqualTo(new PlatformHealthResource.AskHealth("inactive", "readonly-role-not-hardened"));
        assertThat(PlatformHealthResource.ask(rag, () -> ReadonlyHardening.CHECK_FAILED))
            .as("a check that could not run is not a privilege to revoke")
            .isEqualTo(new PlatformHealthResource.AskHealth("inactive", "readonly-role-check-failed"));
    }

    /** #2884: a hub started with other keys is up, and says which are not the ones its data was stored with. */
    @Test
    void the_keys_that_are_not_the_right_ones_are_named() {
        assertThat(PlatformHealthResource.keys(Optional.of(List.of()))).isEqualTo(new PlatformHealthResource.KeysHealth("ok", null));
        assertThat(PlatformHealthResource.keys(Optional.of(List.of("LUMNIK_SECRET_MASTER_KEY"))))
            .isEqualTo(new PlatformHealthResource.KeysHealth("wrong", List.of("LUMNIK_SECRET_MASTER_KEY")));
        assertThat(PlatformHealthResource.keys(Optional.empty())).as("not asked: the rest of the health still answers")
            .isEqualTo(new PlatformHealthResource.KeysHealth("unknown", null));
    }

    /** #2890: a view an earlier hub compiled does not keep to a tenant by itself. */
    @Test
    void the_views_left_to_compile_again_are_counted() {
        assertThat(PlatformHealthResource.views(() -> 0)).isEqualTo(new PlatformHealthResource.ViewsHealth("ok", null));
        assertThat(PlatformHealthResource.views(() -> 2)).isEqualTo(new PlatformHealthResource.ViewsHealth("pending", 2));
        assertThat(PlatformHealthResource.views(() -> { throw new IllegalStateException("no database"); })).as("not asked")
            .isEqualTo(new PlatformHealthResource.ViewsHealth("unknown", null));
    }

    @Test
    void the_door_lists_every_installed_module_including_the_inactive_one() {
        var door = new PlatformHealthResource();
        door.hardening = new ReadonlyHardening() {
            @Override public List<String> stillOpen() { return List.of(); } // no database here
        };
        door.keys = new StoredKeys() {
            @Override public Optional<List<String>> wrong() { return Optional.of(List.of()); } // nor here
        };
        door.views = new StoredViewUpgrade() {
            @Override public int left() { return 0; } // nor here
        };
        door.registry = ModuleManifestRegistryFixture.of(
            List.of(m("core", null), m("rag", List.of("llm"))), x -> true); // llm is not carried
        door.searchGate = new SearchGate() {
            @Override public SearchCapability capability() {
                return new SearchCapability(SearchAvailability.UNAVAILABLE, null, "not_installed", null);
            }
        };
        var modules = door.get().modules();
        assertThat(modules).containsOnlyKeys("core", "rag");
        assertThat(modules.get("rag").status()).isEqualTo("inactive");
    }
}
