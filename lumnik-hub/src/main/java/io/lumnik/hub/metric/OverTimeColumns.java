package io.lumnik.hub.metric;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The output columns of one {@code spec.over_time} entry, named {@code <entry>_<suffix>}, in the order the view carries
 * them (#2248): its preset's columns (#2249; a class is the entry's own name), its statistics, then the proofs of its
 * series. The proofs belong to the series, so they are listed here once; the rest come from their own types.
 */
public final class OverTimeColumns {

    /** What a column holds, so a reader of the citation knows how to read it. */
    public enum Role {
        STATISTIC, PROOF, CLASS;

        /** Its name in a citation: lower case. */
        public String stored() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** The role a citation names; null for null or a name this hub does not know. */
        public static Role ofStored(String name) {
            if (name == null) return null;
            for (Role r : values()) if (r.stored().equals(name)) return r;
            return null;
        }
    }

    /**
     * One column: its entry, its name, its role, its SQL type, what it means in a sentence, whether it is in the unit
     * of the measure the series follows, and whether its entry's preset says it explains an empty class (#2249).
     */
    public record OverTimeColumn(String entry, String column, Role role, String sqlType, String meaning,
                                 boolean inMeasureUnit, boolean explainsUnclassified) {}

    /** The proof that counts a group's periods: a reader multiplies it by the mean for the series' total. */
    static final String PERIOD_COUNT = "period_count";

    /** The proofs of a series: where it starts and ends, how many periods it counts, and the coverage it was cut at. */
    static final List<Proof> PROOFS = List.of(
        new Proof("period_start", "date", "the first day of this group's first period in the series"),
        new Proof("period_end", "date", "the first day of the last complete period the sources' coverage attests"),
        new Proof(PERIOD_COUNT, "integer", "the periods in this group's series"),
        new Proof("coverage_as_of", "timestamptz", "the end of the sources' coverage the series was cut at"));

    record Proof(String suffix, String sqlType, String meaning) {}

    /** A proof's meaning; with a season (#2333) the series' bounds are periods in season, and the proof says so. */
    private static String meaning(OverTime.Entry e, Proof p) {
        if (e.season() == null) return p.meaning();
        return switch (p.suffix()) {
            case "period_start" -> "the first day of this group's first period in season in the series";
            case "period_end" -> "the first day of the last complete period in season ("
                + e.season().describe() + ") the sources' coverage attests";
            case PERIOD_COUNT -> "the periods in season in this group's series";
            default -> p.meaning();
        };
    }

    private OverTimeColumns() {}

    public static List<OverTimeColumn> of(OverTime.Entry e) {
        List<String> explains = e.preset() == null ? List.of() : e.preset().explainsUnclassified();
        List<OverTimeColumn> columns = new ArrayList<>();
        if (e.preset() != null)
            for (SeriesPreset.Output o : e.preset().outputs())
                columns.add(new OverTimeColumn(e.name(), name(e, o.suffix()), o.role(), o.sqlType(), o.meaning(),
                    false, explains.contains(o.suffix())));
        for (SeriesStatistic s : e.statistics())
            columns.add(new OverTimeColumn(e.name(), name(e, s.suffix()), s.role(), s.sqlType(),
                s.describe() + " of " + e.of(), s.inMeasureUnit(), explains.contains(s.suffix())));
        for (Proof p : PROOFS)
            columns.add(new OverTimeColumn(e.name(), name(e, p.suffix()), Role.PROOF, p.sqlType(), meaning(e, p), false,
                explains.contains(p.suffix())));
        return List.copyOf(columns);
    }

    /** {@code <entry>_<suffix>}; the entry's own name for an empty suffix. */
    static String name(OverTime.Entry e, String suffix) {
        return name(e.name(), suffix);
    }

    /** {@link #name(OverTime.Entry, String)} by the entry's name, as a citation gives it. */
    static String name(String entry, String suffix) {
        return suffix.isEmpty() ? entry : entry + "_" + suffix;
    }
}
