package io.lumnik.extraction.spi.ask;

/**
 * The source holding a « data as of » (#2400), as a caller who may read it is told it: a connector and, when one holds
 * the date, its endpoint; or a joined metric. One shape on every door, in this order: {@code {"connector", "endpoint"}}
 * or {@code {"metric"}}, an absent part left out of the JSON (the hub's serializer says so, this module has none).
 */
public record DataAsOfHeldBy(String connector, String endpoint, String metric) {

    /** A connector's stream; {@code endpoint} null for a connector whose runs carry none. */
    public static DataAsOfHeldBy stream(String connector, String endpoint) {
        return new DataAsOfHeldBy(connector, endpoint, null);
    }

    /** A joined metric's result. */
    public static DataAsOfHeldBy metric(String name) {
        return new DataAsOfHeldBy(null, null, name);
    }
}
