package io.lumnik.hub.workflow.entry;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.watch.WatchTransition;
import io.lumnik.hub.process.watch.WatchTransition.Edge;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;

import java.util.Optional;

/**
 * One carried version of a document against its observation (#2232, export-on-workflow-entry spec §7): pure, so every
 * row of the spec's table is a unit test. The decision is Decision Watch's ({@link WatchTransition#edge}): one question,
 * one answer — a document unknown since the baseline that comes inside is not news (§15.2).
 */
public final class EntryEvaluation {

    private EntryEvaluation() {}

    /** A declared state of the set is inside, another declared state outside; an undeclared or blank one neither. */
    public static Verdict verdict(WorkflowGraph g, EntryDef e, String rawStatus) {
        return verdictOf(e, g.resolve(rawStatus));
    }

    /** The verdict of a status already resolved to its code (empty: undeclared). */
    static Verdict verdictOf(EntryDef e, Optional<String> code) {
        return code.map(c -> e.states().contains(c) ? Verdict.TRUE : Verdict.FALSE).orElse(Verdict.UNKNOWN);
    }

    /** What a version does: the edge, the document's new state, and its last canonical state (kept on an unknown). */
    public record Next(Edge edge, Row.State state, String lastState) {}

    /** {@code prior} is the document's state, null without a row (absent counts as outside). */
    public static Next next(WorkflowGraph g, EntryDef e, Row.State prior, String priorLastState, String rawStatus) {
        Optional<String> code = g.resolve(rawStatus);
        Row.State before = prior == null ? Row.State.OUTSIDE : prior;
        Edge edge = WatchTransition.edge(before, verdictOf(e, code));
        Row.State state = switch (edge) {
            case ENTER, INSIDE_SILENT -> Row.State.INSIDE;
            case OUTSIDE_SILENT -> Row.State.OUTSIDE;
            case HOLD -> before;
        };
        return new Next(edge, state, code.orElse(priorLastState));
    }

    /** The silent baseline's state for a version: no edge, only where the document stands. */
    public static Row.State baselineState(Verdict v) {
        return switch (v) {
            case TRUE -> Row.State.INSIDE;
            case FALSE -> Row.State.OUTSIDE;
            case UNKNOWN -> Row.State.UNKNOWN;
        };
    }
}
