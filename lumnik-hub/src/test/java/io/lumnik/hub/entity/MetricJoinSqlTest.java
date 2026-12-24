package io.lumnik.hub.entity;

import io.lumnik.hub.metric.Measure;
import io.lumnik.hub.metric.MetricExprParser;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifest.Across;
import io.lumnik.hub.metric.OverTime;
import io.lumnik.hub.metric.PeriodColumns;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;
import io.lumnik.hub.metric.Periods;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MetricJoinSqlTest {

  /**
   * PostgreSQL passes at most 100 arguments to a function: a join mapping 76 window columns keeps its absent values in
   * calls of at most 50 pairs each, in the join's order, joined with {@code ||} (#2304).
   */
  @Test
  void a_wide_join_keeps_its_absent_values_in_calls_of_fifty_pairs() {
    LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
    for (int i = 0; i < 16; i++) {
      measures.put("m" + i, new Measure.Aggregate("sum", MetricExprParser.parse("amount", false), "EUR"));
    }
    LinkedHashMap<String, Periods.Entry> entries = new LinkedHashMap<>();
    for (String name : List.of("trimestre", "annee")) {
      entries.put(name, new Periods.Entry(name, "due", "quarter", Periods.Compare.TO_DATE, 1,
          List.copyOf(measures.keySet()), new LinkedHashMap<>()));
    }
    MetricManifest metric = new MetricManifest("open_orders", "desk", "T", null, "AcmeOrder", List.of(),
        List.of("segment"), null, measures, true, Across.NONE, OverTime.NONE, new Periods(entries));
    Map<String, String> map = new LinkedHashMap<>();
    for (Periods.Entry entry : entries.values()) {
      for (PeriodColumn c : PeriodColumns.of(entry, Map.of(), measures)) map.put(c.column(), "e_" + c.column());
    }
    assertThat(map).hasSize(76);

    String sql = MetricJoinSql.absentObject(new EntityManifest.MetricJoin("open_orders", Map.of("segment", "segment"),
        map), metric, "w");

    List<String> calls = Arrays.asList(sql.split(" \\|\\| "));
    assertThat(calls).hasSize(2).allMatch(call -> call.startsWith("jsonb_build_object("));
    List<String> columns = List.copyOf(map.values());
    assertThat(pairsOf(calls.get(0))).as("the first call: the first 50 columns").isEqualTo(columns.subList(0, 50));
    assertThat(pairsOf(calls.get(1))).as("the second: the 26 left").isEqualTo(columns.subList(50, 76));
  }

  /** The column names a {@code jsonb_build_object(…)} call pairs, in its order: each pair opens with a quoted name. */
  private static List<String> pairsOf(String call) {
    return Arrays.stream(call.split("'e_")).skip(1).map(part -> "e_" + part.substring(0, part.indexOf('\''))).toList();
  }
}
