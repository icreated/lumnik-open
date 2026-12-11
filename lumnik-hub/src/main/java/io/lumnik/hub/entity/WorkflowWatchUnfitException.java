package io.lumnik.hub.entity;

/**
 * An Entity apply that would make a column an enabled Workflow of the caller's tenant watches — its status, key, order
 * or due date — a column joined from a metric or a formula (#2316). Nothing is applied; the door answers 409 naming the
 * Workflows the caller sees and the column, and saying only, of one in a scope it does not hold, that an integrator
 * holding every scope must apply. Another tenant's Workflow never refuses it: the apply disables it.
 */
public class WorkflowWatchUnfitException extends RuntimeException {

    public WorkflowWatchUnfitException(String message) {
        super(message);
    }
}
