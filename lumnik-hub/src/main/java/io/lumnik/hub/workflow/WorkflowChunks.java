package io.lumnik.hub.workflow;

import io.lumnik.extraction.spi.ExtractionSink;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Removes a workflow's chunk from every sink: what a delete or a disable does, by hand or by an Entity's apply (#2316).
 * Must run with no ambient JTA transaction, as indexing does ({@code WorkflowApplyResource#index} says why). One sink's
 * failure is a warning: it never blocks the others nor the door's answer.
 */
@ApplicationScoped
public class WorkflowChunks {

    private static final Logger LOG = Logger.getLogger(WorkflowChunks.class);

    @Inject Instance<ExtractionSink> sinks;

    public void clear(long tenant, String name) {
        for (ExtractionSink sink : sinks) {
            try {
                sink.clear(tenant, "workflow:" + name);
            } catch (Exception e) {
                LOG.warnf("workflow chunk clear failed on sink %s: %s", sink.name(), e.getMessage());
            }
        }
    }
}
