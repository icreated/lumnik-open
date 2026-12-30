package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SchemaCard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.stream.Collectors;

import static io.lumnik.hub.ask.SqlPromptTest.flat;
import static org.assertj.core.api.Assertions.assertThat;

/** #2841: « depuis mars 2026 » has one bound. The words that open a date, and the bound each gives. */
class OpenDatesTest {

    private static final SchemaCard CARD = new SchemaCard("s", List.of());

    private static String opens(String question) {
        return OpenDates.read(question).opens().stream()
            .map(o -> (o.side() == OpenDates.Side.FROM ? ">=" : "<") + o.bound()).collect(Collectors.joining(" "));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        Combien de commandes depuis mars 2026 ?              | >=2026-03-01
        Combien de commandes DEPUIS MARS 2026 ?              | >=2026-03-01
        depuis le 1er octobre 2026                           | >=2026-10-01
        depuis le 2026-03-01                                 | >=2026-03-01
        depuis le mois de mars 2026                          | >=2026-03-01
        depuis le début de mars 2026                         | >=2026-03-01
        depuis fin mars 2026                                 | >=2026-04-01
        à partir de mars 2026                                | >=2026-03-01
        à partir du 4 juillet 2026                           | >=2026-07-04
        à partir d'octobre 2026                              | >=2026-10-01
        dès mars 2026                                        | >=2026-03-01
        since March 2026                                     | >=2026-03-01
        orders since the 4th of July 2026                    | >=2026-07-04
        starting in March 2026                               | >=2026-03-01
        starting from March 2026                             | >=2026-03-01
        from March 2026 onwards                              | >=2026-03-01
        How many orders from March 2026 on?                  | >=2026-03-01
        How many orders from March 2026 on were late?        | >=2026-03-01
        commandes de plus de 2000 euros depuis mars 2026     | >=2026-03-01
        chiffre d'affaires par trimestre depuis mars 2026    | >=2026-03-01
        revenue per quarter since Q1 2026                    | >=2026-01-01
        commandes par mois avant octobre 2026                | <2026-10-01
        orders since March 2026 that may be late             | >=2026-03-01
        depuis le T3 2026                                    | >=2026-07-01
        since Q4 2026                                        | >=2026-10-01
        après mars 2026                                      | >=2026-04-01
        après le 4 juillet 2026                              | >=2026-07-05
        after December 2026                                  | >=2027-01-01
        after July 2, 2026                                   | >=2026-07-03
        après le troisième trimestre 2026                    | >=2026-10-01
        avant octobre 2026                                   | <2026-10-01
        avant le 1er octobre 2026                            | <2026-10-01
        before October 2026                                  | <2026-10-01
        avant le T3 2026                                     | <2026-07-01
        jusqu'à juin 2026                                    | <2026-07-01
        jusqu’à fin juin 2026                                | <2026-07-01
        jusqu'en juin 2026                                   | <2026-07-01
        jusqu'au 30 juin 2026                                | <2026-07-01
        until June 2026                                      | <2026-07-01
        up to the end of June 2026                           | <2026-07-01
        depuis mars 2026 jusqu'à juin 2026                   | >=2026-03-01 <2026-07-01
        from March 2026 to June 2026                         | >=2026-03-01 <2026-07-01
        du 2026-03-01 au 2026-06-30                          | >=2026-03-01 <2026-07-01
        de mars 2026 à juin 2026                             | >=2026-03-01 <2026-07-01
        après mars 2026 et avant juin 2026                   | >=2026-04-01 <2026-06-01
        """)
    void theWordsBeforeADateOpenIt(String question, String expected) {
        assertThat(opens(question)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        Combien de commandes en mars 2026 ?
        les commandes de mars 2026
        orders from March 2026
        les commandes du 4 juillet 2026
        les chiffres des mars 2026
        en juillet 2026 après le 4
        les 10 jours après le 4 juillet 2026
        within 30 days after July 4, 2026
        la semaine avant le 4 juillet 2026
        after 2026-07-02T08:00
        après le 2026-07-02 à 8h
        depuis 2025
        depuis mars
        les commandes « depuis » mars 2026
        invoices from March 2026 on account 4010
        Compare les commandes avant et après mars 2026
        orders before or after March 2026
        depuis le 4 mars jusqu'au 10 juin 2026
        depuis mars jusqu'à juin 2026
        depuis mars 2026 jusqu'à fin 2026
        orders since May until June 2026
        depuis le T1 jusqu'à juin 2026
        depuis le premier trimestre jusqu'à juin 2026
        depuis le 01/03/2026 jusqu'à juin 2026
        """)
    void otherDatesKeepTheirQuestion(String question) {
        assertThat(opens(question)).isEmpty();
    }

    /** The month is stated with its one bound, and never with both. */
    @Test
    void anOpenedMonthIsStatedWithItsOneBound() {
        String prompt = flat(AskToSqlAgent.sqlPrompt(CARD, "Combien de commandes depuis mars 2026 ?"));
        assertThat(prompt).contains("In this question, \"depuis mars 2026\" means >= '2026-03-01', and nothing else: "
            + "there is no end date.").doesNotContain("2026-04-01");
        assertThat(flat(AskToSqlAgent.sqlPrompt(CARD, "Combien de commandes avant octobre 2026 ?")))
            .contains("\"avant octobre 2026\" means < '2026-10-01', and nothing else: there is no start date.")
            .doesNotContain("2026-11-01");
    }

    @Test
    void anOpenedQuarterIsStatedOnce() {
        assertThat(DateIntent.in("depuis le T3 2026")).isTrue();
        assertThat(flat(AskToSqlAgent.sqlPrompt(CARD, "depuis le T3 2026")))
            .contains("\"depuis le T3 2026\" means >= '2026-07-01'").doesNotContain("2026-10-01");
    }

    /** Beside an opened date, a month named whole keeps both its bounds. */
    @Test
    void theOtherDatesKeepTheirFigures() {
        assertThat(flat(AskToSqlAgent.sqlPrompt(CARD, "commandées depuis mars 2026 et livrées en juin 2026")))
            .contains("means >= '2026-03-01'").contains("June 2026 is >= '2026-06-01' AND < '2026-07-01'")
            .doesNotContain("'2026-04-01'");
    }
}
