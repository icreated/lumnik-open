package io.lumnik.common.unit;

import java.util.regex.Matcher;

/**
 * A declared unit as the hub reads it (#2476): {@link Known} to the catalogue, {@link Opaque} (a unit the hub does not
 * know, a near miss, an ambiguous symbol — compared as written), or {@link PerRow}, one column in braces whose value
 * each row gives. The written text is kept, never rewritten; two units are compared by their meaning.
 */
public sealed interface UnitRef {

    /** A unit of the catalogue, by one of its names: {@code m3/h} is {@code m³/h}, written {@code m3/h}. */
    record Known(Unit unit, String written) implements UnitRef {}

    /** A unit the catalogue does not hold as written. */
    record Opaque(String written) implements UnitRef {}

    /** A unit each row gives, in {@code column}: {@code {free_chlorine_unit}}. */
    record PerRow(String column) implements UnitRef {}

    /** The unit {@code declared} reads as: one column in braces, else the catalogue's, else as written. Not null. */
    static UnitRef of(String declared) {
        return of(declared, Vocabulary.CATALOGUE);
    }

    /** {@link #of(String)} in {@code vocabulary}: an owner's unit as well as the catalogue's (#2540). */
    static UnitRef of(String declared, Vocabulary vocabulary) {
        Matcher perRow = UnitCatalogue.PER_ROW.matcher(declared);
        if (perRow.matches()) return new PerRow(perRow.group(1));
        return vocabulary.lookup(declared) instanceof Lookup.Known k ? new Known(k.unit(), declared)
            : new Opaque(declared);
    }

    /** Two declared units, either possibly absent: the same when both are absent, or both mean one unit. */
    static boolean same(String a, String b) {
        return same(a, b, Vocabulary.CATALOGUE);
    }

    /** {@link #same(String, String)} in {@code vocabulary}. */
    static boolean same(String a, String b, Vocabulary vocabulary) {
        if (a == null || b == null) return a == b;
        return of(a, vocabulary).sameAs(of(b, vocabulary));
    }

    /** The text as declared; a unit read per row is written {@code {column}}. */
    default String written() {
        return switch (this) {
            case Known k -> k.written();
            case Opaque o -> o.written();
            case PerRow p -> "{" + p.column() + "}";
        };
    }

    /**
     * One meaning: the same catalogue unit, or the same text. A unit read per row is its own column's only: one column
     * gives both, row by row; another column's, or a fixed unit, nothing shows to be the same.
     */
    default boolean sameAs(UnitRef other) {
        return switch (this) {
            case Known k -> other instanceof Known o && o.unit().equals(k.unit());
            case Opaque o -> other instanceof Opaque p && p.written().equals(o.written());
            case PerRow p -> other instanceof PerRow q && q.column().equals(p.column());
        };
    }
}
