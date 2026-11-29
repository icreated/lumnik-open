package io.lumnik.hub.process.watch;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2211: a group's identity, the same text and digest on every hub and every release (spec §9). */
class WatchSubjectTest {

    /** A point that keeps a null value, which {@code Map.of} refuses. */
    private static Map<String, Object> point(Object... pairs) {
        Map<String, Object> point = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) point.put((String) pairs[i], pairs[i + 1]);
        return point;
    }

    /** Golden: a change of the text or of the digest would make every subject inside enter again. */
    @Test
    void the_keys_in_declaration_order_with_their_text() {
        WatchSubject s = WatchSubject.of(List.of("article", "warehouse"),
            point("warehouse", "LYON", "article", "A-1042", "stock_qty", 8));
        assertThat(s.canonical()).isEqualTo("{\"article\":\"A-1042\",\"warehouse\":\"LYON\"}");
        assertThat(s.digest()).isEqualTo("b0c2c6ffd0bcf11ea2a685d49305655b0b9a825645fe777e00a7c3e8654be0ba");
    }

    @Test
    void a_null_key_is_not_the_text_null() {
        WatchSubject none = WatchSubject.of(List.of("k"), point("k", null));
        WatchSubject text = WatchSubject.of(List.of("k"), point("k", "null"));
        assertThat(none.canonical()).isEqualTo("{\"k\":null}");
        assertThat(text.canonical()).isEqualTo("{\"k\":\"null\"}");
        assertThat(none.digest()).isNotEqualTo(text.digest());
    }

    @Test
    void no_keys_is_one_subject() {
        assertThat(WatchSubject.of(List.of(), point("coverage_days", 3)).canonical()).isEqualTo("{}");
    }

    @Test
    void escapes_are_json() {
        assertThat(WatchSubject.of(List.of("k"), point("k", "a\"b\\c\né")).canonical())
            .isEqualTo("{\"k\":\"a\\\"b\\\\c\\né\"}");
    }

    @Test
    void a_long_key_has_a_short_digest() {
        assertThat(WatchSubject.of(List.of("k"), point("k", "x".repeat(10_000))).digest()).matches("[0-9a-f]{64}");
    }

    /** A typed key would be rendered by the driver: a widened column would change every subject's identity. */
    @Test
    void a_key_is_its_published_text() {
        assertThatThrownBy(() -> WatchSubject.of(List.of("year"), point("year", 2026)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("the key year is not the published text of the group");
    }

    @Test
    void a_point_without_a_key_is_refused() {
        assertThatThrownBy(() -> WatchSubject.of(List.of("article", "warehouse"), point("article", "A")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("the point has no key warehouse");
    }
}
