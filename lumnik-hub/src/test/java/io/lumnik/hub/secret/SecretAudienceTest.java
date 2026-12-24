package io.lumnik.hub.secret;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretAudienceTest {

  @Test
  void a_read_with_no_audience_is_a_mis_wiring() {
    assertThatThrownBy(SecretAudience::current)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no SecretAudience");
  }

  @Test
  void the_scopes_are_sorted_and_distinct_for_the_span_of_the_read() {
    List<String> seen = SecretAudience.get(List.of("sales", "billing", "sales"), SecretAudience::current);

    assertThat(seen).containsExactly("billing", "sales");
    assertThatThrownBy(SecretAudience::current).as("nothing outlives the read").isInstanceOf(IllegalStateException.class);
  }

  @Test
  void a_nested_reader_has_its_own_scopes_then_the_outer_ones_are_back() throws Exception {
    List<List<String>> seen = SecretAudience.call(List.of("sales"), () -> List.of(
        SecretAudience.current(),
        SecretAudience.get(List.of("billing"), SecretAudience::current),
        SecretAudience.current()));

    assertThat(seen).containsExactly(List.of("sales"), List.of("billing"), List.of("sales"));
  }

  @Test
  void a_thread_started_inside_carries_no_audience() throws Exception {
    AtomicReference<Throwable> seen = new AtomicReference<>();
    SecretAudience.call(List.of("sales"), () -> {
      Thread child = Thread.ofVirtual().start(() -> {
        try {
          SecretAudience.current();
        } catch (IllegalStateException e) {
          seen.set(e);
        }
      });
      child.join();
      return null;
    });

    assertThat(seen.get()).as("as with the ThreadLocal before: the reader names its own audience")
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void the_audience_ends_with_its_scope_when_the_work_throws() {
    assertThatThrownBy(() -> SecretAudience.get(List.of("sales"), () -> {
      throw new IllegalArgumentException("boom");
    })).isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(SecretAudience::current).isInstanceOf(IllegalStateException.class);
  }
}
