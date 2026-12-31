package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConnectorException;

/**
 * A remote read that failed, in the hub's words (#2680): the transport's own failure, else the file's CSV — never a
 * library's message, which the run showed. Authored: the run stores it as written, the one-shot's door answers it
 * (#2853); the cause reaches the hub's log.
 */
public final class RemoteReadException extends ConnectorException implements AuthoredRunFailure {

    RemoteReadException(String path, String why, Exception cause) {
        super("remote read failed for " + path + ": " + why, cause);
    }

    /** The transport dropped while {@code path} was read. */
    public RemoteReadException(String path, TransportReadFailure dropped) {
        this(path, TransportReadFailure.words(dropped), dropped);
    }

    /**
     * A failure while reading the file's CSV: the transport's stream ({@link TransportReadFailure}), else the CSV. A
     * header the parser refuses is not one: {@link CsvHeaderRefusedException} says it, for a local file too.
     */
    static String readFailed(Exception cause) {
        return TransportReadFailure.in(cause) ? TransportReadFailure.words(cause) : "its CSV could not be parsed";
    }
}
