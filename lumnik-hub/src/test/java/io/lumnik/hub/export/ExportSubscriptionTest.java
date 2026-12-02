package io.lumnik.hub.export;

import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2233: what a subscription's refusal may say. The Export's scope is the caller's (the doors filter on it), so a
 * Workflow in another scope may be outside the caller's: the sentence then says only that the scopes differ — never
 * the Workflow's scope, its entries, or whether it is enabled.
 */
class ExportSubscriptionTest {

    private static WorkflowGraph workflow(String scope, String entries) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: loading }
            spec:
              scope: %s
              provenance: declared
              on: { table: connector.t_eoe_loadings, column: status, key: loading_no }
              states:
                - { code: PREPARING, initial: true }
                - { code: READY, terminal: true }
              transitions:
                - { from: [PREPARING], to: READY }
            %s""".formatted(scope, entries);
        return WorkflowGraph.from(new WorkflowManifestParser().parse(yaml));
    }

    private static final ExportManifest.On ON = new ExportManifest.On("loading", "ready-to-ship");

    @Test
    void a_workflow_in_another_scope_is_described_by_nothing_but_that() {
        Optional<String> problem = ExportSubscription.waiting(ON, "logistics",
            Optional.of(workflow("secret-ops", "")), false, null);

        assertThat(problem).contains("scope logistics is not workflow loading's");
    }

    @Test
    void a_workflow_in_the_exports_scope_says_which_entry_is_missing() {
        assertThat(ExportSubscription.problem(ON, "logistics", Optional.of(workflow("logistics", "")), null))
            .contains("workflow loading has no entry ready-to-ship");
    }
}
