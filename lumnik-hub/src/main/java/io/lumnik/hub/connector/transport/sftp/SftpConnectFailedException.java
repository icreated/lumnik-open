package io.lumnik.hub.connector.transport.sftp;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.rest.OutboundFailure;

/**
 * An SFTP connection that failed, said in the hub's words: the kind of failure, never the SSH library's message, which
 * names its own objects and the host (#2258). Authored: the run stores it as written, without its cause's message; the
 * cause reaches the hub's log.
 */
public class SftpConnectFailedException extends RuntimeException implements AuthoredRunFailure {

    public SftpConnectFailedException(Exception cause) {
        super("SFTP connect failed: " + OutboundFailure.describe(cause), cause);
    }
}
