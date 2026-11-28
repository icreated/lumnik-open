package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SchemaCard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The distribution rule is read only by a question that asks for a class headcount or a class's share, over a card
 * holding the distribution it names (#2161): an ordinary "how many" keeps counting.
 */
class DistributionIntentTest {

    static final String PRODUCTS_ABC = "connector.metric_products_abc";
    static final String CANONICAL =
        "Combien de produits sont en A, B et C, et quelle part de la valeur porte chaque classe ?";

    @ParameterizedTest
    @ValueSource(strings = {
        CANONICAL, "Combien de produits en A ?", "Quelle est la répartition ABC des produits ?",
        "How many products are in A, B and C, and what share of the value does each class carry?",
        "How many products are in class B?",
        // all in capitals: no label token is read, the class word still is
        "HOW MANY PRODUCTS ARE IN CLASS B?", "COMBIEN DE PRODUITS PAR CLASSE ?"})
    void a_class_headcount_or_share_is_one(String q) {
        assertThat(DistributionIntent.in(q, productsAbc(List.of(), true))).as(q).singleElement().satisfies(a -> {
            assertThat(a.table().name()).isEqualTo(PRODUCTS_ABC);
            assertThat(a.degree()).isEqualTo(DistributionIntent.Degree.DISTRIBUTION);
        });
    }

    /** A class named without a quantity word asks which groups it holds: the class filter shows the class. */
    @ParameterizedTest
    @ValueSource(strings = {"Quels produits sont en A ?", "Liste les produits de la classe B", "Which products are in C?",
        // a bare label that is no class fires it too: AcrossAskClosedIT measures that it leads nowhere
        "Liste les numéros des commandes au statut BROUILLON, de A à Z.",
        // "parts" is the products in an ERP, never a quantity: "part" is, and English says "share"
        "Which parts are in A?"})
    void a_class_named_alone_is_a_class_filter(String q) {
        assertThat(DistributionIntent.in(q, productsAbc(List.of(), true))).as(q).singleElement().satisfies(a -> {
            assertThat(a.table().name()).isEqualTo(PRODUCTS_ABC);
            assertThat(a.degree()).isEqualTo(DistributionIntent.Degree.CLASS_FILTER);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Combien de commandes y a-t-il ?", "Quelles commandes sont en brouillon ?",
        // a capital that is a label, as the first word, opening a sentence, or before an apostrophe
        "A combien s'élève la valeur des commandes ?", "C'est combien, la commande SO-000001 ?",
        "Combien de commandes ? A Paris.", "Combien de produits en A’ ?",
        // a label inside a word or a code: a letter or a digit touches it
        "Quelle part du CA porte le produit P-1008 ?", "Combien de clients B2B ?", "Combien de commandes TTC ?",
        "Combien de commandes du produit P-1008A ?",
        // a label in another case is a word
        "How many orders are a draft?",
        // a question in capitals has no case to tell a label from a word
        "COMBIEN DE COMMANDES Y A-T-IL ?", "HOW MANY ORDERS ARE A DRAFT?",
        // a capital before a capitalised word: an unaccented à before a name
        "Combien de commandes livrées A Paris ?",
        // a class this distribution does not declare
        "Combien de produits en D ?"})
    void any_other_question_is_not_one(String q) {
        assertThat(DistributionIntent.in(q, productsAbc(List.of(), true))).as(q).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void a_missing_question_is_not_one(String q) {
        assertThat(DistributionIntent.in(q, productsAbc(List.of(), true))).isEmpty();
    }

    @Test
    void a_card_without_a_distribution_has_none_to_ask() {
        assertThat(DistributionIntent.in(CANONICAL, productsAbc(List.of(), false))).isEmpty();
    }

    /** Two cuts on one scope: the rule lists each one the question asks for, once, in card order. */
    @Test
    void eachDistributionAskedHasItsLine() {
        SchemaCard card = new SchemaCard("desk", List.of(
            metric(PRODUCTS_ABC, "abc_class", List.of("A", "B", "C"), List.of(), true),
            metric("connector.metric_products_pareto", "pareto_class", List.of("HEAD", "TAIL"), List.of(), true)));

        assertThat(DistributionIntent.in("Combien de produits en A ?", card))
            .extracting(a -> a.table().name()).containsExactly(PRODUCTS_ABC);
        assertThat(DistributionIntent.in("Combien de produits par classe ?", card))
            .extracting(a -> a.table().name())
            .containsExactly(PRODUCTS_ABC, "connector.metric_products_pareto");

        String prompt = AskToSqlAgent.sqlPrompt(card, "Combien de produits par classe ?");
        assertThat(prompt.lines().filter(l -> l.startsWith("  \"connector\".\"metric_products_abc\", one row per ")))
            .hasSize(1);
        assertThat(prompt.lines().filter(l -> l.startsWith("  \"connector\".\"metric_products_pareto\", one row per ")))
            .hasSize(1);
        // another metric holds the key too, but its rows are groups: never the table of rows counted by class
        assertThat(prompt).doesNotContain("The rows of another table");
        assertThat(AskToSqlAgent.sqlPrompt(card, "Combien de produits en A ?"))
            .doesNotContain("\"metric_products_pareto\", one row per ");

        // a class word alone: one class-filter line, an example per distribution, in card order
        assertThat(AskToSqlAgent.sqlPrompt(card, "Quels produits par classe ?").lines()
            .filter(l -> l.startsWith("- When the question asks which "))).singleElement().asString()
            .contains("WHERE \"abc_class\" = '<class>'; SELECT \"code\", \"pareto_class\" FROM "
                + "\"connector\".\"metric_products_pareto\" WHERE \"pareto_class\" = '<class>'");
    }

    /** The demo's quartiles: a class labelled Q4, Q3, Q2, Q1. */
    static SchemaCard productsQuartile() {
        return new SchemaCard("desk", List.of(metric("connector.metric_products_quartile", "value_quarter",
            List.of("Q4", "Q3", "Q2", "Q1"), List.of(), true)));
    }

    /** #2193: a quartile named alone is still a class; Q1…Q4 before a four-digit year is a calendar quarter, never one. */
    @Test
    void a_quartile_label_before_a_year_is_no_class() {
        assertThat(DistributionIntent.in("Combien d'articles en Q4 ?", productsQuartile())).singleElement()
            .extracting(DistributionIntent.Asked::degree).isEqualTo(DistributionIntent.Degree.DISTRIBUTION);
        for (String q : List.of("Combien de commandes au Q3 2026 ?", "Combien de commandes au Q4 2026 ?",
                "Combien de commandes au Q3 0000 ?", "Combien de commandes au Q3\u00a02026 ?"))
            assertThat(DistributionIntent.in(q, productsQuartile())).as(q).isEmpty();
    }

    /** The demo's metric as its card lists it, its class labelled A, B and C; {@code distributed}, the card holds the cut. */
    static SchemaCard productsAbc(List<String> within, boolean distributed) {
        return new SchemaCard("desk", List.of(metric(PRODUCTS_ABC, "abc_class", List.of("A", "B", "C"), within,
            distributed)));
    }

    private static SchemaCard.Table metric(String table, String label, List<String> labels, List<String> within,
                                           boolean distributed) {
        List<String> read = List.of(label, label + "_count", label + "_count_share", label + "_share");
        List<SchemaCard.Column> columns = new ArrayList<>();
        for (String w : within) columns.add(new SchemaCard.Column(w, "text", w));
        columns.add(new SchemaCard.Column("code", "text", "code"));
        columns.add(new SchemaCard.Column("order_value", "numeric", "order_value"));
        columns.add(new SchemaCard.Column(label, "text", label, "this group's class", null, labels));
        for (String c : read.subList(1, read.size())) columns.add(new SchemaCard.Column(c, "numeric", c));
        List<String> measures = new ArrayList<>(List.of("order_value"));
        measures.addAll(read);
        return new SchemaCard.Table(table, "Valeur commandée par produit", columns, "declared metric", List.of(),
            false, measures, distributed ? List.of(new SchemaCard.Distribution(label, within, read)) : List.of());
    }
}
