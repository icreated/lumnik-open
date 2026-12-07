package io.lumnik.hub.entity;

/**
 * An Entity's metric join that cannot hold (#2288): an unknown or unmaterialised metric, an {@code on} that is not its
 * whole {@code by}, a period, a measure it does not have, scopes not exactly its own, a cycle, a row process watching the
 * Entity. Refused at the apply's preflight, said in structure; the door answers 400.
 */
public class MetricJoinRefusedException extends RuntimeException {

    public MetricJoinRefusedException(String message) {
        super(message);
    }
}
