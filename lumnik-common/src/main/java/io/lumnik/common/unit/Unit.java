package io.lumnik.common.unit;

import java.util.List;

/**
 * A unit the hub knows (#2474): its canonical symbol, what it measures, where its zero sits, how it becomes its
 * dimension's base, and the other spellings that name it — the vocabulary shipped, French and English in v1, not a
 * property of any language. A currency's {@code toBase} is {@link Conversion#IDENTITY}: it has no base to reach.
 */
public record Unit(String symbol, Dimension dimension, Scale scale, Conversion toBase, List<String> aliases) {

    public Unit {
        aliases = List.copyOf(aliases);
    }
}
