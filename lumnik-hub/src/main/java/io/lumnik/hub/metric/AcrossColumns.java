package io.lumnik.hub.metric;

import io.lumnik.hub.metric.AcrossMeasure.Cut;
import io.lumnik.hub.metric.AcrossMeasure.Rank;
import io.lumnik.hub.metric.AcrossMeasure.Share;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The output columns of one {@code spec.across} entry, named {@code <entry><suffix>}, in the order the view carries
 * them (#2161). The one place that knows a primitive's companions, their units and what each one holds.
 */
public final class AcrossColumns {

    /** The percentage-point unit of a share, a prior mass and a class's share. */
    static final String PERCENT = "%";

    /** What a column holds, so a reader of the citation knows how to read it. */
    public enum Role {
        SHARE, TOTAL, RANK, RANKED, LABEL, BEFORE, CLASS_COUNT, CLASS_COUNT_SHARE, CLASS_SHARE, CLASSIFIED, UNCLASSIFIED;

        /** Its name in a citation: lower case. */
        public String stored() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** A column that reads a class distribution: the class label, then its count, count share and value share. */
        public boolean inDistribution() {
            return switch (this) {
                case LABEL, CLASS_COUNT, CLASS_COUNT_SHARE, CLASS_SHARE -> true;
                default -> false;
            };
        }

        /** The role a citation names; null for null or a name this hub does not know. */
        public static Role ofStored(String name) {
            if (name == null) return null;
            for (Role r : values()) if (r.stored().equals(name)) return r;
            return null;
        }
    }

    /** One column: its entry, its name, its unit (null: none), its role and what it means in a sentence. */
    public record AcrossColumn(String entry, String column, String unit, Role role, String meaning) {}

    private AcrossColumns() {}

    /**
     * {@code measureUnit} is the measure's unit, null for a count: a share's {@code _total} takes it as it is. A cut
     * over a measure that does not add up ({@code addsUp} false: an average, a ratio) carries no class share (#2392):
     * the share of a sum of averages would mean nothing. The validator refuses a {@code share} or a {@code pareto}
     * over one.
     */
    public static List<AcrossColumn> of(String entry, AcrossMeasure m, String measureUnit, boolean addsUp) {
        String of = m.of();
        return switch (m) {
            case Share s -> List.of(
                column(entry, "", PERCENT, Role.SHARE, "this group's share of the total"),
                column(entry, "_total", measureUnit, Role.TOTAL, "the total of " + of + " the share is taken of"));
            case Rank r -> List.of(
                column(entry, "", null, Role.RANK, "this group's rank, 1 = largest, tie peers share a rank"),
                column(entry, "_population", null, Role.RANKED, "groups ranked: the N of \"n of N\""));
            case Cut c -> {
                // a weight counts the value before a group, a headcount the groups; only a weight leaves ≤ 0 out
                String before = switch (c.axis()) {
                    case WEIGHT -> "share of " + of + " held by the groups before this one";
                    case HEADCOUNT -> "share of the classified groups before this one";
                };
                String unclassified = switch (c.axis()) {
                    case WEIGHT -> " null or \u2264 0";
                    case HEADCOUNT -> " null";
                };
                // a headcount's values may not be positive: its class share follows share:'s contract
                String carried = switch (c.axis()) {
                    case WEIGHT -> "";
                    case HEADCOUNT -> "; null when the total is \u2264 0";
                };
                List<AcrossColumn> columns = new ArrayList<>(List.of(
                    column(entry, "", null, Role.LABEL, "this group's class; null when unclassified"),
                    column(entry, "_before", PERCENT, Role.BEFORE, before + ": what sets its class"),
                    column(entry, "_count", null, Role.CLASS_COUNT, "groups in this class"),
                    column(entry, "_count_share", PERCENT, Role.CLASS_COUNT_SHARE,
                        "share of the classified groups in this class")));
                if (addsUp)
                    columns.add(column(entry, CLASS_SHARE_SUFFIX, PERCENT, Role.CLASS_SHARE,
                        "share of " + of + " this class carries" + carried));
                columns.add(column(entry, "_population", null, Role.CLASSIFIED, "groups classified"));
                columns.add(column(entry, "_unclassified", null, Role.UNCLASSIFIED,
                    "groups left unclassified (" + of + unclassified + ")"));
                yield List.copyOf(columns);
            }
        };
    }

    /** The suffix of a cut's class share: a cut over a measure that does not add up has no such column (#2392). */
    private static final String CLASS_SHARE_SUFFIX = "_share";

    /** The name a cut's class share column has, when it has one: what the Ask's rule tells a cut without one by. */
    public static String classShareColumn(String entry) {
        return entry + CLASS_SHARE_SUFFIX;
    }

    private static AcrossColumn column(String entry, String suffix, String unit, Role role, String meaning) {
        return new AcrossColumn(entry, entry + suffix, unit, role, meaning);
    }
}
