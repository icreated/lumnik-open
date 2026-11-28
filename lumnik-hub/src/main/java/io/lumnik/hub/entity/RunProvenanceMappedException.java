package io.lumnik.hub.entity;

import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;

/**
 * An Entity maps, as a source or a lookup column, the run column of a REST table the hybrid writer made (#2164): the
 * hub's write provenance, not a fact of the source. Refused at the preflight, which knows the table's kind; the door
 * answers 400. A {@code t_*} table's genuine column of that name maps.
 */
public class RunProvenanceMappedException extends RuntimeException {

    public RunProvenanceMappedException(String role, String table) {
        super(role + " table " + table + ": " + HybridJsonbSpec.RUN_COLUMN
            + " is the hub's write provenance of a REST table, not a source column");
    }
}
