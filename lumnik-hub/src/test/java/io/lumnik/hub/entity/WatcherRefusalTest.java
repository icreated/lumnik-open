package io.lumnik.hub.entity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #2412: the one rule every refusal of an Entity apply over unfit watchers follows. */
class WatcherRefusalTest {

    private static final String WHO = "must be applied by an integrator who holds every scope of its processes";

    private static WatcherRefusal.Kind kind(String head, List<String> named, boolean unseen) {
        return new WatcherRefusal.Kind(head, named, unseen, it -> " — disable " + it);
    }

    @Test
    void nothingUnfitRefusesNothing() {
        assertThat(WatcherRefusal.of(WHO, kind("h", List.of(), false), kind("k", List.of(), false))).isEmpty();
    }

    @Test
    void oneNamedIsIt_severalAreEach() {
        assertThat(WatcherRefusal.of(WHO, kind("h", List.of("a"), false))).contains("h: a — disable it");
        assertThat(WatcherRefusal.of(WHO, kind("h", List.of("a", "b"), false))).contains("h: a; b — disable each");
    }

    @Test
    void theUnseenAreSaidOnce_neitherNamedNorCounted() {
        assertThat(WatcherRefusal.of(WHO, kind("h", List.of(), true))).contains("h; it " + WHO);
        assertThat(WatcherRefusal.of(WHO, kind("h", List.of("a"), true))).contains("h: a — disable it; the entity " + WHO);
        assertThat(WatcherRefusal.of(WHO, kind("h", List.of(), false), kind("k", List.of(), true))).contains("k; it " + WHO);
    }

    @Test
    void everyKindNamedIsSaid_inOrder_theUnseenOnceAtTheEnd() {
        assertThat(WatcherRefusal.of(WHO, kind("h", List.of("a"), true), kind("k", List.of("b", "c"), true)))
            .contains("h: a — disable it; k: b; c — disable each; the entity " + WHO);
        assertThat(WatcherRefusal.of(WHO, kind("h", List.of(), true), kind("k", List.of("b"), false)))
            .contains("k: b — disable it; the entity " + WHO);
    }
}
