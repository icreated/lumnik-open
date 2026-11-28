package io.lumnik.hub.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #2159: a fused column ranks its sources in the order today's SQL sorts them, {@code ORDER BY <order()> value}, and
 * PostgreSQL itself is the judge — the rank is never re-derived from a description of that order.
 */
@QuarkusTest
class EntityFusionRankIT {

  @Inject @DataSource("admin") AgroalDataSource adminDs;

  static Stream<Arguments> orders() {
    List<List<Integer>> times = Arrays.asList(null, List.of(0, 2), List.of(1));
    List<Integer> preferred = Arrays.asList(null, 0, 2, 4);
    List<Arguments> cases = new ArrayList<>();
    for (List<Integer> t : times) for (Integer p : preferred) cases.add(Arguments.of(t, p));
    return cases.stream();
  }

  @ParameterizedTest(name = "[{index}] times {0}, preferred {1}")
  @MethodSource("orders")
  void the_rank_is_the_order_postgres_sorts_the_sources_in(List<Integer> times, Integer preferred) throws Exception {
    EntityViewCompiler.Fusion f = fusion(times, preferred, "t0", "t1", "t2", "t3", "t4");
    assertThat(f.ranked()).isEqualTo(postgresOrder(f, 5));
  }

  @Test
  void eleven_sources_rank_by_number_not_text() throws Exception {
    String[] tables = IntStream.range(0, 11).mapToObj(i -> "s" + i).toArray(String[]::new);
    EntityViewCompiler.Fusion f = fusion(null, 10, tables);
    assertThat(f.ranked()).containsExactly(10, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9).isEqualTo(postgresOrder(f, 11));
  }

  @Test
  void an_unmapped_source_has_no_rank() {
    EntityViewCompiler.Fusion f = fusion(null, null, "a", null, "c");
    assertThat(f.ranked()).containsExactly(0, 2);
  }

  private static EntityViewCompiler.Fusion fusion(List<Integer> times, Integer preferred, String... holders) {
    return new EntityViewCompiler.Fusion(times == null ? null : "timestamptz", times, preferred, true, "UTC",
        Arrays.asList(holders));
  }

  /** Today's order() with {@code _ord} as the ordinal itself, then the value term (the ordinal again, a tie-break). */
  private List<Integer> postgresOrder(EntityViewCompiler.Fusion f, int n) throws Exception {
    String order = ReferenceFusion.of(f).order().replace("_ord", "o");
    String ordinals = String.join(",", IntStream.range(0, n).mapToObj(String::valueOf).toList());
    List<Integer> out = new ArrayList<>();
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT o FROM unnest(ARRAY[" + ordinals + "]) o ORDER BY " + order + "o")) {
      while (rs.next()) out.add(rs.getInt(1));
    }
    return out;
  }
}
