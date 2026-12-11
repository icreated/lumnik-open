package io.lumnik.hub.metric;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.SequencedMap;

/**
 * {@code spec.periods} (#2304): entries that read measures of the metric over two windows that follow the calendar, the
 * current one and the one before, and publish both on each group's own row, with formulas over them. The windows are
 * never a key of the result. Whether the measures, the {@code on} column and the metric's {@code materialize} allow it
 * is the validator's to check.
 */
public record Periods(SequencedMap<String, Entry> entries) {

    /** No {@code spec.periods}. */
    public static final Periods NONE = new Periods(new LinkedHashMap<>());

    /** How the two windows are cut: whole periods, or the current one to the same day of the one before. */
    public enum Compare {
        COMPLETE, TO_DATE;

        /** Its name in a manifest and a citation: lower case. */
        public String stored() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** The mode a manifest or a citation names; null for null or a name this hub does not know. */
        public static Compare ofStored(String name) {
            if (name == null) return null;
            for (Compare c : values()) if (c.stored().equals(name)) return c;
            return null;
        }
    }

    /**
     * A formula of an entry: text in the grammar of a metric's {@code formula} measure, the unit it is declared in, and
     * its tree, read once by the entry that holds it ({@link Entry}), which refuses a text that does not parse at its
     * path. Its operands are entry-relative: {@code <measure>_current}, {@code <measure>_previous} and the entry's
     * earlier formulas; the validator resolves them.
     */
    public record Formula(String formula, String unit, MetricExpr expr) {

        /** A formula as written: no tree yet, its entry reads it. */
        public Formula(String formula, String unit) {
            this(formula, unit, null);
        }

        /** The names it reads, in order of appearance, each once. */
        public List<String> operands() {
            return MetricValidator.measureRefs(expr);
        }
    }

    /**
     * One entry: its {@code name} (the prefix of its columns), the {@code on} column of the entity the windows are cut
     * in, the {@code period} (week, month, quarter or year), how it is compared, the {@code span} (complete periods
     * per window; 1 with {@code to_date}), the {@code measures} it reads and its {@code formulas}, in declared order.
     */
    public record Entry(String name, String on, String period, Compare compare, int span, List<String> measures,
                        SequencedMap<String, Formula> formulas) {

        public Entry {
            MetricManifestParser.periodsName(name, MetricManifestParser.SPEC_PERIODS, "an entry");
            String path = MetricManifestParser.SPEC_PERIODS + "." + name;
            MetricManifestParser.column(on, path + ".on");
            MetricManifestParser.periodsPeriod(period, path + ".period");
            if (compare == null) throw new IllegalArgumentException(path + ".compare is required");
            MetricManifestParser.horizon(span, path + ".span");
            if (compare == Compare.TO_DATE && span != 1) throw new IllegalArgumentException(
                MetricManifestParser.periodsSpanWithToDate(path));
            measures = measures == null ? List.of() : List.copyOf(measures);
            if (measures.isEmpty())
                throw new IllegalArgumentException(path + ".measures takes at least one measure");
            for (int i = 0; i < measures.size(); i++)
                MetricManifestParser.measureRef(measures.get(i), path + ".measures[" + i + "]");
            MetricManifestParser.distinct(measures, path + ".measures");
            LinkedHashMap<String, Formula> declared =
                formulas == null ? new LinkedHashMap<>() : new LinkedHashMap<>(formulas);
            MetricManifestParser.periodsFormulaCount(path, declared.size());
            // each formula read here, once, at its path: the entry holds it with its tree
            declared.replaceAll((formula, f) -> {
                MetricManifestParser.periodsName(formula, path + ".formulas", "a formula");
                String at = path + ".formulas." + formula;
                if (f == null) throw new IllegalArgumentException(at + " is required");
                MetricManifestParser.identifier(f.formula(), at + ".formula");
                MetricManifestParser.requireUnit(f.unit(), at);
                try {
                    return new Formula(f.formula(), f.unit(), MetricExprParser.parse(f.formula(), true));
                } catch (IllegalArgumentException refused) {
                    throw new IllegalArgumentException(at + ".formula: " + refused.getMessage(), refused);
                }
            });
            formulas = Collections.unmodifiableSequencedMap(declared);
        }
    }

    public Periods {
        LinkedHashMap<String, Entry> declared = entries == null ? new LinkedHashMap<>() : new LinkedHashMap<>(entries);
        MetricManifestParser.periodsCount(declared.size());
        declared.forEach((name, e) -> {
            if (e == null || !e.name().equals(name))
                throw new IllegalArgumentException(MetricManifestParser.SPEC_PERIODS + "." + name + " is required");
        });
        entries = Collections.unmodifiableSequencedMap(declared);
    }

    /** Whether the metric declares any {@code periods} entry. */
    public boolean declared() {
        return !entries.isEmpty();
    }
}
