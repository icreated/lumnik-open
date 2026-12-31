package io.lumnik.hub.secret;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.export.AuthoredFailure;

/**
 * A manifest or a command names a secret the tenant does not hold (#2853). A configuration problem and a sentence the hub
 * wrote, as {@link SecretNotServedException} is: a door answers {@code 400}, a run and an export run store it as written.
 */
public class SecretMissingException extends ConfigValidationException implements AuthoredRunFailure, AuthoredFailure {
    public SecretMissingException(String name) {
        super("no secret named " + name + ": lm secret set " + name + " creates it");
    }
}
