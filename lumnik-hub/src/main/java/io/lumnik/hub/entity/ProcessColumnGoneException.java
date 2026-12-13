package io.lumnik.hub.entity;

/**
 * An Entity apply whose definition would not hold a column an enabled row Process of the caller's tenant on its view
 * reads (#2412): every row would read it as empty, and the Process would never decide again while it says it observes.
 * Nothing is applied; the door answers 409 naming the Processes the caller sees, with the gesture, and saying only, of
 * one in a scope it does not hold, that an integrator holding every scope must apply. Another tenant's Process never
 * refuses it: the apply disables it.
 */
public class ProcessColumnGoneException extends RuntimeException {

    public ProcessColumnGoneException(String message) {
        super(message);
    }
}
