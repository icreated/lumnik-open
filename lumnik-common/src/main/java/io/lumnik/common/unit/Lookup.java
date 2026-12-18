package io.lumnik.common.unit;

import java.util.List;

/** What the catalogue makes of a written unit (#2474). */
public sealed interface Lookup {

    /** A symbol or an alias of one unit, exactly as written. */
    record Known(Unit unit) implements Lookup {}

    /** A symbol that reads several ways, {@code gal} or {@code $}; {@code reads} names them in words. */
    record Ambiguous(String reads) implements Lookup {}

    /** Not a unit as written, but one once case and spaces are set aside: {@code Kg} is {@code kg}. Each unit once. */
    record NearMiss(List<String> suggestions) implements Lookup {
        public NearMiss {
            suggestions = List.copyOf(suggestions);
        }
    }

    /** A unit the hub does not know — legitimate ({@code lots}), compared as written and never converted. */
    record Unknown() implements Lookup {}
}
