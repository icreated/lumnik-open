package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #2899: a name with an apostrophe and a text with an underscore, as the 7B writes them, over rows PostgreSQL holds. */
@QuarkusTest
class AskedTextAskIT {

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore store;
    @InjectMock @Analytic ChatPort chatPort;

    @BeforeEach
    void seed() {
        agent.seedDdl("CREATE TABLE IF NOT EXISTS connector.t_asked_text (nom text, segment text, note text)");
        agent.seedDdl("TRUNCATE connector.t_asked_text");
        agent.seedDdl("INSERT INTO connector.t_asked_text VALUES ('Garage O''Brien', 'SILVER', 'joint 50_mm'), "
            + "('L''Étoile d''Or', 'GOLD', 'joint 50 mm'), ('Atlas', 'GOLD', 'remise 10%'), ('Nord', 'GOLD', 'remise 100'), ('Sud', 'GOLD', NULL), ('Est', 'GOLD', '10% remis')");
        store.save(7L, "askedtext", new SchemaCard("askedtext", List.of(
            new SchemaCard.Table("connector.t_asked_text", "Client", List.of(new SchemaCard.Column("nom", "text", "nom"),
                new SchemaCard.Column("segment", "text", "segment"), new SchemaCard.Column("note", "text", "note"))))));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        Combien de clients SILVER se nomment Garage O'Brien ?  | 1 | "nom" = 'Garage O'Brien' AND "segment" = 'SILVER'
        Combien de clients se nomment L'Étoile d'Or ?          | 1 | "nom" = 'L'Étoile d'Or'
        Combien de clients dont la note contient « 50_mm » ?   | 1 | "note" ILIKE '%50_mm%'
        Combien de clients dont la note contient « _ » ?       | 1 | "note" ILIKE '%_%'
        Combien de clients dont la note ne contient pas « _ » ? | 5 | "note" NOT ILIKE '%_%'
        Combien de clients ont la note « remise 10% » ?        | 1 | "note" LIKE 'remise 10%'
        Combien de clients dont la note contient « 10% » ?     | 2 | "note" ILIKE '%10%%'
        Combien de clients dont la note commence par « 10% » ? | 1 | "note" ILIKE '%10%'
        Combien de clients dont la note finit par « 10% » ?    | 1 | "note" ILIKE '%10%'
        """)
    void theTextOfTheQuestionIsTheTextSearched(String question, long expected, String where) {
        String sql = "SELECT COUNT(*) AS n FROM connector.t_asked_text WHERE " + where;
        for (String written : List.of(sql, sql + ";", "```sql\n" + sql + "\n```")) {
            Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(written).thenReturn("Voir les lignes.");
            AskResult r = agent.ask(7L, "askedtext", question, "fr");
            assertThat(r.abstained()).as(r.answer()).isFalse();
            assertThat(r.rows()).as(r.sql()).singleElement()
                .satisfies(row -> assertThat(((Number) row.get("n")).longValue()).isEqualTo(expected));
        }
    }
}
