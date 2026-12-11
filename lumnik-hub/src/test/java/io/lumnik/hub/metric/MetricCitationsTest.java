package io.lumnik.hub.metric;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.lumnik.extraction.spi.ask.MetricCitation;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.hub.metric.StoredCitation.AcrossEntry;
import io.lumnik.hub.metric.StoredCitation.CitedColumn;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** #2150: the words of a citation, read per metric; one that cannot be read never costs the answer or its neighbours. */
class MetricCitationsTest {

    private static final String WORDS = "{\"title\":\"Open orders\",\"measures\":["
        + "{\"column\":\"total\",\"unit\":\"EUR\",\"definition\":\"sum(amount)\"},"
        + "{\"column\":\"orders\",\"unit\":null,\"definition\":\"count(rows)\"}]}";

    private final MetricStore store = mock(MetricStore.class);
    private final MetricCitations citations = new MetricCitations();

    {
        citations.store = store;
    }

    private static MetricObservation seen(String name, Integer version, boolean disputed) {
        return new MetricObservation("connector.metric_" + name, Set.of("total"), version, disputed);
    }

    @Test
    void anOldCitationReadsWithNoAcross() {
        assertThat(StoredCitation.parse("a", WORDS).across()).isEmpty();
    }

    @Test
    void aCitationReadsItsAcrossEntries() {
        String json = "{\"title\":\"T\",\"measures\":[],\"across\":[{\"entry\":\"weight\","
            + "\"definition\":\"share(v) over every group\",\"columns\":[{\"column\":\"weight\",\"unit\":\"%\"},"
            + "{\"column\":\"weight_total\",\"unit\":null}]}]}";

        StoredCitation citation = StoredCitation.parse("a", json);
        assertThat(citation.across()).containsExactly(new AcrossEntry("weight", "share(v) over every group",
            List.of(), List.of(), List.of(new CitedColumn("weight", "%", null, null),
                new CitedColumn("weight_total", null, null, null))));
        assertThat(citation.across().getFirst().columns()).extracting(CitedColumn::column)
            .containsExactly("weight", "weight_total");
    }

    private static final String ABC = "pareto(consumption_value, bounds [80, 95], labels [A, B, C]) within warehouse,"
        + " prior mass, null and \u2264 0 unclassified";

    private static final String ACROSS_WORDS = "{\"title\":\"T\",\"measures\":["
        + "{\"column\":\"consumption_value\",\"unit\":\"EUR\",\"definition\":\"sum(q)\"}],"
        + "\"across\":[{\"entry\":\"abc_class\",\"definition\":\"" + ABC + "\",\"within\":[\"warehouse\"],"
        + "\"labels\":[\"A\",\"B\",\"C\"],\"columns\":["
        + "{\"column\":\"abc_class\",\"unit\":null,\"role\":\"label\",\"meaning\":\"this group's class\"},"
        + "{\"column\":\"abc_class_count\",\"unit\":null,\"role\":\"class_count\","
        + "\"meaning\":\"groups in this class\"}]}]}";

    @Test
    void anAcrossColumnIsCitedWithItsEntrysDefinition() {
        when(store.definition(1L, "a", 2)).thenReturn(Optional.of(ACROSS_WORDS));

        assertThat(citations.of(1L, List.of(new MetricObservation("connector.metric_a",
            Set.of("abc_class_count", "consumption_value"), 2, false)), Map.of())).singleElement().satisfies(c ->
            assertThat(c.measures()).containsExactly(new CitedMeasure("consumption_value", "EUR", "sum(q)"),
                new CitedMeasure("abc_class_count", null, ABC + ": groups in this class")));
    }

    @Test
    void anAnswerShowingOnlyAcrossColumnsIsCited() {
        when(store.definition(1L, "a", 2)).thenReturn(Optional.of(ACROSS_WORDS));

        assertThat(citations.of(1L, List.of(new MetricObservation("connector.metric_a", Set.of("abc_class"), 2,
            false)), Map.of())).singleElement().satisfies(c -> assertThat(c.measures()).containsExactly(
            new CitedMeasure("abc_class", null, ABC + ": this group's class")));
    }

    @Test
    void anAcrossEntryReadsItsRolesWithinAndLabels() {
        StoredCitation.AcrossEntry entry = StoredCitation.parse("a", ACROSS_WORDS).across().get(0);

        assertThat(entry.within()).containsExactly("warehouse");
        assertThat(entry.labels()).containsExactly("A", "B", "C");
        assertThat(entry.columns().get(1)).isEqualTo(new CitedColumn("abc_class_count", null,
            AcrossColumns.Role.CLASS_COUNT, "groups in this class"));
    }

    @Test
    void aCitationWrittenBefore1bStillReads() {
        String old = "{\"title\":\"T\",\"measures\":[],\"across\":[{\"entry\":\"weight\","
            + "\"definition\":\"share(v) over every group\",\"columns\":[{\"column\":\"weight\",\"unit\":\"%\"}]}]}";
        StoredCitation.AcrossEntry entry = StoredCitation.parse("a", old).across().get(0);

        assertThat(entry.within()).isEmpty();
        assertThat(entry.labels()).isEmpty();
        assertThat(entry.columns()).containsExactly(new CitedColumn("weight", "%", null, null));
        assertThat(entry.columns().get(0).cited(entry))
            .isEqualTo(new CitedMeasure("weight", "%", "share(v) over every group"));
    }

    @Test
    void anUnknownRoleReadsAsNone() {
        assertThat(AcrossColumns.Role.ofStored("class_count")).isEqualTo(AcrossColumns.Role.CLASS_COUNT);
        assertThat(AcrossColumns.Role.ofStored("from_the_future")).isNull();
        assertThat(AcrossColumns.Role.ofStored(null)).isNull();
    }

    @Test
    void theMeasuresReadOfTheVersionObserved() {
        when(store.definition(1L, "a", 2)).thenReturn(Optional.of(WORDS));

        assertThat(citations.of(1L, List.of(seen("a", 2, false)), Map.of())).containsExactly(
            new MetricCitation("a", "Open orders", 2, false, List.of(new CitedMeasure("total", "EUR", "sum(amount)"))));
    }

    /** A stale card's measure witnessed the number, and the version observed does not measure it: none cited. */
    @Test
    void aViewReadForNoneOfItsMeasuresIsNotCited() {
        when(store.definition(1L, "a", 2)).thenReturn(Optional.of(WORDS));

        assertThat(citations.of(1L, List.of(new MetricObservation("connector.metric_a", Set.of("segment"), 2, false)), Map.of()))
            .isEmpty();
    }

    @Test
    void anUnknownVersionCitesTheNewestAsDisputed() {
        when(store.latestDefinition(1L, "a")).thenReturn(Optional.of(new MetricStore.Definition(3, WORDS)));

        assertThat(citations.of(1L, List.of(seen("a", null, true)), Map.of())).singleElement().satisfies(c -> {
            assertThat(c.definitionVersion()).isEqualTo(3);
            assertThat(c.disputed()).isTrue();
        });
    }

    /** The name is held by an owner this tenant does not read: its words, and its versions, are another's. */
    @Test
    void aMetricThisTenantDoesNotReadIsNotCited() {
        when(store.definition(1L, "a", 2)).thenReturn(Optional.empty());
        when(store.latestDefinition(1L, "b")).thenReturn(Optional.empty());
        when(store.held("a")).thenReturn(true);
        when(store.held("b")).thenReturn(true);

        assertThat(citations.of(1L, List.of(seen("a", 2, false), seen("b", null, true)), Map.of())).isEmpty();
    }

    /**
     * Deleted since the read committed: no row holds the name, so it has no words to read. The number it gave still
     * stands, so it is cited by its name, as observed, possibly disputed — never shown as if no metric were behind it.
     */
    @Test
    void aMetricDeletedSinceTheReadIsCitedByNameAsDisputed() {
        when(store.definition(1L, "gone", 2)).thenReturn(Optional.empty());
        when(store.latestDefinition(1L, "lost")).thenReturn(Optional.empty());

        assertThat(citations.of(1L, List.of(seen("gone", 2, false), seen("lost", null, true)), Map.of())).containsExactly(
            new MetricCitation("gone", "gone", 2, true, List.of()),
            new MetricCitation("lost", "lost", 0, true, List.of()));
    }

    @Test
    void wordsThatCannotBeReadAreCitedByNameAsDisputedAndTheOthersStand() {
        when(store.definition(1L, "broken", 2)).thenReturn(Optional.of("[]"));
        when(store.definition(1L, "down", 4)).thenThrow(new RuntimeException("MetricStore.definition: SQLSTATE 08006"));
        when(store.latestDefinition(1L, "unknown")).thenThrow(new IllegalStateException("boom"));
        when(store.definition(1L, "fine", 1)).thenReturn(Optional.of(WORDS));

        assertThat(citations.of(1L, List.of(seen("broken", 2, false), seen("down", 4, false), seen("unknown", null, true),
            seen("fine", 1, false)), Map.of())).containsExactly(
            new MetricCitation("broken", "broken", 2, true, List.of()),
            new MetricCitation("down", "down", 4, true, List.of()),
            new MetricCitation("unknown", "unknown", 0, true, List.of()),
            new MetricCitation("fine", "Open orders", 1, false, List.of(new CitedMeasure("total", "EUR", "sum(amount)"))));
    }

    /**
     * A probe that could not tell (it failed): the metric is named, disputed, at version 0, with no measure, whatever
     * its words; its store is not read.
     */
    @Test
    void aProbeThatCouldNotTellNamesTheMetricAsDisputed() {
        assertThat(citations.of(1L, List.of(MetricObservation.unknown("connector.metric_failed")), Map.of())).containsExactly(
            new MetricCitation("failed", "failed", 0, true, List.of()));
    }

    /**
     * A view observed with no measure is named only when the name is this tenant's: one another owner holds (no
     * definition this tenant reads) is never said, at a version read or unknown.
     */
    @Test
    void aNameAnotherOwnerHoldsIsNeverSaid() {
        when(store.held("theirs")).thenReturn(true);
        when(store.definition(1L, "theirs", 2)).thenReturn(Optional.empty());
        when(store.latestDefinition(1L, "theirs")).thenReturn(Optional.empty());
        when(store.held("mine")).thenReturn(true);
        when(store.definition(1L, "mine", 2)).thenReturn(Optional.of(WORDS));

        assertThat(citations.of(1L, List.of(new MetricObservation("connector.metric_theirs", Set.of(), 2, true),
            MetricObservation.unknown("connector.metric_theirs"),
            new MetricObservation("connector.metric_mine", Set.of(), 2, true)), Map.of())).containsExactly(
            new MetricCitation("mine", "mine", 2, true, List.of()));
    }

    /**
     * All or nothing after the witness: one view it relied on cannot be cited (its stored measures do not match what
     * witnessed), so no view is cited by witness. A probe that could not tell still names its metric.
     */
    @Test
    void oneWitnessedViewThatCannotBeCitedCancelsEveryWitnessedCitation() {
        when(store.definition(1L, "fine", 1)).thenReturn(Optional.of(WORDS));
        when(store.definition(1L, "stale", 2)).thenReturn(Optional.of(WORDS));

        assertThat(citations.of(1L, List.of(seen("fine", 1, false),
            new MetricObservation("connector.metric_stale", Set.of("segment"), 2, false),
            MetricObservation.unknown("connector.metric_failed")), Map.of())).containsExactly(
            new MetricCitation("failed", "failed", 0, true, List.of()));
    }

    /**
     * When the witnessed citations go, a witnessed view that was disputed, or whose version is unknown, keeps its
     * name-only disputed line: a disputed figure never reads as clean. A clean one goes.
     */
    @Test
    void aDisputedWitnessedViewKeepsItsNameOnlyLineWhenTheOthersGo() {
        when(store.definition(1L, "disputed", 1)).thenReturn(Optional.of(WORDS));
        when(store.latestDefinition(1L, "unknown")).thenReturn(Optional.of(new MetricStore.Definition(3, WORDS)));
        when(store.definition(1L, "clean", 1)).thenReturn(Optional.of(WORDS));
        when(store.definition(1L, "stale", 2)).thenReturn(Optional.of(WORDS));

        assertThat(citations.of(1L, List.of(seen("disputed", 1, true), seen("unknown", null, false),
            seen("clean", 1, false), new MetricObservation("connector.metric_stale", Set.of("segment"), 2, false)), Map.of()))
            .containsExactly(new MetricCitation("disputed", "disputed", 1, true, List.of()),
                new MetricCitation("unknown", "unknown", 0, true, List.of()));
    }

    /**
     * Words that cannot be read give a line that is possibly disputed by definition: it stays when all or nothing takes
     * the witnessed citations away.
     */
    @Test
    void anUnreadableWordsLineSurvivesAllOrNothing() {
        when(store.definition(1L, "unreadable", 1)).thenThrow(new IllegalStateException("MetricStore.definition: 08006"));
        when(store.definition(1L, "stale", 2)).thenReturn(Optional.of(WORDS));

        assertThat(citations.of(1L, List.of(seen("unreadable", 1, false),
            new MetricObservation("connector.metric_stale", Set.of("segment"), 2, false)), Map.of())).containsExactly(
            new MetricCitation("unreadable", "unreadable", 1, true, List.of()));
    }

    /** The same when a view the witness relied on is held by an owner this tenant does not read. */
    @Test
    void aWitnessedViewOfAnotherOwnerCancelsEveryWitnessedCitation() {
        when(store.definition(1L, "fine", 1)).thenReturn(Optional.of(WORDS));
        when(store.definition(1L, "theirs", 2)).thenReturn(Optional.empty());
        when(store.held("theirs")).thenReturn(true);

        assertThat(citations.of(1L, List.of(seen("fine", 1, false), seen("theirs", 2, false)), Map.of())).isEmpty();
    }

    @Test
    void theStoredCitationIsReadOnceForEveryReader() {
        StoredCitation c = StoredCitation.parse("a", "{\"title\":\"T\",\"description\":\"D\","
            + "\"grain\":{\"unit\":\"month\",\"column\":\"at\",\"zone\":\"UTC\"},\"measures\":[]}");
        assertThat(c.title()).isEqualTo("T");
        assertThat(c.description()).isEqualTo("D");
        assertThat(c.grain()).isEqualTo(new StoredCitation.Grain("month", "at", "UTC"));
        assertThat(StoredCitation.parse("a", "{\"measures\":[]}").grain()).isNull();
        assertThat(c.grouped()).as("a citation from before grouped: unknown").isNull();
        assertThat(StoredCitation.parse("a", "{\"grouped\":false,\"measures\":[]}").grouped()).isFalse();
        assertThat(StoredCitation.parse("a", "{\"grouped\":true,\"measures\":[{\"column\":\"n\",\"unit\":null,"
            + "\"expression\":\"count(rows)\",\"definition\":\"count(rows), by s\"}]}")).satisfies(g -> {
                assertThat(g.grouped()).isTrue();
                assertThat(g.measures()).containsExactly(
                    new StoredCitation.Measure("n", null, "count(rows)", "count(rows), by s", List.of(), List.of(),
                        null));
            });
        assertThat(StoredCitation.parse("a", WORDS).measures()).as("before the expression, the definition stands for it")
            .extracting(StoredCitation.Measure::expression).containsExactly("sum(amount)", "count(rows)");
        for (String bad : List.of("[]", "{\"title\":\"T\"}", "{\"measures\":{}}", "not json", "null"))
            assertThatThrownBy(() -> StoredCitation.parse("a", bad)).as(bad).isInstanceOf(IllegalStateException.class)
                .hasMessage("the stored citation of metric a did not parse");
    }

    /** #2248: an over_time column witnessed by an answer is cited with its entry's rule. */
    @Test
    void anOverTimeColumnIsCitedWithItsEntrysRule() {
        when(store.definition(1L, "a", 2)).thenReturn(Optional.of("{\"title\":\"T\",\"measures\":[],"
            + "\"overTime\":[{\"entry\":\"demande\",\"of\":\"q\",\"period\":{\"unit\":\"week\","
            + "\"column\":\"d\",\"zone\":\"UTC\"},\"horizon\":4,\"definition\":\"series of q\",\"columns\":["
            + "{\"column\":\"demande_mean\",\"unit\":\"u\",\"role\":\"statistic\",\"meaning\":\"the mean\"}]}]}"));

        assertThat(citations.of(1L, List.of(new MetricObservation("connector.metric_a", Set.of("demande_mean"), 2,
            false)), Map.of())).singleElement().satisfies(c -> assertThat(c.measures()).containsExactly(
                new CitedMeasure("demande_mean", "u", "series of q: the mean")));
    }

    private static final String PERIODIC_WORDS = "{\"title\":\"T\",\"measures\":["
        + "{\"column\":\"total\",\"unit\":\"EUR\",\"definition\":\"sum(amount)\"}],"
        + "\"periods\":[{\"entry\":\"tri\",\"definition\":\"quarter to date\",\"columns\":["
        + "{\"column\":\"tri_current\",\"unit\":\"EUR\",\"role\":\"current\",\"of\":\"total\"}]}]}";

    private static final String WINDOWS = "{\"tri\":{\"current_start\":\"2026-10-01\",\"current_end\":\"2026-11-25\","
        + "\"previous_start\":\"2026-07-01\",\"previous_end\":\"2026-08-25\",\"days\":55,"
        + "\"coverage_as_of\":\"2026-11-25T10:00:00Z\"}}";

    private static Availability at(String windows) {
        return Availability.current(null, null, Instant.parse("2026-11-25T10:00:00Z"), windows);
    }

    /** #2319: a windows text that does not read is no window; it never disputes a figure nor drops its rule. */
    @Test
    void aWindowsTextThatDoesNotReadCitesTheRuleAlone() {
        when(store.definition(1L, "a", 2)).thenReturn(Optional.of(PERIODIC_WORDS));
        MetricObservation o = new MetricObservation("connector.metric_a", Set.of("total", "tri_current"), 2, false);

        assertThat(citations.of(1L, List.of(o), Map.of(o.view(), at("{not json")))).singleElement().satisfies(c -> {
            assertThat(c.disputed()).isFalse();
            assertThat(c.measures()).containsExactly(new CitedMeasure("total", "EUR", "sum(amount)"),
                new CitedMeasure("tri_current", "EUR", "quarter to date"));
        });
    }

    /** #2319: a window with no rule to follow is still said, as its words alone. */
    @Test
    void aWindowIsSaidEvenWhenItsColumnHasNoRule() {
        String json = "{\"title\":\"T\",\"measures\":[],\"periods\":[{\"entry\":\"tri\",\"columns\":["
            + "{\"column\":\"tri_current\",\"unit\":\"EUR\"}]}],\"overTime\":[{\"entry\":\"w\",\"of\":\"x\","
            + "\"columns\":[{\"column\":\"w_mean\",\"unit\":null}]}]}";
        when(store.definition(1L, "a", 2)).thenReturn(Optional.of(json));
        MetricObservation o = new MetricObservation("connector.metric_a", Set.of("tri_current", "w_mean"), 2, false);

        assertThat(citations.of(1L, List.of(o), Map.of(o.view(), at(WINDOWS)))).singleElement().satisfies(c ->
            assertThat(c.measures()).containsExactly(
                new CitedMeasure("w_mean", null, "coverage 2026-11-25T10:00:00Z"),
                new CitedMeasure("tri_current", "EUR", "current [2026-10-01, 2026-11-25), previous [2026-07-01, "
                    + "2026-08-25), 55 complete days, coverage 2026-11-25T10:00:00Z")));
    }
}
