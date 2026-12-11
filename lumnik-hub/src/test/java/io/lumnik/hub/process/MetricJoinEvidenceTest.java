package io.lumnik.hub.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.entity.EntityFormulaCitation;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.metric.StoredCitation.Unfolded;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #2303 on a row of an Entity joining a metric (#2288): a joined formula is cited unfolded from the stored citation of
 * the definition version the row read; a citation written before #2303 (no {@code reads}) cites it as written; with no
 * citation, neither unit nor definition is known.
 */
class MetricJoinEvidenceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The stored citation of a rate by client: a filtered count over a count, its formula naming both. */
    private static final String CITATION = """
        {"title": "Taux de litige", "grouped": true, "measures": [
          {"column": "commandes", "unit": null, "expression": "count(rows)", "definition": "count(rows), by client"},
          {"column": "en_litige", "unit": null, "expression": "count(rows) filter (status~litige)",
           "definition": "count(rows) filter (status~litige), by client"},
          {"column": "taux", "unit": "%", "expression": "formula((en_litige / commandes) * 100)",
           "definition": "formula((en_litige / commandes) * 100), by client", "reads": ["en_litige", "commandes"]}]}""";

    private static final EntityManifest.MetricJoin JOIN = new EntityManifest.MetricJoin("disputes",
        new LinkedHashMap<>(Map.of("client", "client")), new LinkedHashMap<>(Map.of("taux", "taux_litige")));

    private static final Map<String, Object> ROW = Map.of("client", "C-1", "taux_litige", new BigDecimal("28.6"));

    private static Map<String, Object> only(StoredCitation citation) {
        List<Map<String, Object>> values = MetricJoinEvidence.values(citation, JOIN, Set.of("taux_litige"), ROW,
            new JoinedWindows.Memo());
        assertThat(values).hasSize(1);
        return values.getFirst();
    }

    @Test
    void aJoinedFormulaIsCitedUnfolded() {
        Map<String, Object> v = only(StoredCitation.parse("disputes", CITATION));
        assertThat(v).containsEntry("column", "taux_litige").containsEntry("measure", "taux")
            .containsEntry("value", new BigDecimal("28.6")).containsEntry("unit", "%")
            .containsEntry("definition", "formula((en_litige / commandes) * 100); "
                + "en_litige = count(rows) filter (status~litige); commandes = count(rows); over: by client");
        // #2369: the parts it joins, in its order, as a decision on the metric hands them (#2362)
        assertThat(v).containsEntry("parts", List.of("formula((en_litige / commandes) * 100)",
            "en_litige = count(rows) filter (status~litige)", "commandes = count(rows)", "over: by client"));
    }

    @Test
    void aCitationFromBeforeCitesItsFormulaAsWritten() throws Exception {
        ObjectNode old = (ObjectNode) JSON.readTree(CITATION);
        ((ObjectNode) old.path("measures").get(2)).remove("reads");
        assertThat(only(StoredCitation.parse("disputes", old.toString())))
            .containsEntry("definition", "formula((en_litige / commandes) * 100), by client")
            .doesNotContainKey("parts");
    }

    @Test
    void noCitationKnowsNeitherUnitNorDefinition() {
        Map<String, Object> v = only(null);
        assertThat(v).containsEntry("unit", null).containsEntry("definition", null)
            .containsEntry("value", new BigDecimal("28.6")).doesNotContainKey("parts");
    }

    // ── a joined window (#2304) ──────────────────────────────────────────────────────────────────

    private static final String GROWTH = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata:
          name: croissance
        spec:
          scope: ventes
          title: Croissance par famille
          source: { entity: ligne }
          materialize: true
          by: [famille]
          measures:
            ca: { sum: "greatest(montant_ht, 0)", unit: EUR }
          periods:
            trimestre:
              on: date_piece
              period: quarter
              compare: to_date
              measures: [ca]
              formulas:
                croissance_ca: { formula: "round((ca_current - ca_previous) / ca_previous * 100, 1)", unit: "%" }
        """;

    private static final StoredCitation GROWTH_CITATION = StoredCitation.of(MetricValidator.validate(
        MetricManifestParser.INSTANCE.parse(GROWTH), new EntityColumns("ligne", Set.of("ventes"),
            Map.of("famille", "text", "montant_ht", "numeric", "date_piece", "date"), Map.of(), Set.of(),
            "Europe/Paris")));

    private static final EntityManifest FAMILLE = new EntityManifestParser().parse("""
        kind: Entity
        name: Famille
        match: [famille]
        scopes: [ventes]
        sources:
          - table: t_familles
            map: { famille: famille }
        joins:
          - metric: croissance
            on: { famille: famille }
            map:
              trimestre_ca_current: t_now
              trimestre_ca_previous: t_before
              trimestre_days: t_days
              trimestre_croissance_ca: t_growth
              ca: ca_plain
        formulas:
          decline: { formula: "t_now - t_before", unit: EUR }
          plain: { formula: "ca_plain * 2", unit: EUR }
        """);

    private static final String WINDOWS = """
        {"trimestre": {"current_start": "2026-10-01", "current_end": "2026-11-10", "previous_start": "2026-07-01",
         "previous_end": "2026-08-10", "days": 40, "coverage_as_of": "2026-11-10T17:00:00Z"}}""";
    private static final String SAID = "; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), "
        + "40 complete days, coverage 2026-11-10T17:00:00Z";
    private static final String CURRENT_RULE = "sum(greatest(montant_ht, 0)), by famille; over date_piece, the quarter to "
        + "date (Europe/Paris): ca over the current window";

    private static Map<String, Object> famille(String windows) {
        Map<String, Object> row = new HashMap<>();
        row.put("t_now", new BigDecimal("41200.00"));
        row.put("t_before", new BigDecimal("52900.00"));
        row.put("t_days", 40L);
        row.put("ca_plain", new BigDecimal("93400.00"));
        row.put("t_growth", new BigDecimal("-22.1"));
        row.put("decline", new BigDecimal("-11700.00"));
        row.put("_croissance_windows", windows);
        return row;
    }

    private static List<Map<String, Object>> joined(Set<String> read, Map<String, Object> row) {
        return MetricJoinEvidence.values(GROWTH_CITATION, FAMILLE.metricJoins().getFirst(), read, row,
            new JoinedWindows.Memo());
    }

    @Test
    void aJoinedWindowValueIsCitedWithItsWindow() throws Exception {
        List<Map<String, Object>> values = joined(Set.of("t_now", "t_days"), famille(WINDOWS));
        assertThat(values).extracting(v -> v.get("column")).containsExactly("t_now", "t_days");
        assertThat(values.getFirst()).containsEntry("definition", CURRENT_RULE + SAID);
        assertThat(values.getFirst().keySet()).containsExactly("column", "measure", "value", "unit", "definition", "window");
        assertThat((JsonNode) JSON.valueToTree(values.getFirst().get("window"))).isEqualTo(JSON.readTree("""
            {"entry": "trimestre", "current_start": "2026-10-01", "current_end": "2026-11-10",
             "previous_start": "2026-07-01", "previous_end": "2026-08-10", "days": 40,
             "coverage_as_of": "2026-11-10T17:00:00Z"}"""));
        assertThat((String) values.get(1).get("definition")).endsWith(SAID);
    }

    @Test
    void aWindowsColumnWithoutAWindowInTheRowIsCitedByItsRuleAlone() {
        for (Object windows : new Object[] {null, "{}", "{\"trimestre\": null}", "not json"}) {
            Map<String, Object> value = joined(Set.of("t_now"), famille((String) windows)).getFirst();
            assertThat(value).containsEntry("definition", CURRENT_RULE).doesNotContainKey("window");
        }
        Map<String, Object> noColumn = famille(null);
        noColumn.remove("_croissance_windows");
        assertThat(joined(Set.of("t_now"), noColumn).getFirst()).doesNotContainKey("window");
    }

    /**
     * #2369: a joined periods formula hands its parts as a decision on the metric does (#2362): its entry's rule last,
     * with the window its row was read with — one part, so another entry's window is never taken for this one's.
     */
    @Test
    void aJoinedPeriodsFormulaCarriesItsWindowInItsLastPart() {
        Map<String, Object> value = joined(Set.of("t_growth"), famille(WINDOWS)).getFirst();
        @SuppressWarnings("unchecked")
        List<String> parts = (List<String>) value.get("parts");
        assertThat(parts).startsWith("formula(round(((trimestre_ca_current - trimestre_ca_previous) / "
            + "trimestre_ca_previous) * 100, 1))").last().asString().endsWith(SAID);
        assertThat(String.join("; ", parts)).isEqualTo(value.get("definition"));
        assertThat(joined(Set.of("t_now"), famille(WINDOWS)).getFirst()).as("a side, cited whole")
            .doesNotContainKey("parts");
    }

    @Test
    void aJoinedValueOutsideAnyWindowIsUnchanged() {
        Map<String, Object> value = joined(Set.of("ca_plain"), famille(WINDOWS)).getFirst();
        assertThat(value.keySet()).containsExactly("column", "measure", "value", "unit", "definition");
        assertThat((String) value.get("definition")).doesNotContain("current [");
    }

    @Test
    void aFormulaOverAWindowCarriesThatWindow() throws Exception {
        Set<String> read = FAMILLE.withFormulaOperands(Set.of("decline"));
        Map<String, StoredCitation> byMetric = Map.of("croissance", GROWTH_CITATION);
        Map<String, Unfolded> definitions = EntityFormulaCitation.unfoldings(FAMILLE, read, byMetric);
        Map<String, Object> value = EntityFormulaCitation.valuesOf(FAMILLE, read, famille(WINDOWS), definitions,
                byMetric, new JoinedWindows.Memo())
            .getFirst();
        // #2369: cited whole, no parts: its last part is no window's rule, the window belongs to t_now
        assertThat(value.keySet()).containsExactly("column", "value", "unit", "definition", "window");
        assertThat(value).containsEntry("definition", definitions.get("decline").definition() + SAID);
        assertThat(definitions.get("decline").definition()).contains("t_now ← croissance: " + CURRENT_RULE);
        assertThat(((JsonNode) JSON.valueToTree(value.get("window"))).path("entry").asText()).isEqualTo("trimestre");
    }

    @Test
    void aFormulaOutsideAnyWindowOrWithoutOneInTheRowIsUnchanged() {
        Map<String, StoredCitation> byMetric = Map.of("croissance", GROWTH_CITATION);
        Set<String> plain = FAMILLE.withFormulaOperands(Set.of("plain"));
        assertThat(EntityFormulaCitation.valuesOf(FAMILLE, plain, famille(WINDOWS),
            EntityFormulaCitation.unfoldings(FAMILLE, plain, byMetric), byMetric, new JoinedWindows.Memo()).getFirst())
            .doesNotContainKey("window");
        Set<String> read = FAMILLE.withFormulaOperands(Set.of("decline"));
        Map<String, Unfolded> definitions = EntityFormulaCitation.unfoldings(FAMILLE, read, byMetric);
        Map<String, Object> value = EntityFormulaCitation.valuesOf(FAMILLE, read, famille(null), definitions, byMetric,
                new JoinedWindows.Memo())
            .getFirst();
        assertThat(value).doesNotContainKey("window").containsEntry("definition", definitions.get("decline").definition())
            .containsEntry("parts", definitions.get("decline").parts());
    }
}
