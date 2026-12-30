package io.lumnik.hub.ask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #2841: an empty value is never the highest, nor the lowest. */
class RankedValuesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        SELECT * FROM t ORDER BY "a" DESC LIMIT 1                | SELECT * FROM t ORDER BY "a" DESC NULLS LAST LIMIT 1
        SELECT * FROM t ORDER BY "a" desc                        | SELECT * FROM t ORDER BY "a" desc NULLS LAST
        SELECT * FROM t ORDER BY a DESC, b DESC, c               | SELECT * FROM t ORDER BY a DESC NULLS LAST, b DESC NULLS LAST, c
        SELECT rank() OVER (ORDER BY SUM(a) DESC) FROM t         | SELECT rank() OVER (ORDER BY SUM(a) DESC NULLS LAST) FROM t
        SELECT * FROM t ORDER BY a DESC NULLS FIRST LIMIT 1      | SELECT * FROM t ORDER BY a DESC NULLS LAST LIMIT 1
        SELECT * FROM t ORDER BY a DESC nulls first, b DESC      | SELECT * FROM t ORDER BY a DESC nulls LAST, b DESC NULLS LAST
        SELECT * FROM t ORDER BY a ASC NULLS FIRST LIMIT 1       | SELECT * FROM t ORDER BY a ASC NULLS LAST LIMIT 1
        SELECT * FROM t ORDER BY a NULLS FIRST                   | SELECT * FROM t ORDER BY a NULLS LAST
        SELECT "nulls", "first" FROM t WHERE a = 'nulls first'   | SELECT "nulls", "first" FROM t WHERE a = 'nulls first'
        SELECT * FROM t ORDER BY a DESC NULLS LAST               | SELECT * FROM t ORDER BY a DESC NULLS LAST
        SELECT * FROM t ORDER BY a ASC                           | SELECT * FROM t ORDER BY a ASC
        SELECT "desc", t."desc", t.desc, x AS desc FROM t        | SELECT "desc", t."desc", t.desc, x AS desc FROM t
        SELECT * FROM t WHERE a = 'order by b desc'              | SELECT * FROM t WHERE a = 'order by b desc'
        """)
    void everyOrderPutsTheEmptyValuesLast(String sql, String expected) {
        assertThat(RankedValues.emptyLast(sql, "Quelle est la commande la plus chère ?")).isEqualTo(expected);
    }

    /** The empty values first are an order like another when the question asks for it: the query keeps what it says. */
    @ParameterizedTest
    @ValueSource(strings = {
        "Liste les commandes en mettant d'abord celles sans montant",
        "Les commandes triées par montant, les montants vides en premier",
        "Trie les clients par ville, ceux dont la ville est manquante en tête",
        "Les commandes par date de livraison, non renseignées au début",
        "List the orders with the ones without an amount first",
        "Orders by amount, missing amounts at the top",
        "Orders by amount, starting with the empty ones",
        "Liste les commandes en mettant en premier celles sans montant",
        "Liste les commandes, d'abord celles qui n'ont pas de montant",
        "Orders by amount, nulls first",
        "The orders with no amount first, then the others"})
    void theEmptyValuesFirstWhenTheQuestionAsksForThem(String question) {
        String asked = "SELECT * FROM t ORDER BY a DESC NULLS FIRST, b ASC NULLS FIRST";
        assertThat(RankedValues.emptyLast(asked, question)).isEqualTo(asked);
        assertThat(RankedValues.emptyLast("SELECT * FROM t ORDER BY a DESC", question))
            .as("written nowhere, it is PostgreSQL's order, not the model's").isEqualTo("SELECT * FROM t ORDER BY a DESC NULLS LAST");
    }

    /** One of the two words alone asks for no such order. */
    @ParameterizedTest
    @ValueSource(strings = {
        "La commande la plus chère sans remise",
        "Quel client a commandé en premier ?",
        "The first orders of March",
        "Which order has no discount and the highest amount?",
        "Which is the most expensive order without a discount in the first quarter of 2026?",
        "La commande la plus chère sans remise au début de mars"})
    void anotherQuestionNeverPutsAnEmptyValueFirst(String question) {
        assertThat(RankedValues.emptyLast("SELECT * FROM t ORDER BY a DESC NULLS FIRST LIMIT 1", question))
            .isEqualTo("SELECT * FROM t ORDER BY a DESC NULLS LAST LIMIT 1");
    }

    @Test
    void noSqlStaysNoSql() {
        assertThat(RankedValues.emptyLast(null, null)).isNull();
    }
}
