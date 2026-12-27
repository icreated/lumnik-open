package io.lumnik.hub.entity;

/**
 * An Entity's apply or delete refused for the Entities whose views read it (#2728): one would no longer compile over the
 * new definition, or is left reading nothing. Nothing is changed; the door answers 409 naming the readers the caller sees,
 * and saying only, of one it does not, that an integrator holding every scope must do it.
 */
public class EntityReadException extends RuntimeException {

    public EntityReadException(String message) {
        super(message);
    }
}
