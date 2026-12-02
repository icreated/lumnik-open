package io.lumnik.hub.process.watch;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.watch.WatchTransition.Action;
import io.lumnik.hub.process.watch.WatchTransition.Change;
import io.lumnik.hub.process.watch.WatchTransition.Change.Delete;
import io.lumnik.hub.process.watch.WatchTransition.Change.Enter;
import io.lumnik.hub.process.watch.WatchTransition.Change.Put;
import io.lumnik.hub.process.watch.WatchTransition.Edge;
import io.lumnik.hub.process.watch.WatchTransition.Generation;
import io.lumnik.hub.process.watch.WatchTransition.Next;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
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
        Next next = WatchTransition.step(Watch.fresh(F), null, new Generation(5, 50), F);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 5L, null, 5L, 50L));
    }

    @Test
    void a_fresh_watch_without_a_generation_is_unknown() {
        Next next = WatchTransition.step(Watch.fresh(F), null, null, F);
        assertThat(next.action()).isEqualTo(Action.NONE);
        assertThat(next.watch()).isEqualTo(Watch.fresh(F));
    }

    @Test
    void nothing_available_is_unknown_and_keeps_the_last_state() {
        Next gap = WatchTransition.step(OBS, null, null, F);
        assertThat(gap.action()).isEqualTo(Action.NONE);
        assertThat(gap.watch()).isEqualTo(new Watch(Watch.State.UNKNOWN, null, F, 1L, null, 4L, 40L));
        Next after = WatchTransition.step(gap.watch(), null, new Generation(6, 60), F);
        assertThat(after.action()).isEqualTo(Action.COMPARE);
        assertThat(after.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L));
    }

    @Test
    void a_generation_already_evaluated_is_nothing() {
        for (Generation g : List.of(new Generation(4, 40), new Generation(3, 30))) {
            Next next = WatchTransition.step(OBS, null, g, F);
            assertThat(next.action()).isEqualTo(Action.NONE);
            assertThat(next.watch()).isEqualTo(OBS);
        }
    }

    @Test
    void a_newer_generation_compares() {
        Next next = WatchTransition.step(OBS, null, new Generation(6, 60), F);
        assertThat(next.action()).isEqualTo(Action.COMPARE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 6L, 60L));
    }

    @Test
    void unfit_suspends_and_keeps_everything_else() {
        Next next = WatchTransition.step(OBS, UNFIT, new Generation(6, 60), F);
        assertThat(next.action()).isEqualTo(Action.NONE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.SUSPENDED, UNFIT, F, 1L, null, 4L, 40L));
    }

    @Test
    void fitting_again_compares_when_the_fingerprint_is_equal() {
        Watch suspended = WatchTransition.step(OBS, UNFIT, new Generation(6, 60), F).watch();
        Next next = WatchTransition.step(suspended, null, new Generation(7, 70), F);
        assertThat(next.action()).isEqualTo(Action.COMPARE);
        assertThat(next.watch()).isEqualTo(new Watch(Watch.State.OBSERVING, null, F, 1L, null, 7L, 70L));
    }

    @Test
    void fitting_again_baselines_when_it_changed() {
        Watch suspended = WatchTransition.step(OBS, UNFIT, new Generation(6, 60), F).watch();
        Next next = WatchTransition.step(suspended, null, new Generation(7, 70), G);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch())
            .isEqualTo(new Watch(Watch.State.OBSERVING, null, G, 7L, "the condition changed", 7L, 70L));
    }

    /** Evaluated under another fingerprint is not evaluated under this one: a baseline, never a skip. */
    @Test
    void a_changed_fingerprint_baselines_even_an_evaluated_generation() {
        Next next = WatchTransition.step(OBS, null, new Generation(4, 40), G);
        assertThat(next.action()).isEqualTo(Action.BASELINE);
        assertThat(next.watch())
            .isEqualTo(new Watch(Watch.State.OBSERVING, null, G, 4L, "the condition changed", 4L, 40L));
    }

    @Test
    void a_reset_carries_its_cause() {
        Next next = WatchTransition.step(Watch.reset(G, "the process was enabled again"), null, new Generation(4, 40),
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
    }

    @Test
    void a_row_says_only_what_its_state_allows() {
        assertThatThrownBy(() -> new Row(Row.State.OUTSIDE, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Row(Row.State.UNKNOWN, 3L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Row(null, null)).isInstanceOf(IllegalArgumentException.class);
    }

    // ── the subject level ───────────────────────────────────────────────────────────────────────

    private static final List<String> KEYS = List.of("article", "warehouse");

    private static final List<ViewFilter> LOW = WatchFingerprintTest.when("coverage_days < 15");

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
        final List<ViewFilter> when;
        final Map<String, Row> rows = new HashMap<>();
        final List<Change> changes = new ArrayList<>();
        long last;

        Store(List<String> keys, List<ViewFilter> when) {
            this.keys = keys;
            this.when = when;
        }

        List<Enter> baseline(long g, List<Map<String, Object>> points) {
            changes.clear();
            rows.clear();
            WatchTransition.baseline(keys, when, points.iterator(), this::apply);
            last = g;
            return enters();
        }

        /** {@code compare} consumes the map it is given: the store hands it a copy, as reading the rows would. */
        List<Enter> generation(long g, List<Map<String, Object>> points) {
            changes.clear();
            WatchTransition.compare(new HashMap<>(rows), last, keys, when, points.iterator(), this::apply);
            last = g;
            return enters();
        }

        private void apply(Change c) {
            changes.add(c);
            switch (c) {
                case Put p -> rows.put(p.subject().digest(), p.row());
                case Enter e -> rows.put(e.subject().digest(), new Row(Row.State.INSIDE, e.enteredSince()));
                case Delete d -> rows.remove(d.digest());
            }
        }

        private List<Enter> enters() {
            return changes.stream().filter(Enter.class::isInstance).map(Enter.class::cast).toList();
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
        List<Enter> g2 = s.generation(2, List.of(point("A", 8)));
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
        List<Enter> g5 = s.generation(5, List.of(point("A", 7)));
        assertThat(g5).extracting(Enter::enteredSince).containsExactly(4L);
    }

    @Test
    void a_null_between_cites_the_last_definite_outside() {
        Store s = new Store(KEYS, LOW);
        s.baseline(3, List.of(point("A", 8)));
        s.generation(4, List.of(point("A", 20)));
        assertThat(s.generation(5, List.of(point("A", null)))).isEmpty();
        assertThat(s.changes).containsExactly(new Put(WatchSubject.of(KEYS, point("A", null)),
            new Row(Row.State.OUTSIDE, 4L)));
        assertThat(s.generation(6, List.of(point("A", 7)))).extracting(Enter::enteredSince).containsExactly(4L);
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
        Store s = new Store(KEYS, WatchFingerprintTest.when("a < 15", "b = X"));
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
        assertThat(s.generation(4, List.of(point("A", 7)))).extracting(Enter::enteredSince).containsExactly(3L);
    }

    @Test
    void a_new_group_inside_enters() {
        Store s = new Store(KEYS, LOW);
        s.baseline(1, List.of(point("A", 18)));
        List<Enter> g2 = s.generation(2, List.of(point("A", 18), point("B", 8)));
        assertThat(g2).extracting(e -> e.subject().digest()).containsExactly(digest("B"));
        assertThat(g2).extracting(Enter::enteredSince).containsExactly(1L);
    }

    @Test
    void a_vanished_group_rearms() {
        Store s = new Store(KEYS, LOW);
        s.baseline(1, List.of(point("A", 18), point("B", 8)));
        s.generation(2, List.of(point("A", 18)));
        assertThat(s.changes).containsExactly(new Delete(digest("B")));
        assertThat(s.generation(3, List.of(point("A", 18), point("B", 8))))
            .extracting(Enter::enteredSince).containsExactly(2L);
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
        assertThat(s.generation(8, List.of(point("A", 8)))).extracting(Enter::enteredSince).containsExactly(6L);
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
                    case Enter e -> e.subject().digest();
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
}
