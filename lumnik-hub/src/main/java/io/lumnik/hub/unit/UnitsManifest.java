package io.lumnik.hub.unit;

import io.lumnik.common.unit.Dimension;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.Vocabulary;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * kind: Units (#2522, step 5a of #2458): how a tenant reads figures, and the units it names beside the catalogue's
 * (#2539). The display is presentation only: nothing stored, recomputed or compared reads it. A unit it defines is read
 * by its owner's manifests (#2526), and once applied is kept: never redefined nor removed.
 */
public record UnitsManifest(String name, Display display, List<Defined> units) {

    public UnitsManifest {
        units = List.copyOf(units);
    }

    /** A unit the tenant defines: as the hub reads it, and its definition as written ({@code 900 L}). */
    public record Defined(Unit unit, String is) {}

    /** The catalogue and the units defined here: what the owner's manifests read. */
    public Vocabulary vocabulary() {
        return vocabulary(units);
    }

    static Vocabulary vocabulary(List<Defined> units) {
        return units.isEmpty() ? Vocabulary.CATALOGUE : new Vocabulary(units.stream().map(Defined::unit).toList());
    }

    /**
     * The locale numbers are written in, the unit system, and the unit a dimension is shown in when it names one.
     * {@code system} null: none chosen — every figure in the unit it is stored in, which metric is not: metric is a
     * choice, and converts (#2527 review).
     */
    public record Display(String locale, UnitSystem system, Map<Dimension, Unit> units) {

        public Display {
            units = Collections.unmodifiableMap(units.isEmpty() ? new EnumMap<>(Dimension.class) : new EnumMap<>(units));
        }

        /** Whether it moves any figure: a system or a unit chosen — none, every figure as stored. */
        public boolean moves() {
            return system != null || !units.isEmpty();
        }
    }

    /** What a tenant reads without any, today's: numbers in fr-FR, every figure in the unit it is stored in. */
    public static final Display DEFAULT = new Display("fr-FR", null, Map.of());
}
