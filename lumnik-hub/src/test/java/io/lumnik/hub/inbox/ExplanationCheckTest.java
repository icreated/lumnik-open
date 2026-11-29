package io.lumnik.hub.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.inbox.ExplanationCheck.Reason;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #2223, spec §6: the check on the model's phrase, from the decision's evidence and message only. The fixtures are the two
 * replayed scenarios' decisions (lumnik-scenario, 2026-11-29): the replenishment one and the laboratory's Q4.
 */
class ExplanationCheckTest {

    static final String STOCK = """
        {"scope":"reappro-rg1129","margin":{"value":8.0,"column":"couverture","operator":"<","threshold":15,"distance_inside":7.0},\
        "metric":{"by":["entrepot","article","libelle"],"name":"scenario_reappro_couverture_rg1129",\
        "as_of":"2026-11-29T15:44:02.061932Z","title":"Couverture de stock par article (suivie)","generation":12,\
        "computed_at":"2026-11-29T15:44:05.008676Z","definition_version":1},\
        "values":[{"unit":"j","value":8.0,"column":"couverture","definition":"formula(round(stock / conso, 1)), by entrepot, article, libelle"}],\
        "subject":{"article":"A-1002","libelle":"Roulement 6204","entrepot":"Lyon"},"disputed":0,\
        "condition":["couverture < 15"],"entered_since":{"last_outside_generation":11}}""";
    static final String STOCK_MESSAGE = "A-1002 (Roulement 6204) à Lyon: 8 jours de stock, 240 unités pour 30 par jour";

    static final String Q4 = """
        {"scope":"veille-v1129","metric":{"name":"scenario_veille_quartile_v1129","as_of":"2026-11-29T07:00:37.876051Z",\
        "title":"Lots non conformes par instrument (suivi)","generation":4,"computed_at":"2026-11-29T07:00:40.005940Z",\
        "definition_version":1},"values":[{"unit":null,"value":"Q4","column":"nc_quartile","definition":\
        "quantile(lots_nc, bounds [25, 50, 75], labels [Q4, Q3, Q2, Q1]) within site, prior headcount, null unclassified: \
        this group's class; null when unclassified"}],"subject":{"site":"Nantes","instrument":"NTE-MS-01",\
        "mise_en_service":"2017"},"disputed":0,"condition":["nc_quartile=Q4"],"entered_since":{"last_outside_generation":3}}""";
    static final String Q4_MESSAGE = "NTE-MS-01 entre en Q4 à Nantes: 34 lots non conformes sur 817";

    static final String JOINED_MESSAGE = "A-1002 à Lyon: 34/817 lots, période 2026-11";

    /** A contains condition: its operand is a number written in a text, held by no numeric leaf. */
    static final String CONTAINS = """
        {"metric":{"name":"m","generation":3},"values":[{"column":"libelle","value":"Roulement 6204","unit":null,\
        "definition":"by libelle"}],"subject":{"libelle":"Roulement 6204"},"disputed":0,"condition":["libelle~6204"]}""";

    static String disputed(int n) {
        return STOCK.replace("\"disputed\":0", "\"disputed\":" + n);
    }

    record Case(String phrase, String evidence, String message) {}

    static Case stock(String phrase) { return new Case(phrase, STOCK, STOCK_MESSAGE); }
    static Case q4(String phrase) { return new Case(phrase, Q4, Q4_MESSAGE); }
    static Case joined(String phrase) { return new Case(phrase, STOCK, JOINED_MESSAGE); }
    static Case disputedTwo(String phrase) { return new Case(phrase, disputed(2), STOCK_MESSAGE); }

    static Stream<Arguments> refused() {
        return Stream.of(
            Arguments.of(stock("9 jours de stock"), Reason.FIGURE),          // 8.0 held; 12 is the result's generation
            Arguments.of(stock("sous le seuil de 10 jours"), Reason.FIGURE),
            Arguments.of(stock("le 2026-11-29"), Reason.FIGURE),
            Arguments.of(stock("le 29/11"), Reason.FIGURE),
            Arguments.of(stock("à 16:44"), Reason.FIGURE),
            Arguments.of(stock("8-12 jours"), Reason.FIGURE),
            Arguments.of(stock("8 - 13 jours"), Reason.FIGURE),                // spaced, 13 is a figure of its own (12 is the generation)
            Arguments.of(joined("817/34 lots"), Reason.FIGURE),
            Arguments.of(joined("34-817 lots"), Reason.FIGURE),
            Arguments.of(joined("34/8 lots"), Reason.FIGURE),
            Arguments.of(joined("817 lots"), Reason.FIGURE),
            Arguments.of(joined("sur la période 11-2026"), Reason.FIGURE),
            // the quote rule reads the corpus's texts with their joined tokens blanked too: "34/817" is not "34 817"
            Arguments.of(joined("A-1002 à Lyon, 34 817 lots"), Reason.FIGURE),
            // a spaced joined token in the message is one unit too: its groups back nothing alone
            Arguments.of(new Case("817 lots", STOCK, "A-1002 à Lyon: 34 / 817 lots"), Reason.FIGURE),
            // a text that is not only a number, as Ask reads a cell, backs nothing
            Arguments.of(new Case("5 lots", STOCK.replace("\"entrepot\":\"Lyon\"", "\"entrepot\":\"+5\""), STOCK_MESSAGE),
                Reason.FIGURE),
            Arguments.of(stock("le stock_min est bas"), Reason.IDENTIFIER),
            Arguments.of(stock("l'article A-1003"), Reason.CODE),
            Arguments.of(q4("il est passé en Q3"), Reason.CLASS),
            Arguments.of(disputedTwo("8 jours de stock"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 lignes"), Reason.DISPUTE),
            Arguments.of(disputedTwo("des lignes contestées"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 lignes sans litige"), Reason.DISPUTE),
            Arguments.of(disputedTwo("aucune des 2 lignes n'est contestée"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 lignes ne sont pas contestées"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 rows, no dispute"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 rows are not disputed"), Reason.DISPUTE),
            Arguments.of(disputedTwo("without any dispute on 2 rows"), Reason.DISPUTE),
            Arguments.of(disputedTwo("2 lignes sont contestées, les autres sans litige"), Reason.DISPUTE),
            // the count stands in a clause that says the rows are disputed, not anywhere in the phrase
            Arguments.of(disputedTwo("8 lignes sont contestées ; la marge est de 2 jours"), Reason.DISPUTE),
            Arguments.of(disputedTwo("8 rows are disputed; the margin is 2 days"), Reason.DISPUTE),
            // the count must stand as a figure of its own, not inside a joined token
            Arguments.of(new Case("2 / 34 lignes contestées", disputed(2), "A-1002: 2 / 34 lignes"), Reason.DISPUTE),
            Arguments.of(stock(""), Reason.EMPTY),
            Arguments.of(stock("   "), Reason.EMPTY),
            Arguments.of(stock("x".repeat(ExplanationCheck.MAX_LENGTH + 1)), Reason.LENGTH));
    }

    @ParameterizedTest
    @MethodSource
    void refused(Case c, Reason reason) {
        assertThat(ExplanationCheck.refusal(c.phrase(), c.evidence(), c.message())).contains(reason);
    }

    static Stream<Case> accepted() {
        return Stream.of(
            stock("A-1002 à Lyon : 8 jours de stock, 7 sous le seuil de 15"),
            stock("8,0 jours"),
            stock("8 jours"),
            stock("240 unités pour 30 par jour"),
            stock("le Roulement 6204 à Lyon"),
            stock("la décision prendrait fin à `couverture >= 15`"),
            q4("il est en Q4"),
            q4("NTE-MS-01 compte 34 lots non conformes sur 817"),
            joined("34/817 lots"),
            joined("34 / 817 lots"),
            joined("sur la période 2026-11"),
            disputedTwo("2 lignes sont contestées"),
            disputedTwo("2 rows are disputed"),
            stock("1. A-1002 à Lyon : 8 jours.\n2. Fin à 15 jours ou plus."),
            // French spacing around a colon or a dash keeps two figures two figures (code review)
            q4("NTE-MS-01, mis en service en 2017 : 34 lots non conformes sur 817"),
            stock("seuil 15 - 7 jours de marge"),
            // every number operand of the condition is the evidence's, a contains' too
            new Case("le libellé contient 6204", CONTAINS, "m"),
            // a backticked key of the evidence is a word of it
            stock("le champ `disputed` vaut 0"),
            // an ordinal and a short abbreviation are neither a code nor an identifier
            q4("NTE-MS-01 entre en Q4, le 4e quartile, à Nantes"),
            stock("8 jours, e.g. sous le seuil de 15"),
            stock("8 jours ".repeat(ExplanationCheck.MAX_LENGTH / 8)));   // exactly the limit
    }

    @ParameterizedTest
    @MethodSource
    void accepted(Case c) {
        assertThat(ExplanationCheck.refusal(c.phrase(), c.evidence(), c.message())).isEmpty();
    }

    @Test
    void theEvidenceOfAMetricDecisionIsExplainable() {
        assertThat(ExplanationCheck.explainable(STOCK)).isTrue();
        assertThat(ExplanationCheck.explainable(Q4)).isTrue();
        assertThat(ExplanationCheck.explainable(disputed(2))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[]", "{}", "not json", "2"})
    void anythingElseIsNot(String evidence) {
        assertThat(ExplanationCheck.explainable(evidence)).isFalse();
    }

    @Test
    void norANullNoMetricOrAnUnreadableDisputedCount() {
        assertThat(ExplanationCheck.explainable(null)).isFalse();
        assertThat(ExplanationCheck.explainable(STOCK.replace("\"metric\":", "\"metrique\":"))).isFalse();
        assertThat(ExplanationCheck.explainable(STOCK.replace("\"disputed\":0,", ""))).isFalse();
        assertThat(ExplanationCheck.explainable(STOCK.replace("\"disputed\":0", "\"disputed\":\"2\""))).isFalse();
        assertThat(ExplanationCheck.explainable(STOCK.replace("\"disputed\":0", "\"disputed\":-1"))).isFalse();
        assertThat(ExplanationCheck.explainable(STOCK.replace("\"disputed\":0", "\"disputed\":1.5"))).isFalse();
    }

    @Test
    void theWireNamesAreLowerCase() {
        assertThat(Stream.of(Reason.values()).map(Reason::wire)).containsExactly(
            "empty", "length", "figure", "identifier", "code", "class", "dispute", "evidence");
    }
}
