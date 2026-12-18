package io.lumnik.hub.metric;

import io.lumnik.hub.view.ViewFilter;

import java.util.List;
import java.util.Set;

/** One declared measure; its name is the key in {@link MetricManifest#measures()}. */
public sealed interface Measure {

    /** The unit the measure declares (#2483); null for a count, or a min/max of a date column. */
    default String unit() {
        return null;
    }

    /** A count or an aggregate over the group's rows: what a {@code where} of its own can narrow (#2299). */
    sealed interface Plain extends Measure {}

    /** {@code count: rows}. */
    record CountRows() implements Plain {}

    /** {@code count: <column>}: rows where the column is not null. A plain column name, as the parser requires. */
    record CountColumn(String column) implements Plain {
        public CountColumn {
            MetricManifestParser.column(column, "count");
        }
    }

    record CountDistinct(String column) implements Plain {
        public CountDistinct {
            MetricManifestParser.column(column, "count_distinct");
        }
    }

    /**
     * {@code sum|avg|min|max} over a row-level expression. A {@code min/max} over a bare column is an
     * {@code Aggregate} whose {@code expr} is a {@code Column}: the compiler decides number or date from the type.
     * {@code unit} is null where the manifest gave none (a {@code min/max} of a date column).
     */
    record Aggregate(String fn, MetricExpr expr, String unit) implements Plain {
        private static final Set<String> FUNCTIONS = Set.of("sum", "avg", "min", "max");

        public Aggregate {
            if (fn == null || !FUNCTIONS.contains(fn))
                throw new IllegalArgumentException("an aggregate's fn must be sum, avg, min or max");
            if (expr == null) throw new IllegalArgumentException("a " + fn + "'s expression is required");
        }
    }

    /**
     * A measure with its own {@code where} (#2299): {@code measure} is taken over the rows that pass the metric's
     * {@code where}, then these filters. A {@link Plain} measure: never a formula, computed between measures, and never
     * filtered twice.
     */
    record Filtered(Plain measure, List<ViewFilter> where) implements Measure {

        /** The unit of the measure it narrows. */
        @Override
        public String unit() {
            return measure.unit();
        }

        public Filtered {
            if (measure == null) throw new IllegalArgumentException("a filtered measure's measure is required");
            if (where == null || where.isEmpty())
                throw new IllegalArgumentException("a measure's where takes at least one filter");
            where = List.copyOf(where);
        }
    }

    /** {@code formula}: computed between measures, once per group. */
    record Formula(MetricExpr expr, String unit) implements Measure {
        public Formula {
            if (expr == null) throw new IllegalArgumentException("a formula's expression is required");
        }
    }
}
