package io.lumnik.hub.ask;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** The HAVING rule is read only by a question that filters on a total (#2116). */
class AggregateFilterIntentTest {

    @ParameterizedTest
    @ValueSource(strings = {
        // a balance word
        "Quelles écritures ne sont pas équilibrées ?", "Quelles écritures sont déséquilibrées ?",
        "Quelle écriture n'est pas équilibrée ?", "Les écritures non équilibrées",
        // the four agreements: masculine singular and plural too
        "Quel document est déséquilibré ?", "Quels comptes sont déséquilibrés ?", "Quel journal n'est pas équilibré ?",
        "Quels comptes ne sont pas équilibrés ?","Which entries do not balance?",
        "Which entries don't balance?", "List the unbalanced entries", "Which entries are not balanced?",
        "Which entries are out of balance?",
        // a total, a sum, compared
        "Quelles écritures ont un total des débits différent du total des crédits ?",
        "Quelles écritures ont une différence non nulle entre le total des débits et le total des crédits ?",
        "Quelles sont les écritures dont le total débit n'est pas égal au total crédit ?",
        "Quels clients ont une somme des factures supérieure à 1000 ?",
        "Which customers have a total amount greater than 1000?", "Which entries have a sum of debits that differs from the sum of credits?",
        "Quels comptes ont un TOTAL inférieur à zéro ?"})
    void a_filter_on_a_total_is_one(String q) {
        assertThat(AggregateFilterIntent.in(q)).as(q).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // a comparison alone filters rows, not a total
        "Quelles écritures ont un débit différent du crédit ?", "Quelles lignes ont un montant supérieur à 1000 ?",
        "Which orders have an amount greater than 1000?", "Les articles dont le prix est différent de 10",
        // a total alone is not filtered
        "Pour chaque écriture, quelle est la différence entre le total des débits et le total des crédits ?",
        "Quel est le total des débits ?", "What is the total revenue?", "Somme des crédits par journal",
        // a balance that is a column, not a check
        "Quel est le solde du compte 411 ?", "What is the balance of account 411?"})
    void a_comparison_alone_or_a_total_alone_is_not_one(String q) {
        assertThat(AggregateFilterIntent.in(q)).as(q).isFalse();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    void a_missing_question_is_not_one(String q) {
        assertThat(AggregateFilterIntent.in(q)).isFalse();
        assertThat(AggregateFilterIntent.comparesRows(q)).isFalse();
    }

    /** #2186: a comparison with no total word beside it, nor a balance, compares rows. */
    @ParameterizedTest
    @ValueSource(strings = {
        "Liste les codes produit des commandes de plus de 1500 EUR, de A à Z.",
        "Quelles lignes ont un montant supérieur à 1000 ?", "Which orders have an amount greater than 1000?",
        "Les commandes qui dépassent 500 EUR", "Quels produits ont une valeur commandée de plus de 1500 EUR ?"})
    void a_comparison_without_a_total_compares_rows(String q) {
        assertThat(AggregateFilterIntent.comparesRows(q)).as(q).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Quels produits ont une valeur commandée de plus de 1500 EUR au total ?",
        "Which products have a total order value greater than 1500?", "Quels clients ont une somme des factures supérieure à 1000 ?",
        "Quelles écritures sont déséquilibrées ?", "Quelle est la valeur commandée par produit ?"})
    void a_total_a_balance_or_no_comparison_compares_no_rows(String q) {
        assertThat(AggregateFilterIntent.comparesRows(q)).as(q).isFalse();
    }
}
