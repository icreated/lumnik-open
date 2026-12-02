package io.lumnik.hub.connector.transport.sftp;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;

/**
 * The server answered, and refused the credentials: no authentication method it accepts is left. Typed (#2234) so an
 * export destination tells a refused configuration from a network that failed. Its message is the hub's own, so the run
 * stores it without its cause's, which is the SSH library's (#2258).
 */
public class SftpAuthRefusedException extends RuntimeException implements AuthoredRunFailure {

    public SftpAuthRefusedException(String message, Throwable cause) {
        super(message, cause);
    }
}
