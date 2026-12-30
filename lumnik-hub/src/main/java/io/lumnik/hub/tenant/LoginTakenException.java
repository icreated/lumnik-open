package io.lumnik.hub.tenant;

/**
 * An external identity was not created (#2849): another account of its tenant holds its login. It may be the same person,
 * when the hub's sign-in address changed, or someone else: a subject is its issuer's own, so the hub does not say which.
 */
public class LoginTakenException extends RuntimeException {

    public LoginTakenException(Throwable cause) {
        super("the login of this external identity is taken in its tenant", cause);
    }
}
