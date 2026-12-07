package io.lumnik.hub.process;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.watch.WatchTransition;
import io.lumnik.hub.process.watch.WatchTransition.Row;

import java.util.Optional;

/**
 * The transition of a Process on rows (#2287): it decides when its subject ENTERS the condition, stays silent while
 * the subject stays inside, and is re-armed once the subject is seen outside. Pure, so every rule is a unit test.
 *
 * <p>A subject without a state was outside, or never seen since the baseline. {@code INSIDE} was last seen inside;
 * {@code UNKNOWN} has been unknown since the baseline and never seen outside, so seeing it inside is no entry. An
 * unknown verdict (a null the condition reads, a missing lookup row) changes nothing: it is not « outside ».
 */
public final class RowEntry {

    private RowEntry() {}

    public enum State { INSIDE, UNKNOWN }

    /** Whether to decide, and the state to keep afterwards; empty: no state (outside). */
    public record Step(boolean decide, Optional<State> next) {}

    /**
     * Decision Watch's one answer for every watcher ({@link WatchTransition#edge}), no state read as outside: the same
     * table as a metric's groups and a Workflow's documents.
     */
    public static Step step(Optional<State> now, Verdict verdict) {
        Row.State before = now.map(st -> st == State.INSIDE ? Row.State.INSIDE : Row.State.UNKNOWN).orElse(Row.State.OUTSIDE);
        return switch (WatchTransition.edge(before, verdict)) {
            case ENTER -> new Step(true, Optional.of(State.INSIDE));
            case HOLD -> new Step(false, now);
            case INSIDE_SILENT -> new Step(false, Optional.of(State.INSIDE));
            case OUTSIDE_SILENT -> new Step(false, Optional.empty());
        };
    }
}
