package io.lumnik.hub.workflow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2232: a status read from the data resolves to its declared code (a code or an alias, trimmed, case-insensitive),
 * or to nothing when no state declares it — the answer a Workflow entry needs (export-on-workflow-entry spec §15.4).
 */
class WorkflowGraphResolveTest {

    private static final WorkflowGraph G = new WorkflowGraph("loading", "logistics", "connector.t_loading", "status",
        "declared", "loading_no", null,
        List.of(new WorkflowGraph.StateDto("PREPARING", null, List.of(), false),
            new WorkflowGraph.StateDto("READY", null, List.of("Prêt"), false),
            new WorkflowGraph.StateDto("SHIPPED", null, List.of(), true)),
        "PREPARING", List.of(), null, null);

    @Test
    void a_code_resolves_to_itself() {
        assertThat(G.resolve("READY")).contains("READY");
    }

    @Test
    void an_alias_resolves_to_its_code() {
        assertThat(G.resolve("Prêt")).contains("READY");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"' ready '|READY", "' PRÊT '|READY", "shipped|SHIPPED"})
    void case_and_padding_do_not_matter(String raw, String code) {
        assertThat(G.resolve(raw)).contains(code);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"Prët", "", "   "})
    void undeclared_null_and_blank_are_empty(String raw) {
        assertThat(G.resolve(raw)).isEqualTo(Optional.empty());
    }
}
