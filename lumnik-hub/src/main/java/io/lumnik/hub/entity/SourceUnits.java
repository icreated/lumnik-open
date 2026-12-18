package io.lumnik.hub.entity;

import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.unit.UnitSql;
import io.lumnik.hub.unit.UnitWarnings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * #2480: a source's {@code units}, normalised once, at the Entity. Each source's value of a column is converted into
 * the column's declared unit in its own branch of the view, before fusion: the value and its unit always come from one
 * row of one source, and every reader after the view — fusion, {@code _conflicts}, a previous reading, a formula, a
 * metric, a process, Ask — reads one unit per column. A unit read per row that converts into none is {@code NULL},
 * named in the view's {@code _units}; the raw value stays in the source table. A unit is read in the Entity's owner's
 * vocabulary (#2540): the catalogue, and the units its kind: Units names.
 */
final class SourceUnits {

    private SourceUnits() {}

    /** The view's column naming, per column, the units read per row that converted into none. */
    static final String UNITS = "_units";

    /**
     * What the manifest alone says against {@code source} for {@code column}, in words; null when nothing: a unit read
     * per row names a column the same source maps, never the column itself. Whether it converts is the apply's, in its
     * owner's units ({@link #requireConvertible}).
     */
    static String perRowRefusal(UnitRef source, String column, Predicate<String> mapped) {
        return switch (source) {
            case UnitRef.PerRow p when p.column().equals(column) -> "reads its unit from itself";
            case UnitRef.PerRow p when !mapped.test(p.column()) ->
                "reads its unit from '" + p.column() + "', a column this source does not map";
            default -> null;
        };
    }

    /**
     * #2540: each source's {@code units}, judged at apply in {@code units}, the Entity's owner's — refused,
     * {@link SourceUnitRefusedException}, when one does not convert into its column's unit.
     */
    static void requireConvertible(EntityManifest m, Vocabulary units) {
        for (EntityManifest.Source s : m.sources())
            s.units().forEach((column, unit) -> {
                String why = refusal(UnitRef.of(unit, units), UnitRef.of(m.columns().get(column).unit(), units), units);
                if (why != null)
                    throw new SourceUnitRefusedException("source '" + s.table() + "', units." + column + ": " + why);
            });
    }

    /**
     * Why {@code source} cannot become {@code target}, in words; null when it can. A unit read per row converts into a
     * unit the hub knows; where it reads its unit from, the parse judged ({@link #perRowRefusal}).
     */
    private static String refusal(UnitRef source, UnitRef target, Vocabulary units) {
        return switch (source) {
            case UnitRef.PerRow p -> target instanceof UnitRef.Known ? null
                : target.written() + " is not a unit the hub knows; a unit read per row converts only into one it knows";
            case UnitRef.Known k when target instanceof UnitRef.Known t ->
                UnitCatalogue.refusal(k.unit(), t.unit()).orElse(null);
            default -> source.sameAs(target) ? null : UnitWarnings.unknown(source, source, target, units);
        };
    }

    /** Whether some source of {@code m} converts {@code column}: the view then holds it as {@code numeric}. */
    static boolean converts(EntityManifest m, String column) {
        return m.sources().stream().anyMatch(s -> s.units().containsKey(column));
    }

    /** The columns some source reads the unit of per row, in the view's order: each has its {@code _units} entry. */
    static List<String> perRow(EntityManifest m) {
        List<String> columns = new ArrayList<>();
        for (String c : m.fusedColumns())
            if (m.sources().stream().anyMatch(s -> perRowColumn(s, c) != null)) columns.add(c);
        return columns;
    }

    /**
     * {@code value}, source {@code s}'s aligned value of {@code column}, in the column's unit; {@code qualifier} prefixes
     * the source's physical columns. As it is when the source declares no unit for it, or the same one.
     */
    static String converted(Vocabulary units, EntityManifest m, EntityManifest.Source s, String column, String value,
                            String qualifier) {
        String declared = s.units().get(column);
        if (declared == null) return value;
        UnitRef target = UnitRef.of(m.columns().get(column).unit(), units);
        UnitRef source = UnitRef.of(declared, units);
        return switch (source) {
            case UnitRef.Known k when target instanceof UnitRef.Known t ->
                UnitSql.fixed(value, UnitCatalogue.conversion(k.unit(), t.unit()));
            case UnitRef.PerRow p when target instanceof UnitRef.Known t ->
                UnitSql.perRow(value, qualifier + quoteIdent(physical(s, p.column())), t.unit(), units);
            // the same unit as written: nothing to convert. Any other the apply refused; one a rebuild no longer reads (an
            // owner's units this hub cannot read) converts into none, never passes as it was written
            default -> source.sameAs(target) ? value : "NULL::numeric";
        };
    }

    /** Source {@code s}'s row unit of {@code column} as written when it converts into none; {@code NULL} otherwise. */
    static String unconvertible(Vocabulary units, EntityManifest m, EntityManifest.Source s, String column,
                                String qualifier) {
        String unitColumn = perRowColumn(s, column);
        // a column whose unit a rebuild no longer reads converts nothing: its values are NULL, none named
        if (unitColumn == null || !(UnitRef.of(m.columns().get(column).unit(), units) instanceof UnitRef.Known target))
            return "NULL::text";
        return UnitSql.unconvertible(qualifier + quoteIdent(physical(s, column)),
            qualifier + quoteIdent(physical(s, unitColumn)), target.unit(), units);
    }

    /** The canonical column giving {@code s}'s unit of {@code column} per row, or null. */
    private static String perRowColumn(EntityManifest.Source s, String column) {
        String declared = s.units().get(column);
        return declared != null && UnitRef.of(declared) instanceof UnitRef.PerRow p ? p.column() : null;
    }

    /** The physical column of {@code s} its {@code map} writes as {@code canonical}. */
    private static String physical(EntityManifest.Source s, String canonical) {
        for (Map.Entry<String, String> e : s.map().entrySet()) if (e.getValue().equals(canonical)) return e.getKey();
        throw new IllegalStateException("source '" + s.table() + "' maps no '" + canonical + "' — validate first");
    }
}
