package io.lumnik.hub.process;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.metric.StoredCitation;
import java.math.BigDecimal;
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
        List<Map<String, Object>> values = MetricJoinEvidence.values(citation, JOIN, Set.of("taux_litige"), ROW);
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
    }

    @Test
    void aCitationFromBeforeCitesItsFormulaAsWritten() throws Exception {
        ObjectNode old = (ObjectNode) JSON.readTree(CITATION);
        ((ObjectNode) old.path("measures").get(2)).remove("reads");
        assertThat(only(StoredCitation.parse("disputes", old.toString())))
            .containsEntry("definition", "formula((en_litige / commandes) * 100), by client");
    }

    @Test
    void noCitationKnowsNeitherUnitNorDefinition() {
        Map<String, Object> v = only(null);
        assertThat(v).containsEntry("unit", null).containsEntry("definition", null)
            .containsEntry("value", new BigDecimal("28.6"));
    }
}
