package io.lumnik.hub.entity;

import static io.lumnik.hub.testsupport.EntityFormulaFixture.PAYMENTS;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.SALES;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.TAUX;
import static io.lumnik.hub.testsupport.EntityFormulaFixture.commercial;
import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.metric.StoredCitation;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #2300: an Entity formula as a reader cites it — written from its tree, then each column it reads, depth first, each
 * once, down to the metrics: a joined measure with its metric's own definition, another formula with its own, a column
 * the row holds as such. The citations are the two metrics of {@link io.lumnik.hub.testsupport.EntityFormulaFixture}, as
 * their compilation stores them.
 */
class EntityFormulaCitationTest {

    private static final String SALES_CITATION = """
        {"title": "Ventes", "grouped": true, "measures": [
          {"column": "ca", "unit": "EUR", "expression": "sum(greatest(montant_ht, 0))",
           "definition": "sum(greatest(montant_ht, 0)), by commercial"},
          {"column": "avoirs", "unit": "EUR", "expression": "sum(-least(montant_ht, 0))",
           "definition": "sum(-least(montant_ht, 0)), by commercial"}]}""";

    private static final String PAYMENTS_CITATION = """
        {"title": "Encaissé", "grouped": true, "measures": [
          {"column": "encaisse", "unit": "EUR", "expression": "sum(montant)", "definition": "sum(montant), by commercial"},
          {"column": "encaissements", "unit": null, "expression": "count(rows)",
           "definition": "count(rows), by commercial"}]}""";

    private static final Map<String, StoredCitation> CITATIONS = Map.of(
        SALES, StoredCitation.parse(SALES, SALES_CITATION),
        PAYMENTS, StoredCitation.parse(PAYMENTS, PAYMENTS_CITATION));

    private static final String CA = "ca ← ef_ventes: sum(greatest(montant_ht, 0)), by commercial";
    private static final String AVOIRS = "avoirs ← ef_ventes: sum(-least(montant_ht, 0)), by commercial";
    private static final String ENCAISSE = "encaisse ← ef_encaisse: sum(montant), by commercial";

    private static EntityManifest withFormulas(String formulas) {
        return new EntityManifestParser().parse(commercial(formulas));
    }

    /** The definition of a lone formula {@code x}, its unit EUR. */
    private static String definitionOf(String formula) {
        return EntityFormulaCitation.unfolding(withFormulas("  x: { formula: \"" + formula + "\", unit: EUR }\n"), "x",
            CITATIONS).definition();
    }

    @Test
    void aFormulaUnfoldsToItsMetrics() {
        assertThat(EntityFormulaCitation.unfolding(withFormulas(TAUX), "taux_encaisse", CITATIONS).definition()).isEqualTo(
            "formula(round((encaisse / (ca - avoirs)) * 100, 1)); encaisse ← ef_encaisse: sum(montant), by commercial; "
                + "ca ← ef_ventes: sum(greatest(montant_ht, 0)), by commercial; "
                + "avoirs ← ef_ventes: sum(-least(montant_ht, 0)), by commercial");
    }

    /**
     * Depth first: {@code net}'s own operands follow it, before {@code taux}'s next operand; {@code ca}, read by both,
     * once. Breadth first would put {@code encaisse} before {@code ca}.
     */
    @Test
    void aFormulaOverAFormulaUnfoldsItToo() {
        EntityManifest m = withFormulas("""
              net: { formula: "ca - avoirs", unit: EUR }
              taux: { formula: "round((net - encaisse) / ca * 100, 1)", unit: "%" }
            """);
        assertThat(EntityFormulaCitation.unfolding(m, "taux", CITATIONS).definition()).isEqualTo(
            "formula(round(((net - encaisse) / ca) * 100, 1)); net ← formula(ca - avoirs); " + CA + "; " + AVOIRS + "; "
                + ENCAISSE);
    }

    /**
     * #2369: the parts its definition joins, each whole, in its order: what « Chiffres composés » says once across a
     * decision's formulas. A joined measure's part holds its metric's whole definition, never cut.
     */
    @Test
    void aFormulaHandsItsPartsEachWhole() {
        EntityManifest m = withFormulas("""
              net: { formula: "ca - avoirs", unit: EUR }
              taux: { formula: "round((net - encaisse) / ca * 100, 1)", unit: "%" }
            """);
        StoredCitation.Unfolded taux = EntityFormulaCitation.unfolding(m, "taux", CITATIONS);
        assertThat(taux.parts()).containsExactly("formula(round(((net - encaisse) / ca) * 100, 1))",
            "net ← formula(ca - avoirs)", CA, AVOIRS, ENCAISSE);
        assertThat(taux.definition()).isEqualTo(String.join("; ", taux.parts()));
        assertThat(EntityFormulaCitation.unfoldings(m, Set.of("taux"), CITATIONS)).containsEntry("taux", taux);
    }

    @Test
    void aRowColumnSaysSo() {
        assertThat(definitionOf("encaisse / plafond")).isEqualTo("formula(encaisse / plafond); " + ENCAISSE
            + "; plafond ← the row");
    }

    /** A metric whose definition the row's version cannot be found: named, never a definition guessed. */
    @Test
    void aMetricWithoutItsCitationSaysSo() {
        Map<String, StoredCitation> salesOnly = new HashMap<>(Map.of(SALES, CITATIONS.get(SALES)));
        salesOnly.put(PAYMENTS, null);
        assertThat(EntityFormulaCitation.unfolding(withFormulas(TAUX), "taux_encaisse", salesOnly).definition()).isEqualTo(
            "formula(round((encaisse / (ca - avoirs)) * 100, 1)); encaisse ← ef_encaisse (no definition); " + CA + "; "
                + AVOIRS);
        assertThat(EntityFormulaCitation.unfolding(withFormulas(TAUX), "taux_encaisse", Map.of()).definition())
            .as("no citation at all").contains("encaisse ← ef_encaisse (no definition)", "ca ← ef_ventes (no definition)");
    }

    /**
     * The definition is written from the tree, never from the text: two texts that parse to one tree are one formula and
     * read the same; two trees never do.
     */
    @Test
    void twoFormulasNeverReadTheSame() {
        assertThat(new EntityManifest.Formula("ca - (avoirs)", "EUR").expr())
            .isEqualTo(new EntityManifest.Formula("ca - avoirs", "EUR").expr());
        assertThat(definitionOf("ca - (avoirs)")).isEqualTo(definitionOf("ca - avoirs"));
        assertThat(definitionOf("avoirs - ca")).isNotEqualTo(definitionOf("ca - avoirs"));
        assertThat(definitionOf("ca - avoirs - encaisse")).isNotEqualTo(definitionOf("ca - (avoirs - encaisse)"));
    }

    /** Each formula among the columns read, in their order, with its value, its declared unit and its definition. */
    @Test
    void eachFormulaReadIsCitedInTheReadOrder() {
        EntityManifest m = withFormulas(TAUX + "  net: { formula: \"ca - avoirs\", unit: EUR }\n");
        Map<String, Object> row = Map.of("commercial", "V-01", "ca", new BigDecimal("100000"),
            "net", new BigDecimal("98000"), "taux_encaisse", new BigDecimal("91.2"));
        List<Map<String, Object>> values = values(m,
            new LinkedHashSet<>(List.of("net", "commercial", "ca", "taux_encaisse")), row);

        assertThat(values).extracting(v -> v.get("column")).containsExactly("net", "taux_encaisse");
        assertThat(values.getFirst()).containsEntry("value", new BigDecimal("98000")).containsEntry("unit", "EUR")
            .containsEntry("definition", "formula(ca - avoirs); " + CA + "; " + AVOIRS);
        assertThat(values.get(1)).containsEntry("value", new BigDecimal("91.2")).containsEntry("unit", "%")
            .containsEntry("definition", EntityFormulaCitation.unfolding(m, "taux_encaisse", CITATIONS).definition());
        assertThat(values(m, new LinkedHashSet<>(List.of("commercial", "ca")), row)).as("no formula read").isEmpty();
    }

    /** The values a decision cites: each formula's definition unfolded with {@link #CITATIONS}. */
    private static List<Map<String, Object>> values(EntityManifest m, Set<String> read, Map<String, Object> row) {
        return EntityFormulaCitation.valuesOf(m, read, row, EntityFormulaCitation.unfoldings(m, read, CITATIONS),
            CITATIONS, new JoinedWindows.Memo());
    }
}
