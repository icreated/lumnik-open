package io.lumnik.hub.metric;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.AskToSqlAgent;
import io.lumnik.hub.ask.MetricSchemaBuilder;
import io.lumnik.hub.ask.ReadonlyTransactionsProfile;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * #2319: the chat's {@code metric:} line says which window a periodic figure was cut at. A {@code periods} column is
 * cited with its entry's window (both intervals, the complete days, the coverage), an {@code over_time} column with its
 * coverage, a plain measure with neither; the words are the decision evidence's ({@link PeriodWindow#said}). The
 * window is the one of the generation the answer's rows came from, read in the Ask's own snapshot: a rebuild committed
 * after the read never changes it. Built on Wednesday 2026-11-25 (Paris) as {@link MetricPeriodsWindowsIT}: the
 * quarter to date holds the 55 days from 10-01 to 11-24.
 */
@QuarkusTest
@TestProfile(ReadonlyTransactionsProfile.class)
class MetricWindowCitationIT extends MetricOverTimeITSupport {

    static final Instant WEDNESDAY = Instant.parse("2026-11-25T10:00:00Z");
    static final Instant THURSDAY = Instant.parse("2026-11-26T10:00:00Z");
    static final String SCOPE = "desk";
    static final String VIEW = "connector.metric_" + METRIC;
    static final String WINDOW = "; current [2026-10-01, 2026-11-25), previous [2026-07-01, 2026-08-25), "
        + "55 complete days, coverage 2026-11-25T10:00:00Z";

    static final String PERIODIC = """
        materialize: true
        by: [article]
        measures:
          quantite: { sum: quantite, unit: u }
        periods:
          trimestre: { on: ordered_on, period: quarter, compare: to_date, measures: [quantite] }""";

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore cards;
    @Inject MetricSchemaBuilder metricSchemas;
    @InjectMock @Analytic ChatPort chatPort;

    private UUID writer;

    @BeforeEach
    void steadySalesAndAWriter() {
        rows("'P1', 'STEADY', '2026-08-15', 7", "'C1', 'STEADY', '2026-10-05', 10", "'C2', 'STEADY', '2026-11-24', 5",
            "'S1', 'STEADY', '2026-10-27', 10", "'S2', 'STEADY', '2026-11-03', 10", "'S3', 'STEADY', '2026-11-10', 10",
            "'S4', 'STEADY', '2026-11-17', 10");
        writer = writer("c2248_w", TABLE);
        run(writer, null, "Completed", WEDNESDAY);
    }

    @AfterEach
    void forgetTheCard() {
        sql("DELETE FROM connector.schema_card WHERE scope = '" + SCOPE + "'");
    }

    @Test
    void aPeriodsColumnIsCitedWithItsWindow() {
        built(PERIODIC);

        AskResult r = ask("SELECT trimestre_quantite_current FROM " + VIEW + " WHERE article = 'STEADY'", "25.");

        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.measures()).singleElement().satisfies(c -> {
                assertThat(c.column()).isEqualTo("trimestre_quantite_current");
                assertThat(c.definition()).endsWith(WINDOW).contains("quarter to date");
            });
        });
    }

    @Test
    void anOverTimeColumnIsCitedWithItsCoverage() {
        built(WEEKLY);

        AskResult r = ask("SELECT demande_mean FROM " + VIEW + " WHERE article = 'STEADY'", "10.");

        assertThat(r.metrics()).singleElement().satisfies(m -> assertThat(m.measures()).singleElement().satisfies(c -> {
            assertThat(c.column()).isEqualTo("demande_mean");
            assertThat(c.definition()).endsWith("; coverage 2026-11-25T10:00:00Z").doesNotContain("current [");
        }));
    }

    /** A stored windows value that reads as no window never disputes a figure: both are cited by their rules. */
    @Test
    void windowsThatReadAsNoneCiteTheRulesAlone() {
        built(PERIODIC);
        sql("UPDATE core.metric_generation SET windows = '\"junk\"' WHERE tenant_id = " + TENANT + " AND metric = '"
            + METRIC + "' AND current");

        AskResult r = ask("SELECT quantite, trimestre_quantite_current FROM " + VIEW + " WHERE article = 'STEADY'",
            "52 and 25.");

        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.disputed()).isFalse();
            assertThat(m.measures()).extracting(c -> c.column()).containsExactlyInAnyOrder("quantite",
                "trimestre_quantite_current");
            assertThat(m.measures()).extracting(c -> c.definition()).noneMatch(d -> d.contains("complete day"));
        });
    }

    @Test
    void aPlainMeasureIsCitedWithNeither() {
        built(PERIODIC);

        AskResult r = ask("SELECT quantite FROM " + VIEW + " WHERE article = 'STEADY'", "52.");

        assertThat(r.metrics()).singleElement().satisfies(m -> assertThat(m.measures()).singleElement()
            .satisfies(c -> assertThat(c.definition()).doesNotContain("coverage").doesNotContain("complete day")));
    }

    @Test
    void aRebuildAfterTheReadNeverChangesTheWindowCited() throws Exception {
        built(PERIODIC);
        Mockito.when(chatPort.chat(Mockito.anyString()))
            .thenReturn("SELECT trimestre_quantite_current FROM " + VIEW + " WHERE article = 'STEADY'")
            .thenAnswer(phrasing -> {
                run(writer, null, "Completed", THURSDAY);   // committed: the next generation is cut a day later
                build();
                return "25.";
            });

        AskResult r = agent.ask(TENANT, SCOPE, "the quarter?", "en");

        assertThat(r.metrics()).singleElement().satisfies(m -> assertThat(m.measures()).singleElement()
            .satisfies(c -> assertThat(c.definition()).endsWith(WINDOW)));
        assertThat(windows().path("trimestre").path("current_end").asText()).as("the metric did move on")
            .isEqualTo("2026-11-26");
    }

    @Test
    void theModelNeverReadsTheWindow() throws Exception {
        built(PERIODIC);

        ask("SELECT trimestre_quantite_current FROM " + VIEW + " WHERE article = 'STEADY'", "25.");

        // the words PeriodWindow builds, read back from the generation, and the coverage inside them
        PeriodWindow window = PeriodWindow.of(windows().path("trimestre")).orElseThrow();
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        Mockito.verify(chatPort, Mockito.atLeastOnce()).chat(prompts.capture());
        assertThat(prompts.getAllValues()).isNotEmpty()
            .noneMatch(p -> p.contains(window.said()) || p.contains(PeriodWindow.coverageSaid("", window.coverageAsOf())));
    }

    private void built(String spec) {
        applied(metric(spec));
        assertThat(materializer.materialize(due())).isEqualTo(MaterializeOutcome.PUBLISHED);
        List<SchemaCard.Table> tables = metricSchemas.resolve(TENANT, SCOPE);
        cards.save(TENANT, SCOPE, new SchemaCard(SCOPE, tables));
    }

    private JsonNode windows() throws Exception {
        List<List<String>> rows = admin("SELECT windows::text FROM core.metric_generation WHERE tenant_id = " + TENANT
            + " AND metric = '" + METRIC + "' AND current");
        assertThat(rows).as("one current generation of this tenant's metric").hasSize(1);
        return MetricPeriodsWindowsIT.JSON.readTree(rows.getFirst().getFirst());
    }

    private AskResult ask(String sql, String answer) {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sql).thenReturn(answer);
        return agent.ask(TENANT, SCOPE, "the figure?", "en");
    }
}
