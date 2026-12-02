package io.lumnik.hub.workflow.entry;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.watch.WatchTransition.Edge;
import io.lumnik.hub.process.watch.WatchTransition.Row;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2232: one carried version against a document's observation — the export-on-workflow-entry spec's §7 table, row by
 * row, through Decision Watch's decision table (§15.1, §15.2).
 */
class EntryEvaluationTest {

    static final WorkflowGraph G = new WorkflowGraph("loading", "logistics", "connector.t_loading", "status",
        "declared", "loading_no", null,
        List.of(new WorkflowGraph.StateDto("PREPARING", null, List.of(), false),
            new WorkflowGraph.StateDto("READY", null, List.of("Prêt"), false),
            new WorkflowGraph.StateDto("SHIPPED", null, List.of(), true)),
        "PREPARING", List.of(), null, null, List.of(new EntryDef("ready-to-ship", List.of("READY", "SHIPPED"))));
    static final EntryDef E = G.entries().get(0);

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(delimiter = '|', nullValues = "NULL", value = {
        "READY|TRUE", "' ready '|TRUE", "Prêt|TRUE", "SHIPPED|TRUE", "PREPARING|FALSE",
        "Prët|UNKNOWN", "''|UNKNOWN", "NULL|UNKNOWN"})
    void a_status_is_inside_outside_or_unknown(String raw, Verdict verdict) {
        assertThat(EntryEvaluation.verdict(G, E, raw)).isEqualTo(verdict);
    }

    /** prior (NULL: no row), its last state, the status read → edge, the row's state, its last state. */
    @ParameterizedTest(name = "{0}/{1} then {2} → {3} {4} {5}")
    @CsvSource(delimiter = '|', nullValues = "NULL", value = {
        "NULL     |NULL     |READY    |ENTER          |INSIDE |READY",      // first seen inside after the baseline
        "NULL     |NULL     |PREPARING|OUTSIDE_SILENT |OUTSIDE|PREPARING",
        "OUTSIDE  |PREPARING|SHIPPED  |ENTER          |INSIDE |SHIPPED",    // case 2: READY happened between two runs
        "INSIDE   |READY    |SHIPPED  |HOLD           |INSIDE |SHIPPED",    // case 3
        "INSIDE   |READY    |PREPARING|OUTSIDE_SILENT |OUTSIDE|PREPARING",  // re-arms
        "INSIDE   |READY    |Prët     |HOLD           |INSIDE |READY",      // case 17: a dirty spelling is no exit
        "UNKNOWN  |NULL     |READY    |INSIDE_SILENT  |INSIDE |READY",      // case 6a, §15.2
        "UNKNOWN  |NULL     |PREPARING|OUTSIDE_SILENT |OUTSIDE|PREPARING",
        "OUTSIDE  |PREPARING|NULL     |HOLD           |OUTSIDE|PREPARING",
        "NULL     |NULL     |Prët     |HOLD           |OUTSIDE|NULL"})
    void one_version_against_the_observation(Row.State prior, String priorLast, String raw,
                                             Edge edge, Row.State state, String last) {
        EntryEvaluation.Next next = EntryEvaluation.next(G, E, prior, priorLast, raw);
        assertThat(next).isEqualTo(new EntryEvaluation.Next(edge, state, last));
    }

    @Test
    void the_baseline_records_a_verdict_as_a_state() {
        assertThat(EntryEvaluation.baselineState(Verdict.TRUE)).isEqualTo(Row.State.INSIDE);
        assertThat(EntryEvaluation.baselineState(Verdict.FALSE)).isEqualTo(Row.State.OUTSIDE);
        assertThat(EntryEvaluation.baselineState(Verdict.UNKNOWN)).isEqualTo(Row.State.UNKNOWN);
    }
}
