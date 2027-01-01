package io.lumnik.extraction.spi.ask;

import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Persisted, per-scope schema enriched with business labels: the level-1 registry card
 * (table/column names + inferred types), plus optional level-2 grounding (description,
 * example value, allowed-values domain) that reduces hallucination in generated SQL.
 */
public record SchemaCard(String scope, List<Table> tables) {

    public SchemaCard {
        tables = requireList(tables, "tables");
    }

    /**
     * A column the SQL-generation model may use. Beyond the structural {@code label}, optional
     * grounding reduces hallucination: a {@code description} (business meaning), an {@code example}
     * value, and the {@code allowedValues} domain (the DomainGuard refuses a filter on a value not
     * in this set). The grounding fields are nullable for backward compatibility (old cards / connector
     * tables carry none); the 3-arg constructor preserves all existing call sites. {@code unit} (#2509): the unit of
     * its values as its Entity declares it, {@code {column}} when each row says its own in that column; null when it
     * declares none, and on a card stored before the field existed, which Jackson reads with the field absent.
     */
    public record Column(String name, String pgType, String label,
                         String description, String example, List<String> allowedValues, String unit) {
        public Column {
            requireName(name, "column name");
        }

        public Column(String name, String pgType, String label,
                      String description, String example, List<String> allowedValues) {
            this(name, pgType, label, description, example, allowedValues, null);
        }

        public Column(String name, String pgType, String label) {
            this(name, pgType, label, null, null, null);
        }
    }

    /**
     * The table's declared points (#1974): two numeric columns read as one WGS84 point. Empty on every table that
     * declares none — and on a card stored before points existed, which Jackson reads with the field absent.
     *
     * <p>{@code oneRow} (#2150): a declared metric with no groups, one row already aggregated, which a count would
     * answer 1 of. False on every other table, on a metric whose groups are unknown, and on a card stored before the
     * field existed, which Jackson reads with the field absent. {@code measures}: a declared metric's measure columns,
     * the ones an answer cites it for; empty on every other table. {@code distributions} (#2161): the class
     * distributions a declared metric carries on every row; empty on every other table, and on a card stored before
     * the field existed. {@code across} (#2187): a declared metric's across columns, each a position or a
     * distribution, and its over_time columns (#2248: each group's statistics over a series of periods, and that
     * series' proofs), which an answer cites when it reads one as it is, never for a value computed under a name of its
     * own; empty on every other table, and on a card stored before the field existed. {@code joined} (#2288): an
     * Entity's columns joined from a metric, each its group's figure, never the row's own; empty on every other table,
     * and on a card stored before the field existed. {@code composed} (#2300): an Entity's formulas, each computed on each
     * row from the columns it names, never added nor averaged over rows; empty on every other table, and on a card stored
     * before the field existed. {@code durations} (#2399): an Entity's durations, each a column of the row the chat reads
     * as any number, never counted again from its two dates; empty on every other table. {@code key} (#2882): the columns
     * whose values name one row — an Entity's match key, a metric's groups; empty on every other table, on an Entity or a
     * metric without them, and on a card stored before the field existed.
     */
    public record Table(String name, String label, List<Column> columns, String description, List<Point> points,
                        boolean oneRow, List<String> measures, List<Distribution> distributions, List<String> across,
                        List<Joined> joined, List<Composed> composed, List<Duration> durations, List<String> key) {
        public Table {
            requireName(name, "table name");
            columns = requireList(columns, "columns");
            points = points == null ? List.of() : List.copyOf(points);
            measures = measures == null ? List.of() : List.copyOf(measures);
            distributions = distributions == null ? List.of() : List.copyOf(distributions);
            across = across == null ? List.of() : List.copyOf(across);
            joined = joined == null ? List.of() : List.copyOf(joined);
            composed = composed == null ? List.of() : List.copyOf(composed);
            durations = durations == null ? List.of() : List.copyOf(durations);
            key = key == null ? List.of() : List.copyOf(key);
        }

        public Table(String name, String label, List<Column> columns, String description, List<Point> points,
                     boolean oneRow, List<String> measures, List<Distribution> distributions, List<String> across,
                     List<Joined> joined, List<Composed> composed, List<Duration> durations) {
            this(name, label, columns, description, points, oneRow, measures, distributions, across, joined, composed,
                durations, List.of());
        }

        public Table(String name, String label, List<Column> columns, String description, List<Point> points,
                     boolean oneRow, List<String> measures, List<Distribution> distributions, List<String> across,
                     List<Joined> joined, List<Composed> composed) {
            this(name, label, columns, description, points, oneRow, measures, distributions, across, joined, composed,
                List.of());
        }

        public Table(String name, String label, List<Column> columns, String description, List<Point> points,
                     boolean oneRow, List<String> measures, List<Distribution> distributions, List<String> across,
                     List<Joined> joined) {
            this(name, label, columns, description, points, oneRow, measures, distributions, across, joined, List.of());
        }

        public Table(String name, String label, List<Column> columns, String description, List<Point> points,
                     boolean oneRow, List<String> measures, List<Distribution> distributions, List<String> across) {
            this(name, label, columns, description, points, oneRow, measures, distributions, across, List.of());
        }

        public Table(String name, String label, List<Column> columns, String description, List<Point> points,
                     boolean oneRow, List<String> measures, List<Distribution> distributions) {
            this(name, label, columns, description, points, oneRow, measures, distributions, List.of());
        }

        public Table(String name, String label, List<Column> columns, String description, List<Point> points,
                     boolean oneRow, List<String> measures) {
            this(name, label, columns, description, points, oneRow, measures, List.of());
        }

        public Table(String name, String label, List<Column> columns, String description, List<Point> points) {
            this(name, label, columns, description, points, false, List.of());
        }

        public Table(String name, String label, List<Column> columns, String description) {
            this(name, label, columns, description, List.of());
        }

        public Table(String name, String label, List<Column> columns) {
            this(name, label, columns, null);
        }
    }

    /**
     * A class distribution a declared metric carries on every row (#2161): its label column, the partition it is read
     * within, and the columns that read it (the label, then the class's count, count share and value share).
     */
    public record Distribution(String label, List<String> within, List<String> columns) {
        public Distribution {
            within = within == null ? List.of() : List.copyOf(within);
            columns = columns == null ? List.of() : List.copyOf(columns);
        }

        /** The columns its reading names: the partition first, then its own. */
        public List<String> readColumns() {
            return Stream.concat(within.stream(), columns.stream()).toList();
        }
    }

    /**
     * An Entity's column joined from a metric (#2288): the column, the metric, its title, the metric's {@code by} keys
     * the join meets, the Entity's columns that meet them ({@code on}, in the same order), and the measure's words as a
     * metric's card entry writes them (its expression, then its unit) — what a guard reads, as it reads a metric's
     * measure. {@code rowPerGroup}: each row of the Entity is a group of the metric (the join meets its whole match
     * key), so the column is the row's own figure, and adding it over those rows counts each group once.
     */
    public record Joined(String column, String metric, String title, List<String> keys, List<String> on, String words,
                         boolean rowPerGroup) {
        public Joined {
            keys = keys == null ? List.of() : List.copyOf(keys);
            on = on == null ? List.of() : List.copyOf(on);
        }
    }

    /**
     * An Entity's formula (#2300): the column, its words — the formula as written, its unit right after it, then each
     * column it reads unfolded down to the metrics — and the metrics its operands read, transitively ({@code metrics}),
     * whose results it is composed from. Computed on each row from the columns it names, which may be the row's group's
     * figures; never added nor averaged over rows: a sum of rates is no rate.
     *
     * <p>{@code formula} is the expression as the manifest wrote it (#2315), for the guards that read it as data; null
     * for a metric's own periods, and for a card stored before it.
     */
    public record Composed(String column, String words, List<String> metrics, String formula) {
        public Composed {
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
        }
    }

    /**
     * An Entity's duration (#2399): its column, and the two dates of the row it counts the days between, {@code from}
     * then {@code to}, in the Entity's zone.
     */
    public record Duration(String column, String from, String to) {}

    /** A point an Entity declares (#1974): its name, then its latitude and longitude columns, in that order. */
    public record Point(String name, String lat, String lon) {}

    /**
     * The one field of a card that every reader dereferences: {@code LeakGuard} and
     * {@code UndocumentedColumnGuard} fold it to lower case, five apply-time resolvers compare it, and
     * the renderer quotes it. A null or blank name is not a degraded card but an unusable one, and it
     * used to TRAVEL — the render appended the literal {@code null} and the crash landed in a guard,
     * one model call later, as an anonymous 500. Refusing it here is the shape that prevents the whole
     * class, instead of a null check per reader.
     *
     * <p>No builder can produce one ({@code connector.dynamic_table.table_name} is NOT NULL, and JSON
     * object keys cannot be null), so what this actually closes is the unvalidated path: a corrupt or
     * hand-edited {@code connector.schema_card} row, which Jackson hands to this very constructor.
     */
    private static void requireName(String name, String what) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException(
                what + " must not be null or blank — a schema card whose name cannot name anything is "
                    + "unusable, and every reader of the card dereferences it");
        }
    }

    /** A list every reader of the card walks: a card stored without it, or with a null in it, is refused when it is read (#2670). */
    private static <T> List<T> requireList(List<T> list, String what) {
        if (list == null || list.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(what + " must be a list with no null in it");
        }
        return List.copyOf(list);   // the check holds for every reader, as it does for the card's other lists
    }

    public List<String> tableNames() {
        return tables.stream().map(Table::name).toList();
    }

    /**
     * Render for the SQL-generation prompt: each column shows its meaning, examples, and allowed
     * values — the card as the model sees it.
     *
     * <p>Rendering only, one method per nesting level so each reads at its own scale. (S3776: six
     * repetitions of "present and not blank" carried most of the count.)
     */
    public String toPrompt() {
        StringBuilder sb = new StringBuilder();
        for (Table t : tables) appendTable(sb, t);
        return sb.toString();
    }

    private static void appendTable(StringBuilder sb, Table t) {
        sb.append("TABLE ").append(quotedTable(t.name()));
        if (present(t.label())) sb.append("  -- ").append(t.label());
        if (present(t.description())) sb.append(" (").append(t.description()).append(')');
        sb.append('\n');
        for (Column c : t.columns()) appendColumn(sb, c);
        for (Point p : t.points()) appendPoint(sb, p);
        sb.append('\n');
    }

    /** Only on a table with a point: a rule in the prompt is read by every question, this line by the ones about it. */
    private static void appendPoint(StringBuilder sb, Point p) {
        sb.append("  -- point ").append(quoted(p.name())).append(" = (").append(quoted(p.lat())).append(", ")
            .append(quoted(p.lon())).append("), WGS84 degrees. Metres between two points, latitude first: ")
            .append("connector.distance_m(lat1, lon1, lat2, lon2)\n");
    }

    private static void appendColumn(StringBuilder sb, Column c) {
        sb.append("  ").append(quoted(c.name())).append(' ').append(c.pgType());
        String meaning = present(c.description()) ? c.description() : c.label();
        if (present(meaning)) sb.append("  -- ").append(meaning);
        // one unit after the meaning, once: a measure's, a formula's or a joined column's meaning already says it
        // (#2509); a unit read per row is no unit of the column, said in the brackets
        String unit = present(c.unit()) && !PER_ROW.matcher(c.unit()).matches() ? "(" + c.unit() + ")" : null;
        if (unit != null && !(present(meaning) && meaning.contains(unit))) sb.append(present(meaning) ? " " : "  -- ").append(unit);
        String grounding = grounding(c);
        if (!grounding.isEmpty()) sb.append(" [").append(grounding).append(']');
        sb.append('\n');
    }

    /** A unit read per row, {@code {column}}, as {@code UnitCatalogue.PER_ROW} reads it (this module cannot see it). */
    private static final Pattern PER_ROW = Pattern.compile("\\{([^{}\\s]+)}");

    /** The bracketed hints: an example, the declared value domain, the column a unit is read from on each row (#2509). */
    private static String grounding(Column c) {
        StringBuilder extra = new StringBuilder();
        if (present(c.example())) extra.append("e.g. ").append(c.example());
        if (c.allowedValues() != null && !c.allowedValues().isEmpty()) {
            if (extra.length() > 0) extra.append("; ");
            extra.append("allowed: ").append(String.join(", ", c.allowedValues()));
        }
        Matcher perRow = present(c.unit()) ? PER_ROW.matcher(c.unit()) : null;
        if (perRow != null && perRow.matches()) {
            if (extra.length() > 0) extra.append("; ");
            extra.append("unit read from ").append(quoted(perRow.group(1))).append(" on each row");
        }
        return extra.toString();
    }

    /**
     * A table reference as the model must copy it: {@code schema.table} with both parts quoted, a bare
     * name quoted whole — splitting on the FIRST dot, the boundary {@code SqlIdentifiers.quoteTable}
     * already draws for real SQL.
     *
     * <p>The manifest door was supposed to make this unnecessary, and does not: its predicate is
     * {@code [A-Za-z_][A-Za-z0-9_]*}, which accepts {@code Orders}, and nothing lowercases a manifest
     * name — so the writer creates {@code connector.t_Orders} and the registry reads it straight back
     * into a card. Measured under the empty {@code search_path} the ask path uses: bare, the model's
     * copy answers {@code relation "connector.t_orders" does not exist}; quoted, it returns rows.
     */
    private static String quotedTable(String name) {
        int dot = name.indexOf('.');
        return dot < 0 ? quoted(name)
            : quoted(name.substring(0, dot)) + "." + quoted(name.substring(dot + 1));
    }

    /**
     * The column name as the model must copy it: double-quoted, embedded quotes doubled.
     *
     * <p>A column name is whatever the source called its field: nothing validates it — unlike the table,
     * which at least passes a door predicate (an insufficient one, see {@link #quotedTable}) — and the
     * kafka reader has no mapping block to rename one. Rendered bare, three real names
     * from the kafka bench were unaskable: {@code c_bpartner.id} (the dot is the qualifier separator,
     * so the model's copy named a table that does not exist), {@code Partner Name} (the rendered line
     * {@code Partner Name text} cannot even be parsed by its reader, and the model INVENTED
     * {@code Partner_Name} against the prompt's own rule), and {@code MONTANT_€} (bare, it case-folds).
     * Quoted, all three answer.
     *
     * <p>Unconditional, because a predicate here would be a second thing to keep true: on plain names
     * the quoted card produced byte-identical SQL (measured, qwen2.5-coder:7b at temperature 0) since the
     * model drops quotes it does not need. So there is no allowlist, no keyword table — a column named
     * {@code order} is carried by the same line.
     *
     * <p>Render-time only. The stored {@link Column#name()} is what {@code UndocumentedColumnGuard}
     * compares a filtered column against and what {@code LeakGuard} folds into its declared set;
     * quoting at build time would poison both, and every persisted card with them. (The executable twin
     * for real SQL is {@code SqlIdentifiers.quoteIdent} in the hub — a module the SPI cannot see. This
     * is prompt text, not a statement, so it is not that class's injection surface.)
     */
    private static String quoted(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    private static boolean present(String s) {
        return s != null && !s.isBlank();
    }
}
