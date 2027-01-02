package io.lumnik.hub.connector.transport;

import io.lumnik.hub.connector.exceptions.ConfigValidationException;

/**
 * An archive that lies where its source is listed (#2888): each archived file would be a new one there. Refused by the
 * manifest door, and by the transport itself, which a connector stored by another door or before that rule reaches: the file
 * stays where it is, read once, and the run counts it as not archived.
 */
public final class ArchiveReadAgainException extends ConfigValidationException {

    public static final String MESSAGE = "the archive lies where the connector reads: each archived file would be read and "
        + "archived again, under a longer name each time";

    public ArchiveReadAgainException() {
        super(MESSAGE);
    }
}
