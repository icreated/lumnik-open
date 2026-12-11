package io.lumnik.hub.entity;

/**
 * An Entity apply that would leave the roll of an enabled row Process of the caller's tenant on its view unfit (#2304):
 * a column the Process reads would become a window it declares no roll for, or the last window it reads would go.
 * Nothing is applied; the door answers 409 naming the Processes the caller sees, with the gesture, and saying only,
 * of one in a scope it does not hold, that an integrator holding every scope must apply. Another tenant's Process
 * never refuses it: the apply disables it.
 */
public class ProcessRollUnfitException extends RuntimeException {

    public ProcessRollUnfitException(String message) {
        super(message);
    }
}
