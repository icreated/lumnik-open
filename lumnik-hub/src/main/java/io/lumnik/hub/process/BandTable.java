package io.lumnik.hub.process;

import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * An ordered table of named bands, highest first (#2301): what a Process (on rows or on a metric) declares in place of
 * one {@code when}. A {@code when} Process is its one-band case, with no name and no default. Pure.
 *
 * @param bands     the bands in priority order
 * @param otherwise the default, the band of none; null for a {@code when} Process, which declares no table
 * @param descent   whether a fall to a lower band decides
 */
public record BandTable(List<Band> bands, Band otherwise, Descent descent) {

    /**
     * A band's name and the default's: the database's check on a period close's name and a tier's, for a band becomes
     * a tier. The close reads its names by this rule.
     */
    public static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,62}");

    /** {@link #NAME} in words, for a refusal. */
    public static final String NAME_RULE = "lower-case letters, digits, - and _ (at most 63)";

    /**
     * One band: its lines ({@code when}, empty for the default), its words, the columns it cites, and the bands a move
     * into it decides from ({@code from}, #2401; empty: any band — the default's is always empty).
     */
    public record Band(String name, List<String> when, String message, List<String> fields, List<String> from) {
        public Band {
            fields = fields == null ? List.of() : fields;
            from = from == null ? List.of() : from;
        }

        /** A band whose moves decide from any band. */
        public Band(String name, List<String> when, String message, List<String> fields) {
            this(name, when, message, fields, null);
        }
    }

    /**
     * Whether a move from rank {@code left} into rank {@code reached} may decide (#2401), ranks as {@link #rank} gives
     * them (the bands' count: no band): the band reached has no {@code from}, or it names the band left — the default's
     * name for no band. A {@code when} Process declares none, and the default takes none.
     */
    public boolean decidesFrom(int left, int reached) {
        int none = bands.size();
        if (!declared() || reached == none) return true;
        List<String> from = bands.get(reached).from();
        return from.isEmpty() || from.contains(left == none ? otherwise.name() : bands.get(left).name());
    }

    /** What a fall to a lower band does: nothing, or a decision. */
    public enum Descent {
        SILENT("silent"), DECIDE("decide");

        private final String stored;

        Descent(String stored) { this.stored = stored; }

        public String stored() { return stored; }

        /** The manifest's word; absent is {@code silent}, any other word is refused under {@code path}. */
        public static Descent parse(String raw, String path) {
            if (raw == null) return SILENT;
            for (Descent d : values()) if (d.stored.equals(raw)) return d;
            throw new IllegalArgumentException(path + " must be silent or decide");
        }
    }

    /** Whether the manifest declared a table, with its default. */
    public boolean declared() {
        return otherwise != null;
    }

    /** The bands whose words a decision may show: the bands, then the default when the table declares one. */
    public List<Band> worded() {
        if (!declared()) return bands;
        List<Band> worded = new ArrayList<>(bands);
        worded.add(otherwise);
        return worded;
    }

    /**
     * The observation of one row, from its verdict on each band in order: the rank of the first {@code TRUE}, unless
     * an {@code UNKNOWN} comes before it (null: missing data never becomes a band); the bands' count (no band) when
     * every one is {@code FALSE}. The close's tier rule.
     */
    public static Integer rank(List<Verdict> membership) {
        for (int i = 0; i < membership.size(); i++) {
            switch (membership.get(i)) {
                case TRUE -> { return i; }
                case UNKNOWN -> { return null; }
                case FALSE -> { }
            }
        }
        return membership.size();
    }
}
