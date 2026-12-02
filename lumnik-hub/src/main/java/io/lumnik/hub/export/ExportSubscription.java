package io.lumnik.hub.export;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;
import io.lumnik.hub.workflow.WorkflowRegistry;

import java.util.Optional;

/**
 * Whether an Export's {@code spec.on} can fire (#2233, spec 2026-11-30 §5, §10, §12): its Workflow exists, declares
 * the entry, has the Export's scope, and the entity declares that scope too. One rule, asked by the apply door (a 400),
 * by the consumer when it reserves a delivery and by the drainer when it takes one (a {@code Failed}/{@code definition}
 * run), and by {@code lm export list} ({@code waiting: …}). Scope is a security boundary: a key from one scope never
 * drives a delivery under another, so it is checked every time, never frozen. No Workflow or Entity apply is refused
 * because an Export subscribes to it.
 */
public final class ExportSubscription {

    private ExportSubscription() {}

    /**
     * Why {@code on} cannot fire for an Export of {@code scope} reading {@code entity}; empty when it can. The scope is
     * asked first, and the sentence never names the Workflow's: whoever reads it holds the Export's scope (every door
     * filters on it), not necessarily the Workflow's, so a Workflow in another scope is described by that alone — not
     * by its scope, its entries, or whether it is enabled.
     */
    public static Optional<String> problem(ExportManifest.On on, String scope, Optional<WorkflowGraph> workflow,
                                           EntityManifest entity) {
        if (workflow.isEmpty()) return Optional.of("workflow " + on.workflow() + " does not exist");
        WorkflowGraph g = workflow.get();
        if (!g.scope().equals(scope))
            return Optional.of("scope " + scope + " is not workflow " + on.workflow() + "'s");
        if (g.entries().stream().map(EntryDef::name).noneMatch(on.entry()::equals))
            return Optional.of("workflow " + on.workflow() + " has no entry " + on.entry());
        if (entity == null) return Optional.of("its entity does not exist");
        if (!entity.scopes().contains(scope))
            return Optional.of("scope " + scope + " is not declared by entity " + entity.name());
        return Optional.empty();
    }

    /** What {@code lm export list} says of a subscription: {@link #problem}, else a disabled Workflow; empty when it fires. */
    public static Optional<String> waiting(ExportManifest.On on, String scope, Optional<WorkflowGraph> workflow,
                                           boolean enabled, EntityManifest entity) {
        Optional<String> problem = problem(on, scope, workflow, entity);
        if (problem.isPresent() || enabled) return problem;
        return Optional.of("workflow " + on.workflow() + " is disabled");
    }

    /** The tenant's Workflow of that name as it is stored now; empty when there is none or it no longer parses. */
    public static Optional<WorkflowGraph> workflow(WorkflowRegistry registry, long tenant, String name) {
        try {
            return registry.findByName(tenant, name);
        } catch (IllegalArgumentException unparsable) {
            return Optional.empty();
        }
    }
}
