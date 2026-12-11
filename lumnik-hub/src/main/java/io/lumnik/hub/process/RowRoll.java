package io.lumnik.hub.process;

import io.lumnik.hub.entity.JoinedWindows.WindowRead;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BinaryOperator;

/**
 * #2304: how a row watch rolls with the windows its Process reads, pure — the anchors it holds against those of a
 * publication, the Process's roll, and whether what a row with no group reads changed for its condition. One action,
 * in this precedence: a window moved back is a silent baseline, whatever else moved; a window moved forward under
 * {@code rearm} forgets the subjects and decides every row again; what a row with no group reads changed for the
 * condition reads every row again, deciding, nothing forgotten; otherwise the anchors only move or are recorded.
 */
public final class RowRoll {

    /** {@code RECORD}: a window the watch held no anchor of; {@code CONTINUE}: one moved forward under {@code continue}. */
    public enum Action { NONE, RECORD, CONTINUE, REPLAY, REARM, BACK }

    /** The action, the anchors the watch keeps afterwards, and the cause a run it starts says (null: it starts none). */
    public record Next(Action action, List<RowAnchor> anchors, String cause) {}

    private RowRoll() {}

    /**
     * {@code held} against {@code now}, each window the Process reads in the order it cites them, a start null when the
     * publication has none of it. {@code absentChanged} is the first window whose read by a row with no group changed so
     * that a line of the condition can change its verdict ({@link AbsentReplay}); null when none did.
     */
    public static Next step(List<RowAnchor> held, List<RowAnchor> now, Roll roll, WindowRead absentChanged) {
        RowAnchor back = null;
        RowAnchor later = null;
        boolean recorded = false;
        for (RowAnchor a : now) {
            if (a.start() == null) continue;
            LocalDate before = startOf(held, a);
            if (before == null) recorded = true;
            else if (a.start().isBefore(before) && back == null) back = a;
            else if (a.start().isAfter(before) && later == null) later = a;
        }
        List<RowAnchor> anchors = moved(held, now);
        if (back != null)
            return new Next(Action.BACK, anchors, "the period of " + back.entry() + " of " + back.metric() + " moved back");
        if (later != null && roll == Roll.REARM)
            return new Next(Action.REARM, anchors, "a new period: " + later.entry() + " of " + later.metric() + " from "
                + later.start());
        if (absentChanged != null)
            return new Next(Action.REPLAY, anchors, "the window of " + absentChanged.entry() + " of "
                + absentChanged.metric() + " changed");
        if (later != null) return new Next(Action.CONTINUE, anchors, null);
        return new Next(recorded ? Action.RECORD : Action.NONE, anchors, null);
    }

    /**
     * What a step keeps, and what a baseline starts from: {@code now}'s windows in its order, each at its start there, or
     * at the one {@code held} keeps when it has none; a window known in neither is no anchor.
     */
    static List<RowAnchor> moved(List<RowAnchor> held, List<RowAnchor> now) {
        return merged(held, now, (atNow, atHeld) -> atNow != null ? atNow : atHeld);
    }

    /**
     * What an apply that keeps its baseline records: {@code now}'s windows in its order, each at the anchor
     * {@code held} keeps, a window it starts reading at its start in {@code now}.
     */
    static List<RowAnchor> kept(List<RowAnchor> held, List<RowAnchor> now) {
        return merged(held, now, (atNow, atHeld) -> atHeld != null ? atHeld : atNow);
    }

    /**
     * {@code now}'s windows in its order, each at the start {@code pick} chooses between its start in {@code now} and
     * the one {@code held} keeps, either null where it has none; a window it finds no start for is no anchor.
     */
    private static List<RowAnchor> merged(List<RowAnchor> held, List<RowAnchor> now, BinaryOperator<LocalDate> pick) {
        List<RowAnchor> anchors = new ArrayList<>();
        for (RowAnchor a : now) {
            LocalDate start = pick.apply(a.start(), startOf(held, a));
            if (start != null) anchors.add(new RowAnchor(a.metric(), a.entry(), start));
        }
        return List.copyOf(anchors);
    }

    /**
     * Whether a row is out of step with its watch, which holds {@code held} (#2304): one of its windows later than the
     * watch's under {@code rearm} — read under a publication whose step has not run yet, and whose run reads every row —
     * or earlier under either roll — one that moved back. Out of step, a row is neither kept nor decided. A window the
     * watch holds no anchor of, or the row reads none of, is no reason; nor, under {@code continue}, a later one: the
     * state crosses the period. {@code row} is the row's anchors of the watch's windows ({@link RowAnchor#inRow}).
     */
    static boolean outOfStep(List<RowAnchor> held, List<RowAnchor> row, Roll roll) {
        if (roll == null) return false;   // a Process with no roll reads no window
        for (RowAnchor a : row) {
            LocalDate watch = startOf(held, a);
            if (a.start() == null || watch == null) continue;
            if (a.start().isBefore(watch) || roll == Roll.REARM && a.start().isAfter(watch)) return true;
        }
        return false;
    }

    /** The start {@code anchors} hold of {@code window}'s window; null when they hold none. */
    private static LocalDate startOf(List<RowAnchor> anchors, RowAnchor window) {
        return anchors.stream().filter(window::sameWindow).map(RowAnchor::start).findFirst().orElse(null);
    }
}
