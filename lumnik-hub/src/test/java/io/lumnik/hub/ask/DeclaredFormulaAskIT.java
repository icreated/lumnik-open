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
 * #2315 through the agent, with a stubbed model: a query that works a declared Entity formula out again from its
 * operands is refused before it runs, in the asker's language, naming the column to read; the query that reads the
 * column runs.
 */
@QuarkusTest
class DeclaredFormulaAskIT {

    private static final String REBUILT = "SELECT code FROM connector.t_declared_formula WHERE open_amount / ordered_amount > 0.8";
    private static final String READ = "SELECT code FROM connector.t_declared_formula WHERE part_en_cours > 80";

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore store;
    @InjectMock @Analytic ChatPort chatPort;

    @BeforeEach
    void seed() {
        agent.seedDdl("CREATE TABLE IF NOT EXISTS connector.t_declared_formula "
            + "(code text, open_amount numeric, ordered_amount numeric, part_en_cours numeric)");
        agent.seedDdl("TRUNCATE connector.t_declared_formula");
        agent.seedDdl("INSERT INTO connector.t_declared_formula VALUES ('C1', 90, 100, 90), ('C2', 10, 100, 10)");
        store.save(7L, "formula", new SchemaCard("formula", List.of(new SchemaCard.Table("connector.t_declared_formula",
            "Exposure", List.of(new SchemaCard.Column("code", "text", "code"),
                new SchemaCard.Column("open_amount", "numeric", "open_amount"),
                new SchemaCard.Column("ordered_amount", "numeric", "ordered_amount"),
                new SchemaCard.Column("part_en_cours", "numeric", "part_en_cours")), null, List.of(), false, List.of(),
            List.of(), List.of(), List.of(), List.of(new SchemaCard.Composed("part_en_cours",
                "formula(round((open_amount / ordered_amount) * 100, 1)) (%); open_amount ← the row; "
                    + "ordered_amount ← the row", List.of(), "round((open_amount / ordered_amount) * 100, 1)"))))));
    }

    @Test
    void aFigureRebuiltFromTheOperandsIsRefusedInFrenchNamingTheColumn() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(REBUILT);
        AskResult r = agent.ask(7L, "formula", "Quels clients ont plus de 80 % de commandes en cours ?", "fr");
        assertThat(r.abstained()).isTrue();
        assertThat(r.sql()).startsWith(REBUILT);
        assertThat(r.rowCount()).isZero();
        assertThat(r.answer()).contains("Je n'exécuterai pas", "« part_en_cours »");
    }

    @Test
    void aFigureRebuiltFromTheOperandsIsRefusedInEnglishNamingTheColumn() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(REBUILT);
        AskResult r = agent.ask(7L, "formula", "Which customers have over 80% of their orders still open?", "en");
        assertThat(r.abstained()).isTrue();
        assertThat(r.answer()).contains("I won't run this", "'part_en_cours'");
    }

    @Test
    void theQueryThatReadsTheColumnRuns() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(READ).thenReturn("C1.");
        AskResult r = agent.ask(7L, "formula", "Quels clients ont plus de 80 % de commandes en cours ?", "fr");
        assertThat(r.abstained()).isFalse();
        assertThat(r.rowCount()).isEqualTo(1);
    }
}
