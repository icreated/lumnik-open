package io.lumnik.hub.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2176: a read of a fused view's {@code _conflicts} is grouped sorted, never hashed. Hashing is cheaper only on the
 * planner's estimate, and an ordering filter it cannot estimate (the {@code CASE}-shaped one) turned that into a serial
 * scan, 3× slower than the parallel sorted plan. Sorting is made dear here ({@code enable_sort = off}), so the planner
 * hashes whenever it may: the sorted grouping it still picks proves it may not, whatever the data size.
 */
@QuarkusTest
class EntityFusionGroupingPlanIT {

  private static final String VIEW = "connector.\"v_gpcustomer\"";
  private static final String MANIFEST = """
      kind: Entity
      name: GpCustomer
      match: [code]
      sources:
        - table: t_gp_a
          map: { code: code, name: name }
        - table: t_gp_b
          map: { code: code, name: name }
      """;

  private static final String ONE_SOURCE_VIEW = "connector.\"v_gpsolo\"";
  private static final String ONE_SOURCE = """
      kind: Entity
      name: GpSolo
      match: [code]
      sources:
        - table: t_gp_a
          map: { code: code, name: name }
      """;

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Inject @DataSource("admin") AgroalDataSource adminDs;

  @BeforeEach
  void compileTheView() throws Exception {
    dropFixtures();
    EntityManifest m = new EntityManifestParser().parse(MANIFEST);
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("CREATE TABLE connector.t_gp_a (code text, name text)");
      st.execute("CREATE TABLE connector.t_gp_b (code text, name text)");
      st.execute("INSERT INTO connector.t_gp_a SELECT 'C-' || g, 'Name ' || g FROM generate_series(1, 200) g");
      st.execute("INSERT INTO connector.t_gp_b SELECT 'C-' || g, CASE WHEN g % 10 = 0 THEN 'Other ' || g ELSE 'Name ' || g END"
          + " FROM generate_series(1, 200) g");
      st.execute("ANALYZE connector.t_gp_a");
      st.execute("ANALYZE connector.t_gp_b");
      for (String sql : new EntityViewCompiler().buildStatements(m, EntityViewCompiler.sources(c, m))) st.execute(sql);
    }
  }

  @AfterEach
  void dropFixtures() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      st.execute("DROP VIEW IF EXISTS " + VIEW);
      st.execute("DROP VIEW IF EXISTS " + ONE_SOURCE_VIEW);
      st.execute("DROP TABLE IF EXISTS connector.t_gp_a");
      st.execute("DROP TABLE IF EXISTS connector.t_gp_b");
    }
  }

  /**
   * The key's grouping is sorted, and fed by one sort on the key then {@code _ord}: the input sort every ordered array
   * shares (PostgreSQL 16's presorted aggregates), not one sort per group and per array.
   */
  @Test
  void a_read_of_the_conflicts_is_grouped_sorted_even_when_sorting_is_dear() throws Exception {
    JsonNode grouping = grouping(planWithSortingDear("count(*) FILTER (WHERE _conflicts <> '{}')"));
    assertThat(grouping.path("Strategy").asText()).isEqualTo("Sorted");
    List<String> sortKeys = new ArrayList<>();
    collect(grouping, "Sort Key", sortKeys);
    assertThat(sortKeys).anySatisfy(key -> assertThat(key).contains("code").contains("_ord"));
  }

  /** The switch is real, and a read that leaves {@code _conflicts} out keeps its own best plan, hashing included. */
  @Test
  void a_read_of_the_columns_only_may_still_hash() throws Exception {
    assertThat(grouping(planWithSortingDear("count(name)")).path("Strategy").asText()).isEqualTo("Hashed");
  }

  /**
   * An Entity of one source has no column two sources hold, so nothing orders its arrays: a serial read groups faster
   * by hashing, and it never had the misestimate's cost (#2176).
   */
  @Test
  void a_read_of_the_conflicts_of_one_source_may_still_hash() throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      EntityManifest m = new EntityManifestParser().parse(ONE_SOURCE);
      for (String sql : new EntityViewCompiler().buildStatements(m, EntityViewCompiler.sources(c, m))) st.execute(sql);
    }
    assertThat(grouping(planWithSortingDear("count(*) FILTER (WHERE _conflicts <> '{}')", ONE_SOURCE_VIEW))
        .path("Strategy").asText()).isEqualTo("Hashed");
  }

  /** The aggregate that groups by the match key: the fused view's own, whatever sits above or beside it. */
  private static JsonNode grouping(JsonNode plan) {
    if ("Aggregate".equals(plan.path("Node Type").asText()) && plan.path("Group Key").toString().contains("code")) {
      return plan;
    }
    for (JsonNode child : plan.path("Plans")) {
      JsonNode found = grouping(child);
      if (!found.isMissingNode()) return found;
    }
    return plan.path("no grouping");
  }

  private static void collect(JsonNode plan, String field, List<String> out) {
    if (plan.has(field)) out.add(plan.path(field).toString());
    for (JsonNode child : plan.path("Plans")) collect(child, field, out);
  }

  private JsonNode planWithSortingDear(String measure) throws Exception {
    return planWithSortingDear(measure, VIEW);
  }

  private JsonNode planWithSortingDear(String measure, String view) throws Exception {
    try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
      c.setAutoCommit(false);
      try {
        st.execute("SET LOCAL enable_sort = off");
        try (ResultSet rs = st.executeQuery("EXPLAIN (FORMAT JSON) SELECT " + measure + " FROM " + view)) {
          rs.next();
          return MAPPER.readTree(rs.getString(1)).get(0).path("Plan");
        }
      } finally {
        c.rollback();
      }
    }
  }
}
