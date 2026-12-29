package io.lumnik.hub.entity;

import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.process.RowRollFit;
import io.lumnik.hub.tenant.TenantContextFilter;
import io.lumnik.hub.workflow.WorkflowChunks;
import io.lumnik.hub.workflow.WorkflowColumnFit;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * What follows, once committed, a Process or a Workflow that an Entity's door disabled: its apply (#2316, #2412) or its
 * delete (#2746).
 */
@ApplicationScoped
class DisabledWatchers {

    @Inject AuditRecorder audit;
    @Inject WorkflowChunks workflowChunks;

    /**
     * Each recorded in its own tenant's trail, as a disable by hand is, with why; and the chat no longer reads a lifecycle
     * the hub stopped watching. Outside every transaction, as a workflow's own disable clears it.
     */
    void recordDisabled(List<RowRollFit.Elsewhere> processes, List<WorkflowColumnFit.Elsewhere> workflows) {
        for (WorkflowColumnFit.Elsewhere w : workflows) {
            workflowChunks.clear(w.tenant(), w.workflow());
            audit.record(w.tenant(), TenantContextFilter.currentUser(), "WorkflowManifest", w.workflow(), "UPDATE",
                Map.of("scope", w.scope(), "enabled", false, "reason", w.reason()));
        }
        for (RowRollFit.Elsewhere p : processes)
            audit.record(p.tenant(), TenantContextFilter.currentUser(), "Process", p.process(), "UPDATE",
                Map.of("scope", p.scope(), "enabled", false, "reason", p.reason()));
    }
}
