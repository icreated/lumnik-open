package io.lumnik.hub.connector.transport.sftp;

import io.lumnik.hub.connector.exceptions.ConfigValidationException;

/**
 * The private key the configuration names cannot be read: no key pair parsed from it, or no key at all. A
 * {@link ConfigValidationException}: a door answers {@code 400}, with the message the reader has always shown; typed (#2234) so an export destination
 * counts it as its configuration refused, never as a network that failed.
 */
public class SftpKeyUnreadableException extends ConfigValidationException {

    public SftpKeyUnreadableException(String message, Throwable cause) {
        super(message, cause);
    }
}
