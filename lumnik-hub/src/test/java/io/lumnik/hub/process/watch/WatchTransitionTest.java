package io.lumnik.hub.process.watch;

import io.lumnik.hub.process.BandTable;
import io.lumnik.hub.process.BandTable.Band;
import io.lumnik.hub.process.BandTable.Descent;
import io.lumnik.hub.process.ProcessConsumer.Rule;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.Roll;
import io.lumnik.hub.process.RowEntry;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.Move;
import io.lumnik.hub.process.RowEntry.Observed;
import io.lumnik.hub.process.watch.WatchTransition.Action;
import io.lumnik.hub.process.watch.WatchTransition.Anchor;
import io.lumnik.hub.process.watch.WatchTransition.Change;
import io.lumnik.hub.process.watch.WatchTransition.Change.Delete;
import io.lumnik.hub.process.watch.WatchTransition.Change.Decide;
import io.lumnik.hub.process.watch.WatchTransition.Change.Put;
import io.lumnik.hub.process.watch.WatchTransition.Edge;
import io.lumnik.hub.process.watch.WatchTransition.Generation;
import io.lumnik.hub.process.watch.WatchTransition.Next;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.SequencedMap;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2211: the transition evaluator of a metric watch (spec §7, §9). The watch level decides what a generation is for —
 * a baseline, a comparison, nothing — and the subject level turns a compared generation into entries and rows; the
 * stories are the spec's §14.
 */
class WatchTransitionTest {

    private static final WatchFingerprint F = WatchFingerprint.parse("{\"condition\":[\"a < 15\"]}");
    private static final WatchFingerprint G = WatchFingerprint.parse("{\"condition\":[\"a < 10\"]}");
    private static final Watch OBS = new Watch(Watch.State.OBSERVING, null, F, 1L, null, 4L, 40L);
    private static final String UNFIT = "coverage_days is no longer a column of coverage_by_article";

    /** The step of a Process that reads no periods column: no anchors, no roll. */
    private static Next step(Watch w, String unfit, Generation available, WatchFingerprint current) {
        return WatchTransition.step(w, unfit, available, current, anchors(), null);
    }

    /** An entry's rule, as the watch compares it: never a date. */
    private static final String QUARTER = "over ordered_on, the quarter to date against the previous quarter to the "
        + "same day (Europe/Paris)";
    private static final String MONTH = QUARTER.replace("quarter", "month");

    /**
     * Entry then start, pair by pair, in order, each under {@link #QUARTER}; a null start is an entry read whose anchor
     * is unknown.
     */
    private static SequencedMap<String, Anchor> anchors(String... entryThenStart) {
        SequencedMap<String, Anchor> anchors = new LinkedHashMap<>();
        started(entryThenStart).forEach((entry, start) -> anchors.put(entry, new Anchor(QUARTER, start)));
        return anchors;
    }

    /** Entry then start, pair by pair, in order: the entries a period started with. */
    private static SequencedMap<String, LocalDate> started(String... entryThenStart) {
        SequencedMap<String, LocalDate> started = new LinkedHashMap<>();
        for (int i = 0; i < entryThenStart.length; i += 2) {
            String start = entryThenStart[i + 1];
            started.put(entryThenStart[i], start == null ? null : LocalDate.parse(start));
        }
        return started;
    }

    // ── the decision table, shared with a Workflow entry (#2232, export-on-workflow-entry spec §15.1) ──

    @ParameterizedTest(name = "{0} then {1} → {2}")
    @CsvSource({
        "OUTSIDE, TRUE,    ENTER",
        "INSIDE,  TRUE,    HOLD",
        "UNKNOWN, TRUE,    INSIDE_SILENT",
        "OUTSIDE, FALSE,   OUTSIDE_SILENT",
        "INSIDE,  FALSE,   OUTSIDE_SILENT",
        "UNKNOWN, FALSE,   OUTSIDE_SILENT",
        "OUTSIDE, UNKNOWN, HOLD",
        "INSIDE,  UNKNOWN, HOLD",
        "UNKNOWN, UNKNOWN, HOLD",
    })
    void the_decision_table_is_one_answer(Row.State before, Verdict now, Edge edge) {
        assertThat(WatchTransition.edge(before, now)).isEqualTo(edge);
    }

    // ── the watch level ─────────────────────────────────────────────────────────────────────────

    @Test
    void a_fresh_watch_baselines_the_available_generation() {
        Next next = step(Watch.fresh(F), null, new Generation(5, 50), F);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch())
            .isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 5L, null, 5L, 50L, anchors(), 5L, started()));
    }

    @Test
    void a_fresh_watch_without_a_generation_is_unknown() {
        Next next = step(Watch.fresh(F), null, null, F);
        assertThat(next.action()).isEqualTo(Action.NONE);
        assertThat(next.watch()).isEqualTo(Watch.fresh(F));
    }

    @Test
    void nothing_available_is_unknown_and_keeps_the_last_state() {
        Next gap = step(OBS, null, null, F);
        assertThat(gap.action()).isEqualTo(Action.NONE);
        assertThat(gap.watch()).isEqualTo(new Watch(Watch.State.UNKNOWN, null, F, 1L, null, 4L, 40L));
        Next after = step(gap.watch(), null, new Generation(6, 60), F);
        assertThat(after.action()).isEqualTo(Action.COMPARE);
        assertThat(after.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L));
    }

    @Test
    void a_generation_already_evaluated_is_nothing() {
        for (Generation g : List.of(new Generation(4, 40), new Generation(3, 30))) {
            Next next = step(OBS, null, g, F);
            assertThat(next.action()).isEqualTo(Action.NONE);
            assertThat(next.watch()).isEqualTo(OBS);
        }
    }

    @Test
    void a_newer_generation_compares() {
        Next next = step(OBS, null, new Generation(6, 60), F);
        assertThat(next.action()).isEqualTo(Action.COMPARE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L));
    }

    @Test
    void unfit_suspends_and_keeps_everything_else() {
        Next next = step(OBS, UNFIT, new Generation(6, 60), F);
        assertThat(next.action()).isEqualTo(Action.NONE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.SUSPENDED, UNFIT, F, 1L, null, 4L, 40L));
    }

    @Test
    void fitting_again_compares_when_the_fingerprint_is_equal() {
        Watch suspended = step(OBS, UNFIT, new Generation(6, 60), F).watch();
        Next next = step(suspended, null, new Generation(7, 70), F);
        assertThat(next.action()).isEqualTo(Action.COMPARE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 7L, 70L));
    }

    @Test
    void fitting_again_baselines_when_it_changed() {
        Watch suspended = step(OBS, UNFIT, new Generation(6, 60), F).watch();
        Next next = step(suspended, null, new Generation(7, 70), G);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, G, 7L, "the condition changed", 7L,
            70L, anchors(), 7L, started()));
    }

    /** Evaluated under another fingerprint is not evaluated under this one: a baseline, never a skip. */
    @Test
    void a_changed_fingerprint_baselines_even_an_evaluated_generation() {
        Next next = step(OBS, null, new Generation(4, 40), G);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, G, 4L, "the condition changed", 4L,
            40L, anchors(), 4L, started()));
    }

    @Test
    void a_reset_carries_its_cause() {
        Next next = step(Watch.reset(G, "the process was enabled again"), null, new Generation(4, 40),
            G);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch().baselineCause()).isEqualTo("the process was enabled again");
        assertThat(next.watch().baselineGeneration()).isEqualTo(4L);
    }

    @Test
    void a_watch_says_only_what_its_state_allows() {
        assertThatThrownBy(() -> new Watch(Watch.State.SUSPENDED, null, F, null, null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Watch(Watch.State.OBSERVING, UNFIT, F, 1L, null, 1L, 10L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Watch(Watch.State.OBSERVING, null, F, 1L, null, 1L, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Watch(Watch.State.OBSERVING, null, F, null, null, 1L, 10L))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Watch(Watch.State.UNKNOWN, null, null, null, null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Watch(Watch.State.OBSERVING, null, F, 1L, null, 1L, 10L, anchors(), null,
            started("trimestre", "2026-10-01")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("a watch's period started at a generation");
        assertThatThrownBy(() -> new Watch(Watch.State.OBSERVING, null, F, 1L, null, 1L, 10L,
            anchors("trimestre", null), null, started()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("a watch remembers known anchors only");
        assertThatThrownBy(() -> new Watch(Watch.State.OBSERVING, null, F, 1L, null, 1L, 10L, anchors(), 1L,
            started("trimestre", null)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("a watch remembers known anchors only");
        assertThatThrownBy(() -> new Anchor(null, LocalDate.parse("2026-10-01")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("an anchor has its entry's rule");
    }

    @Test
    void aBandIsKeptInsideOnly() {
        assertThat(new Row(Row.State.INSIDE, null, "palier-2").band()).isEqualTo("palier-2");
        assertThat(new Row(Row.State.INSIDE, 3L).band()).isNull();
        assertThatThrownBy(() -> new Row(Row.State.OUTSIDE, 3L, "palier-2")).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("a band is kept inside only");
        assertThatThrownBy(() -> new Row(Row.State.UNKNOWN, null, "palier-2")).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("a band is kept inside only");
    }

    @Test
    void a_row_says_only_what_its_state_allows() {
        assertThatThrownBy(() -> new Row(Row.State.OUTSIDE, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Row(Row.State.UNKNOWN, 3L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Row(null, null)).isInstanceOf(IllegalArgumentException.class);
    }

    // ── the period (#2304): an entry's anchor, its current window's first day, rolls the watch ────

    private static final Generation G6 = new Generation(6, 60);

    /** Observing since the baseline on 1, last on 4, remembering {@code anchors} and the period it last started. */
    private static Watch observing(SequencedMap<String, Anchor> anchors, Long periodGeneration,
                                   SequencedMap<String, LocalDate> periodStarted) {
        return new Watch(Watch.State.OBSERVING, null, F, 1L, null, 4L, 40L, anchors, periodGeneration, periodStarted);
    }

    @Test
    void anAnchorForwardRearms() {
        Next next = WatchTransition.step(observing(anchors("trimestre", "2026-07-01"), 1L, started()), null, G6, F,
            anchors("trimestre", "2026-10-01"), Roll.REARM);
        assertThat(next.action()).isEqualTo(Action.REARM);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L,
            anchors("trimestre", "2026-10-01"), 6L, started("trimestre", "2026-10-01")));
    }

    @Test
    void anAnchorForwardContinues() {
        Next next = WatchTransition.step(observing(anchors("trimestre", "2026-07-01"), 1L, started()), null, G6, F,
            anchors("trimestre", "2026-10-01"), Roll.CONTINUE);
        assertThat(next.action()).as("the state crosses the period").isEqualTo(Action.COMPARE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L,
            anchors("trimestre", "2026-10-01"), 6L, started("trimestre", "2026-10-01")));
    }

    /** T4 back to T3, the coverage reset: never a new business period, never a decision. */
    @Test
    void anAnchorBackIsASilentBaseline() {
        Watch rolled = observing(anchors("trimestre", "2026-10-01"), 4L, started("trimestre", "2026-10-01"));
        Next next = WatchTransition.step(rolled, null, G6, F, anchors("trimestre", "2026-07-01"), Roll.REARM);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 6L,
            "the period of trimestre moved back", 6L, 60L, anchors("trimestre", "2026-07-01"), 6L, started()));
    }

    @Test
    void backWinsOverForward() {
        Watch w = observing(anchors("mois", "2026-10-01", "trimestre", "2026-10-01"), 1L, started());
        Next next = WatchTransition.step(w, null, G6, F, anchors("mois", "2026-11-01", "trimestre", "2026-07-01"),
            Roll.REARM);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch().baselineCause()).isEqualTo("the period of trimestre moved back");
        assertThat(next.watch().anchors()).isEqualTo(anchors("mois", "2026-11-01", "trimestre", "2026-07-01"));
        assertThat(next.watch().periodStarted()).isEmpty();
        // two moved back: the first in the anchors' order is named
        assertThat(WatchTransition.step(w, null, G6, F, anchors("trimestre", "2026-07-01", "mois", "2026-09-01"),
            Roll.REARM).watch().baselineCause()).isEqualTo("the period of trimestre moved back");
    }

    /** A result without coverage has no anchor: unknown, so its first known anchor is no roll. */
    @Test
    void anUnknownAnchorIsNoRoll() {
        Next next = WatchTransition.step(OBS, null, G6, F, anchors("trimestre", "2026-10-01"), Roll.REARM);
        assertThat(next.action()).isEqualTo(Action.COMPARE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L,
            anchors("trimestre", "2026-10-01"), null, started()));
    }

    @Test
    void theLastKnownAnchorIsKept() {
        Next gap = WatchTransition.step(observing(anchors("trimestre", "2026-07-01"), 1L, started()), null, G6, F,
            anchors("trimestre", null), Roll.REARM);
        assertThat(gap.action()).isEqualTo(Action.COMPARE);
        assertThat(gap.watch().anchors()).isEqualTo(anchors("trimestre", "2026-07-01"));
        Next roll = WatchTransition.step(gap.watch(), null, new Generation(7, 70), F,
            anchors("trimestre", "2026-10-01"), Roll.REARM);
        assertThat(roll.action()).as("rolled against the anchor kept").isEqualTo(Action.REARM);
        assertThat(roll.watch().periodStarted()).isEqualTo(started("trimestre", "2026-10-01"));
    }

    /** A message that stops citing an entry: its anchor goes, so citing it again later is unknown, never a roll. */
    @Test
    void anEntryNoLongerReadIsForgotten() {
        Next next = WatchTransition.step(observing(anchors("mois", "2026-10-01", "trimestre", "2026-07-01"), 1L,
            started()), null, G6, F, anchors("trimestre", "2026-07-01"), Roll.REARM);
        assertThat(next.action()).isEqualTo(Action.COMPARE);
        assertThat(next.watch().anchors()).isEqualTo(anchors("trimestre", "2026-07-01"));
    }

    @Test
    void noPeriodNoAnchorsNoRoll() {
        Next next = WatchTransition.step(OBS, null, G6, F, anchors(), null);
        assertThat(next.action()).isEqualTo(Action.COMPARE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L));
    }

    /** A definition change is a silent baseline before any anchor is looked at: never a roll, never "moved back". */
    @Test
    void aFingerprintChangeStillBaselinesFirst() {
        Watch rolled = observing(anchors("trimestre", "2026-10-01"), 4L, started("trimestre", "2026-10-01"));
        for (String start : List.of("2026-07-01", "2027-01-01")) {
            Next next = WatchTransition.step(rolled, null, G6, G, anchors("trimestre", start), Roll.REARM);
            assertThat(next.action()).isEqualTo(Action.BASELINE);
            assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, G, 6L, "the condition changed",
                6L, 60L, anchors("trimestre", start), 6L, started()));
        }
    }

    @Test
    void onlyTheEntriesThatMovedForwardStartAPeriod() {
        Watch w = observing(anchors("mois", "2026-10-01", "trimestre", "2026-10-01"), 1L, started());
        Next next = WatchTransition.step(w, null, G6, F, anchors("mois", "2026-11-01", "trimestre", "2026-10-01"),
            Roll.REARM);
        assertThat(next.action()).isEqualTo(Action.REARM);
        assertThat(next.watch().periodStarted()).isEqualTo(started("mois", "2026-11-01"));
        assertThat(next.watch().anchors()).isEqualTo(anchors("mois", "2026-11-01", "trimestre", "2026-10-01"));
        assertThat(next.watch().periodGeneration()).isEqualTo(6L);
        // both rolling (a new year): each one, in the anchors' order — the Process's, never the stored one
        Next both = WatchTransition.step(w, null, G6, F, anchors("trimestre", "2027-01-01", "mois", "2027-01-01"),
            Roll.REARM);
        assertThat(both.watch().periodStarted().sequencedKeySet()).containsExactly("trimestre", "mois");
        assertThat(both.watch().anchors().sequencedKeySet()).containsExactly("trimestre", "mois");
    }

    /**
     * The metric re-applied from the quarter to the month: the anchor moves, but under another rule — a new
     * definition, never a new period. A silent baseline naming the entry, which wins over another entry moving forward,
     * and is one even while the new rule's anchor is unknown.
     */
    @Test
    void aNewRuleIsASilentBaselineNeverARoll() {
        String why = "the definition of the periods entry trimestre changed";
        Watch rolled = observing(anchors("trimestre", "2026-10-01"), 4L, started("trimestre", "2026-10-01"));
        SequencedMap<String, Anchor> month = new LinkedHashMap<>();
        month.put("trimestre", new Anchor(MONTH, LocalDate.parse("2026-11-01")));
        Next next = WatchTransition.step(rolled, null, G6, F, month, Roll.REARM);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 6L, why, 6L, 60L, month, 6L,
            started()));

        SequencedMap<String, Anchor> unknown = new LinkedHashMap<>();
        unknown.put("trimestre", new Anchor(MONTH, null));
        Next blind = WatchTransition.step(rolled, null, G6, F, unknown, Roll.REARM);
        assertThat(blind.action()).isEqualTo(Action.BASELINE);
        assertThat(blind.watch().baselineCause()).isEqualTo(why);
        assertThat(blind.watch().anchors()).as("nothing known of the new rule").isEmpty();

        Watch two = observing(anchors("mois", "2026-10-01", "trimestre", "2026-10-01"), 1L, started());
        SequencedMap<String, Anchor> both = anchors("mois", "2026-11-01");
        both.put("trimestre", new Anchor(MONTH, LocalDate.parse("2026-11-01")));
        Next first = WatchTransition.step(two, null, G6, F, both, Roll.REARM);
        assertThat(first.action()).isEqualTo(Action.BASELINE);
        assertThat(first.watch().baselineCause()).isEqualTo(why);
        assertThat(first.watch().periodStarted()).isEmpty();
    }

    /**
     * An entry the Process starts reading (a message re-applied, which no fingerprint holds): recorded with its rule
     * and its anchor, never a roll; its next period is one.
     */
    @Test
    void anEntryReadSinceIsRecordedNeverARoll() {
        Watch w = observing(anchors("trimestre", "2026-10-01"), 1L, started());
        SequencedMap<String, Anchor> now = anchors("trimestre", "2026-10-01");
        now.put("mois", new Anchor(MONTH, LocalDate.parse("2026-11-01")));
        Next next = WatchTransition.step(w, null, G6, F, now, Roll.REARM);
        assertThat(next.action()).isEqualTo(Action.COMPARE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L, now, 1L,
            started()));
        assertThat(next.watch().anchors().sequencedKeySet()).containsExactly("trimestre", "mois");

        SequencedMap<String, Anchor> december = anchors("trimestre", "2026-10-01");
        december.put("mois", new Anchor(MONTH, LocalDate.parse("2026-12-01")));
        Next roll = WatchTransition.step(next.watch(), null, new Generation(7, 70), F, december, Roll.REARM);
        assertThat(roll.action()).isEqualTo(Action.REARM);
        assertThat(roll.watch().periodStarted()).isEqualTo(started("mois", "2026-12-01"));
    }

    /** Whatever caused it: the first one, a definition change, an anchor moving back. */
    @Test
    void aBaselineEmptiesPeriodStarted() {
        Watch rolled = observing(anchors("trimestre", "2026-10-01"), 4L, started("trimestre", "2026-10-01"));
        List<Next> baselines = List.of(
            WatchTransition.step(Watch.fresh(F), null, G6, F, anchors("trimestre", "2026-10-01"), Roll.REARM),
            WatchTransition.step(rolled, null, G6, G, anchors("trimestre", "2026-10-01"), Roll.REARM),
            WatchTransition.step(rolled, null, G6, F, anchors("trimestre", "2026-07-01"), Roll.REARM));
        for (Next next : baselines) {
            assertThat(next.action()).isEqualTo(Action.BASELINE);
            assertThat(next.watch().periodGeneration()).isEqualTo(6L);
            assertThat(next.watch().periodStarted()).isEmpty();
        }
    }

    /** Unfit, nothing available, already evaluated: the period is kept as it was, whatever the anchors say. */
    @Test
    void thePeriodSurvivesWhatEvaluatesNothing() {
        Watch rolled = observing(anchors("trimestre", "2026-10-01"), 4L, started("trimestre", "2026-10-01"));
        SequencedMap<String, Anchor> later = anchors("trimestre", "2027-01-01");
        for (Next next : List.of(WatchTransition.step(rolled, UNFIT, G6, F, later, Roll.REARM),
            WatchTransition.step(rolled, null, null, F, later, Roll.REARM),
            WatchTransition.step(rolled, null, new Generation(4, 40), F, later, Roll.REARM))) {
            assertThat(next.action()).isEqualTo(Action.NONE);
            assertThat(next.watch().anchors()).isEqualTo(rolled.anchors());
            assertThat(next.watch().periodGeneration()).isEqualTo(4L);
            assertThat(next.watch().periodStarted()).isEqualTo(rolled.periodStarted());
        }
    }

    // ── the subject level ───────────────────────────────────────────────────────────────────────

    private static final List<String> KEYS = List.of("article", "warehouse");

    /** A {@code when} Process on a metric: a table of one band with no name. */
    private static Rule when(String... lines) {
        return Rule.of(new StoredProcess("p", "s", null, List.of(lines), "decision.x", null, List.of(), null, true, "m",
            1));
    }

    private static final Rule LOW = when("coverage_days < 15");

    /** A point of article {@code a} at LYON; {@code coverage} may be null. */
    private static Map<String, Object> point(String a, Integer coverage) {
        Map<String, Object> p = new HashMap<>();
        p.put("article", a);
        p.put("warehouse", "LYON");
        p.put("coverage_days", coverage);
        return p;
    }

    private static String digest(String a) {
        return WatchSubject.of(KEYS, point(a, 0)).digest();
    }

    /** What the store would hold: the rows by digest, the watch's last generation; each change applied as it comes. */
    private static final class Store {
        final List<String> keys;
        final Rule rule;
        final Map<String, Row> rows = new HashMap<>();
        final List<Change> changes = new ArrayList<>();
        long last;

        Store(List<String> keys, Rule rule) {
            this.keys = keys;
            this.rule = rule;
        }

        List<Decide> baseline(long g, List<Map<String, Object>> points) {
            changes.clear();
            rows.clear();
            WatchTransition.baseline(keys, rule, points.iterator(), this::apply);
            last = g;
            return decides();
        }

        /** {@code compare} consumes the map it is given: the store hands it a copy, as reading the rows would. */
        List<Decide> generation(long g, List<Map<String, Object>> points) {
            changes.clear();
            WatchTransition.compare(new HashMap<>(rows), last, keys, rule, points.iterator(), this::apply);
            last = g;
            return decides();
        }

        private void apply(Change c) {
            changes.add(c);
            switch (c) {
                case Put p -> rows.put(p.subject().digest(), p.row());
                // as the store does: a band reached is the row, no band deletes it
                case Decide d -> d.reached().ifPresentOrElse(
                    k -> rows.put(d.subject().digest(), new Row(Row.State.INSIDE, d.enteredSince(), k.band())),
                    () -> rows.remove(d.subject().digest()));
                case Delete d -> rows.remove(d.digest());
            }
        }

        private List<Decide> decides() {
            return changes.stream().filter(Decide.class::isInstance).map(Decide.class::cast).toList();
        }
    }

    @Test
    void the_baseline_is_silent() {
        Store s = new Store(KEYS, LOW);
        assertThat(s.baseline(1, List.of(point("A", 18), point("B", 8), point("C", null)))).isEmpty();
        assertThat(s.rows).isEqualTo(Map.of(digest("B"), new Row(Row.State.INSIDE, null),
            digest("C"), new Row(Row.State.UNKNOWN, null)));
    }

    @Test
    void an_entry_opens_once() {
        Store s = new Store(KEYS, LOW);
        s.baseline(1, List.of(point("A", 18)));
        List<Decide> g2 = s.generation(2, List.of(point("A", 8)));
        assertThat(g2).hasSize(1);
        assertThat(g2.getFirst().enteredSince()).isEqualTo(1);
        assertThat(g2.getFirst().point()).isEqualTo(point("A", 8));
        assertThat(g2.getFirst().subject().digest()).isEqualTo(digest("A"));
        assertThat(s.generation(3, List.of(point("A", 8)))).isEmpty();
        assertThat(s.changes).isEmpty();
    }

    @Test
    void leaving_rearms() {
        Store s = new Store(KEYS, LOW);
        s.baseline(1, List.of(point("A", 18)));
        s.generation(2, List.of(point("A", 8)));
        s.generation(3, List.of(point("A", 8)));
        assertThat(s.generation(4, List.of(point("A", 20)))).isEmpty();
        assertThat(s.rows).isEmpty();
        List<Decide> g5 = s.generation(5, List.of(point("A", 7)));
        assertThat(g5).extracting(Decide::enteredSince).containsExactly(4L);
    }

    @Test
    void a_null_between_cites_the_last_definite_outside() {
        Store s = new Store(KEYS, LOW);
        s.baseline(3, List.of(point("A", 8)));
        s.generation(4, List.of(point("A", 20)));
        assertThat(s.generation(5, List.of(point("A", null)))).isEmpty();
        assertThat(s.changes).containsExactly(new Put(WatchSubject.of(KEYS, point("A", null)),
            new Row(Row.State.OUTSIDE, 4L)));
        assertThat(s.generation(6, List.of(point("A", 7)))).extracting(Decide::enteredSince).containsExactly(4L);
    }

    @Test
    void a_null_while_inside_keeps_it_inside() {
        Store s = new Store(KEYS, LOW);
        s.baseline(1, List.of(point("A", 8)));
        s.generation(2, List.of(point("A", null)));
        assertThat(s.changes).isEmpty();
        assertThat(s.rows).isEqualTo(Map.of(digest("A"), new Row(Row.State.INSIDE, null)));
        assertThat(s.generation(3, List.of(point("A", 8)))).isEmpty();
    }

    @Test
    void one_false_filter_exits_beside_a_null() {
        Store s = new Store(KEYS, when("a < 15", "b = X"));
        Map<String, Object> inside = point("A", null);
        inside.put("a", 8);
        inside.put("b", "X");
        s.baseline(1, List.of(inside));
        Map<String, Object> half = point("A", null);
        half.put("a", null);
        half.put("b", "Y");
        s.generation(2, List.of(half));
        assertThat(s.changes).containsExactly(new Delete(digest("A")));
    }

    @Test
    void unknown_at_baseline_never_claims_an_entry() {
        Store s = new Store(KEYS, LOW);
        s.baseline(1, List.of(point("A", null)));
        assertThat(s.generation(2, List.of(point("A", 8)))).isEmpty();
        assertThat(s.changes).containsExactly(new Put(WatchSubject.of(KEYS, point("A", 8)),
            new Row(Row.State.INSIDE, null)));
        s.generation(3, List.of(point("A", 20)));
        assertThat(s.changes).containsExactly(new Delete(digest("A")));
        assertThat(s.generation(4, List.of(point("A", 7)))).extracting(Decide::enteredSince).containsExactly(3L);
    }

    @Test
    void a_new_group_inside_enters() {
        Store s = new Store(KEYS, LOW);
        s.baseline(1, List.of(point("A", 18)));
        List<Decide> g2 = s.generation(2, List.of(point("A", 18), point("B", 8)));
        assertThat(g2).extracting(e -> e.subject().digest()).containsExactly(digest("B"));
        assertThat(g2).extracting(Decide::enteredSince).containsExactly(1L);
    }

    @Test
    void a_vanished_group_rearms() {
        Store s = new Store(KEYS, LOW);
        s.baseline(1, List.of(point("A", 18), point("B", 8)));
        s.generation(2, List.of(point("A", 18)));
        assertThat(s.changes).containsExactly(new Delete(digest("B")));
        assertThat(s.generation(3, List.of(point("A", 18), point("B", 8))))
            .extracting(Decide::enteredSince).containsExactly(2L);
    }

    @Test
    void a_metric_without_keys_is_one_subject() {
        Store s = new Store(List.of(), LOW);
        int enters = s.baseline(1, List.of(total(18))).size();
        long g = 1;
        for (int coverage : new int[] {8, 8, 20, 7}) enters += s.generation(++g, List.of(total(coverage))).size();
        assertThat(enters).isEqualTo(2);
        assertThat(s.rows).containsOnlyKeys(WatchSubject.of(List.of(), total(7)).digest());
    }

    private static Map<String, Object> total(int coverage) {
        return new HashMap<>(Map.of("coverage_days", coverage));
    }

    @Test
    void a_bridge_lives_only_across_unknowns() {
        Store s = new Store(KEYS, LOW);
        Put bridge = new Put(WatchSubject.of(KEYS, point("A", null)), new Row(Row.State.OUTSIDE, 1L));
        s.baseline(1, List.of(point("A", 20)));
        s.generation(2, List.of(point("A", null)));
        assertThat(s.changes).containsExactly(bridge);
        s.generation(3, List.of(point("A", null)));
        assertThat(s.changes).isEmpty();
        assertThat(s.rows.get(digest("A"))).isEqualTo(new Row(Row.State.OUTSIDE, 1L));
        s.generation(4, List.of(point("A", 20)));
        assertThat(s.changes).containsExactly(new Delete(digest("A")));
        assertThat(s.rows).isEmpty();
        s.generation(5, List.of(point("A", null)));
        assertThat(s.rows.get(digest("A"))).isEqualTo(new Row(Row.State.OUTSIDE, 4L));
        s.generation(6, List.of(point("B", 30)));
        assertThat(s.changes).containsExactly(new Delete(digest("A")));
        s.generation(7, List.of(point("A", null)));
        assertThat(s.rows.get(digest("A"))).isEqualTo(new Row(Row.State.OUTSIDE, 6L));
        assertThat(s.generation(8, List.of(point("A", 8)))).extracting(Decide::enteredSince).containsExactly(6L);
    }

    /**
     * Bounded whatever the churn: after each generation a subject has a row exactly when its verdict there was true
     * or unknown, so the rows are a part of that generation's groups. Bridges form and go along the way.
     */
    @Test
    void rows_stay_within_the_last_generation_under_churn() {
        Random random = new Random(2211);
        Store s = new Store(KEYS, LOW);
        int bridgesWritten = 0;
        int bridgesEnded = 0;
        for (long g = 1; g <= 60; g++) {
            List<Map<String, Object>> points = new ArrayList<>();
            Map<String, Verdict> verdicts = new HashMap<>();
            for (int i = 0; i < 200; i++) {
                if (random.nextInt(4) == 0) continue;   // absent from this generation
                Integer coverage = random.nextInt(3) == 0 ? null : random.nextInt(31);
                points.add(point("A-" + i, coverage));
                verdicts.put(digest("A-" + i),
                    coverage == null ? Verdict.UNKNOWN : coverage < 15 ? Verdict.TRUE : Verdict.FALSE);
            }
            Set<String> bridgedBefore = new HashSet<>();
            s.rows.forEach((d, row) -> {
                if (row.state() == Row.State.OUTSIDE) bridgedBefore.add(d);
            });
            if (g == 1) s.baseline(g, points);
            else s.generation(g, points);
            for (Change c : s.changes) {
                if (c instanceof Put p && p.row().state() == Row.State.OUTSIDE) bridgesWritten++;
                String d = switch (c) {
                    case Put p -> p.subject().digest();
                    case Decide e -> e.subject().digest();
                    case Delete x -> x.digest();
                };
                if (bridgedBefore.contains(d) && !(c instanceof Put)) bridgesEnded++;
            }
            for (String d : verdicts.keySet()) {
                Verdict v = verdicts.get(d);
                assertThat(s.rows.containsKey(d)).as("generation %d", g).isEqualTo(v != Verdict.FALSE);
                if (v == Verdict.TRUE) assertThat(s.rows.get(d).state()).isEqualTo(Row.State.INSIDE);
                if (s.rows.containsKey(d) && s.rows.get(d).state() == Row.State.OUTSIDE)
                    assertThat(v).isEqualTo(Verdict.UNKNOWN);
            }
            assertThat(verdicts.keySet()).containsAll(s.rows.keySet());
            assertThat(s.rows.size()).isLessThanOrEqualTo(points.size());
        }
        assertThat(bridgesWritten).isPositive();
        assertThat(bridgesEnded).isPositive();
    }

    // ── a table of bands on a metric (#2301) ────────────────────────────────────────────────────

    private static final long LAST = 9;

    /**
     * A {@code when} Process moves as today's decision table says, for every row and verdict: today's
     * {@code Enter} is a {@code Decide RISE} with the same {@code enteredSince}, every other change is the same.
     */
    @ParameterizedTest(name = "{0} then {1}")
    @CsvSource({
        "NONE, TRUE", "NONE, FALSE", "NONE, UNKNOWN",
        "INSIDE, TRUE", "INSIDE, FALSE", "INSIDE, UNKNOWN",
        "UNKNOWN, TRUE", "UNKNOWN, FALSE", "UNKNOWN, UNKNOWN",
        "OUTSIDE, TRUE", "OUTSIDE, FALSE", "OUTSIDE, UNKNOWN",
    })
    void aOneBandTableStepsAsTheEdgeTable(String before, Verdict verdict) {
        Row row = switch (before) {
            case "NONE" -> null;
            case "OUTSIDE" -> new Row(Row.State.OUTSIDE, 3L);
            default -> new Row(Row.State.valueOf(before), null);
        };
        Map<String, Object> point = point("A", switch (verdict) {
            case TRUE -> 8;
            case FALSE -> 20;
            case UNKNOWN -> null;
        });
        WatchSubject s = WatchSubject.of(KEYS, point);
        Map<String, Row> rows = new HashMap<>();
        if (row != null) rows.put(s.digest(), row);
        List<Change> changes = new ArrayList<>();
        WatchTransition.compare(rows, LAST, KEYS, LOW, List.of(point).iterator(), changes::add);
        assertThat(changes).hasSizeLessThanOrEqualTo(1);
        Change actual = changes.isEmpty() ? null : changes.getFirst();
        // today's transition, read off the shared decision table
        switch (WatchTransition.edge(row == null ? Row.State.OUTSIDE : row.state(), verdict)) {
            case ENTER -> assertThat(actual).isEqualTo(new Decide(s, point, Move.RISE, Optional.empty(),
                new Observed(0, List.of(Verdict.TRUE)), row == null ? LAST : row.lastOutsideGeneration(),
                Optional.of(new Kept(RowEntry.State.INSIDE, null))));
            case INSIDE_SILENT -> assertThat(actual).isEqualTo(new Put(s, new Row(Row.State.INSIDE, null)));
            case OUTSIDE_SILENT -> assertThat(actual).isEqualTo(row == null ? null : new Delete(s.digest()));
            case HOLD -> assertThat(actual).isEqualTo(row == null ? new Put(s, new Row(Row.State.OUTSIDE, LAST)) : null);
        }
    }

    private static final Band HORS_PALIER = new Band("hors-palier", List.of(), "d", List.of());

    /** Two bands, highest first: under 5 days with late orders, then under 15 days. */
    private static Rule paliers(Descent descent) {
        BandTable table = new BandTable(List.of(
            new Band("palier-2", List.of("coverage_days < 5", "late_orders > 0"), "m2", List.of()),
            new Band("palier-1", List.of("coverage_days < 15"), "m1", List.of())), HORS_PALIER, descent);
        return Rule.of(new StoredProcess("p", "s", null, null, "decision.x", null, List.of(), null, true, "m", 1, null,
            table));
    }

    private static final Rule SILENT = paliers(Descent.SILENT);
    private static final Rule DECIDE = paliers(Descent.DECIDE);

    /** A point of article {@code a} with one late order. */
    private static Map<String, Object> late(String a, Integer coverage) {
        Map<String, Object> p = point(a, coverage);
        p.put("late_orders", 1);
        return p;
    }

    private static WatchSubject subject(String a) {
        return WatchSubject.of(KEYS, point(a, 0));
    }

    private static Observed observed(Verdict... membership) {
        List<Verdict> m = List.of(membership);
        return new Observed(BandTable.rank(m), m);
    }

    private static final Observed IN_2 = observed(Verdict.TRUE);
    private static final Observed IN_1 = observed(Verdict.FALSE, Verdict.TRUE);
    private static final Observed NO_BAND = observed(Verdict.FALSE, Verdict.FALSE);

    private static Optional<Kept> in(String band) {
        return Optional.of(new Kept(RowEntry.State.INSIDE, band));
    }

    @Test
    void aRiseFromNoBandCitesTheLastOutsideGeneration() {
        Store s = new Store(KEYS, SILENT);
        s.baseline(1, List.of(late("A", 20)));
        assertThat(s.generation(2, List.of(late("A", 8)))).containsExactly(new Decide(subject("A"), late("A", 8),
            Move.RISE, Optional.empty(), IN_1, 1L, in("palier-1")));
        assertThat(s.rows).isEqualTo(Map.of(digest("A"), new Row(Row.State.INSIDE, 1L, "palier-1")));
        s.generation(3, List.of(late("A", 20)));
        assertThat(s.changes).containsExactly(new Delete(digest("A")));
        assertThat(s.generation(4, List.of(late("A", 3)))).containsExactly(new Decide(subject("A"), late("A", 3),
            Move.RISE, Optional.empty(), IN_2, 3L, in("palier-2")));
    }

    @Test
    void aRiseAcrossTheBridgeCitesTheBridgesGeneration() {
        Store s = new Store(KEYS, SILENT);
        s.baseline(1, List.of(late("A", 20)));
        s.generation(2, List.of(late("A", 20)));
        assertThat(s.changes).isEmpty();
        s.generation(3, List.of(late("A", null)));
        assertThat(s.changes).containsExactly(new Put(subject("A"), new Row(Row.State.OUTSIDE, 2L)));
        assertThat(s.generation(4, List.of(late("A", 3)))).containsExactly(new Decide(subject("A"), late("A", 3),
            Move.RISE, Optional.empty(), IN_2, 2L, in("palier-2")));
        assertThat(s.rows).isEqualTo(Map.of(digest("A"), new Row(Row.State.INSIDE, 2L, "palier-2")));
    }

    @Test
    void aBandHeldAcrossAnUnknownRisesFromThatBand() {
        Store s = new Store(KEYS, SILENT);
        s.baseline(1, List.of(late("A", 20)));
        s.generation(2, List.of(late("A", 8)));
        s.generation(3, List.of(late("A", null)));
        assertThat(s.changes).isEmpty();
        List<Decide> g4 = s.generation(4, List.of(late("A", 3)));
        assertThat(g4).containsExactly(new Decide(subject("A"), late("A", 3), Move.RISE, in("palier-1"), IN_2, null,
            in("palier-2")));
        assertThat(s.rows).isEqualTo(Map.of(digest("A"), new Row(Row.State.INSIDE, null, "palier-2")));
    }

    @Test
    void aSilentDescentIntoABandWritesTheLowerBand() {
        Store silent = new Store(KEYS, SILENT);
        silent.baseline(1, List.of(late("A", 3)));
        assertThat(silent.generation(2, List.of(late("A", 8)))).isEmpty();
        assertThat(silent.changes).containsExactly(new Put(subject("A"), new Row(Row.State.INSIDE, null, "palier-1")));

        Store decide = new Store(KEYS, DECIDE);
        decide.baseline(1, List.of(late("A", 3)));
        assertThat(decide.generation(2, List.of(late("A", 8)))).containsExactly(new Decide(subject("A"),
            late("A", 8), Move.DESCENT, in("palier-2"), IN_1, null, in("palier-1")));
        assertThat(decide.rows).isEqualTo(Map.of(digest("A"), new Row(Row.State.INSIDE, null, "palier-1")));
    }

    @Test
    void aDecidedDescentIntoNoBandDeletesTheRowAndDecides() {
        Store decide = new Store(KEYS, DECIDE);
        decide.baseline(1, List.of(late("A", 3)));
        assertThat(decide.generation(2, List.of(late("A", 20)))).containsExactly(new Decide(subject("A"),
            late("A", 20), Move.DESCENT, in("palier-2"), NO_BAND, null, Optional.empty()));
        assertThat(decide.rows).isEmpty();

        Store silent = new Store(KEYS, SILENT);
        silent.baseline(1, List.of(late("A", 3)));
        silent.generation(2, List.of(late("A", 20)));
        assertThat(silent.changes).containsExactly(new Delete(digest("A")));
    }

    /** #2401: {@code palier-2} decides only from {@code palier-1}; a group reaching it from no band is silent, tracked. */
    @Test
    void onAMetricARiseFromABandFromDoesNotNameIsSilentButTracked() {
        BandTable table = new BandTable(List.of(
            new Band("palier-2", List.of("coverage_days < 5", "late_orders > 0"), "m2", List.of(), List.of("palier-1")),
            new Band("palier-1", List.of("coverage_days < 15"), "m1", List.of())), HORS_PALIER, Descent.SILENT);
        Rule rule = Rule.of(new StoredProcess("p", "s", null, null, "decision.x", null, List.of(), null, true, "m", 1,
            null, table));
        Store s = new Store(KEYS, rule);
        s.baseline(1, List.of(late("A", 20)));
        assertThat(s.generation(2, List.of(late("A", 3)))).as("no band → palier-2").isEmpty();
        assertThat(s.changes).containsExactly(new Put(subject("A"), new Row(Row.State.INSIDE, null, "palier-2")));
        assertThat(s.generation(3, List.of(late("A", 8)))).as("a silent descent").isEmpty();
        assertThat(s.generation(4, List.of(late("A", 3)))).containsExactly(new Decide(subject("A"), late("A", 3),
            Move.RISE, in("palier-1"), IN_2, null, in("palier-2")));
    }

    @Test
    void anUnknownAboveAnInsideBandIsNothing() {
        Store s = new Store(KEYS, DECIDE);
        s.baseline(1, List.of(late("A", 8)));
        Map<String, Object> above = late("A", 3);
        above.put("late_orders", null);   // palier-2 unknown, palier-1 true: the rank is unknown
        s.generation(2, List.of(above));
        assertThat(s.changes).isEmpty();
        assertThat(s.rows).isEqualTo(Map.of(digest("A"), new Row(Row.State.INSIDE, null, "palier-1")));
    }

    @Test
    void aGroupAbsentUnderDecideIsDeletedSilently() {
        Store s = new Store(KEYS, DECIDE);
        s.baseline(1, List.of(late("A", 3), late("B", 8)));
        s.generation(2, List.of(late("B", 8)));
        assertThat(s.changes).containsExactly(new Delete(digest("A")));
    }

    @Test
    void aBaselineWritesBandsAndUnknownsOnly() {
        Store s = new Store(KEYS, DECIDE);
        assertThat(s.baseline(1, List.of(late("A", 3), late("B", 8), late("C", 20), late("D", null)))).isEmpty();
        assertThat(s.changes).containsExactly(
            new Put(subject("A"), new Row(Row.State.INSIDE, null, "palier-2")),
            new Put(subject("B"), new Row(Row.State.INSIDE, null, "palier-1")),
            new Put(subject("D"), new Row(Row.State.UNKNOWN, null)));
    }

    @Test
    void anUnknownSinceTheBaselineAdoptsItsBandSilently() {
        Store s = new Store(KEYS, DECIDE);
        s.baseline(1, List.of(late("A", null), late("B", null)));
        assertThat(s.generation(2, List.of(late("A", 3), late("B", 20)))).isEmpty();
        assertThat(s.changes).containsExactly(new Put(subject("A"), new Row(Row.State.INSIDE, null, "palier-2")),
            new Delete(digest("B")));
    }
}
