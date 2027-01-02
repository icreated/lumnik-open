package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

/**
 * #2883 through the agent, with a stubbed model that writes what the 7B wrote: four customers, one without a city; six
 * orders, one of a customer that does not exist, one of nobody, one without a note.
 */
@QuarkusTest
class DenialAskIT {

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore store;
    @InjectMock @Analytic ChatPort chatPort;

    @BeforeEach
    void seed() {
        agent.seedDdl("CREATE TABLE IF NOT EXISTS connector.t_denial_client (code text, ville text)");
        agent.seedDdl("CREATE TABLE IF NOT EXISTS connector.t_denial_commande (numero text, client text, statut text, note text)");
        agent.seedDdl("TRUNCATE connector.t_denial_client, connector.t_denial_commande");
        agent.seedDdl("INSERT INTO connector.t_denial_client VALUES ('C1', 'Lyon'), ('C2', 'Paris'), ('C3', NULL), ('C4', 'Nice')");
        agent.seedDdl("INSERT INTO connector.t_denial_commande VALUES ('SO-1', 'C1', 'EN_COURS', 'pompe'), "
            + "('SO-2', 'C1', 'EN_COURS', 'joint'), ('SO-3', 'C2', 'LIVREE', 'vis'), ('SO-4', 'C2', 'ANNULEE', NULL), "
            + "('SO-5', 'C9', 'FACTUREE', 'vis'), ('SO-6', NULL, NULL, 'vis')");
        store.save(7L, "denial", new SchemaCard("denial", List.of(
            new SchemaCard.Table("connector.t_denial_client", "Client", List.of(new SchemaCard.Column("code", "text", "code"),
                new SchemaCard.Column("ville", "text", "ville"))),
            new SchemaCard.Table("connector.t_denial_commande", "Commande", List.of(
                new SchemaCard.Column("numero", "text", "numero"), new SchemaCard.Column("client", "text", "client"),
                new SchemaCard.Column("statut", "text", "statut", null, null, List.of("EN_COURS", "LIVREE", "ANNULEE", "FACTUREE")),
                new SchemaCard.Column("note", "text", "note"))))));
    }

    private AskResult ask(String question, String sql) {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sql).thenReturn("Voir les lignes.");
        return agent.ask(7L, "denial", question, "fr");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        Combien de clients ne sont pas à Lyon ?                       | 3 | SELECT COUNT(*) AS n FROM connector.t_denial_client WHERE "ville" != 'Lyon'
        Combien de commandes dont la note ne contient pas pompe ?     | 5 | SELECT COUNT(*) AS n FROM connector.t_denial_commande WHERE "note" NOT ILIKE '%pompe%'
        Combien de commandes ne sont pas livrées ?                    | 5 | SELECT COUNT(*) AS n FROM connector.t_denial_commande WHERE "statut" = 'EN_COURS'
        Combien de commandes citent un client qui n'existe pas ?      | 1 | SELECT COUNT(*) AS n FROM connector.t_denial_commande r WHERE NOT EXISTS (SELECT 1 FROM connector.t_denial_client x WHERE x."code" = r."client")
        Combien de clients n'ont aucune commande ?                    | 2 | SELECT COUNT(*) AS n FROM connector.t_denial_client WHERE "code" NOT IN (SELECT "client" FROM connector.t_denial_commande)
        Combien de clients n'ont aucune commande et ne sont pas à Nice ? | 1 | SELECT COUNT(*) AS n FROM connector.t_denial_client WHERE "code" NOT IN (SELECT "client" FROM connector.t_denial_commande) AND "ville" IS DISTINCT FROM 'Nice'
        Combien de clients n'ont aucune commande livrée ou notée vis ? | 3 | SELECT COUNT(*) AS n FROM connector.t_denial_client WHERE "code" NOT IN (SELECT "client" FROM connector.t_denial_commande WHERE "statut" = 'LIVREE' OR "note" = 'vis')
        """)
    void theCountIsTheOneTheQuestionAsks(String question, long expected, String sql) {
        for (String written : List.of(sql, sql + ";", "```sql\n" + sql + "\n```")) {   // the 7B often fences its SQL
            AskResult r = ask(question, written);
            assertThat(r.abstained()).as(r.answer()).isFalse();
            assertThat(r.rows()).as(r.sql()).singleElement()
                .satisfies(row -> assertThat(((Number) row.get("n")).longValue()).isEqualTo(expected));
        }
    }

    @Test
    void anotherStatusKeptForWhatIsNotDeliveredIsRefused() {
        AskResult r = ask("How many orders are not delivered?", "SELECT COUNT(*) AS n FROM connector.t_denial_commande WHERE \"statut\" = 'ANNULEE'");
        assertThat(r.abstained()).isTrue();
        assertThat(r.rowCount()).isZero();
        assertThat(r.answer()).contains("Je n'exécuterai pas", "statut", "ANNULEE");
    }
}
