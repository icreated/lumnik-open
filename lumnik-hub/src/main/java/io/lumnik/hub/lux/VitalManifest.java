package io.lumnik.hub.lux;

import java.math.BigDecimal;

/**
 * A parsed kind:Vital manifest (#2336): one rule over one measure of a materialised metric. {@code direction} is the
 * way the value gets worse; {@code critical} lies strictly past {@code watch} in it. {@code owner} is a role, or null.
 */
public record VitalManifest(String name, String metric, String measure, Direction direction, BigDecimal watch,
                            BigDecimal critical, String owner) {

    /** The direction in which the value gets worse. */
    public enum Direction { ABOVE, BELOW }
}
