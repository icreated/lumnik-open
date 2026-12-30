package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2841, whatever the model writes: a query that closes a date the question opens is refused before it runs, and the
 * highest value is never the empty one. The model's own reading is {@code DateLiteralAskClosedIT}'s.
 */
@QuarkusTest
class OpenDateAskIT {

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore store;
    @InjectMock @Analytic ChatPort chatPort;

    @BeforeEach
    void seed() {
        agent.seedDdl("CREATE TABLE IF NOT EXISTS connector.t_open_date_orders (order_no text, ordered_on date, amount numeric, "
            + "placed_at timestamptz)");
        agent.seedDdl("TRUNCATE connector.t_open_date_orders");
        agent.seedDdl("INSERT INTO connector.t_open_date_orders VALUES ('SO-1', '2026-03-10', 900, '2026-03-10 08:00Z'), "
            + "('SO-2', '2026-05-10', NULL, '2026-05-10 18:00Z'), ('SO-3', '2026-12-10', 300, '2026-12-10 08:00Z'), "
            + "('SO-4', '2026-02-28', 100, '2026-02-28 14:00Z')");
        store.save(7L, "open-dates", new SchemaCard("open-dates", List.of(
            new SchemaCard.Table("connector.t_open_date_orders", "orders", List.of(
                new SchemaCard.Column("order_no", "text", "order number"),
                new SchemaCard.Column("ordered_on", "date", "order date"),
                new SchemaCard.Column("placed_at", "timestamp with time zone", "order time"),
                new SchemaCard.Column("amount", "numeric", "amount"))))));
    }

    private AskResult ask(String question, String sql) {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sql).thenReturn("answered");
        return agent.ask(7L, "open-dates", question, "fr");
    }

    @Test
    void aQueryThatClosesAnOpenedDateIsRefused() {
        AskResult r = ask("Combien de commandes depuis mars 2026 ?", "SELECT COUNT(*) FROM connector.t_open_date_orders "
            + "WHERE \"ordered_on\" >= '2026-03-01' AND \"ordered_on\" < '2026-04-01'");

        assertThat(r.abstained()).isTrue();
        assertThat(r.rows()).isEmpty();
        assertThat(r.answer()).contains("« depuis mars 2026 »");
    }

    @Test
    void theOneBoundWantedRuns() {
        AskResult r = ask("Combien de commandes depuis mars 2026 ?",
            "SELECT COUNT(*) FROM connector.t_open_date_orders WHERE \"ordered_on\" >= '2026-03-01'");

        assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row.get("count")).hasToString("3"));
    }

    /** On a timestamp, a day is its midnight: the afternoon of the day before March is not March, that of the last day counts. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        Combien de commandes depuis mars 2026 ?                  | > '2026-02-28'                            | 3
        Combien de commandes jusqu'au 10 mai 2026 ?              | <= '2026-05-10'                           | 3
        Combien de commandes du 1er mars 2026 au 10 mai 2026 ?   | BETWEEN '2026-03-01' AND '2026-05-10'     | 2
        """)
    void aBoundCountsWholeDaysOnATimestamp(String question, String bound, String count) {
        for (String column : List.of("placed_at", "ordered_on")) {
            AskResult r = ask(question, "SELECT COUNT(*) FROM connector.t_open_date_orders WHERE \"" + column + "\" " + bound);

            assertThat(r.rows()).as(column + ": " + r.answer()).singleElement()
                .satisfies(row -> assertThat(row.get("count")).as(column).hasToString(count));
        }
    }

    @Test
    void aNegatedBoundIsRefusedBeforeItRuns() {
        AskResult r = ask("Combien de commandes depuis mars 2026 ?",
            "SELECT COUNT(*) FROM connector.t_open_date_orders WHERE NOT (\"ordered_on\" >= '2026-03-01')");

        assertThat(r.abstained()).isTrue();
        assertThat(r.rows()).isEmpty();
    }

    @Test
    void theEmptyValuesComeFirstWhenAsked() {
        AskResult r = ask("Liste les commandes en mettant d'abord celles sans montant", "SELECT \"order_no\", \"amount\" FROM "
            + "connector.t_open_date_orders ORDER BY \"amount\" DESC NULLS FIRST");

        assertThat(r.rows()).hasSize(4).first().satisfies(row -> assertThat(row).containsEntry("order_no", "SO-2"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " NULLS FIRST"})
    void theHighestValueIsNeverTheEmptyOne(String empty) {
        AskResult r = ask("Quelle est la commande la plus chère ?", "SELECT \"order_no\", \"amount\" FROM "
            + "connector.t_open_date_orders ORDER BY \"amount\" DESC" + empty + " LIMIT 1");

        assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row).containsEntry("order_no", "SO-1"));
        assertThat(r.sql()).as("the SQL shown is the one that ran").contains("DESC NULLS LAST");
    }
}
