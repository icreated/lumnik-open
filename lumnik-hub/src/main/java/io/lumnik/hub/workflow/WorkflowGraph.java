package io.lumnik.hub.workflow;

import io.lumnik.common.text.Text;
import io.lumnik.hub.entity.EntityViewCompiler;

import java.util.List;
import java.util.Optional;

import static io.lumnik.hub.workflow.WorkflowManifestParser.norm;

/**
 * The served shape of a document lifecycle — built from a kind:Workflow manifest.
 *
 * <p><b>Invariant.</b> {@code table} and {@code column} ride into the SQL of
 * {@link WorkflowDataTruth#check} and of the dormancy sweep. They ride quoted, so the NAME is free;
 * what quoting cannot do is confine WHICH table is watched, and only the parser does that
 * (see {@code WorkflowManifestParser.requireWatchedColumn}). The canonical constructor accepts any
 * string, so a graph that reaches SQL MUST have come from {@link #from(WorkflowManifest)}, i.e. from
 * a parsed manifest. Minting one by hand is a test-only liberty.
 */
public record WorkflowGraph(
    String name, String scope, String table, String column, String provenance,
    String key, WorkflowManifest.DormancyDef dormancy,
    List<StateDto> states,
    String initialState,
    List<TransitionDto> transitions,
    WorkflowManifest.DueDef due,       // nullable — a watched due date (#1448)
    String order,                      // nullable — the column ordering a document's versions (#1588)
    List<WorkflowManifest.EntryDef> entries   // never null — named sets of states (#2232)
) {
    /** A graph without entries: the shape every reader had before #2232. */
    public WorkflowGraph(String name, String scope, String table, String column, String provenance, String key,
                         WorkflowManifest.DormancyDef dormancy, List<StateDto> states, String initialState,
                         List<TransitionDto> transitions, WorkflowManifest.DueDef due, String order) {
        this(name, scope, table, column, provenance, key, dormancy, states, initialState, transitions, due, order,
            List.of());
    }

    public record StateDto(String code, String label, List<String> aliases, boolean terminal) {}
    public record TransitionDto(List<String> from, String to) {}

    /** Watches a fused entity view rather than an ingest table: no ingest order, no {@code tenant_id} (#1588). */
    public boolean onFusedView() {
        return EntityViewCompiler.entityNameFromView(table) != null;
    }

    /**
     * The declared code a status read from the data resolves to: a code or an alias, trimmed and case-insensitive
     * ({@link WorkflowManifestParser#norm}); empty when it is null, blank, or no state declares it.
     */
    public Optional<String> resolve(String raw) {
        if (Text.blank(raw)) return Optional.empty();
        String n = norm(raw);
        for (StateDto s : states) {
            if (norm(s.code()).equals(n)) return Optional.of(s.code());
            for (String a : s.aliases()) if (norm(a).equals(n)) return Optional.of(s.code());
        }
        return Optional.empty();
    }

    /** The declared label of {@code state}, or the code itself when it has none (or is undeclared). */
    public String labelOf(String state) {
        return states.stream().filter(s -> s.code().equals(state) && s.label() != null)
            .map(StateDto::label).findFirst().orElse(state);
    }

    public static WorkflowGraph from(WorkflowManifest m) {
        return new WorkflowGraph(
            m.name(), m.scope(), m.table(), m.column(), m.provenance(),
            m.key(), m.dormancy(),
            m.states().stream()
                .map(s -> new StateDto(s.code(), s.label(), s.aliases(), s.terminal()))
                .toList(),
            m.initialState(),
            m.transitions().stream()
                .map(t -> new TransitionDto(t.from(), t.to()))
                .toList(),
            m.due(),
            m.order(),
            m.entries());
    }
}
