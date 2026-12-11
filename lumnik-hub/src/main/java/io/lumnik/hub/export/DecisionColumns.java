package io.lumnik.hub.export;

import java.util.List;

/**
 * The columns of an Export of decisions (#2294): the default set and the most it may declare, in this order. A column
 * here is a name, never an entity column.
 */
public final class DecisionColumns {

    /** The one column a read may skip: it is the only one parsed. */
    public static final String EVIDENCE = "evidence";

    public static final List<String> ALL =
        List.of("decision_id", "occurred_at", "process", "band", "subject", "message", EVIDENCE);

    private DecisionColumns() {}
}
