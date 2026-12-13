package io.lumnik.hub.process;

import io.lumnik.hub.process.BandTable.Band;
import io.lumnik.hub.process.BandTable.Descent;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.view.ViewFilter;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.RowEntry.Kept;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.lumnik.hub.process.ProcessRuleEvaluator.Verdict.FALSE;
import static io.lumnik.hub.process.ProcessRuleEvaluator.Verdict.TRUE;
import static io.lumnik.hub.process.ProcessRuleEvaluator.Verdict.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2301: the observation rule of a table of bands, the close's tier rule. */
class BandTableTest {

    @Test
    void rank_isTheFirstTrue() {
        assertThat(BandTable.rank(List.of(FALSE, TRUE, TRUE))).isEqualTo(1);
    }

    @Test
    void rank_anUnknownBeforeTheFirstTrueIsUnknown() {
        assertThat(BandTable.rank(List.of(UNKNOWN, TRUE, TRUE))).isNull();
    }

    @Test
    void rank_anUnknownAfterTheFirstTrueDoesNotMatter() {
        assertThat(BandTable.rank(List.of(TRUE, UNKNOWN))).isEqualTo(0);
    }

    @Test
    void rank_everyFalseIsNoBand() {
        assertThat(BandTable.rank(List.of(FALSE, FALSE))).isEqualTo(2);
    }

    @Test
    void bandsAreAPriorityNotANesting() {
        List<ViewFilter> high = List.of(ViewFilter.parseProcessCondition("ca>=100"));
        List<ViewFilter> low = List.of(ViewFilter.parseProcessCondition("marge>=30"));
        Map<String, Object> row = Map.of("ca", 50, "marge", 40);
        List<Verdict> membership = List.of(ProcessRuleEvaluator.verdict(row, high),
            ProcessRuleEvaluator.verdict(row, low));
        assertThat(BandTable.rank(membership)).isEqualTo(1);
    }

    @Test
    void descent_parse() {
        assertThat(Descent.parse(null, "spec.descent")).isEqualTo(Descent.SILENT);
        assertThat(Descent.parse("silent", "spec.descent")).isEqualTo(Descent.SILENT);
        assertThat(Descent.parse("decide", "spec.descent")).isEqualTo(Descent.DECIDE);
        assertThat(Descent.DECIDE.stored()).isEqualTo("decide");
        assertThatThrownBy(() -> Descent.parse("Decide", "spec.descent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.descent must be silent or decide");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", " decide "})
    void descent_blankAndPaddedAreRefused(String raw) {
        assertThatThrownBy(() -> Descent.parse(raw, "spec.descent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.descent must be silent or decide");
    }

    @Test
    void aTableIsDeclaredWithItsDefault() {
        Band band = new Band("p", List.of("ca>=1"), "m", null);
        assertThat(band.fields()).isEmpty();
        assertThat(new BandTable(List.of(band), null, Descent.SILENT).declared()).isFalse();
        assertThat(new BandTable(List.of(band), new Band("none", List.of(), null, List.of()), Descent.SILENT).declared())
            .isTrue();
    }

    /** #2401: a band with from decides from the bands it names, the default's name for no band; no band always may. */
    @Test
    void decidesFromReadsTheBandReachedsFromAgainstTheBandLeft() {
        BandTable t = new BandTable(List.of(
            new Band("palier-2", List.of("ca>=100"), "m2", List.of(), List.of("palier-1")),
            new Band("palier-1", List.of("ca>=50"), "m1", List.of(), List.of("hors-palier"))),
            new Band("hors-palier", List.of(), "d", List.of()), Descent.DECIDE);
        assertThat(t.decidesFrom(1, 0)).as("palier-1 → palier-2").isTrue();
        assertThat(t.decidesFrom(2, 0)).as("no band → palier-2").isFalse();
        assertThat(t.decidesFrom(2, 1)).as("no band → palier-1").isTrue();
        assertThat(t.decidesFrom(0, 1)).as("palier-2 → palier-1").isFalse();
        assertThat(t.decidesFrom(0, 2)).as("into no band: the default takes no from").isTrue();
        BandTable when = new BandTable(List.of(new Band(null, List.of("ca>=1"), "m", List.of())), null, Descent.SILENT);
        assertThat(when.decidesFrom(1, 0)).as("a when Process").isTrue();
    }

    private static StoredProcess table() {
        BandTable t = new BandTable(List.of(
            new Band("palier-2", List.of("ca>=100"), "{vendeur}", List.of("ca")),
            new Band("palier-1", List.of("marge>=30"), "m1", List.of())),
            new Band("hors-palier", List.of(), "{note}", List.of()), Descent.DECIDE);
        return new StoredProcess("p", "s", "t", null, "decision.x", null, List.of(), "k", true, null, 1, null, t);
    }

    @Test
    void aRuleReadsEachBandAndObservesTheFirstTrue() {
        ProcessConsumer.Rule rule = ProcessConsumer.Rule.of(table());
        assertThat(rule.conds()).hasSize(2);
        assertThat(rule.observe(Map.of("ca", 50, "marge", 40)).rank()).isEqualTo(1);
        assertThat(rule.observe(Map.of("ca", 50, "marge", 10)).rank()).isEqualTo(2);
        assertThat(rule.observe(Map.of("marge", 40)).rank()).isNull();
    }

    @Test
    void aTableReadsOneSourcePerPartInOrder() {
        assertThat(ProcessConsumer.Rule.of(table()).readSources()).containsOnlyKeys("spec.bands[0].when",
            "spec.bands[0].message", "spec.bands[0].fields", "spec.bands[1].when", "spec.bands[1].message",
            "spec.bands[1].fields", "spec.default.message", "spec.default.fields");
        assertThat(ProcessConsumer.Rule.of(table()).readSources().keySet()).first().isEqualTo("spec.bands[0].when");
        assertThat(ProcessConsumer.Rule.of(table()).columnsRead()).containsExactlyInAnyOrder("ca", "marge", "vendeur", "note");
    }

    @Test
    void aWhenIsItsOneBandTable() {
        StoredProcess p = new StoredProcess("p", "s", "t", List.of("ca>=100"), "decision.x", "m {a}", List.of("b"), "k",
            true, null, 1);
        assertThat(p.table().bands()).containsExactly(new Band(null, List.of("ca>=100"), "m {a}", List.of("b")));
        assertThat(p.table().declared()).isFalse();
        assertThat(ProcessConsumer.Rule.of(p).readSources()).isEqualTo(
            MetricJoinEvidence.readSources(ProcessConsumer.Rule.of(p).conds(), "m {a}", List.of("b")));
    }

    /** #2435: {held_since} is the Process's own word, never a column it reads; a duration in a column is one. */
    @Test
    void aHeldProcessReadsItsDurationColumnAndNotHeldSince() {
        StoredProcess p = new StoredProcess("p", "s", "t", List.of("co2_ppm>{co2_max}"), "decision.x",
            "{room} since {held_since}", List.of(), "room", true, null, 1, null, null, "{hold_minutes}m");
        assertThat(ProcessConsumer.Rule.of(p).readSources().get("spec.emit.message")).containsExactly("room");
        assertThat(ProcessConsumer.Rule.of(p).readSources().get("spec.hold")).containsExactly("hold_minutes");
        assertThat(ProcessConsumer.Rule.of(p).columnsRead()).containsExactlyInAnyOrder("co2_ppm", "co2_max", "room",
            "hold_minutes");
        assertThat(ProcessConsumer.Rule.of(p).readsClock()).as("time passing can make it hold long enough").isTrue();
    }

    /**
     * The review of #2445: a duration of zero or less in its column cannot be counted, as {@code spec.hold: 0m} is
     * refused — it breaks the hold as an empty column does, and the next valid reading starts it again.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aDurationOfZeroOrLessInItsColumnBreaksTheHold(int minutes) {
        ProcessConsumer.Rule rule = ProcessConsumer.Rule.of(new StoredProcess("p", "s", "t", List.of("co2_ppm>{co2_max}"),
            "decision.x", "{room}", List.of(), "room", true, null, 1, null, null, "{hold_minutes}m"));
        Instant at = Instant.parse("2026-12-09T09:45:00Z");
        Optional<Kept> since0910 = Optional.of(Kept.holding(Instant.parse("2026-12-09T09:10:00Z")));
        RowEntry.Observed inside = new RowEntry.Observed(0, List.of(TRUE));

        RowEntry.Step step = rule.step(since0910, inside, Map.of("hold_minutes", minutes), at);
        assertThat(step.decide()).isFalse();
        assertThat(step.next()).as("broken, not decided").isEmpty();
        assertThat(rule.step(since0910, inside, Map.of("hold_minutes", 30), at).decide()).as("35 minutes of 30: held")
            .isTrue();
    }
}
