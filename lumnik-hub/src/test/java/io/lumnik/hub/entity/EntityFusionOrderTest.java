package io.lumnik.hub.entity;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1379 review: the shown value and the ledger's first entry come from one order, whatever mixes in the column. Since
 * #2159 that order is {@code ranked()}: the representative reads the sources in it, the ledger lists them in it.
 */
class EntityFusionOrderTest {

  private static final List<String> TWO = List.of("t_a", "t_b");

  @Test
  void a_day_beside_a_time_orders_the_ledger_like_the_value_times_first_then_the_preferred_source() {
    // Source 0 holds times, source 1 holds days and is preferred: a day still never hides the hour.
    EntityViewCompiler.Fusion f = new EntityViewCompiler.Fusion("timestamptz", List.of(0), 1, true, "UTC", TWO);
    assertThat(f.representative("due"))
        .isEqualTo("COALESCE(min(\"due\") FILTER (WHERE _ord = 0), min(\"due\") FILTER (WHERE _ord = 1))");
    assertThat(f.ledger("due"))
        .startsWith("CASE WHEN min(\"due\") FILTER (WHERE _ord IN (0)) <> max(\"due\") FILTER (WHERE _ord IN (0))"
            + " OR min((\"due\" AT TIME ZONE 'UTC')::date) <> max((\"due\" AT TIME ZONE 'UTC')::date) THEN ")
        .contains("jsonb_agg(jsonb_build_object('src', s, 'value', v::text) ORDER BY r, v)")
        .contains("SELECT 't_a'::text AS s, 1 AS r, unnest(array_agg(\"due\" ORDER BY _ord) FILTER (WHERE _ord = 0 AND \"due\" IS NOT NULL)) AS v"
            + " UNION ALL SELECT 't_b'::text AS s, 2 AS r, unnest(array_agg(\"due\" ORDER BY _ord) FILTER (WHERE _ord = 1 AND \"due\" IS NOT NULL)) AS v")
        .endsWith(") t) END");
  }

  @Test
  void without_a_preference_nor_a_day_the_order_is_the_source_order() {
    EntityViewCompiler.Fusion f = new EntityViewCompiler.Fusion(null, null, null, true, "UTC", TWO);
    assertThat(f.representative("city"))
        .isEqualTo("COALESCE(min(\"city\") FILTER (WHERE _ord = 0), min(\"city\") FILTER (WHERE _ord = 1))");
    assertThat(f.ledger("city")).startsWith("CASE WHEN min(\"city\") <> max(\"city\") THEN ")
        .contains("jsonb_build_object('src', s, 'value', v) ORDER BY r, v)");
  }

  @Test
  void a_preferred_source_comes_first_in_the_value_and_the_ledger() {
    EntityViewCompiler.Fusion f = new EntityViewCompiler.Fusion(null, null, 1, true, "UTC", TWO);
    assertThat(f.representative("city"))
        .isEqualTo("COALESCE(min(\"city\") FILTER (WHERE _ord = 1), min(\"city\") FILTER (WHERE _ord = 0))");
    assertThat(f.ledger("city")).contains("SELECT 't_b'::text AS s, 1 AS r, unnest(array_agg(\"city\" ORDER BY _ord) FILTER (WHERE _ord = 1");
  }

  @Test
  void the_value_shown_and_the_ledger_follow_one_rank() {
    List<EntityViewCompiler.Fusion> fusions = List.of(
        new EntityViewCompiler.Fusion("timestamptz", List.of(0, 2), 1, true, "UTC", List.of("a", "b", "c")),
        new EntityViewCompiler.Fusion(null, null, 2, true, "UTC", List.of("a", "b", "c")),
        new EntityViewCompiler.Fusion(null, null, null, true, "UTC", Arrays.asList("a", null, "c")));
    for (EntityViewCompiler.Fusion f : fusions) {
      assertThat(ordinals(f.representative("x"), "_ord = (\\d+)\\)")).isEqualTo(f.ranked());
      assertThat(ordinals(f.ledger("x"), "_ord = (\\d+) AND")).isEqualTo(f.ranked());
    }
  }

  /** #2176: one array per source, each ordered by {@code _ord} — the one order every array shares. */
  @Test
  void every_array_of_the_ledger_is_ordered_by_ord() {
    EntityViewCompiler.Fusion f = new EntityViewCompiler.Fusion(null, null, 2, true, "UTC", List.of("a", "b", "c"));
    String ledger = f.ledger("x");
    assertThat(ledger.split(Pattern.quote("unnest(array_agg(\"x\" ORDER BY _ord) FILTER (WHERE _ord = "), -1))
        .hasSize(f.ranked().size() + 1);
    assertThat(ledger).doesNotContainPattern("array_agg\\(\"x\"\\s*\\)");
  }

  /** A column one source holds cannot be what holds the grouping sorted: its array is left as it was (#2176). */
  @Test
  void a_column_one_source_holds_keeps_an_unordered_array() {
    EntityViewCompiler.Fusion f = new EntityViewCompiler.Fusion(null, null, null, true, "UTC", Arrays.asList("a", null));
    assertThat(f.ledger("x")).contains("unnest(array_agg(\"x\") FILTER (WHERE _ord = 0 AND").doesNotContain("ORDER BY _ord");
  }

  /** #1449: a column whose sources progress (a stage across flows) declares conflicts: false — it is never compared. */
  @Test
  void a_column_that_is_not_compared_has_no_ledger_and_keeps_its_value_rule() {
    EntityViewCompiler.Fusion f = new EntityViewCompiler.Fusion(null, null, null, false, "UTC", TWO);
    assertThat(f.ledger("stage")).isEqualTo("NULL::jsonb");
    assertThat(f.representative("stage")).startsWith("COALESCE(min(\"stage\") FILTER (WHERE _ord = 0)");
  }

  private static List<Integer> ordinals(String sql, String regex) {
    List<Integer> out = new ArrayList<>();
    Matcher m = Pattern.compile(regex).matcher(sql);
    while (m.find()) out.add(Integer.parseInt(m.group(1)));
    return out;
  }
}
