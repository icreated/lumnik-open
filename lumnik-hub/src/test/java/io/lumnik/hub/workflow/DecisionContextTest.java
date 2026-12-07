package io.lumnik.hub.workflow;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DecisionContextTest {

    private static final String MESSAGE = "{doc_key} is still {state}. Owner: {owner} ({laboratory})";

    @Test
    void columns_are_the_cited_non_reserved_names_then_the_declared_ones_once_each() {
        assertThat(DecisionContext.columns(MESSAGE, DormancyMessage.PLACEHOLDERS, List.of("state", "owner_email", "owner")))
            .containsExactly("owner", "laboratory", "state", "owner_email");
        assertThat(DecisionContext.columns(null, DormancyMessage.PLACEHOLDERS, List.of())).isEmpty();
    }

    /** {state} in the sentence is the resolved state; a source column named state rides in fields as written. */
    @Test
    void the_reserved_state_wins_in_the_sentence_and_the_column_rides_in_fields() {
        Map<String, Object> context = new HashMap<>(Map.of("owner", "Dr. Lina Moreau", "laboratory", "Cryobiology Lab",
            "state", "open "));
        String sentence = DecisionContext.render(MESSAGE, context, Map.of("doc_key", "DOOR-17", "state", "OPEN"));
        assertThat(sentence).isEqualTo("DOOR-17 is still OPEN. Owner: Dr. Lina Moreau (Cryobiology Lab)");
        assertThat(DecisionContext.fields(context))
            .containsEntry("state", "open ").containsEntry("owner", "Dr. Lina Moreau");
    }

    @Test
    void null_is_empty_in_the_sentence_and_null_in_fields() {
        Map<String, Object> context = new HashMap<>();
        context.put("owner", null);
        assertThat(DecisionContext.render("Owner: {owner}", context, Map.of())).isEqualTo("Owner: ");
        assertThat(DecisionContext.fields(context)).containsEntry("owner", null);
    }

    @Test
    void temporal_and_numeric_values_render_as_a_process_renders_them() {
        Map<String, Object> context = Map.of("at", Timestamp.from(Instant.parse("2026-10-26T10:00:00Z")),
            "t", new BigDecimal("-67.4000"));
        assertThat(DecisionContext.render("{at} {t}", context, Map.of())).isEqualTo("2026-10-26T10:00:00Z -67.4");
        assertThat(DecisionContext.fields(context))
            .containsEntry("at", "2026-10-26T10:00:00Z").containsEntry("t", new BigDecimal("-67.4000"));
    }

    /** #2283: the evidence the inbox shows carries each number as the column holds it, as text: a browser reads a JSON
     *  number as a float and drops its zeros (1290.00 would read 1290); the payload's top-level fields stay numbers. */
    @Test
    void the_evidence_carries_the_state_its_label_the_judged_keys_and_each_field_as_written() {
        WorkflowGraph g = WorkflowGraph.from(new WorkflowManifestParser().parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: wf-evidence }
            spec:
              scope: s
              provenance: declared
              on: { table: connector.t_x, column: st, key: k }
              states:
                - { code: A, label: "à faire", initial: true }
                - { code: B, terminal: true }
            """));
        Map<String, Object> fields = new HashMap<>();
        fields.put("montant", new BigDecimal("1290.00"));
        fields.put("client", "Garage");
        fields.put("compte", null);
        Map<String, Object> p = new HashMap<>(Map.of("state", "A", "due", "2026-10-19", "other", "x", "fields", fields));
        Map<String, Object> e = DecisionContext.evidence(g, p, "due");
        assertThat(e).containsOnlyKeys("state", "state_label", "due", "fields")
            .containsEntry("state", "A").containsEntry("state_label", "à faire").containsEntry("due", "2026-10-19");
        @SuppressWarnings("unchecked") Map<String, Object> f = (Map<String, Object>) e.get("fields");
        assertThat(f).containsEntry("montant", "1290.00").containsEntry("client", "Garage")
            .containsEntry("compte", null);
        assertThat(DecisionContext.evidence(g, Map.of("state", "B"))).containsOnlyKeys("state");
    }
}
