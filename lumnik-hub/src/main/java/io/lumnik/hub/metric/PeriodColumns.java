package io.lumnik.hub.metric;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The output columns of one {@code spec.periods} entry, named {@code <entry>_<suffix>}, in the order the view carries
 * them (#2304): each measure's current then previous reading, the entry's formulas, the four bounds of the windows
 * (the ends exclusive), the days the current window counts and the coverage the windows were cut at.
 */
public final class PeriodColumns {

    /** What a column holds, so a reader of the citation knows how to read it. */
    public enum Role {
        CURRENT, PREVIOUS, FORMULA, BOUND, DAYS, COVERAGE;

        /** Its name in a citation: lower case. */
        public String stored() {
            return name().toLowerCase(Locale.ROOT);
        }

        /**
         * Whether it is the generation's own, the same for every point of it: a bound, the days, the coverage — a
         * side or a formula is a group's (#2304).
         */
        public boolean ofTheGeneration() {
            return switch (this) {
                case BOUND, DAYS, COVERAGE -> true;
                case CURRENT, PREVIOUS, FORMULA -> false;
            };
        }

        /** The role a citation names; null for null or a name this hub does not know. */
        public static Role ofStored(String name) {
            if (name == null) return null;
            for (Role r : values()) if (r.stored().equals(name)) return r;
            return null;
        }
    }

    /**
     * One column: its entry, its name, its role, the measure ({@code of}) or formula it reads for a current, a previous
     * or a formula column (null otherwise), the field of its entry's window it holds for a bound, the days or the
     * coverage ({@code field}, one of {@link PeriodWindow#FIELDS}; null otherwise), its SQL type, its unit (null for a
     * bound, the coverage and a count; the days' is {@code days}) and what it means in a sentence.
     */
    public record PeriodColumn(String entry, String column, Role role, String of, String field, String sqlType,
                               String unit, String meaning) {}

    private PeriodColumns() {}

    /**
     * The columns of {@code e}, {@code unitByMeasure} giving each measure's unit (a count has none) and {@code measures}
     * the metric's, which say what a side holds: a count's sides are whole numbers ({@code bigint}), a sum's are
     * {@code numeric}, as is a formula.
     */
    public static List<PeriodColumn> of(Periods.Entry e, Map<String, String> unitByMeasure,
                                        Map<String, Measure> measures) {
        List<PeriodColumn> columns = new ArrayList<>();
        for (String m : e.measures()) {
            String type = sideType(measures.get(m));
            columns.add(column(e, m + "_current", Role.CURRENT, m, type, unitByMeasure.get(m),
                m + " over the current window"));
            columns.add(column(e, m + "_previous", Role.PREVIOUS, m, type, unitByMeasure.get(m),
                m + " over the previous window"));
        }
        e.formulas().forEach((name, f) -> columns.add(column(e, name, Role.FORMULA, name, "numeric", f.unit(),
            "the entry's formula " + f.formula())));
        columns.add(column(e, "current_start", Role.BOUND, null, "date", null,
            "the first day of the current window"));
        columns.add(column(e, "current_end", Role.BOUND, null, "date", null,
            "the day the current window ends on, exclusive"));
        columns.add(column(e, "previous_start", Role.BOUND, null, "date", null,
            "the first day of the previous window"));
        columns.add(column(e, "previous_end", Role.BOUND, null, "date", null,
            "the day the previous window ends on, exclusive"));
        columns.add(column(e, "days", Role.DAYS, null, "integer", "days", "the complete days in the current window"));
        columns.add(column(e, "coverage_as_of", Role.COVERAGE, null, "timestamptz", null,
            "the end of the sources' coverage the windows were cut at"));
        return List.copyOf(columns);
    }

    /** A count is a whole number, a sum is not; the validator refuses every other measure for an entry. */
    private static String sideType(Measure measure) {
        return switch (measure) {
            case Measure.CountRows c -> "bigint";
            case Measure.CountColumn c -> "bigint";
            case Measure.Aggregate a -> "numeric";
            case Measure.Filtered f -> sideType(f.measure());
            case Measure.CountDistinct c -> throw new IllegalArgumentException("not an additive measure");
            case Measure.Formula f -> throw new IllegalArgumentException("not an additive measure");
        };
    }

    /** A column named by {@code suffix}, which is also the window's field a bound, the days or the coverage holds. */
    private static PeriodColumn column(Periods.Entry e, String suffix, Role role, String of, String sqlType,
                                       String unit, String meaning) {
        return new PeriodColumn(e.name(), OverTimeColumns.name(e.name(), suffix), role, of,
            role.ofTheGeneration() ? suffix : null, sqlType, unit, meaning);
    }
}
