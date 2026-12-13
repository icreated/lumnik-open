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
import org.mockito.Mockito;

/**
 * #2399 through the agent, with a stubbed model and a card read back from the store: a query that counts a declared
 * duration's days again from its two dates is refused before it runs, naming the column to read; the query that reads
 * the column — a filter, an average — runs.
 */
@QuarkusTest
class DeclaredDurationAskIT {

    private static final String REBUILT = "SELECT ligne FROM connector.t_declared_duration "
        + "WHERE recu_le::date - commande_le > 20";
    private static final String AVERAGE_REBUILT = "SELECT AVG(EXTRACT(EPOCH FROM (recu_le - commande_le)) / 86400) "
        + "FROM connector.t_declared_duration";
    private static final String READ = "SELECT ligne FROM connector.t_declared_duration WHERE delai_livraison > 20";
    private static final String AVERAGE = "SELECT AVG(delai_livraison) FROM connector.t_declared_duration";

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore store;
    @InjectMock @Analytic ChatPort chatPort;

    @BeforeEach
    void seed() {
        agent.seedDdl("CREATE TABLE IF NOT EXISTS connector.t_declared_duration "
            + "(ligne text, commande_le date, recu_le timestamptz, delai_livraison integer)");
        agent.seedDdl("TRUNCATE connector.t_declared_duration");
        agent.seedDdl("INSERT INTO connector.t_declared_duration VALUES ('B-02', '2026-03-10', '2026-03-31T22:30:00Z', "
            + "22), ('A-01', '2026-03-02', '2026-03-09T08:10:00Z', 7)");
        store.save(7L, "duration", new SchemaCard("duration", List.of(new SchemaCard.Table(
            "connector.t_declared_duration", "BuyLeadTime", List.of(new SchemaCard.Column("ligne", "text", "ligne"),
                new SchemaCard.Column("commande_le", "date", "commande_le"),
                new SchemaCard.Column("recu_le", "timestamp with time zone", "recu_le"),
                new SchemaCard.Column("delai_livraison", "integer", "Délai de livraison")), null, List.of(), false,
            List.of(), List.of(), List.of(), List.of(), List.of(),
            List.of(new SchemaCard.Duration("delai_livraison", "commande_le", "recu_le"))))));
    }

    @Test
    void theDaysCountedAgainAreRefusedInFrenchNamingTheColumn() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(REBUILT);
        AskResult r = agent.ask(7L, "duration", "Quelles lignes ont un délai de livraison de plus de 20 jours ?", "fr");
        assertThat(r.abstained()).isTrue();
        assertThat(r.sql()).startsWith(REBUILT);
        assertThat(r.rowCount()).isZero();
        assertThat(r.answer()).contains("Je n'exécuterai pas", "« delai_livraison »");
    }

    @Test
    void anAverageCountedAgainInSecondsIsRefusedInEnglish() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(AVERAGE_REBUILT);
        AskResult r = agent.ask(7L, "duration", "What is the average lead time?", "en");
        assertThat(r.abstained()).isTrue();
        assertThat(r.answer()).contains("I won't run this", "'delai_livraison'");
    }

    @Test
    void theQueryThatReadsTheColumnRuns() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(READ).thenReturn("B-02.");
        AskResult r = agent.ask(7L, "duration", "Quelles lignes ont un délai de livraison de plus de 20 jours ?", "fr");
        assertThat(r.abstained()).isFalse();
        assertThat(r.rowCount()).isEqualTo(1);
    }

    @Test
    void itsAverageRuns() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(AVERAGE).thenReturn("14.5 jours.");
        AskResult r = agent.ask(7L, "duration", "Quel est le délai de livraison moyen ?", "fr");
        assertThat(r.abstained()).isFalse();
        assertThat(r.rowCount()).isEqualTo(1);
    }
}
