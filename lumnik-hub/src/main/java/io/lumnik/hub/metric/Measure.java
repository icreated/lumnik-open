package io.lumnik.hub.metric;

import java.util.Set;

/** One declared measure; its name is the key in {@link MetricManifest#measures()}. */
public sealed interface Measure {

    /** {@code count: rows}. */
    record CountRows() implements Measure {}

    /** {@code count: <column>}: rows where the column is not null. A plain column name, as the parser requires. */
    record CountColumn(String column) implements Measure {
        public CountColumn {
            MetricManifestParser.column(column, "count");
        }
    }

    record CountDistinct(String column) implements Measure {
        public CountDistinct {
            MetricManifestParser.column(column, "count_distinct");
        }
    }

    /**
     * {@code sum|avg|min|max} over a row-level expression. A {@code min/max} over a bare column is an
     * {@code Aggregate} whose {@code expr} is a {@code Column}: the compiler decides number or date from the type.
     * {@code unit} is null where the manifest gave none (a {@code min/max} of a date column).
     */
    record Aggregate(String fn, MetricExpr expr, String unit) implements Measure {
        private static final Set<String> FUNCTIONS = Set.of("sum", "avg", "min", "max");

        public Aggregate {
            if (fn == null || !FUNCTIONS.contains(fn))
                throw new IllegalArgumentException("an aggregate's fn must be sum, avg, min or max");
            if (expr == null) throw new IllegalArgumentException("a " + fn + "'s expression is required");
        }
    }

    /** {@code formula}: computed between measures, once per group. */
    record Formula(MetricExpr expr, String unit) implements Measure {
        public Formula {
            if (expr == null) throw new IllegalArgumentException("a formula's expression is required");
        }
    }
}
