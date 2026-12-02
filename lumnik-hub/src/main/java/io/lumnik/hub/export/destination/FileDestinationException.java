package io.lumnik.hub.export.destination;

import io.lumnik.hub.export.AuthoredFailure;

/**
 * A destination's failure, and whose it is (#2234, spec 2026-11-30 §10): the destination classifies it, so an Export's
 * queue can tell a document that cannot leave from a server that cannot be reached or a configuration it refuses.
 */
public class FileDestinationException extends RuntimeException implements AuthoredFailure {

    /** Whose failure: the document's (the queue goes on), the destination unreachable (it pauses), or the
     *  destination refusing its configuration (it is suspended). */
    public enum Fault { DOCUMENT, UNREACHABLE, REFUSED }

    private final Fault fault;

    /** Unclassified, so {@link Fault#UNREACHABLE}: the queue retries, capped at 1 h, rather than stopping (§10). */
    public FileDestinationException(String message) { this(Fault.UNREACHABLE, message, null); }

    public FileDestinationException(Fault fault, String message, Throwable cause) {
        super(message, cause);
        this.fault = fault;
    }

    public Fault fault() { return fault; }
}
