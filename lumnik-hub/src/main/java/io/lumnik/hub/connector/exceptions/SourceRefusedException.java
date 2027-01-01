package io.lumnik.hub.connector.exceptions;

/**
 * The source answered and refused the connection: its login, or the name of its database (#2873). Said once: no reader
 * could go on, and nothing changes before somebody corrects the connector or the source.
 */
public class SourceRefusedException extends ConnectorException {

    public SourceRefusedException(String message, Throwable cause) {
        super(message, cause);
    }
}
