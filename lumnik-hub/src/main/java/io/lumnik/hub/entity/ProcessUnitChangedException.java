package io.lumnik.hub.entity;

/**
 * An Entity apply that would change the unit of a column an enabled row Process of the caller's tenant on its view
 * compares (#2484), or a metric's apply, the unit of a column such an Entity joins from it (#2515): the Process's
 * thresholds were written in the old unit, and it would read the same numbers in the new one. Nothing is applied; the
 * door answers 409 naming the Processes the caller sees, with the gesture, and saying only, of one in a scope it does
 * not hold, that an integrator holding every scope must apply. Another tenant's Process never refuses it: the apply
 * disables it.
 */
public class ProcessUnitChangedException extends RuntimeException {

    public ProcessUnitChangedException(String message) {
        super(message);
    }
}
