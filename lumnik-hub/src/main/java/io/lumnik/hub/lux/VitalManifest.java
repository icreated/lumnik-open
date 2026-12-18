package io.lumnik.hub.lux;

import java.math.BigDecimal;

/**
 * A parsed kind:Vital manifest (#2336): one rule over one measure of a materialised metric. {@code direction} is the
 * way the value gets worse; {@code critical} lies strictly past {@code watch} in it. {@code owner} is a role, or null.
 * {@code unit} is the unit {@code watch} and {@code critical} are written in (#2476), or null: it is read against the
 * measure's, never converted.
 */
public record VitalManifest(String name, String metric, String measure, Direction direction, BigDecimal watch,
                            BigDecimal critical, String owner, String unit) {

    /** A vital that does not say its unit. */
    public VitalManifest(String name, String metric, String measure, Direction direction, BigDecimal watch,
                         BigDecimal critical, String owner) {
        this(name, metric, measure, direction, watch, critical, owner, null);
    }

    /** The direction in which the value gets worse. */
    public enum Direction { ABOVE, BELOW }
}
