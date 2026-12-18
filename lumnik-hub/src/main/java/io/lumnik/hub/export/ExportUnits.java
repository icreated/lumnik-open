package io.lumnik.hub.export;

import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.view.ViewFilter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * #2508: the unit each column of an Export delivers in. A column may declare its receiver's ({@code unit}, beside
 * {@code as} and {@code format}); the hub converts into it from the unit the column holds — its Entity's, a metric's
 * measure's — and refuses, in words, a column it cannot convert, before anything is delivered. A column declaring none,
 * or the unit it holds, is delivered as it reads.
 */
final class ExportUnits {

    private ExportUnits() {}

    /**
     * {@code units}, each read per row that a single-value filter of {@code manifest} holds to a unit the hub knows
     * read as that unit, as a Process's condition does (#2489): the units its columns hold, as it reads them — in
     * {@code vocabulary}, its source's owner's (#2541): a filter names a unit of the source's rows.
     */
    static Map<String, UnitRef> read(Map<String, UnitRef> units, ExportManifest manifest, Vocabulary vocabulary) {
        List<ViewFilter> pins = manifest.filter().stream().filter(f -> f.values().size() == 1)
            .map(f -> new ViewFilter(f.column(), "=", f.values().getFirst(), null)).toList();
        return UnitWarnings.pinnedTo(units, pins, vocabulary);
    }

    /**
     * How each column of {@code manifest} that declares its receiver's unit is converted into it from the one it holds
     * — {@code units}, the source's, as {@link #read} reads them in {@code source}, its owner's units: a column
     * delivered as it reads is absent. {@code unread} names the source's columns whose unit an Export does not read,
     * each with what it is (one joined from a metric). A receiver's unit is read in {@code vocabulary}, the Export's
     * owner's (#2541).
     * Throws, worded as the apply door's 400, at the first column it cannot convert.
     */
    static Map<String, Conversion> conversions(ExportManifest manifest, Map<String, UnitRef> units,
                                               Map<String, String> unread, Vocabulary source, Vocabulary vocabulary) {
        Map<String, UnitRef> held = read(units, manifest, source);
        Map<String, Conversion> conversions = new HashMap<>();
        for (int i = 0; i < manifest.output().size(); i++) {
            ExportManifest.Column column = manifest.output().get(i);
            if (column.unit() == null) continue;
            UnitRef from = held.get(column.name());
            String refused = unread.containsKey(column.name()) && from == null
                ? column.name() + " is " + unread.get(column.name()) + ": an Export converts no such column"
                : refusal(column, from, source, vocabulary);
            if (refused != null) throw new IllegalArgumentException("spec.columns[" + i + "].unit: " + refused);
            if (from instanceof UnitRef.Known f && UnitRef.of(column.unit(), vocabulary) instanceof UnitRef.Known t
                && !f.sameAs(t))
                conversions.put(column.name(), UnitCatalogue.conversion(f.unit(), t.unit()));
        }
        return conversions;
    }

    /**
     * Each column {@code conversions} converts is a number in the source's view, as {@code kinds} types it: a text cast
     * to one would fail the run on its first cell that is not. Throws, worded as the apply door's 400, at the first
     * that is not.
     */
    static void requireNumbers(ExportManifest manifest, Map<String, Conversion> conversions,
                               Map<String, ColumnKind> kinds, String source) {
        for (int i = 0; i < manifest.output().size(); i++) {
            String column = manifest.output().get(i).name();
            ColumnKind kind = kinds.get(column);
            if (conversions.containsKey(column) && (kind == null || !kind.number()))
                throw new IllegalArgumentException("spec.columns[" + i + "].unit: " + column + " is not a number in "
                    + source + ": type it in its connector, or let a source convert it (units)");
        }
    }

    /**
     * Whether {@code column} declares its receiver's unit, and delivers in it holding {@code held}: {@code held} read
     * in {@code source}, the source's owner's units, the receiver's in {@code vocabulary}, the Export's owner's.
     */
    static boolean converts(ExportManifest.Column column, UnitRef held, Vocabulary source, Vocabulary vocabulary) {
        return column.unit() != null && refusal(column, held, source, vocabulary) == null;
    }

    /**
     * Why {@code column}, holding {@code from}, cannot be delivered in its receiver's unit; null when it can. Each unit
     * worded as the vocabulary that read it reads it: {@code from} its source's, the receiver's the Export's (#2542).
     */
    private static String refusal(ExportManifest.Column column, UnitRef from, Vocabulary source,
                                  Vocabulary vocabulary) {
        UnitRef to = UnitRef.of(column.unit(), vocabulary);
        if (to instanceof UnitRef.PerRow) return "a receiver's unit is one unit, never one read from each row";
        if (from != null && from.sameAs(to)) return null;
        if (from == null) return column.name() + " holds no unit: there is nothing to convert from";
        if (from instanceof UnitRef.PerRow p)
            return column.name() + "'s unit is read from each row (" + p.column() + "): hold it to one unit with a "
                + "filter on " + p.column();
        if (!(to instanceof UnitRef.Known t)) return UnitWarnings.unknown(to, from, to, vocabulary);
        if (!(from instanceof UnitRef.Known f)) return UnitWarnings.unknown(from, from, to, source);
        return UnitCatalogue.refusal(f.unit(), t.unit()).map(why -> column.name() + " holds " + from.written() + " — "
            + why).orElse(null);
    }
}
