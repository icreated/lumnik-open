package io.lumnik.hub.connector.transport.sftp;

import io.lumnik.hub.connector.exceptions.ConnectorException;

/**
 * The server presented a host key that is not the declared one. A {@link ConnectorException} with the message the
 * reader has always shown; typed (#2234) so an export destination can tell its configuration was refused, and say
 * which key the server presented.
 */
public class SftpHostKeyRefusedException extends ConnectorException {

    private final String presented;

    public SftpHostKeyRefusedException(String message, String presented, Throwable cause) {
        super(message, cause);
        this.presented = presented;
    }

    /** The fingerprint the server presented ({@code SHA256:…}): public, safe to show. */
    public String presented() {
        return presented;
    }
}
