package io.lumnik.hub.process.watch;

import io.lumnik.hub.process.ProcessRuleEvaluator;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.view.ViewFilter;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The transition evaluator of a Process watching a metric (#2211, spec §7, §9): pure, so every rule is a unit test.
 *
 * <p>Two levels. {@link #step} decides what an available generation is for: a silent baseline, a comparison with the
 * watch's last state, or nothing (unfit, none available, already evaluated). {@link #baseline} and {@link #compare}
 * then fold the generation's points, streamed, into {@link Change}s; the caller writes them, with the decisions, in
 * one transaction.
 *
 * <p>The observation invariant: a subject without a row was definitely outside, or absent, at the watch's last
 * generation. A row is a subject inside; unknown since the baseline, never seen outside; or, {@code OUTSIDE}, a bridge
 * across an unknown that keeps the last generation it was definitely outside. A definite outside, or an absence,
 * deletes the row, so the rows are always a part of the last generation's groups.
 */
public final class WatchTransition {

    private WatchTransition() {}

    /**
     * What a watch remembers. {@code reason} says why it is {@code SUSPENDED}, and only then. The baseline it compares
     * against was taken on {@code baselineGeneration} (null with {@code lastGeneration}: none yet under this
     * fingerprint), caused by {@code baselineCause} (null: the first one). {@code lastGeneration} and its
     * {@code lastRequestSeq}: the last generation it evaluated.
     */
    public record Watch(State state, String reason, WatchFingerprint fingerprint, Long baselineGeneration,
                        String baselineCause, Long lastGeneration, Long lastRequestSeq) {

        public enum State { UNKNOWN, OBSERVING, SUSPENDED }

        public Watch {
            if (state == null) throw new IllegalArgumentException("a watch has a state");
            if (fingerprint == null) throw new IllegalArgumentException("a watch has a fingerprint");
            if ((state == State.SUSPENDED) != (reason != null))
                throw new IllegalArgumentException("a watch has a reason when it is suspended, and only then");
            if ((lastGeneration == null) != (lastRequestSeq == null))
                throw new IllegalArgumentException("a watch's last generation and its request_seq go together");
            if ((baselineGeneration == null) != (lastGeneration == null))
                throw new IllegalArgumentException("a watch that evaluated a generation has a baseline, and only then");
        }

        /** A watch that has evaluated nothing: its first available generation will be its baseline. */
        public static Watch fresh(WatchFingerprint fingerprint) {
            return reset(fingerprint, null);
        }

        /** The same, with what the next baseline will say caused it (a re-apply, an enable). */
        public static Watch reset(WatchFingerprint fingerprint, String cause) {
            return new Watch(State.UNKNOWN, null, fingerprint, null, cause, null, null);
        }

        /** The same watch in another state; {@code why} is a suspension's reason, null for any other state. */
        private Watch as(State s, String why) {
            return new Watch(s, why, fingerprint, baselineGeneration, baselineCause, lastGeneration, lastRequestSeq);
        }

        /** Observing, having just evaluated {@code g} against the baseline taken on {@code baseline}. */
        private static Watch observing(WatchFingerprint f, long baseline, String cause, Generation g) {
            return new Watch(State.OBSERVING, null, f, baseline, cause, g.id(), g.requestSeq());
        }
    }

    /** The available generation of the metric (current, at the manifest's version) and its order token. */
    public record Generation(long id, long requestSeq) {}

    public enum Action { NONE, BASELINE, COMPARE }

    /** What to do with the available generation, and the watch to write afterwards. */
    public record Next(Action action, Watch watch) {}

    /**
     * {@code unfit} is why the Process no longer fits the metric as it now is (null: it fits); {@code available} is
     * null when no generation is. The fingerprint is compared before the order token: a generation evaluated under
     * another fingerprint was not evaluated under this one, so it becomes the new baseline instead of being skipped.
     */
    public static Next step(Watch w, String unfit, Generation available, WatchFingerprint current) {
        if (unfit != null) return new Next(Action.NONE, w.as(Watch.State.SUSPENDED, unfit));
        if (available == null) return new Next(Action.NONE, w.as(Watch.State.UNKNOWN, null));
        String changed = current.change(w.fingerprint());
        if (changed != null || w.lastGeneration() == null)
            return new Next(Action.BASELINE, Watch.observing(current, available.id(),
                changed != null ? changed : w.baselineCause(), available));
        if (available.requestSeq() <= w.lastRequestSeq())
            return new Next(Action.NONE, w.as(Watch.State.OBSERVING, null));
        return new Next(Action.COMPARE,
            Watch.observing(w.fingerprint(), w.baselineGeneration(), w.baselineCause(), available));
    }

    /** One subject's row: {@code lastOutsideGeneration} is the last evaluated generation it was definitely outside. */
    public record Row(State state, Long lastOutsideGeneration) {

        public enum State { INSIDE, OUTSIDE, UNKNOWN }

        public Row {
            if (state == null) throw new IllegalArgumentException("a row has a state");
            if (state == State.OUTSIDE && lastOutsideGeneration == null)
                throw new IllegalArgumentException("an outside row is a bridge: it names its last outside generation");
            if (state == State.UNKNOWN && lastOutsideGeneration != null)
                throw new IllegalArgumentException("an unknown row was never seen outside");
        }
    }

    /** What a generation changes, in the order the points came. */
    public sealed interface Change {

        /** Write the subject's row. */
        record Put(WatchSubject subject, Row row) implements Change {}

        /** The subject entered: one decision, citing {@code enteredSince}; its row becomes {@code INSIDE}. */
        record Enter(WatchSubject subject, Map<String, Object> point, long enteredSince) implements Change {}

        /** The subject is definitely outside, or absent: its row goes. */
        record Delete(String digest) implements Change {}
    }

    /** A silent baseline: the subjects inside, and those unknown, get a row; nothing enters. */
    public static void baseline(List<String> keys, List<ViewFilter> when,
                                Iterator<? extends Map<String, Object>> points, Consumer<Change> changes) {
        while (points.hasNext()) {
            Map<String, Object> point = points.next();
            Row.State state = switch (ProcessRuleEvaluator.verdict(point, when)) {
                case TRUE -> Row.State.INSIDE;
                case UNKNOWN -> Row.State.UNKNOWN;
                case FALSE -> null;   // definitely outside: no row
            };
            if (state != null) changes.accept(new Change.Put(WatchSubject.of(keys, point), new Row(state, null)));
        }
    }

    /**
     * One generation against the watch's state: {@code rows} by digest (consumed: each subject met is removed, so what
     * is left at the end was absent), {@code lastGeneration} the watch's last evaluated generation.
     */
    public static void compare(Map<String, Row> rows, long lastGeneration, List<String> keys, List<ViewFilter> when,
                               Iterator<? extends Map<String, Object>> points, Consumer<Change> changes) {
        while (points.hasNext()) {
            Map<String, Object> point = points.next();
            WatchSubject subject = WatchSubject.of(keys, point);
            Change c = next(subject, point, rows.remove(subject.digest()), ProcessRuleEvaluator.verdict(point, when),
                lastGeneration);
            if (c != null) changes.accept(c);
        }
        for (String absent : rows.keySet()) changes.accept(new Change.Delete(absent));
    }

    /** What one subject's verdict does to it, whoever watches: a metric's group, a Workflow's document (#2232). */
    public enum Edge {
        /** Definitely outside, now inside: the one moment that is news. */
        ENTER,
        /** Nothing moves: still inside, or a value that says neither inside nor outside. */
        HOLD,
        /** Inside, but never seen outside since the baseline: not news. */
        INSIDE_SILENT,
        /** Definitely outside: silent, and it re-arms. */
        OUTSIDE_SILENT
    }

    /**
     * The decision table (§7), one answer for every watcher: {@code before} is the subject's last state, {@code OUTSIDE}
     * for a subject without one (absent counts as outside); {@code now} its verdict. A watcher maps the edge to its own
     * rows.
     */
    public static Edge edge(Row.State before, Verdict now) {
        return switch (now) {
            case TRUE -> switch (before) {
                case OUTSIDE -> Edge.ENTER;
                case INSIDE -> Edge.HOLD;
                case UNKNOWN -> Edge.INSIDE_SILENT;
            };
            case FALSE -> Edge.OUTSIDE_SILENT;
            case UNKNOWN -> Edge.HOLD;
        };
    }

    /** One subject's transition (§7) in a metric's rows; null when nothing changes. */
    private static Change next(WatchSubject s, Map<String, Object> point, Row row, Verdict v, long last) {
        return switch (edge(row == null ? Row.State.OUTSIDE : row.state(), v)) {
            case ENTER -> new Change.Enter(s, point, row == null ? last : row.lastOutsideGeneration());
            case INSIDE_SILENT -> new Change.Put(s, new Row(Row.State.INSIDE, null));   // never seen outside
            case OUTSIDE_SILENT -> row == null ? null : new Change.Delete(s.digest());
            case HOLD -> row == null ? new Change.Put(s, new Row(Row.State.OUTSIDE, last)) : null;   // a bridge
        };
    }
}
