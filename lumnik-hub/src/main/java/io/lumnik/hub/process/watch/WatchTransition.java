package io.lumnik.hub.process.watch;

import io.lumnik.hub.process.BandTable;
import io.lumnik.hub.process.ProcessConsumer.Rule;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.Roll;
import io.lumnik.hub.process.RowEntry;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.Observed;
import io.lumnik.hub.process.RowEntry.Step;

import java.time.LocalDate;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.function.Consumer;

/**
 * The transition evaluator of a Process watching a metric (#2211, spec §7, §9): pure, so every rule is a unit test.
 *
 * <p>Two levels. {@link #step} decides what an available generation is for: a silent baseline, a comparison with the
 * watch's last state or, on a new period, with every subject outside (#2304), or nothing (unfit, none available,
 * already evaluated). {@link #baseline} and {@link #compare} then fold the generation's points, streamed, into
 * {@link Change}s; the caller writes them, with the decisions, in one transaction.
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
     *
     * <p>The period (#2304): {@code anchors}, each periods entry the Process reads with its rule and its last known
     * anchor, in the Process's order (empty for a Process that reads none); {@code periodGeneration}, the generation
     * of its last roll or baseline; {@code periodStarted}, the entries that moved forward there, with their new
     * anchors, in the same order — empty after a baseline. Both hold known anchors only; null reads as empty.
     */
    public record Watch(State state, String reason, WatchFingerprint fingerprint, Long baselineGeneration,
                        String baselineCause, Long lastGeneration, Long lastRequestSeq,
                        SequencedMap<String, Anchor> anchors, Long periodGeneration,
                        SequencedMap<String, LocalDate> periodStarted) {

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
            anchors = copy(anchors);
            periodStarted = copy(periodStarted);
            if (anchors.values().stream().anyMatch(a -> a == null || a.start() == null)
                || periodStarted.containsValue(null))
                throw new IllegalArgumentException("a watch remembers known anchors only");
            if (!periodStarted.isEmpty() && periodGeneration == null)
                throw new IllegalArgumentException("a watch's period started at a generation");
        }

        /** A watch on no period: no anchor, no roll. */
        public Watch(State state, String reason, WatchFingerprint fingerprint, Long baselineGeneration,
                     String baselineCause, Long lastGeneration, Long lastRequestSeq) {
            this(state, reason, fingerprint, baselineGeneration, baselineCause, lastGeneration, lastRequestSeq, null,
                null, null);
        }

        /** An unmodifiable copy in its order, so a watch read back compares equal to the one written. */
        private static <V> SequencedMap<String, V> copy(SequencedMap<String, V> map) {
            SequencedMap<String, V> copy = new LinkedHashMap<>();
            if (map != null) copy.putAll(map);
            return Collections.unmodifiableSequencedMap(copy);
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
            return new Watch(s, why, fingerprint, baselineGeneration, baselineCause, lastGeneration, lastRequestSeq,
                anchors, periodGeneration, periodStarted);
        }

        /**
         * Observing, its baseline just taken on {@code g} for {@code cause}: the anchors {@code g} knows of
         * {@code read} (nothing inherited), and a period that starts there with no entry having moved.
         */
        private static Watch baselined(WatchFingerprint f, String cause, Generation g,
                                       SequencedMap<String, Anchor> read) {
            SequencedMap<String, Anchor> anchors = new LinkedHashMap<>();
            read.forEach((entry, a) -> {
                if (a.start() != null) anchors.put(entry, a);
            });
            return new Watch(State.OBSERVING, null, f, g.id(), cause, g.id(), g.requestSeq(), anchors, g.id(), null);
        }

        /** Observing, having just compared {@code g} against its baseline, with the period as it now stands. */
        private Watch compared(Generation g, SequencedMap<String, Anchor> anchors, Long periodGeneration,
                               SequencedMap<String, LocalDate> periodStarted) {
            return new Watch(State.OBSERVING, null, fingerprint, baselineGeneration, baselineCause, g.id(),
                g.requestSeq(), anchors, periodGeneration, periodStarted);
        }
    }

    /**
     * A periods entry as a watch reads it (#2304): its rule — how its windows are cut, never a date — and its
     * anchor, its current window's first day; {@code start} null when unknown (no point, no coverage).
     */
    public record Anchor(String rule, LocalDate start) {

        public Anchor {
            if (rule == null) throw new IllegalArgumentException("an anchor has its entry's rule");
        }
    }

    /** The available generation of the metric (current, at the manifest's version) and its order token. */
    public record Generation(long id, long requestSeq) {}

    /** {@code REARM}: a new period, every subject started outside, so each one inside now enters, once. */
    public enum Action { NONE, BASELINE, COMPARE, REARM }

    /** What to do with the available generation, and the watch to write afterwards. */
    public record Next(Action action, Watch watch) {}

    /**
     * {@code unfit} is why the Process no longer fits the metric as it now is (null: it fits); {@code available} is
     * null when no generation is. The fingerprint is compared before the order token: a generation evaluated under
     * another fingerprint was not evaluated under this one, so it becomes the new baseline instead of being skipped.
     *
     * <p>{@code anchors} maps each periods entry the Process reads, in its order, to its rule and its anchor in
     * {@code available}: an unknown anchor keeps the last known one; an entry it no longer reads is forgotten; one it
     * starts reading is recorded, never a roll. {@code roll} is the Process's, null when it reads no period. On a
     * generation compared, an entry whose rule changed, or whose anchor moved back, is a silent baseline, the first one
     * named; otherwise the entries that moved forward roll the watch — {@code REARM}, or a comparison under
     * {@code CONTINUE} — and start its period there.
     */
    public static Next step(Watch w, String unfit, Generation available, WatchFingerprint current,
                            SequencedMap<String, Anchor> anchors, Roll roll) {
        if (unfit != null) return new Next(Action.NONE, w.as(Watch.State.SUSPENDED, unfit));
        if (available == null) return new Next(Action.NONE, w.as(Watch.State.UNKNOWN, null));
        String changed = current.change(w.fingerprint());
        if (changed != null || w.lastGeneration() == null)
            return new Next(Action.BASELINE, Watch.baselined(current, changed != null ? changed : w.baselineCause(),
                available, anchors));
        if (available.requestSeq() <= w.lastRequestSeq())
            return new Next(Action.NONE, w.as(Watch.State.OBSERVING, null));
        SequencedMap<String, Anchor> merged = new LinkedHashMap<>();
        SequencedMap<String, LocalDate> forward = new LinkedHashMap<>();
        for (Map.Entry<String, Anchor> a : anchors.entrySet()) {
            String entry = a.getKey();
            Anchor before = w.anchors().get(entry);   // null: an entry read since, recorded without a roll
            Anchor now = a.getValue();
            // another rule cuts other windows: its anchor moving is no new period (the condition's columns carry the
            // rule in the fingerprint; the message's and the fields' only here)
            if (before != null && !now.rule().equals(before.rule()))
                return new Next(Action.BASELINE, Watch.baselined(w.fingerprint(),
                    "the definition of the periods entry " + entry + " changed", available, anchors));
            if (before != null && now.start() != null) {
                // a coverage reset, never a new business period: what was seen is not compared across it
                if (now.start().isBefore(before.start()))
                    return new Next(Action.BASELINE, Watch.baselined(w.fingerprint(),
                        "the period of " + entry + " moved back", available, anchors));
                if (now.start().isAfter(before.start())) forward.put(entry, now.start());
            }
            Anchor last = now.start() != null ? now : before;
            if (last != null) merged.put(entry, last);
        }
        if (forward.isEmpty())
            return new Next(Action.COMPARE, w.compared(available, merged, w.periodGeneration(), w.periodStarted()));
        return new Next(roll == Roll.REARM ? Action.REARM : Action.COMPARE,
            w.compared(available, merged, available.id(), forward));
    }

    /**
     * One subject's row: {@code lastOutsideGeneration} is the last evaluated generation it was definitely outside;
     * {@code band} (#2301) is the band an {@code INSIDE} group of a table of bands is in, null for any other row.
     */
    public record Row(State state, Long lastOutsideGeneration, String band) {

        public enum State { INSIDE, OUTSIDE, UNKNOWN }

        public Row {
            if (state == null) throw new IllegalArgumentException("a row has a state");
            if (state == State.OUTSIDE && lastOutsideGeneration == null)
                throw new IllegalArgumentException("an outside row is a bridge: it names its last outside generation");
            if (state == State.UNKNOWN && lastOutsideGeneration != null)
                throw new IllegalArgumentException("an unknown row was never seen outside");
            if (band != null && state != State.INSIDE)
                throw new IllegalArgumentException("a band is kept inside only");
        }

        /** A row with no band. */
        public Row(State state, Long lastOutsideGeneration) {
            this(state, lastOutsideGeneration, null);
        }
    }

    /** What a generation changes, in the order the points came. */
    public sealed interface Change {

        /** Write the subject's row. */
        record Put(WatchSubject subject, Row row) implements Change {}

        /**
         * The subject moved through the table (#2301): one decision, a rise or a descent, from what it kept
         * ({@code before}, empty: no band) to what it is seen in ({@code now}). {@code enteredSince} is the last
         * generation it was in no band, on a rise from no band only. {@code reached} is the row that follows: the
         * band reached, {@code INSIDE}; empty, no band, and the row goes.
         */
        record Decide(WatchSubject subject, Map<String, Object> point, RowEntry.Move move, Optional<Kept> before,
                      Observed now, Long enteredSince, Optional<Kept> reached) implements Change {}

        /** The subject is definitely outside, or absent: its row goes. */
        record Delete(String digest) implements Change {}
    }

    /** A row unknown since the baseline: it adopts what it is seen in next, in silence. */
    private static final Optional<Kept> NEVER_KNOWN = Optional.of(new Kept(RowEntry.State.UNKNOWN, null));

    /**
     * A silent baseline: the subjects in a band, and those unknown, get a row; no band, none. Nothing decides: each
     * subject adopts what it is seen in, as one never known does.
     */
    public static void baseline(List<String> keys, Rule rule, Iterator<? extends Map<String, Object>> points,
                                Consumer<Change> changes) {
        while (points.hasNext()) {
            Map<String, Object> point = points.next();
            Optional<Kept> kept = RowEntry.step(NEVER_KNOWN, rule.observe(point), rule.table()).next();
            if (kept.isPresent()) changes.accept(new Change.Put(WatchSubject.of(keys, point), row(kept.get())));
        }
    }

    /**
     * One generation against the watch's state: {@code rows} by digest (consumed: each subject met is removed, so what
     * is left at the end was absent), {@code lastGeneration} the watch's last evaluated generation.
     */
    public static void compare(Map<String, Row> rows, long lastGeneration, List<String> keys, Rule rule,
                               Iterator<? extends Map<String, Object>> points, Consumer<Change> changes) {
        while (points.hasNext()) {
            Map<String, Object> point = points.next();
            WatchSubject subject = WatchSubject.of(keys, point);
            Change c = next(subject, point, rows.remove(subject.digest()), rule.observe(point), rule.table(),
                lastGeneration);
            if (c != null) changes.accept(c);
        }
        // absent: its row goes, silent whatever the table's descent says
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
     * The decision table (§7) for one condition: {@code before} is the subject's last state, {@code OUTSIDE} for a
     * subject without one (absent counts as outside); {@code now} its verdict. The Workflow watch reads it and maps the
     * edge to its own rows; a metric's watch goes through {@link RowEntry#step} instead.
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

    /**
     * One subject's step through the table (§7, #2301) in a metric's rows; null when nothing changes. A {@code when}
     * Process is its one-band case, so the decision table above still holds for it.
     */
    private static Change next(WatchSubject s, Map<String, Object> point, Row row, Observed now, BandTable table,
                               long last) {
        // unknown changes nothing; a subject in no band last time is bridged across it
        if (now.rank() == null) return row == null ? new Change.Put(s, new Row(Row.State.OUTSIDE, last)) : null;
        Optional<Kept> before = kept(row);
        Step step = RowEntry.step(before, now, table);
        if (step.decide()) {
            Long since = before.isEmpty() ? (row == null ? last : row.lastOutsideGeneration()) : null;
            return new Change.Decide(s, point, step.move(), before, now, since, step.next());
        }
        Optional<Kept> next = step.next();
        if (next.isEmpty()) return row == null ? null : new Change.Delete(s.digest());   // a bridge ends too
        return next.equals(before) ? null : new Change.Put(s, row(next.get()));
    }

    /** What a row keeps: none, or a bridge, is no band. */
    private static Optional<Kept> kept(Row row) {
        if (row == null) return Optional.empty();
        return switch (row.state()) {
            case OUTSIDE -> Optional.empty();
            case UNKNOWN -> NEVER_KNOWN;
            case INSIDE -> Optional.of(new Kept(RowEntry.State.INSIDE, row.band()));
        };
    }

    /** The row that keeps {@code k}. */
    private static Row row(Kept k) {
        return switch (k.state()) {
            case INSIDE -> new Row(Row.State.INSIDE, null, k.band());
            case UNKNOWN -> new Row(Row.State.UNKNOWN, null);
            // spec.hold is a Process on rows' (#2435): the apply refuses it on a metric
            case HOLDING -> throw new IllegalStateException("a Process on a metric holds no duration");
        };
    }
}
