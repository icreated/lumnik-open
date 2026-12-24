package io.lumnik.hub.workflow.entry;

import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2232: an entry's fingerprint is what decides membership — table, status column, key, the set, and the whole
 * resolver; nothing else (export-on-workflow-entry spec §8).
 */
class EntryFingerprintTest {

    private static final EntryDef E = new EntryDef("ready-to-ship", List.of("READY", "SHIPPED"));

    private static WorkflowGraph graph(String preparingLabel, List<String> preparingAliases, boolean shippedTerminal,
                                       List<WorkflowGraph.TransitionDto> transitions) {
        return new WorkflowGraph("loading", "logistics", "connector.t_loading", "status", "declared", "loading_no", null,
            List.of(new WorkflowGraph.StateDto("PREPARING", preparingLabel, preparingAliases, false),
                new WorkflowGraph.StateDto("READY", null, List.of("Prêt"), false),
                new WorkflowGraph.StateDto("SHIPPED", null, List.of(), shippedTerminal)),
            "PREPARING", transitions, null, null, List.of(E));
    }

    private static final WorkflowGraph BASE = graph(null, List.of(), true, List.of());

    private static String digest(WorkflowGraph g, EntryDef e) {
        return EntryFingerprint.digest(EntryFingerprint.of(g, e));
    }

    @Test
    void an_alias_added_outside_the_set_changes_it() {
        assertThat(digest(graph(null, List.of("Prep"), true, List.of()), E)).isNotEqualTo(digest(BASE, E));
    }

    @Test
    void a_label_a_transition_and_terminal_do_not() {
        WorkflowGraph other = graph("En préparation", List.of(), false,
            List.of(new WorkflowGraph.TransitionDto(List.of("PREPARING"), "READY")));
        assertThat(digest(other, E)).isEqualTo(digest(BASE, E));
    }

    @Test
    void the_order_of_the_set_does_not() {
        assertThat(digest(BASE, new EntryDef("ready-to-ship", List.of("SHIPPED", "READY")))).isEqualTo(digest(BASE, E));
    }

    @Test
    void another_set_or_key_does() {
        assertThat(digest(BASE, new EntryDef("ready-to-ship", List.of("READY")))).isNotEqualTo(digest(BASE, E));
        WorkflowGraph otherKey = new WorkflowGraph("loading", "logistics", "connector.t_loading", "status", "declared",
            "ref", null, BASE.states(), "PREPARING", List.of(), null, null, List.of(E));
        assertThat(digest(otherKey, E)).isNotEqualTo(digest(BASE, E));
    }

    @Test
    void it_reads_as_sha256_hex() {
        assertThat(digest(BASE, E)).matches("sha256:[0-9a-f]{64}");
    }

    /**
     * #2498: the digest is stored, so the text it hashes never moves: the fields in their fixed order, compact, the
     * aliases normalized. The expected digest is {@code printf '%s' '<that text>' | shasum -a 256} of
     * {@code {"table":"connector.t_loading","column":"status","key":"loading_no","states":["READY","SHIPPED"],
     * "resolver":[{"code":"PREPARING","aliases":[]},{"code":"READY","aliases":["prêt"]},
     * {"code":"SHIPPED","aliases":[]}]}} (one line).
     */
    @Test
    void it_hashes_the_fingerprint_as_this_exact_text() {
        assertThat(digest(BASE, E))
            .isEqualTo("sha256:c34ba0ab2f547e6234c7986e450845ecb0efdd196c7b318b3d618c8aefad971b");
    }
}
