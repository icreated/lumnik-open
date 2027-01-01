package io.lumnik.hub.ask;

import static io.lumnik.hub.ask.SqlFilters.isAny;
import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isOp;
import static io.lumnik.hub.ask.SqlFilters.isPunct;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * #2882: a {@code sum} or an {@code avg} of one table's column over rows a join multiplied. The credit limits of the
 * customers who have orders, added over customers joined to orders, count a customer once per order. Refused before it
 * runs, unless each added row is shown to meet one row at most of every other table.
 *
 * <p><b>What shows it</b>: the keys the card holds ({@link SchemaCard.Table#key}: an Entity's match key, a metric's groups)
 * and the equalities of one {@code SELECT}. A table names another when its columns give the other's whole key: an order names
 * its customer. The added row is there once when it names every other table. A payment does not name an order by their
 * customer: an order counts once per payment.
 *
 * <p><b>A subquery</b> is read the same way: its rows are told apart by the columns of its {@code DISTINCT}, its
 * {@code GROUP BY} or its {@code UNION}, all of them together, else by the keys of the tables it reads. {@code SELECT
 * DISTINCT client, statut} holds a customer once per status.
 *
 * <p><b>What is not told shows nothing</b>: a column that is unique and declared nowhere, a connector's own table, whose key
 * is on no card, a function, a type this class does not read. Such a total is refused too. A count is not read: the rows of
 * the join are what a count may well be asked for.
 */
final class MultipliedSumGuard {

    /** The table of a column that no table read has. */
    private static final Relation NOWHERE = new Relation("", null, null);
    /** What ends a {@code SELECT} at its own depth. */
    static final Set<String> SET_OPERATION = Set.of("union", "intersect", "except");
    /** {@code = ANY (…)}: several values. */
    private static final Set<String> SEVERAL = Set.of("any", "some", "all");
    /** What follows a comparison and turns it: {@code a = 'x' IS NOT TRUE}. */
    private static final Set<String> TESTS = Set.of("is", "not", "in", "like", "ilike", "between", "isnull", "notnull");
    /** A {@code GROUP BY} that gives totals beside its groups. */
    private static final Set<String> TOTALS = Set.of("rollup", "cube", "grouping");
    /** The functions that give a row several rows; MultipliedSumAskIT asks PostgreSQL for them. */
    static final Pattern ROWS = Pattern.compile("unnest|generate_\\w+|regexp_matches|\\w+_to_table|jsonb?_\\w*(?:each|elements|keys|set|query)(?:_text|_tz)?|ts_stat|txid_snapshot_xip");
    /** Those of them that give one column, named as the function is. */
    private static final Pattern ONE_COLUMN = Pattern.compile("unnest|generate_\\w+|regexp_matches|\\w+_to_table|jsonb?_object_keys|jsonb_path_query(?:_tz)?");
    /** Functions of one row beside those {@link Held} tells the type of. */
    private static final Pattern ONE_ROW = Pattern.compile("to_jsonb?|jsonb?_(?:array_length|build_array|build_object|extract_path|extract_path_text|typeof)|string_to_array"
        + "|regexp_(?:match|split_to_array|count|instr|like)|array_(?:position|to_string|append|prepend|cat|remove)");
    /** Those whose values are all different. */
    private static final Pattern EACH_ONCE = Pattern.compile("generate_\\w+|jsonb_object_keys");
    /**
     * The functions PostgreSQL computes again for each row, its {@code VOLATILE} ones; MultipliedSumAskIT asks it for them. One of
     * another schema is taken for one.
     */
    static final Pattern VOLATILE = Pattern.compile("random\\w*|clock_timestamp|timeofday|gen_\\w+|uuid\\w*|nextval|currval|lastval|setval|setseed|set_config"
        + "|array_sample|array_shuffle|cursor_to_\\w+|query_to_\\w+|current_query|currtid2|txid_\\w+|ts_stat|ts_rewrite|pg_\\w+|lo_\\w+|loread|lowrite|brin_\\w+|gin_\\w+|binary_upgrade_\\w+|amvalidate|.*\\..*");
    private static final Pattern STEP = Pattern.compile("\\s*(\\d{1,4})\\s*(day|week|month|year)s?\\s*", Pattern.CASE_INSENSITIVE);
    private static final Set<String> MATERIALIZED = Set.of("not", "materialized");
    private static final Set<String> AGGREGATE = Set.of("max", "min", "sum", "avg", "count", "bool_or", "bool_and", "every",
        "string_agg", "array_agg", "json_agg", "jsonb_agg", "any_value", "mode", "percentile_cont", "percentile_disc",
        "stddev", "stddev_pop", "stddev_samp", "variance", "var_pop", "var_samp");
    private static final Set<String> OUTER = Set.of("left", "right", "full");
    private static final Set<String> JOIN_WORD = Set.of("join", "inner", "left", "right", "full", "outer", "cross");
    /** Words of an expression that name no column. */
    private static final Set<String> NO_COLUMN = Set.of("end", "null", "true", "false", "interval", "date", "timestamp");
    private static final Map<String, String> FORMATS = Map.of("YYYY-MM-DD", "day", "YYYY-MM", "month", "YYYY", "year");
    /** {@code double precision}, {@code character varying}, {@code timestamp with time zone}: a type of several words, no alias. */
    private static final Set<String> TYPE_ENDS = Set.of("precision", "varying", "zone");
    private static final Set<String> TYPE_STARTS = Set.of("double", "character", "time");
    private static final Set<String> VALUE_WORDS = Set.of("at", "time", "zone", "local", "without", "precision", "varying", "end", "array", "collate", "for", "placing", "interval", "both", "leading", "trailing");
    private static final Set<String> ORDER_WORDS = Set.of("order", "asc", "desc", "nulls", "first", "last", "fetch", "rows", "row", "only");
    /** The functions that give one of their figures, or near it. */
    private static final Set<String> SPLIT = Set.of("coalesce", "nullif", "greatest", "least", "round", "trunc", "ceil", "ceiling", "floor");
    private static final Set<String> CALL_ENDS = Set.of("filter", "over", "within");
    private static final Set<String> LOGIC = Set.of("and", "or", "exists");
    private static final Set<String> COMPARISONS = Set.of("=", "<", ">", "<=", ">=", "<>", "!=");
    /** The operators of other characters that give a true or a false; one that is nowhere here is not told. */
    private static final Set<String> MATCHES = Set.of("~", "!~", "~*", "!~*", "@>", "<@", "&&");
    private static final Set<String> SIGNS = Set.of("+", "-", "*", "/", "%");
    /** As many columns as a subquery is read for: {@code SELECT *} over names that read one another doubles them each time. */
    private static final int MOST_OUTPUTS = 1000;
    /** As many figures of one column as are followed, each counted again in its own way. */
    private static final int MOST_FIGURES = 50;

    private MultipliedSumGuard() {}

    /** {@code column}, of the table {@code one}, added over rows that repeat it once per row of {@code many}; {@code chosen}: it chooses the figure added. */
    record Refusal(String column, String one, String many, boolean chosen) {
        Refusal(String column, String one, String many) {
            this(column, one, many, false);
        }

        Refusal choosing() {
            return new Refusal(column, one, many, true);
        }

        String message(String lang) {
            return AskSentences.multipliedSum(lang, column, one, many, chosen);
        }
    }

    /**
     * The {@code columns} of one figure; {@code chosen}: they only choose it, {@code CASE WHEN o.statut = 'LIVREE' THEN 100 ELSE
     * 50 END}, which is a figure of the order all the same. It is added on rows that have one value in each of {@code given}, and none of
     * {@code absent}: {@code CASE WHEN rn = 1}, {@code CASE WHEN p.id IS NULL} after a {@code LEFT JOIN}.
     */
    private record Term(Set<Column> columns, boolean chosen, Set<Column> given, Set<Relation> absent) {
        /** A figure of no row: {@code 100}. */
        static final Term CONSTANT = new Term(Set.of(), true);
        /** {@code 0}: added any number of times it changes no sum, and every average. A {@code NULL} is no term at all. */
        static final Term ZERO = new Term(Set.of(), false);

        Term(Set<Column> columns, boolean chosen) {
            this(columns, chosen, Set.of(), Set.of());
        }

        static Term of(Column column) {
            return new Term(Set.of(column), false);
        }

        /** The two multiplied: what chooses says nothing more beside a figure of a row. */
        Term times(Term other) {
            if (equals(ZERO) || other.equals(ZERO)) return ZERO;
            Set<Column> both = chosen == other.chosen ? both(columns, other.columns) : chosen ? other.columns : columns;
            return new Term(both, chosen && other.chosen, both(given, other.given), both(absent, other.absent));
        }

        /** The same, when nothing says on which rows it is added. */
        Term anywhere() {
            return new Term(columns, chosen);
        }

        /** Added on the rows of {@code choice} only. */
        Term on(Term choice) {
            return new Term(columns, chosen, both(given, choice.given), both(absent, choice.absent));
        }

        Term as(boolean choosing) {
            return choosing == chosen || columns.isEmpty() ? this : new Term(columns, choosing, given, absent);
        }

        private static <T> Set<T> both(Set<T> one, Set<T> other) {
            if (other.isEmpty() || one.equals(other)) return one;
            Set<T> both = new LinkedHashSet<>(one);
            both.addAll(other);
            return both;
        }
    }

    /**
     * A relation of one {@code FROM}: a table of the card, or a subquery that was read; neither, it may hold anything. Equal
     * to itself only: what it reads is never compared. {@code merged}: the columns a {@code USING} says it has, told of or not;
     * {@code rowOf}: the tables a function or a {@code LATERAL} without
     * a table computes its rows from, each of one row of theirs; {@code tells}: the columns of the tables before it a {@code LATERAL} asks its rows to equal.
     */
    private record Relation(String qualifier, SchemaCard.Table table, Subquery subquery, Set<String> merged, Set<Relation> rowOf, Set<Column> tells) {
        Relation(String qualifier, SchemaCard.Table table, Subquery subquery) {
            this(qualifier, table, subquery, new HashSet<>(), new LinkedHashSet<>(), new HashSet<>());
        }

        @Override public boolean equals(Object other) {
            return this == other;
        }

        @Override public int hashCode() {
            return System.identityHashCode(this);
        }

        String label() {
            return table != null ? table.label() : qualifier;
        }

        /** Whether it gives one value to the whole query. */
        boolean isOneValue() {
            return subquery != null && tells.isEmpty() && rowOf.isEmpty() && (subquery.oneRow() || subquery.isOneRowOf(Set.of()));
        }

        /** Whether several of its rows can hold one value: so for a metric whose groups are not told. */
        boolean mayRepeat() {
            return table == null ? subquery == null || !subquery.oneRow() && !subquery.isOneRowOf(Set.of()) : !table.oneRow();
        }

        boolean has(String column) {
            if (merged.contains(column)) return true;
            return table != null ? table.columns().stream().anyMatch(c -> c.name().equals(column))
                : subquery != null && subquery.outputs().stream().anyMatch(o -> o.name().equals(column));
        }

        /** Whether at most one of its rows holds one value in each of {@code columns}. */
        boolean isOneRowOf(Set<String> columns) {
            return table != null ? !table.key().isEmpty() && columns.containsAll(table.key())
                : subquery != null && !subquery.oneRow() && subquery.isOneRowOf(columns);
        }
    }

    /**
     * A value a subquery gives or groups by. {@code column}: the one it is, null for an expression; {@code from}: all those
     * it is computed from, none for a constant, null when they were not all read; {@code text}: as written, its tables' names
     * aside; {@code held}: what it holds; {@code terms}: the figures it adds, {@link #terms}, none for a total of several rows.
     */
    private record Output(String name, Column column, List<Column> from, String text, Held held, List<Term> terms) {

        /** What a {@code *} gives beside the columns the card tells of: no name, no place, and maybe what tells two rows apart. */
        static final Output UNTOLD = new Output("*", null);

        Output(String name, Column column, List<Column> from, String text, Held held) {
            this(name, column, from, text, held, List.of(Term.CONSTANT));
        }

        Output(String name, String text) {
            this(name, null, null, text == null ? "" : text, Held.UNTOLD);
        }

        boolean isUntold() {
            return name.equals(UNTOLD.name);
        }

        /** Whether a function gives it, several for one row: {@code unnest(quantites)}. */
        boolean isListed() {
            return Stream.of(text.split(" ")).anyMatch(word -> ROWS.matcher(word).matches());
        }

        /** Whether it is an average, or its distance: the one figure a row is measured against. */
        boolean isAverage() {
            return List.of(text.split(" ")).contains("avg");
        }

        Output as(String other) {
            return new Output(other, column, from, text, held, terms);
        }
    }

    /**
     * What a subquery gives, and what tells two of its rows apart: each list of {@code apart} does, and, with
     * {@code ownRows}, so do the rows of the tables of its {@code level}. {@code parts}: those of a {@code UNION}, null for one not read;
     * {@code listed}: its rows are those of its tables, each given several times by a function of the {@code SELECT} list. {@code answered}: what {@link #isOneRowOf} said,
     * since names of a {@code WITH} share what they read.
     */
    private record Subquery(Level level, List<Output> outputs, List<List<Output>> apart, boolean ownRows, boolean oneRow,
                            List<Subquery> parts, boolean listed, Map<Set<String>, Boolean> answered, Map<List<Object>, List<Again>> figures) {

        Subquery(Level level, List<Output> outputs, List<List<Output>> apart, boolean ownRows, boolean oneRow) {
            this(level, outputs, apart, ownRows, oneRow, List.of(), false);
        }

        Subquery(Level level, List<Output> outputs, List<List<Output>> apart, boolean ownRows, boolean oneRow, List<Subquery> parts, boolean listed) {
            this(level, outputs, apart, ownRows, oneRow, parts, listed, new HashMap<>(), new HashMap<>());
        }

        boolean isOneRowOf(Set<String> columns) {
            Boolean said = answered.get(columns);
            if (said == null) answered.put(columns, said = isOneRow(columns));
            return said;
        }

        private boolean isOneRow(Set<String> columns) {
            Set<Column> known = new HashSet<>(level.given());
            outputs.stream().filter(o -> o.column() != null && columns.contains(o.name())).map(Output::column).forEach(known::add);
            Set<Relation> named = named(Set.of(), level, known);
            return ownRows && level.relations().stream().allMatch(r -> named.contains(r) || !r.mayRepeat() || level.isAbsent(r))
                || apart.stream().anyMatch(all -> areTold(all, columns, known, named));
        }

        private static boolean areTold(List<Output> all, Set<String> columns, Set<Column> known, Set<Relation> named) {
            return all.stream().allMatch(o -> columns.contains(o.name())
                || o.from() != null && o.from().stream().allMatch(c -> known.contains(c) || named.contains(c.relation())));
        }

        /** Whether it gives one row at most for what {@code known} and {@code named} tell, one value in each of {@code columns}; {@code once}: its rows all differ. */
        boolean isOnce(Set<String> columns, boolean once, Set<Column> known, Set<Relation> named) {
            return apart.stream().anyMatch(all -> areTold(all, columns, known, named)) || once && areTold(outputs, columns, known, named);
        }

        /**
         * Why what its columns {@code names} make together counts a figure several times: a join inside repeats the row it is of.
         * {@code columns}: those with one value, for the query around; {@code once}: its rows all differ, of a {@code UNION} that
         * keeps no double.
         */
        List<Again> again(List<String> names, boolean chosen, boolean average, Set<String> columns, boolean once) {
            if (oneRow) return List.of();
            List<Object> asked = List.of(names, chosen, average, columns, once);
            List<Again> said = figures.putIfAbsent(asked, List.of());
            if (said != null) return said;
            List<Integer> places = names.stream().map(name -> IntStream.range(0, outputs.size()).filter(i -> outputs.get(i).name().equals(name)).findFirst().orElse(-1)).toList();
            List<Again> again = List.of();
            if (parts.isEmpty()) {
                boolean read = !places.contains(-1);
                List<Term> terms = read ? product(places.stream().map(i -> chosen ? choosers(outputs.get(i).terms()) : places.size() > 1 ? together(outputs.get(i).terms()) : outputs.get(i).terms()).toList()) : List.of(Term.of(new Column(NOWHERE, names.getFirst())));
                again = MultipliedSumGuard.again(terms, level, new Asked(this, columns, once, read && places.stream().anyMatch(i -> outputs.get(i).isListed()), average, Term.CONSTANT));
            } else {
                boolean placed = !places.contains(-1) && parts.stream().allMatch(part -> part != null && part.outputs().size() == outputs.size() && part.outputs().stream().noneMatch(Output::isUntold));
                for (Subquery part : parts)   // a * may hide how many columns come before: then by name
                    if (again.isEmpty() && part != null) again = part.again(placed ? places.stream().map(i -> part.outputs().get(i).name()).toList() : names, chosen, average, Set.of(), once || !apart.isEmpty());
            }
            figures.put(asked, again);
            return again;
        }

        /** What makes a value read beside another, maybe by a function: {@code ABS(debit - credit)} is no 0 where one of them is. */
        private static List<Term> together(List<Term> terms) {
            List<Term> read = terms.stream().map(term -> term.equals(Term.ZERO) ? Term.CONSTANT : term).distinct().toList();
            return read.isEmpty() ? List.of(Term.CONSTANT) : read;
        }

        /** What makes a value that chooses, true or false: it says nothing of the rows one of the two is of. */
        private static List<Term> choosers(List<Term> terms) {
            List<Term> choosers = terms.stream().filter(term -> !term.columns().isEmpty()).map(term -> term.anywhere().as(true)).toList();
            return choosers.isEmpty() ? List.of(Term.CONSTANT) : choosers;
        }
    }

    /** A figure counted again, and the columns {@code told} by the row it is of, of the subquery that gives it. */
    private record Again(Refusal refusal, Set<String> told) {}

    /** What a figure is asked of: a {@code subquery}, as {@link Subquery#again} says; {@code listed}: a value its list gives. None for the query itself.
     * {@code average}: an {@code AVG}, which counts every value but a {@code NULL}; {@code rows}: those a {@code FILTER} keeps. */
    private record Asked(Subquery subquery, Set<String> columns, boolean once, boolean listed, boolean average, Term rows) {
        static Asked query(boolean average, Term rows) {
            return new Asked(null, Set.of(), false, false, average, rows);
        }

        boolean isOnce(Set<Column> known, Set<Relation> named) {
            return subquery != null && subquery.isOnce(columns, once, known, named);
        }

        boolean ownRows() {
            return subquery == null || subquery.ownRows() || listed && subquery.listed();
        }

        Set<String> told(Set<Column> known, Set<Relation> named) {
            return subquery == null ? Set.of() : subquery.outputs().stream().filter(o -> Subquery.areTold(List.of(o), columns, known, named)).map(Output::name).collect(Collectors.toSet());
        }

        Set<Column> given() {
            return subquery == null ? Set.of() : subquery.outputs().stream().filter(o -> o.column() != null && columns.contains(o.name())).map(Output::column).collect(Collectors.toSet());
        }
    }

    private record Column(Relation relation, String name) {

        /** What the column of a table it comes from holds, through casts that keep its values apart: what another cast is judged on. */
        Held origin() {
            return output().filter(o -> o.column() != null).map(o -> o.column().origin()).orElseGet(this::held);
        }

        /** The column of a subquery, or of a table, it is as it was read. */
        Column root() {
            return output().map(Output::column).map(Column::root).orElse(this);
        }

        private Optional<Output> output() {
            return relation.subquery() == null ? Optional.empty() : relation.subquery().outputs().stream().filter(o -> o.name().equals(name)).findFirst();
        }

        private boolean reads(Column other) {
            return name.equals(other.name) && relation.subquery() != null && relation.subquery() == other.relation.subquery();
        }

        /** What it holds, read where it is computed. */
        Held held() {
            if (relation.subquery() != null) return output().map(Output::held).orElse(Held.UNTOLD);
            if (relation.table() == null) return Held.UNTOLD;
            return relation.table().columns().stream().filter(c -> c.name().equals(name)).findFirst().map(c -> {
                String type = c.pgType() == null ? null : Held.type(c.pgType().replaceAll("\\(.*?\\)", ""));
                boolean period = Held.PERIODS.contains(name) && !Held.TIMESTAMPTZ.equals(type) && !relation.table().measures().isEmpty() && MetricSchemaBuilder.isPeriod(c);
                return new Held(type, period ? name : null);
            }).orElse(Held.UNTOLD);
        }
    }

    /** A column as a condition writes it; {@code kept}: cast or not, two of its values are still two. */
    private record Written(Column column, boolean kept) {

        /** Compared, as the {@code held} it is written as, with {@code other}, which is {@code same} when one column gives both: nothing is turned then. */
        Written against(Held held, Held other, boolean same) {
            return new Written(column, kept && (held.isExactAgainst(other.type()) || same && held.type() == null && other.type() == null));
        }

        /** What one column held twice, by two rows: {@code a.k = b.k}. */
        static boolean isSame(Optional<Written> left, Optional<Written> right) {
            return left.isPresent() && right.isPresent() && left.get().column().root().reads(right.get().column().root());
        }

        Written cast(Cast to) {
            return new Written(column, kept && !to.sized() && column.origin().isKeptBy(to.type()));
        }
    }

    /**
     * {@code to} has one value for one value of each of {@code from}: {@code a = b} says it both ways, {@code a = trim(b)} one.
     * Said by the {@code ON} of an outer join, it may hold only on the rows one of {@code sure} is on, empty for every row.
     * {@code matched}: those rows have the table of {@code to} as well; {@code orNone}: that table, or none of its side.
     */
    private record Equality(List<Column> from, Column to, Set<Relation> sure, boolean matched, boolean orNone) {}

    /** A join: the tables {@code before} it, the one {@code added}; {@code kind}: left, right or full, empty when no row may miss one. */
    private record Join(Set<Relation> before, Relation added, String kind) {
        static final Join INNER = new Join(Set.of(), null, "");

        static Join of(String kind, List<Relation> relations) {
            int last = relations.size() - 1;
            return kind.isEmpty() ? INNER : new Join(Set.copyOf(relations.subList(0, last)), relations.get(last), kind);
        }

        boolean full() {
            return kind.equals("full");
        }

        /** The sides a row may miss. */
        List<Set<Relation>> sides() {
            return kind.isEmpty() ? List.of() : Stream.of(Set.of(added), before).filter(side -> !side.isEmpty() && !optional(side.iterator().next()).isEmpty()).toList();
        }

        /** The side of the join {@code relation} is on when a row may miss that side, else none. */
        Set<Relation> optional(Relation relation) {
            boolean isAdded = relation.equals(added);
            return kind.isEmpty() || kind.equals(isAdded ? "right" : "left") ? Set.of() : isAdded ? Set.of(added) : before;
        }
    }

    /**
     * A side of an outer join: its tables are there, or not, by what {@code columns} of the other side hold; {@code equal}: the
     * {@code ON} asks that columns are equal, and nothing more.
     */
    private record Side(Set<Relation> relations, List<Column> columns, boolean equal) {}

    /**
     * What one {@code SELECT} says of its rows: the tables it reads, the columns made equal, those given one value, those
     * its {@code WHERE} wants empty. Of its outer joins: the tables {@code present} on every row, the columns {@code ifThere}
     * given one value when their table is there, those {@code met} by the other side, never empty then, and their {@code sides}.
     * {@code tied}: the columns of {@code outer} its rows equal. {@code outer}: the one a subquery
     * of one value is written in, null for none; {@code nested} reads such a subquery by its bracket.
     */
    private record Level(List<Relation> relations, List<Equality> equal, Set<Column> given, Set<Column> empty, Set<Relation> present,
                         Set<Column> ifThere, Set<Column> met, List<Side> sides, Set<Column> tied, Level outer, BiFunction<Integer, Level, Subquery> nested) {

        void depends(List<Column> from, Column to, Join join) {
            depends(from, to, join, false);
        }

        private void depends(List<Column> from, Column to, Join join, boolean plain) {
            if (join.kind().isEmpty()) {
                present.add(to.relation());
                equal.add(new Equality(from, to, Set.of(), false, false));
                return;
            }
            boolean toAdded = to.relation().equals(join.added());
            Relation source = from.stream().map(Column::relation).filter(r -> r.equals(join.added()) != toAdded).findFirst().orElse(null);
            if (source == null && (join.full() || join.optional(to.relation()).isEmpty())) return;   // the row stays when it is not so
            equal.add(new Equality(from, to, source == null ? Set.of() : join.optional(source), !join.full(), plain && join.full() && !toAdded));
        }

        void same(Written left, Written right, Join join) {
            names(left, right, join);
            names(right, left, join);
            for (Column c : List.of(left.column(), right.column())) if (!join.full() && !join.optional(c.relation()).isEmpty()) met.add(c);
        }

        private void names(Written from, Written to, Join join) {
            if (to.kept()) depends(List.of(from.column()), to.column(), join, true);
            else there(to.column(), join);
        }

        /** A condition on {@code column} that proves no single row still wants its table there. */
        void there(Column column, Join join) {
            if (join.kind().isEmpty()) present.add(column.relation());
        }

        boolean isSame(Column left, Column right) {
            return equal.stream().anyMatch(e -> e.to().equals(right) && e.from().equals(List.of(left)))
                && equal.stream().anyMatch(e -> e.to().equals(left) && e.from().equals(List.of(right)));
        }

        void given(Column column, Join join) {
            if (join.kind().isEmpty()) {
                given.add(column);
                present.add(column.relation());
            } else if (!join.full() && !join.optional(column.relation()).isEmpty()) {
                ifThere.add(column);
            }
        }

        /** Whether {@code relation} is there for one reason only: what is {@code told} says it, or a table of its side {@code present}. */
        boolean isTold(Relation relation, Set<Relation> present, Predicate<Column> told) {
            return sides.stream().filter(side -> side.relations().contains(relation))
                .allMatch(side -> side.relations().stream().anyMatch(present::contains) || side.columns().stream().allMatch(told));
        }

        static Level nothing() {
            return of(new ArrayList<>(), null, (open, level) -> null);
        }

        static Level of(List<Relation> relations, Level outer, BiFunction<Integer, Level, Subquery> nested) {
            return new Level(relations, new ArrayList<>(), new HashSet<>(), new HashSet<>(), new HashSet<>(), new HashSet<>(), new HashSet<>(), new ArrayList<>(), new HashSet<>(), outer, nested);
        }

        /** {@code LEFT JOIN o … WHERE o.numero IS NULL}: the rows {@code o} does not have, each there once. */
        boolean isAbsent(Relation relation) {
            return empty.stream().anyMatch(c -> c.relation().equals(relation) && isNever(c));
        }

        /** Whether {@code column} is never empty on a row that has its table: one of its key, or one the join asks to equal another. */
        boolean isNever(Column column) {
            SchemaCard.Table table = column.relation().table();
            return table != null && table.key().contains(column.name()) || met.contains(column);
        }
    }

    static Optional<Refusal> check(List<Token> t, SchemaCard card) {
        Reading read = new Reading();
        Map<Integer, Level> levels = new TreeMap<>();
        Map<Integer, Integer> ends = new HashMap<>();
        for (int i = 0; i < t.size(); i++) {
            if (!isKeyword(t.get(i), "select")) continue;
            int start = i + 1;
            int end = clauseEnd(t, start, t.size(), SET_OPERATION);
            Optional<Level> found = level(t, start, end, card, read, around(t, i, read, levels, ends));
            levels.put(start, found.orElseGet(Level::nothing));
            ends.put(start, end);
            Optional<Refusal> refusal = found.filter(level -> !level.relations().isEmpty())
                .flatMap(level -> multiplied(t, start, end, level));
            if (found.isEmpty()) refusal = notRead(t, start, end);
            if (refusal.isPresent()) return refusal;
        }
        return Optional.empty();
    }

    /**
     * The level whose columns the {@code SELECT} at {@code i} may name beside its own: what its subquery was read with, one of
     * a {@code FROM} not seeing the tables beside it; for one not read, a value or an {@code EXISTS}, the {@code SELECT} it is in.
     */
    private static Level around(List<Token> t, int i, Reading read, Map<Integer, Level> levels, Map<Integer, Integer> ends) {
        int open = opening(t, i - 1);
        if (open < 0) return null;
        for (int out = open; out >= 0 && isPunct(t.get(out), "("); out--)
            if (read.around().containsKey(out + 1)) return read.around().get(out + 1);
        return levels.keySet().stream().filter(start -> start <= open && open < ends.get(start)).reduce((a, b) -> b).map(levels::get).orElse(null);
    }

    /** The bracket still open at {@code i}; -1 for none. */
    private static int opening(List<Token> t, int i) {
        for (int open = i; open >= 0; open--) {
            if (isPunct(t.get(open), "(")) return open;
            if (isPunct(t.get(open), ")")) open = SqlFilters.openingParen(t, open);
        }
        return -1;
    }

    /** The first sum of the {@code SELECT} whose row the join may repeat. */
    private static Optional<Refusal> multiplied(List<Token> t, int start, int end, Level level) {
        // the columns the rows are grouped by hold one value in each sum
        List<int[]> groups = grouped(t, start, end);
        List<Output> outputs = groups.isEmpty() ? List.of() : outputs(t, start, end, level);
        groups.stream().map(item -> group(t, item[0], item[1], outputs, level).column()).filter(Objects::nonNull).forEach(level.given()::add);
        for (int i = start; i < end; i++) {
            if (isSubquery(t, i)) {
                i = close(t, i, end);
                continue;
            }
            String function = SqlFilters.calledFunction(t, i);
            if (function == null || !JoinedSumGuard.ADDING.contains(function)) continue;
            int close = close(t, i + 1, end);
            List<Term> terms = terms(t, i + 2, close, level);
            Term rows = Term.CONSTANT;
            if (close + 2 < end && isKeyword(t.get(close + 1), "filter") && isPunct(t.get(close + 2), "(")) {   // SUM(100) FILTER (WHERE o.statut = 'LIVREE')
                rows = choice(t, close + 4, close(t, close + 2, end), level);
                if (terms.contains(Term.CONSTANT) && terms.stream().allMatch(term -> term.columns().isEmpty())) terms = List.of(rows);
            }
            Optional<Refusal> again = again(terms, level, Asked.query(function.equals("avg"), rows)).stream().map(Again::refusal).findFirst();
            if (again.isPresent()) return again;
        }
        return Optional.empty();
    }

    /**
     * Those of {@code terms} whose row is there several times: {@code qte * prix} is a figure of the line, which names its
     * article. An average the query has one value of is left out of a sum of several.
     */
    private static List<Again> again(List<Term> terms, Level level, Asked asked) {
        Set<Again> all = new LinkedHashSet<>();   // v + v is one figure: names that read one another would double it each time
        List<Term> figures = terms.stream().filter(term -> !term.columns().isEmpty()).toList();
        Map<Relation, Integer> uses = new HashMap<>();
        for (Term term : figures) term.columns().stream().map(Column::relation).distinct().forEach(r -> uses.merge(r, 1, Integer::sum));
        boolean everywhere = asked.average() && figures.size() < terms.size();   // an average counts the rows that add 0
        for (Term written : new LinkedHashSet<>(figures)) {
            if (figures.size() > 1 && written.columns().stream().allMatch(c -> c.relation().isOneValue() && c.root().output().filter(Output::isAverage).isPresent())) continue;
            // the rows one figure is added on prove nothing when another is of the same table: CASE WHEN depot = 'A' THEN prix WHEN depot = 'B' THEN prix
            boolean alone = !everywhere && written.columns().stream().allMatch(c -> uses.get(c.relation()) == 1);
            Term term = (alone ? written : written.anywhere()).on(asked.rows());
            List<Again> first = List.of();
            boolean shown = false;
            boolean nowhere = term.columns().stream().anyMatch(c -> c.relation() == NOWHERE);
            for (Relation one : nowhere ? level.relations() : term.columns().stream().map(Column::relation).distinct().toList()) {
                List<Again> again = again(one, term.columns().stream().filter(c -> nowhere || c.relation().equals(one)).map(Column::name).toList(), term, level, asked);
                shown |= again.isEmpty();
                if (first.isEmpty()) first = again;
            }
            if (nowhere || !shown) all.addAll(first);
            if (all.size() > MOST_FIGURES) return List.of(new Again(all.iterator().next().refusal(), Set.of()));   // refused, whatever comes after
        }
        return List.copyOf(all);
    }

    /** The same of what the columns {@code names} of {@code one} make together. */
    private static List<Again> again(Relation one, List<String> names, Term term, Level level, Asked asked) {
        Set<Column> known = new HashSet<>(level.given());
        known.addAll(asked.given());
        known.addAll(term.given());
        Set<String> given = known.stream().filter(c -> c.relation().equals(one)).map(Column::name).collect(Collectors.toSet());
        Set<Relation> once = once(one, level, known);
        if (!asked.isOnce(known, once)) {
            Optional<Relation> many = level.relations().stream().filter(r -> !once.contains(r) && r.mayRepeat() && !level.isAbsent(r) && !term.absent().contains(r)).findFirst();
            if (many.isEmpty() && !asked.ownRows()) many = Optional.of(one);
            if (many.isPresent()) return List.of(new Again(new Refusal(names.getFirst().isEmpty() ? "*" : names.getFirst(), one.label(), many.get().label(), term.chosen()), asked.told(known, once)));
        }
        List<Again> inside = one.subquery() == null ? List.of() : one.subquery().again(names, term.chosen(), asked.average(), given, false);
        // counted again inside: a DISTINCT or a GROUP BY here may bring each back to one
        return inside.stream().flatMap(again -> {
            Set<Column> told = new HashSet<>(level.given());
            told.addAll(asked.given());
            told.addAll(term.given());
            again.told().forEach(name -> told.add(new Column(one, name)));
            Set<Relation> by = named(Set.of(), level, told);
            return asked.isOnce(told, by) ? Stream.<Again>empty() : Stream.of(new Again(term.chosen() ? again.refusal().choosing() : again.refusal(), asked.told(told, by)));
        }).distinct().toList();
    }

    /** The tables one row of {@code one} meets one row at most of; {@code known} holds what is, and then what that row tells. */
    private static Set<Relation> once(Relation one, Level level, Set<Column> known) {
        Set<Relation> fixed = new HashSet<>(one.rowOf());
        fixed.add(one);
        for (Relation r : fixed) known.addAll(r.tells());   // of the added row alone: a value it gives may be there once per row of theirs
        // a subquery of one row gives its values to every row
        level.relations().stream().filter(r -> r.subquery() != null && r.subquery().oneRow() && level.isTold(r, Set.of(), none -> false)).forEach(fixed::add);
        return named(fixed, level, known);
    }

    /** A sum in a {@code SELECT} whose tables are not read: no row of them is shown to be there once. */
    private static Optional<Refusal> notRead(List<Token> t, int start, int end) {
        int from = from(t, start, end);
        if (from < 0) return Optional.empty();
        int stop = clauseEnd(t, from + 1, end, ReaggregationGuard.FROM_END);
        boolean joins = false;
        for (int i = from + 1; i < stop && !joins; i++) {
            if (isRows(t, i)) i = close(t, i, stop);
            joins = isPunct(t.get(i), ",") || isKeyword(t.get(i), "join");
        }
        for (int i = start; joins && i < end; i++) {
            if (isSubquery(t, i)) i = close(t, i, end);
            String function = SqlFilters.calledFunction(t, i);
            if (function == null || !JoinedSumGuard.ADDING.contains(function)) continue;
            List<String> names = columns(t, i + 2, close(t, i + 1, end), Level.nothing()).stream().map(Column::name).toList();
            if (!names.isEmpty()) return Optional.of(new Refusal(names.stream().filter(name -> !name.isEmpty()).findFirst().orElse("*"), "", ""));
        }
        return Optional.empty();
    }

    /**
     * The columns of each figure an expression adds: {@code a - b} adds two, {@code a * b} one, {@code (a - b) * c} two, and a
     * {@code CASE} or a {@code COALESCE} one for each value it may give. Each is added for itself: {@code l.qte - c.encours}
     * counts a customer's limit once per line. Two dates make one figure, and so does what a function makes of several.
     */
    private static List<Term> terms(List<Token> t, int from, int to, Level level) {
        int brackets = brackets(t, from, to);
        int start = from + brackets;
        int stop = to - brackets;
        if (start > 0 && start < stop && isQuery(t, start - 1)) return List.of(Term.of(scalar(t, start - 1, level)));
        while (start < stop && (isOp(t.get(start), "-") || isOp(t.get(start), "+"))) start++;
        List<Integer> adds = new ArrayList<>();
        List<Integer> times = new ArrayList<>();
        for (int i = start; i < stop; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, stop);
            else if (isKeyword(t.get(i), "case")) i = caseEnd(t, i, stop);
            else if (isAny(t.get(i), TESTS) || isAny(t.get(i), LOGIC)) return compared(t, start, stop, level);   // true or false: it chooses rows
            else if (numberEnd(t, i, stop) > i) i = numberEnd(t, i, stop) - 1;
            else if (i > start && t.get(i).kind() == Kind.OP && t.get(i - 1).kind() != Kind.OP && !isOp(t.get(i), "::")) {
                String operator = operator(t, i, stop);
                if (COMPARISONS.contains(operator)) return compared(t, start, stop, level);
                if (operator.equals("+") || operator.equals("-")) adds.add(i);
                else if (operator.equals("*") || operator.equals("/")) times.add(i);
                else return one(t, start, stop, level);
            }
        }
        if (!adds.isEmpty()) {
            List<int[]> parts = parts(start, adds, stop);
            List<Term> terms = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                int[] part = parts.get(i);
                int[] next = i + 1 < parts.size() ? parts.get(i + 1) : null;
                boolean dates = next != null && held(t, part[0], part[1], level).isMoment() && held(t, next[0], next[1], level).isMoment();
                terms.addAll(dates ? one(t, part[0], next[1], level) : terms(t, part[0], part[1], level));
                if (dates) i++;
            }
            return terms;
        }
        if (times.isEmpty()) return term(t, start, stop, level);
        return product(parts(start, times, stop).stream().map(factor -> terms(t, factor[0], factor[1], level)).toList());
    }

    /** What figures multiplied give: one for each of the first with each of the second. */
    private static List<Term> product(List<List<Term>> factors) {
        List<Term> terms = List.of(Term.CONSTANT);
        for (List<Term> each : factors) {
            if ((long) terms.size() * each.size() > MOST_OUTPUTS) return factors.stream().flatMap(List::stream).map(Term::anywhere).distinct().toList();
            terms = terms.stream().flatMap(a -> each.stream().map(a::times)).toList();
        }
        return terms;
    }

    /** The same of one operand, cast or not. */
    private static List<Term> term(List<Token> t, int from, int to, Level level) {
        boolean cases = from < to && isKeyword(t.get(from), "case");
        int end = cases ? caseEnd(t, from, to) + 1 : operandEnd(t, from, to);
        if (end < 0 || SqlFilters.castEnd(t, end, to) != to) return one(t, from, to, level);
        if (cases) return branched(t, from, end, level);
        if (isPunct(t.get(from), "(")) return terms(t, from, end, level);
        int name = SqlFilters.lastPart(t, from, to);
        if (name < 0 || name + 1 >= end) return one(t, from, to, level);
        Cast cast = castTo(t, name, end);
        if (cast != null) return terms(t, name + 2, cast.from(), level);
        String function = SqlFilters.calledFunction(t, name);
        if (function == null || !SPLIT.contains(function)) return one(t, from, to, level);
        return items(t, name + 1, end).stream().limit(function.equals("nullif") ? 1 : Long.MAX_VALUE).flatMap(item -> terms(t, item[0], item[1], level).stream()).toList();
    }

    private static List<Term> one(List<Token> t, int from, int to, Level level) {
        List<Column> columns = columns(t, from, to, level);
        if (!columns.isEmpty()) return List.of(new Term(new LinkedHashSet<>(columns), false));
        String literal = literal(t, from, to);
        return literal.equalsIgnoreCase("null") ? List.of() : List.of(literal.matches("0+(\\.0*)?") ? Term.ZERO : new Term(choosing(t, from, to, level), true));
    }

    /** The same of a condition made a number, 1 or 0. */
    private static List<Term> compared(List<Token> t, int from, int to, Level level) {
        return List.of(choice(t, from, to, level), Term.ZERO);
    }

    /** The one literal written from {@code from} to {@code to}, cast or not; empty for anything else. */
    private static String literal(List<Token> t, int from, int to) {
        int brackets = brackets(t, from, to);
        int at = from + brackets;
        return at < to - brackets && SqlFilters.castEnd(t, at + 1, to - brackets) == to - brackets ? t.get(at).text() : "";
    }

    /**
     * The same of a {@code CASE}, a value at a time: one written in the query is of the rows its own {@code WHEN} chooses, that of
     * an {@code ELSE} of the rows all of them pass over. Beside a figure of the same rows it is one of theirs: {@code CASE WHEN
     * l.qte > 10 THEN 10 ELSE l.qte END}.
     */
    private static List<Term> branched(List<Token> t, int from, int end, Level level) {
        List<Branch> branches = branches(t, from, end);
        int operand = clauseEnd(t, from + 1, end, Set.of("when"));
        Term passed = new Term(choosing(t, from + 1, operand, level), true);
        List<Term> terms = new ArrayList<>();
        for (Branch branch : branches) {
            Term choice = passed;
            if (branch.when() >= 0) {
                choice = choice(t, branch.when(), branch.then(), level);
                passed = passed.times(new Term(choice.columns(), true));
                if (operand > from + 1) {   // CASE x.rn WHEN 1
                    Level asked = Level.of(level.relations(), level.outer(), level.nested());
                    equal(t, from + 1, operand, branch.when(), branch.then(), asked, Join.INNER);
                    choice = choice.times(new Term(choosing(t, from + 1, operand, level), true, asked.given(), Set.of()));
                }
            }
            Term on = choice;
            terms(t, branch.value(), branch.end(), level).stream()
                .map(term -> term.equals(Term.ZERO) ? term : term.chosen() ? term.times(on) : term.on(on)).forEach(terms::add);
        }
        Set<Relation> figures = terms.stream().filter(term -> !term.chosen()).flatMap(term -> term.columns().stream()).map(Column::relation).collect(Collectors.toSet());
        return terms.stream().map(term -> term.as(term.chosen() && !term.columns().stream().map(Column::relation).allMatch(figures::contains))).toList();
    }

    /** What the condition written from {@code from} to {@code to} says of the rows it chooses, and the columns it reads. */
    private static Term choice(List<Token> t, int from, int to, Level level) {
        Level asked = Level.of(level.relations(), level.outer(), level.nested());
        Period period = new Period(new HashMap<>(), new HashMap<>(), new HashMap<>());
        condition(t, from, to, asked, period, Join.INNER, true);
        asked.given().addAll(period.kept());
        Set<Column> columns = choosing(t, from, to, level);
        Set<Relation> absent = new LinkedHashSet<>();
        for (Side side : level.sides())
            for (Relation r : side.relations())
                if (asked.empty().stream().anyMatch(c -> c.relation().equals(r) && level.isNever(c))) {   // the row that met none of its rows
                    absent.add(r);
                    columns.removeIf(c -> c.relation().equals(r));
                    if (columns.isEmpty()) columns.addAll(side.columns());
                }
        return new Term(columns, true, asked.given(), absent);
    }

    /** The columns a condition reads, in its subqueries as well; one a {@code USING} merges is of each of its tables, unless it reads another of one. */
    private static Set<Column> choosing(List<Token> t, int from, int to, Level level) {
        Set<Column> columns = new LinkedHashSet<>(named(t, from, to, level.relations()));
        Set<Relation> read = columns.stream().map(Column::relation).collect(Collectors.toSet());
        Set<Column> merged = unplaced(t, from, to, level.relations());
        merged.stream().filter(c -> merged.stream().noneMatch(other -> other.name().equals(c.name()) && read.contains(other.relation()))).forEach(columns::add);
        return columns;
    }

    /** The value of the subquery that opens at {@code open}, as a column: its rows are of the rows around that it asks to equal. */
    private static Column scalar(List<Token> t, int open, Level level) {
        Subquery subquery = level.nested().apply(open, level);
        if (subquery == null || subquery.outputs().size() != 1) return new Column(NOWHERE, "");
        Relation value = new Relation("", null, subquery);
        value.tells().addAll(subquery.level().tied());
        return new Column(value, subquery.outputs().getFirst().name());
    }

    /** Whether an expression is a total of rows, each there once in it or not: what it adds was read where it is written. */
    private static boolean isTotal(List<Token> t, int from, int to) {
        return aggregates(t, from, to) || t.subList(from, to).stream().anyMatch(word -> isKeyword(word, "over"));
    }

    private static List<int[]> parts(int start, List<Integer> signs, int stop) {
        List<int[]> parts = new ArrayList<>();
        int at = start;
        for (int sign : signs) {
            parts.add(new int[] {at, sign});
            at = sign + 1;
        }
        parts.add(new int[] {at, stop});
        return parts;
    }

    /**
     * The tables one row of each of {@code from} names, {@code from} included: their columns, and those {@code known},
     * reach another's whole key through the equalities, which add to {@code known}. With nothing known, a table of one row is
     * named by nobody. So on each row, one an outer join leaves without the other table included.
     */
    private static Set<Relation> named(Set<Relation> from, Level level, Set<Column> known) {
        Set<Relation> named = new HashSet<>(from);
        Set<Relation> present = new HashSet<>(level.present());
        present.addAll(from);
        Predicate<Column> told = c -> known.contains(c) || named.contains(c.relation());
        for (boolean more = true; more; ) {
            more = false;
            for (Equality e : level.equal()) {
                if (!e.sure().isEmpty()) {
                    if (e.sure().stream().noneMatch(present::contains)) continue;
                    if (e.matched() || e.orNone() && e.sure().stream().anyMatch(named::contains)) more |= present.add(e.to().relation());
                }
                if (!named.contains(e.to().relation()) && e.from().stream().allMatch(told)) more |= known.add(e.to());
            }
            for (Relation r : level.relations()) {
                if (named.contains(r) || !level.isTold(r, present, told)) continue;
                Set<String> given = Stream.concat(known.stream(), level.ifThere().stream()).filter(c -> c.relation().equals(r)).map(Column::name).collect(Collectors.toSet());
                if (!given.isEmpty() && r.isOneRowOf(given)) more |= named.add(r);
            }
        }
        return named;
    }

    /** The {@code SELECT} written from {@code start} to {@code end}; empty when it reads no table, or is not read. */
    private static Optional<Level> level(List<Token> t, int start, int end, SchemaCard card,
            Reading read, Level outer) {
        int from = from(t, start, end);
        if (from < 0) return Optional.empty();
        int stop = clauseEnd(t, from + 1, end, ReaggregationGuard.FROM_END);
        Level level = nothing(t, card, read, outer);
        Period period = new Period(new HashMap<>(), new HashMap<>(), new HashMap<>());
        List<Condition> conditions = new ArrayList<>();
        String kind = "";
        boolean natural = false;
        int i = from + 1;
        while (i < stop) {
            Token token = t.get(i);
            if (isJoined(t, i, stop)) {   // (a JOIN b ON …): the same as without the brackets, of inner joins
                if (!kind.isEmpty() || t.subList(i, close(t, i, stop)).stream().anyMatch(word -> isAny(word, Set.of("right", "full")))) return Optional.empty();
                i++;
                continue;
            }
            if (isPunct(token, ")")) {
                if (i + 1 < stop && t.get(i + 1).kind() == Kind.IDENT && !isAny(t.get(i + 1), SqlRelation.NOT_AN_ALIAS) || i + 1 < stop && isKeyword(t.get(i + 1), "as")) return Optional.empty();
                i++;
                continue;
            }
            if (isKeyword(token, "natural")) {
                natural = true;
                i++;
                continue;
            }
            if (isAny(token, OUTER)) kind = token.text().toLowerCase(Locale.ROOT);
            if (isPunct(token, ",") || isAny(token, JOIN_WORD) || isKeyword(token, "lateral") || isKeyword(token, "only")) {
                i++;
            } else if (level.relations().isEmpty() && (isKeyword(token, "on") || isKeyword(token, "using"))) {
                return Optional.empty();
            } else if (isKeyword(token, "on")) {
                int conditionEnd = conditionEnd(t, i + 1, stop);
                conditions.add(new Condition(i + 1, conditionEnd, Join.of(kind, level.relations())));
                kind = "";
                i = conditionEnd;
            } else if (isKeyword(token, "using") && i + 1 < stop && isPunct(t.get(i + 1), "(")) {
                int close = close(t, i + 1, stop);
                using(t, i + 2, close, level, Join.of(kind, level.relations()));
                kind = "";
                i = close + 1;
            } else {
                int next = relation(t, i, stop, card, level, read);
                if (next < 0) return Optional.empty();
                tied(t, i, next, level);
                if (natural && !shared(level, Join.of(kind, level.relations()))) return Optional.empty();
                if (kind.equals("right") || kind.equals("full")) level.present().clear();
                if (kind.isEmpty() || kind.equals("right")) level.present().add(level.relations().getLast());
                if (natural) kind = "";
                natural = false;
                i = next;
            }
        }
        if (stop < end && isKeyword(t.get(stop), "where"))
            conditions.add(new Condition(stop + 1, clauseEnd(t, stop + 1, end, ReaggregationGuard.FROM_END), Join.INNER));
        for (Condition c : conditions) {
            List<Column> asked = named(t, c.from(), c.to(), level.relations());
            boolean equal = t.subList(c.from(), c.to()).stream().allMatch(token -> isOp(token, "=") || isOp(token, "::") || token.kind() == Kind.PUNCT
                || token.kind() == Kind.IDENT && !isAny(token, TESTS) && !isKeyword(token, "or"));
            for (Set<Relation> side : c.join().sides())
                level.sides().add(new Side(side, asked.stream().filter(column -> !side.contains(column.relation())).toList(), equal));
            condition(t, c.from(), c.to(), level, period, c.join(), c.from() == stop + 1);
        }
        period.kept().forEach(column -> level.given(column, period.outer().getOrDefault(column, Join.INNER)));
        return Optional.of(level);
    }

    private record Condition(int from, int to, Join join) {}

    /** Whether the bracket at {@code i} holds joins, not a query. */
    private static boolean isJoined(List<Token> t, int i, int stop) {
        return isPunct(t.get(i), "(") && i + 1 < stop && !isRows(t, i);
    }

    /** A query in brackets, or a {@code VALUES}. */
    private static boolean isRows(List<Token> t, int i) {
        return isQuery(t, i) || isPunct(t.get(i), "(") && i + 1 < t.size() && isKeyword(t.get(i + 1), "values");
    }

    /**
     * A {@code LATERAL} or a function just read, written from {@code i}. One that reads no table makes its rows of one row of
     * the tables before it that it names; one that does may read a same row for several of them, unless its rows equal theirs.
     */
    private static void tied(List<Token> t, int i, int next, Level level) {
        int open = isPunct(t.get(i), "(") ? i : SqlFilters.lastPart(t, i, next) + 1;   // never the names of its columns: k AS z(a, b)
        if (open >= next || !isPunct(t.get(open), "(") || open == i && !isKeyword(t.get(i - 1), "lateral")) return;
        Relation last = level.relations().getLast();
        int first = open == i ? i + 2 : i;
        if (first > close(t, open, next)) return;
        if (t.subList(first, close(t, open, next)).stream().anyMatch(word -> isKeyword(word, "select")) || open == i && from(t, first, close(t, open, next)) >= 0) {
            if (last.subquery() != null) last.tells().addAll(last.subquery().level().tied());
            return;
        }
        List<Relation> before = level.relations().subList(0, level.relations().size() - 1);
        for (int at = open; at < close(t, open, next); at++) {
            int part = SqlFilters.lastPart(t, at, next);
            if (part < 0) continue;
            resolve(t, at, part, before).map(Column::relation).ifPresent(r -> {
                last.rowOf().add(r);
                last.rowOf().addAll(r.rowOf());
            });
            at = part;
        }
    }

    /** {@code NATURAL JOIN}: the columns of one name are equal; false when those of a table are not told. */
    private static boolean shared(Level level, Join join) {
        List<Relation> relations = level.relations();
        if (relations.stream().anyMatch(r -> r.table() == null && (r.subquery() == null || r.subquery().outputs().stream().anyMatch(Output::isUntold)))) return false;
        Relation last = relations.getLast();
        (last.table() != null ? last.table().columns().stream().map(SchemaCard.Column::name) : last.subquery().outputs().stream().map(Output::name))
            .distinct().toList().forEach(name -> using(name, level, join));
        return true;
    }

    /** What was read of a query: its {@code subqueries} by the token each starts at, and the level each one is written in, {@code around}. */
    private record Reading(Map<Integer, Optional<Subquery>> subqueries, Map<Integer, Level> around) {
        Reading() {
            this(new HashMap<>(), new HashMap<>());
        }
    }

    /** A {@code SELECT} without a level: one that reads no table, or one whose tables are not read, and may be of any name. */
    private static Level unread(List<Token> t, int start, int end, SchemaCard card, Reading read, Level outer) {
        return nothing(t, card, read, from(t, start, end) < 0 ? outer : null);
    }

    /** A level of no table yet, whose subqueries are read. */
    private static Level nothing(List<Token> t, SchemaCard card, Reading read, Level outer) {
        return Level.of(new ArrayList<>(), outer, (open, level) -> subquery(t, open + 1, close(t, open, t.size()), card, read, level));
    }

    /** Reads the relation written at {@code i} into {@code relations}; the token after it, or -1 when it is not read. */
    private static int relation(List<Token> t, int i, int stop, SchemaCard card, Level level,
            Reading read) {
        List<Relation> relations = level.relations();
        SqlRelation written = SqlRelation.at(t, i);
        if (written != null && written.next() <= stop && !(written.next() < stop && isPunct(t.get(written.next()), "("))) {
            relations.add(new Relation(written.qualifier(), written.on(card), null));
            return written.next();
        }
        int next;
        Subquery subquery = null;
        String name = null;
        int call = -1;
        if (isRows(t, i)) {
            next = close(t, i, stop) + 1;
            subquery = subquery(t, i + 1, next - 1, card, read, isKeyword(t.get(i - 1), "lateral") ? level : level.outer());
        } else if (t.get(i).kind() == Kind.IDENT && !SqlFilters.isSyntaxWord(t.get(i))) {   // a WITH name, a function
            Given given = given(t, i, SqlRelation.identifier(t.get(i)));
            subquery = given == null || !isRows(t, given.body()) ? null : subquery(t, given.body() + 1, close(t, given.body(), t.size()), card, read, null);
            if (given != null && given.names() >= 0) subquery = renamed(t, given.names(), subquery);
            next = i + 1;
            while (next + 1 < stop && isPunct(t.get(next), ".")) next += 2;
            name = SqlRelation.identifier(t.get(next - 1));
            if (next < stop && isPunct(t.get(next), "(")) {
                call = next - 1;
                next = close(t, next, stop) + 1;
            }
        } else {
            return -1;
        }
        boolean numbered = call >= 0 && next + 1 < stop && isKeyword(t.get(next), "with") && isKeyword(t.get(next + 1), "ordinality");
        int end = next;
        if (numbered) next += 2;
        if (next < stop && isKeyword(t.get(next), "as")) next++;
        if (next < stop && t.get(next).kind() == Kind.IDENT && !isAny(t.get(next), SqlRelation.NOT_AN_ALIAS)) {
            name = SqlRelation.identifier(t.get(next++));
            if (call >= 0) subquery = function(t, call, end, name, numbered, level);
            if (next < stop && isPunct(t.get(next), "(")) {   // s(a, b): its columns renamed
                subquery = renamed(t, next, subquery);
                next = close(t, next, stop) + 1;
            }
        } else if (call >= 0) {
            subquery = function(t, call, end, name, numbered, level);
        }
        relations.add(new Relation(name == null ? "" : name, null, subquery));
        return next;
    }

    /** What the function at {@code call} gives to a {@code FROM}, its column named {@code name}: one row, or several, maybe {@code numbered}. */
    private static Subquery function(List<Token> t, int call, int end, String name, boolean numbered, Level level) {
        String function = SqlFilters.calledFunction(t, call);
        List<int[]> arguments = items(t, call + 1, end);
        boolean several = function == null || ROWS.matcher(function).matches();
        boolean one = !several && isOne(function) || isKeyword(t.get(call), "cast");
        boolean series = "generate_series".equals(function) && arguments.size() > 1;
        boolean told = one || function != null && ONE_COLUMN.matcher(function).matches() && (series || arguments.size() == 1 || !function.equals("unnest"));
        Held held = one ? called(t, call, end, level) : !series ? Held.UNTOLD
            : Held.series(arguments.stream().map(a -> held(t, a[0], a[1], level)).toList(), arguments.size() < 3 ? "" : step(t, arguments.get(2)));
        List<Output> outputs = new ArrayList<>();
        outputs.add(told ? new Output(name, null, null, "", held) : function != null && function.endsWith("_elements") || function != null && function.endsWith("_elements_text")
            ? new Output("value", "") : Output.UNTOLD);
        List<List<Output>> apart = new ArrayList<>();
        if (told && !one && EACH_ONCE.matcher(function).matches()) apart.add(List.of(outputs.getFirst()));
        if (told && !one && !arguments.isEmpty() && isList(t, arguments.getFirst()) && areApart(t, items(t, arguments.getFirst()[0] + 2, arguments.getFirst()[1] - 1))) apart.add(List.of(outputs.getFirst()));
        if (numbered) {
            outputs.add(new Output("ordinality", null, null, "", Held.number("1").cast("bigint")));
            apart.add(List.of(outputs.getLast()));
        }
        return new Subquery(Level.nothing(), outputs, apart, false, one);
    }

    /** Whether {@code function} is known to give one row. */
    static boolean isOne(String function) {
        return Held.isOne(function) || ONE_ROW.matcher(function).matches();
    }

    /** {@code ARRAY['C1', 'C2']}. */
    private static boolean isList(List<Token> t, int[] written) {
        return written[1] - written[0] > 2 && isKeyword(t.get(written[0]), "array") && isOp(t.get(written[0] + 1), "[") && isOp(t.get(written[1] - 1), "]");
    }

    /** Whether the values written in {@code cells} are literals of one type, all different. */
    private static boolean areApart(List<Token> t, List<int[]> cells) {
        Set<String> types = new HashSet<>();
        Set<String> texts = new HashSet<>();
        for (int[] cell : cells) {
            Token first = t.get(cell[0]);
            List<Cast> casts = casts(t, cell[0] + 1, cell[1]).orElse(null);
            if (casts == null || casts.size() > 1 || first.kind() != Kind.STRING && (first.kind() != Kind.NUMBER || !casts.isEmpty())) return false;
            String type = first.kind() == Kind.NUMBER ? "integer" : casts.isEmpty() ? Held.TEXT : casts.getFirst().sized() ? "" : casts.getFirst().type();
            boolean once = switch (type) {   // one text for each value: '01' and '1' are one integer
                case Held.TEXT -> true;
                case "integer", "bigint" -> first.text().matches("0|[1-9]\\d*");
                case Held.DATE -> first.text().matches("\\d{4}-\\d{2}-\\d{2}");
                default -> false;
            };
            types.add(type);
            if (!once || !texts.add(first.text())) return false;
        }
        return types.size() == 1;
    }

    /** The interval a {@code generate_series} steps by, as written; empty when it is computed. */
    private static String step(List<Token> t, int[] written) {
        int at = isKeyword(t.get(written[0]), "interval") ? written[0] + 1 : written[0];
        if (at > written[0] && written[1] == at + 2 && t.get(at + 1).kind() == Kind.IDENT) return t.get(at).text() + " " + t.get(at + 1).text();   // INTERVAL '1' DAY
        return at < written[1] && t.get(at).kind() == Kind.STRING && SqlFilters.castEnd(t, at + 1, written[1]) == written[1] ? t.get(at).text() : "";
    }

    /** What the {@code VALUES} written from {@code from} to {@code to} gives: a column of different literals tells its rows apart. */
    private static Subquery values(List<Token> t, int from, int to, Level level) {
        List<List<int[]>> rows = new ArrayList<>();
        for (int i = from + 1; i < to && isPunct(t.get(i), "("); i++) {
            int close = close(t, i, to);
            rows.add(items(t, i, close + 1));
            i = close + 1;
            if (i < to && !isPunct(t.get(i), ",")) break;
        }
        if (rows.isEmpty()) return new Subquery(Level.nothing(), List.of(Output.UNTOLD), List.of(), false, false);
        List<Output> outputs = new ArrayList<>();
        List<List<Output>> apart = new ArrayList<>();
        int columns = rows.stream().mapToInt(List::size).min().orElse(0);
        for (int place = 0; place < columns; place++) {
            int at = place;
            List<int[]> cells = rows.stream().map(row -> row.get(at)).toList();
            outputs.add(new Output("column" + (place + 1), null, null, "", Held.common(cells.stream().map(c -> held(t, c[0], c[1], level)).toList())));
            if (areApart(t, cells)) apart.add(List.of(outputs.getLast()));
        }
        return new Subquery(Level.nothing(), outputs, apart, false, rows.size() == 1);
    }

    /**
     * The bracket that opens what {@code name}, read at {@code at}, is given by a {@code WITH}, as PostgreSQL looks for it: in
     * the nearest one around that gives it. 0 when its columns are renamed or it is no {@code SELECT}; -1 for no such name.
     */
    static int with(List<Token> t, int at, String name) {
        Given given = given(t, at, name);
        return given == null ? -1 : given.names() >= 0 || !isQuery(t, given.body()) ? 0 : given.body();
    }

    /** What a {@code WITH} gives for a name: the bracket of its {@code body}, and the one of the {@code names} of its columns, -1 without. */
    private record Given(int body, int names) {}

    private static Given given(List<Token> t, int at, String name) {
        for (int open = at - 1; open >= -1; open--) {
            if (open >= 0 && isPunct(t.get(open), ")")) open = SqlFilters.openingParen(t, open);
            else if (open < 0 || isPunct(t.get(open), "(")) {
                Given given = given(t, open + 1, at, name);
                if (given != null) return given;
            }
        }
        return null;
    }

    /** {@code subquery} with the column names written in the bracket at {@code open}, by place; null when a place is not told. */
    private static Subquery renamed(List<Token> t, int open, Subquery subquery) {
        List<int[]> names = items(t, open, close(t, open, t.size()) + 1);
        if (subquery == null || names.size() > subquery.outputs().size() || names.stream().anyMatch(n -> n[1] - n[0] != 1)
            || subquery.outputs().subList(0, names.size()).stream().anyMatch(Output::isUntold)) return null;
        List<Output> before = subquery.outputs();
        List<Output> after = IntStream.range(0, before.size())
            .mapToObj(i -> i < names.size() ? before.get(i).as(SqlRelation.identifier(t.get(names.get(i)[0]))) : before.get(i)).toList();
        List<List<Output>> apart = subquery.apart().stream().map(all -> all.stream().map(o -> {
            List<Integer> same = IntStream.range(0, before.size()).filter(i -> before.get(i) == o || !o.name().isEmpty() && before.get(i).name().equals(o.name())).boxed().toList();
            return o.as(same.size() == 1 ? after.get(same.getFirst()).name() : "");   // a name of before says nothing now
        }).toList()).toList();
        return new Subquery(subquery.level(), after, apart, subquery.ownRows(), subquery.oneRow(), subquery.parts(), subquery.listed());
    }

    /** The same in the {@code WITH} written at {@code with}: inside one of its names, only those before it, all of them when it is {@code RECURSIVE}. */
    private static Given given(List<Token> t, int with, int at, String name) {
        if (!isKeyword(t.get(with), "with")) return null;
        boolean recursive = isKeyword(t.get(with + 1), "recursive");
        for (int i = with + 1; i < t.size() && !isKeyword(t.get(i), "select"); i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, t.size());
            if (!isKeyword(t.get(i), "as")) continue;
            int body = i + 1;
            while (body < t.size() && isAny(t.get(body), MATERIALIZED)) body++;
            if (body >= t.size() || !isPunct(t.get(body), "(")) continue;
            int end = close(t, body, t.size());
            if (at <= end && !recursive) return null;
            boolean renamed = isPunct(t.get(i - 1), ")");
            int named = renamed ? SqlFilters.openingParen(t, i - 1) - 1 : i - 1;
            if (named > with && t.get(named).kind() == Kind.IDENT && SqlRelation.identifier(t.get(named)).equals(name))
                return new Given(body, renamed ? named + 1 : -1);
            i = end;
        }
        return null;
    }

    /** {@code USING (a, b)}: the table just read and each one before it that has the column hold one value there. */
    private static void using(List<Token> t, int from, int to, Level level, Join join) {
        for (int i = from; i < to; i++)
            if (t.get(i).kind() == Kind.IDENT) {
                String column = SqlRelation.identifier(t.get(i));
                using(column, level, join);
                if (level.relations().stream().filter(r -> r.has(column)).count() < 2) level.relations().forEach(r -> r.merged().add(column));
            }
    }


    private static void using(String column, Level level, Join join) {
        Relation joined = level.relations().getLast();
        for (Relation before : level.relations().subList(0, level.relations().size() - 1))
            if (before.has(column)) {
                Column left = new Column(before, column);
                Column right = new Column(joined, column);
                boolean same = left.root().reads(right.root());
                level.same(new Written(left, true).against(left.held(), right.held(), same), new Written(right, true).against(right.held(), left.held(), same), join);
            }
    }

    /**
     * What a condition holds to be true: the equalities and the bounds {@code AND} joins, never one of an {@code OR} or of a
     * {@code CASE}; in a {@code WHERE}, the columns it wants empty.
     */
    private static void condition(List<Token> t, int from, int to, Level level, Period period, Join join, boolean where) {
        int brackets = brackets(t, from, to);
        from += brackets;
        to -= brackets;
        List<Integer> ands = new ArrayList<>();
        int equals = -1;
        boolean cases = false;
        for (int i = from; i < to; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, to);
            else if (isKeyword(t.get(i), "case")) {
                cases = true;
                i = caseEnd(t, i, to);
            } else if (isKeyword(t.get(i), "or")) {
                return;
            } else if (isKeyword(t.get(i), "between")) i = clauseEnd(t, i, to, Set.of("and"));
            else if (isKeyword(t.get(i), "and")) ands.add(i);
            else if (isOp(t.get(i), "=")) equals = i;
        }
        if (!ands.isEmpty()) {
            ands.add(to);
            int start = from;
            for (int and : ands) {
                condition(t, start, and, level, period, join, where);
                start = and + 1;
            }
            return;
        }
        if (cases || from < to && isKeyword(t.get(from), "not")) return;
        if (where && to - from > 2 && isKeyword(t.get(to - 2), "is") && isKeyword(t.get(to - 1), "null"))
            written(t, from, to - 2, level.relations()).map(Written::column).ifPresent(level.empty()::add);
        period.bound(t, from, to, level.relations(), join);
        int in = equals < 0 ? clauseEnd(t, from, to, Set.of("in")) : to;
        if (in + 1 < to && in > from && !isKeyword(t.get(in - 1), "not") && close(t, in + 1, to) == to - 1
                && t.subList(in + 1, to).stream().noneMatch(word -> isAny(word, Set.of("select", "values", "table")))) {   // IN ('D1')
            List<int[]> values = items(t, in + 1, to);
            if (values.size() == 1) equal(t, from, in, values.getFirst()[0], values.getFirst()[1], level, join);
        }
        if (equals < 0 || equals + 1 >= to) return;
        if (isAny(t.get(equals + 1), SEVERAL)) {   // = ANY (ARRAY['D1'])
            int[] list = {equals + 3, to - 1};
            List<int[]> values = list[0] < list[1] && !isKeyword(t.get(equals + 1), "all") && isList(t, list) ? items(t, list[0] + 2, list[1] - 1) : List.of();
            if (values.size() == 1) equal(t, from, equals, values.getFirst()[0], values.getFirst()[1], level, join);
            return;
        }
        List<int[]> left = row(t, from, equals);
        List<int[]> right = row(t, equals + 1, to);
        if (left.size() > 1 && left.size() == right.size())
            for (int i = 0; i < left.size(); i++) equal(t, left.get(i)[0], left.get(i)[1], right.get(i)[0], right.get(i)[1], level, join);
        else equal(t, from, equals, equals + 1, to, level, join);
    }

    /** The values of {@code (a, b)}; one for anything else. */
    private static List<int[]> row(List<Token> t, int from, int to) {
        boolean row = from < to && isPunct(t.get(from), "(") && close(t, from, to) == to - 1 && !isSubquery(t, from);
        return row ? items(t, from, to) : List.of(new int[] {from, to});
    }

    /** {@code left = right}, each written from its first token to its end. */
    private static void equal(List<Token> t, int leftFrom, int leftTo, int rightFrom, int rightTo, Level level, Join join) {
        Held leftHeld = held(t, leftFrom, leftTo, level);
        Held rightHeld = held(t, rightFrom, rightTo, level);
        Optional<Written> leftWritten = written(t, leftFrom, leftTo, level.relations());
        Optional<Written> rightWritten = written(t, rightFrom, rightTo, level.relations());
        boolean same = Written.isSame(leftWritten, rightWritten);
        Optional<Written> left = leftWritten.map(w -> w.against(leftHeld, rightHeld, same));
        Optional<Written> right = rightWritten.map(w -> w.against(rightHeld, leftHeld, same));
        if (left.isPresent() && right.isPresent()) {
            level.same(left.get(), right.get(), join);
        } else if (left.isPresent() || right.isPresent()) {
            Written one = left.orElseGet(right::get);
            int value = left.isPresent() ? rightFrom : leftFrom;
            int valueEnd = left.isPresent() ? rightTo : leftTo;
            for (int i = value; i < valueEnd; i++) {
                if (isPunct(t.get(i), "(")) i = close(t, i, valueEnd);
                else if (isAny(t.get(i), TESTS)) return;
            }
            List<Column> of = named(t, value, valueEnd, level.relations());
            Held valueHeld = left.isPresent() ? rightHeld : leftHeld;
            Held oneHeld = left.isPresent() ? leftHeld : rightHeld;
            int name = SqlFilters.lastPart(t, value + brackets(t, value, valueEnd), valueEnd);
            if (level.outer() != null && join.kind().isEmpty() && of.isEmpty() && name > value && level.relations().stream().noneMatch(r -> r.qualifier().equals(SqlRelation.identifier(t.get(name - 2)))))
                written(t, value, valueEnd, level.outer().relations()).map(w -> w.against(valueHeld, oneHeld, false)).filter(Written::kept).map(Written::column).ifPresent(level.tied()::add);
            if (!one.kept() || isVolatile(t, value, valueEnd, level) || !isPlaced(t, value, valueEnd, level.relations())) level.there(one.column(), join);
            else if (of.isEmpty()) level.given(one.column(), join);
            else if (!of.contains(one.column())) level.depends(of, one.column(), join);
            String type = (left.isPresent() ? leftHeld : rightHeld).type();
            boolean back = of.stream().allMatch(c -> c.held().isExactAgainst(type)) && (isShifted(t, value, valueEnd, of, level.relations()) || isCoalesce(t, value, valueEnd, level.relations()) && holdsOneRowOfEach(of, level));
            if (back) for (Column c : of) level.depends(List.of(one.column()), c, join);
        }
    }

    /**
     * {@code day + 1}, {@code month - INTERVAL '1 month'}: one value for each of the column's, and back. Months are added to
     * a period's first day only: 30 and 31 January both give the end of February.
     */
    private static boolean isShifted(List<Token> t, int from, int to, List<Column> of, List<Relation> relations) {
        int brackets = brackets(t, from, to);
        int start = from + brackets;
        int end = to - brackets;
        int casts = end;
        if (start < end && isPunct(t.get(start), "(") && SqlFilters.castEnd(t, close(t, start, end) + 1, end) == end) {
            casts = close(t, start, end) + 1;
            int inside = brackets(t, start, casts);
            start += inside;
            end = casts - inside;
        }
        int sign = end - (end - start > 2 && t.get(end - 1).kind() == Kind.STRING && isKeyword(t.get(end - 2), "interval") ? 3 : 2);
        if (sign <= start || !isOp(t.get(sign), "+") && !isOp(t.get(sign), "-")) return false;
        Column moved = written(t, start, sign, relations).filter(Written::kept).map(Written::column).orElse(null);
        if (moved == null || of.size() != 1 || !of.contains(moved)) return false;
        Held held = held(t, start, sign, columnsOf(relations));
        String by = t.get(end - 1).text();
        if (sign == end - 2) {
            if (t.get(end - 1).kind() != Kind.NUMBER || held.type() == null || held.isFloat()) return false;
        } else if (!held.takes(by)) {
            return false;
        }
        Held after = sign == end - 2 ? held : held.plus(by);   // some hours after a day's start is no day's start
        List<Cast> written = casts(t, casts, casts == end ? end : to - brackets).orElse(null);
        if (written == null) return false;
        for (Cast cast : written) {
            if (cast.sized() || !after.isKeptBy(cast.type())) return false;
            after = after.cast(cast.type());
        }
        return true;
    }

    /** Whether a value is computed again for each row: {@code floor(random() * 20)} is not one value of the query. */
    private static boolean isVolatile(List<Token> t, int from, int to) {
        for (int i = from; i < to; i++) {
            String function = SqlFilters.calledFunction(t, i);
            if (function != null && VOLATILE.matcher(function).matches()) return true;
        }
        return false;
    }

    /** The same, a subquery that names nothing outside aside: PostgreSQL computes it once for the whole query. */
    private static boolean isVolatile(List<Token> t, int from, int to, Level level) {
        int start = from;
        for (int i = from; i < to; i++) {
            if (!isSubquery(t, i)) continue;
            int close = close(t, i, to);
            if (isVolatile(t, start, i) || !isApart(t, i, close, level) && isVolatile(t, i, close)) return true;
            i = close;
            start = close;
        }
        return isVolatile(t, start, to);
    }

    /** Whether each name of the subquery written from {@code open} to {@code close} is of its own tables. */
    private static boolean isApart(List<Token> t, int open, int close, Level level) {
        Subquery subquery = level.nested().apply(open, level);
        int from = from(t, open + 2, close);
        int stop = from < 0 ? close : clauseEnd(t, from, close, ReaggregationGuard.FROM_END);
        if (subquery == null || !isKeyword(t.get(open + 1), "select") || from >= 0 && t.subList(from, stop).stream().anyMatch(word -> isAny(word, Set.of("on", "lateral")) || isPunct(word, "("))) return false;
        List<Relation> own = subquery.level().relations();
        for (int i = open + 2; i < close; i++) {
            if (i == from) i = stop;
            if (i >= close) break;
            if (isSubquery(t, i)) return false;
            if (isOp(t.get(i), "::")) {
                i = Math.max(i, SqlFilters.castEnd(t, i, close) - 1);
                continue;
            }
            int last = SqlFilters.lastPart(t, i, close);
            if (last < 0 || last == i && (isWord(t, i, close) || isAny(t.get(i), ORDER_WORDS))) continue;
            String name = SqlRelation.identifier(t.get(last == i ? i : last - 2));
            if (own.stream().noneMatch(r -> isPunct(t.get(last - 1), ".") ? r.qualifier().equals(name) : r.has(name))) return false;
            i = last;
        }
        return true;
    }

    /** Whether every bare name of a value, a subquery's aside, is a column of one table, or may be none of a table not read. */
    private static boolean isPlaced(List<Token> t, int from, int to, List<Relation> relations) {
        return unplaced(t, from, to, relations).isEmpty();
    }

    /** The others: of each table that has one, which a {@code USING} merges, or of {@link #NOWHERE}. */
    private static Set<Column> unplaced(List<Token> t, int from, int to, List<Relation> relations) {
        Set<Column> unplaced = new LinkedHashSet<>();
        boolean open = relations.stream().anyMatch(r -> r.table() == null && (r.subquery() == null || r.subquery().outputs().stream().anyMatch(Output::isUntold)));
        for (int i = from; i < to; i++) {
            if (isSubquery(t, i)) i = close(t, i, to);
            if (isOp(t.get(i), "::")) {
                i = Math.max(i, SqlFilters.castEnd(t, i, to) - 1);
                continue;
            }
            int last = SqlFilters.lastPart(t, i, to);
            if (last != i) {
                i = Math.max(i, last);
                continue;
            }
            if (isNoName(t, i, to)) continue;
            String name = SqlRelation.identifier(t.get(i));
            List<Relation> holders = relations.stream().filter(r -> r.has(name)).toList();
            if (holders.size() > 1) holders.forEach(r -> unplaced.add(new Column(r, name)));
            else if (holders.isEmpty() && (relations.stream().anyMatch(r -> r.qualifier().equals(name)) || open && !isWord(t, i, to))) unplaced.add(new Column(NOWHERE, name));
        }
        return unplaced;
    }

    /** Whether the name at {@code i} is a word of the syntax, a function, a type or the field of an {@code EXTRACT}. */
    private static boolean isWord(List<Token> t, int i, int to) {
        return isNoName(t, i, to) || i + 1 < to && isKeyword(t.get(i + 1), "from") || SqlFilters.isSyntaxWord(t.get(i)) || SqlFilters.isValueKeyword(t.get(i).text(), t.get(i).quoted()) || isAny(t.get(i), VALUE_WORDS)
            || i > 0 && (isKeyword(t.get(i - 1), "as") || t.get(i - 1).kind() == Kind.STRING || t.get(i - 1).kind() == Kind.NUMBER && t.get(i - 1).end() == t.get(i).start());
    }

    /** A function's name, or the type of {@code DATE '2026-03-01'}. */
    private static boolean isNoName(List<Token> t, int i, int to) {
        return i + 1 < to && (isPunct(t.get(i + 1), "(") || t.get(i + 1).kind() == Kind.STRING);
    }

    /** A level to read what a column holds. */
    private static Level columnsOf(List<Relation> relations) {
        return Level.of(relations, null, (open, level) -> null);
    }

    /** {@code COALESCE(a.client, b.client)}, of columns alone. */
    private static boolean isCoalesce(List<Token> t, int from, int to, List<Relation> relations) {
        return "coalesce".equals(SqlFilters.calledFunction(t, from)) && close(t, from + 1, to) == to - 1
            && items(t, from + 1, to).stream().allMatch(item -> column(t, item[0], item[1], relations).isPresent());
    }

    /**
     * Whether one value of the first of {@code columns} that is there is one row of each one's table: the outer join asks that
     * they are equal. When it asks anything else, one value may have a row of each side, apart.
     */
    private static boolean holdsOneRowOfEach(List<Column> columns, Level level) {
        return columns.stream().skip(1).allMatch(c -> level.isSame(columns.getFirst(), c))
            && level.sides().stream().filter(side -> columns.stream().anyMatch(c -> side.relations().contains(c.relation()))
                && !columns.stream().allMatch(c -> side.relations().contains(c.relation()))).allMatch(side -> side.equal() && columns.containsAll(side.columns()));
    }

    /** The columns a value is written from; in a subquery, those it names by one of these tables, its own aside. */
    private static List<Column> named(List<Token> t, int from, int to, List<Relation> relations) {
        List<Column> named = new ArrayList<>();
        int opened = from;
        int subquery = from;
        for (int i = from; i < to; i++) {
            if (i >= subquery && isSubquery(t, i)) {
                opened = i;
                subquery = close(t, i, to);
            }
            int last = SqlFilters.lastPart(t, i, to);
            if (last < 0 || last == i && isNoName(t, i, to)) continue;
            boolean outer = i >= subquery || last > i && !isDeclared(t, i, opened, SqlRelation.identifier(t.get(last - 2)));
            if (outer) resolve(t, i, last, relations).ifPresent(named::add);
            i = last;
        }
        return named;
    }

    /** Whether a {@code SELECT} around the token at {@code i}, up to the subquery opened at {@code opened}, reads a relation called {@code name}. */
    private static boolean isDeclared(List<Token> t, int i, int opened, String name) {
        for (int at = i - 1; at >= opened; at--) {
            if (isPunct(t.get(at), ")")) at = SqlFilters.openingParen(t, at);
            else if (isPunct(t.get(at), "(")) {
                for (int k = at + 1; k < t.size() && !isPunct(t.get(k), ")"); k++) {
                    SqlRelation relation = isAny(t.get(k - 1), Set.of("from", "join")) || isPunct(t.get(k - 1), ",") ? SqlRelation.at(t, k) : null;
                    if (relation != null && relation.qualifier().equals(name)) return true;
                    if (isPunct(t.get(k), "(")) k = close(t, k, t.size());
                }
            }
        }
        return false;
    }

    /**
     * The days a metric's period column is kept between; {@code outer}: said by an outer join, of the rows its table is on. In one period it holds one value: {@code month >= '2026-03-01' AND
     * month < '2026-04-01'}, as the SQL prompt has a month written. The period is the one the column holds, {@link Held}.
     */
    private record Period(Map<Column, LocalDate> first, Map<Column, LocalDate> next, Map<Column, Join> outer) {

        /** Reads the one comparison written from {@code from} to {@code to}, when it is such a bound. */
        void bound(List<Token> t, int from, int to, List<Relation> relations, Join join) {
            for (int i = from + 1; i + 1 < to; i++) {
                if (isPunct(t.get(i), "(")) i = close(t, i, to);
                if (i + 1 >= to) return;
                if (isKeyword(t.get(i), "between")) {
                    int and = clauseEnd(t, i, to, Set.of("and"));
                    if (isKeyword(t.get(i - 1), "not") || and >= to) return;
                    bound(t, from, i, relations, join, day(t, i + 1, and), true);
                    bound(t, from, i, relations, join, after(day(t, and + 1, to)), false);
                    return;
                }
                boolean lower = isOp(t.get(i), ">=");
                boolean upTo = isOp(t.get(i), "<=");
                if (!lower && !upTo && !isOp(t.get(i), "<")) continue;
                LocalDate day = day(t, i + 1, to);
                bound(t, from, i, relations, join, upTo ? after(day) : day, lower);
                return;
            }
        }

        /** The day a period's start must come before to be {@code day} at most: each one is a day's start. */
        private static LocalDate after(LocalDate day) {
            return day == null ? null : day.plusDays(1);
        }

        private void bound(List<Token> t, int from, int to, List<Relation> relations, Join join, LocalDate day, boolean lower) {
            Optional<Column> column = column(t, from, to, relations);
            if (day == null || column.isEmpty() || join.full()) return;
            if (!join.kind().isEmpty()) {
                if (join.optional(column.get().relation()).isEmpty()) return;
                outer.put(column.get(), join);
            }
            if (lower) first.merge(column.get(), day, (a, b) -> a.isAfter(b) ? a : b);
            else next.merge(column.get(), day, (a, b) -> a.isBefore(b) ? a : b);
        }

        /** The columns kept in one period. */
        List<Column> kept() {
            return first.keySet().stream().filter(column -> {
                LocalDate day = first.get(column);
                LocalDate end = next.get(column);
                LocalDate one = switch (column.held().period()) {
                    case null -> null;
                    case "day" -> day.plusDays(1);
                    case "week" -> day.plusWeeks(1);
                    case "month" -> day.plusMonths(1);
                    case "quarter" -> day.plusMonths(3);
                    case "year" -> day.plusYears(1);
                    default -> null;
                };
                return end != null && one != null && !end.isAfter(one);
            }).toList();
        }
    }

    /** The day written from {@code from} to {@code to}, cast or not, some days or months away or not: {@code DATE '…' + INTERVAL '1 month'}; null for anything more. */
    private static LocalDate day(List<Token> t, int from, int to) {
        int brackets = brackets(t, from, to);
        int day = from + brackets;
        int end = to - brackets;
        if (end - day > 3 && t.get(end - 1).kind() == Kind.STRING && isKeyword(t.get(end - 2), "interval") && (isOp(t.get(end - 3), "+") || isOp(t.get(end - 3), "-")))
            return moved(day(t, day, end - 3), t.get(end - 1).text(), isOp(t.get(end - 3), "-"));
        if (day + 1 < end && isAny(t.get(day), Set.of("date", "timestamp"))) day++;
        if (day >= end || t.get(day).kind() != Kind.STRING || SqlFilters.castEnd(t, day + 1, end) != end) return null;
        try {
            String text = t.get(day).text().strip().replaceFirst("[ T]00:00(:00)?$", "");
            return text.length() == 10 ? LocalDate.parse(text) : null;
        } catch (DateTimeParseException notADay) {
            return null;
        }
    }

    private static LocalDate moved(LocalDate day, String interval, boolean back) {
        Matcher by = STEP.matcher(interval);
        if (day == null || !by.matches()) return null;
        long many = (back ? -1 : 1) * Long.parseLong(by.group(1));
        return switch (by.group(2).toLowerCase(Locale.ROOT)) {
            case "day" -> day.plusDays(many);
            case "week" -> day.plusWeeks(many);
            case "month" -> day.plusMonths(many);
            default -> day.plusYears(many);
        };
    }

    /** Each expression of the {@code GROUP BY} written from {@code from} to {@code end}; none without one. */
    private static List<int[]> grouped(List<Token> t, int from, int end) {
        for (int i = from; i + 1 < end; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, end);
            else if (isKeyword(t.get(i), "group") && isKeyword(t.get(i + 1), "by"))
                return items(t, i + 2, clauseEnd(t, i + 2, end, ReaggregationGuard.FROM_END));
        }
        return List.of();
    }

    /** What the commas from {@code from} to {@code to} separate, those of a list in brackets included. */
    static List<int[]> items(List<Token> t, int from, int to) {
        int brackets = brackets(t, from, to);
        List<int[]> items = new ArrayList<>();
        int start = from + brackets;
        int array = 0;   // ARRAY[1, 2] is one
        for (int i = start; i < to - brackets; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, to);
            else if (isOp(t.get(i), "[")) array++;
            else if (isOp(t.get(i), "]")) array--;
            else if (array == 0 && isPunct(t.get(i), ",")) {
                items.add(new int[] {start, i});
                start = i + 1;
            }
        }
        if (start < to - brackets) items.add(new int[] {start, to - brackets});
        return items;
    }

    /** The one column written from {@code from} to {@code to}, in brackets or not, or under a cast that keeps its values apart. */
    private static Optional<Column> column(List<Token> t, int from, int to, List<Relation> relations) {
        return written(t, from, to, relations).filter(Written::kept).map(Written::column);
    }

    /** The one column written from {@code from} to {@code to}, in brackets or not, cast or not, or the start of the period it already is. */
    private static Optional<Written> written(List<Token> t, int from, int to, List<Relation> relations) {
        int brackets = brackets(t, from, to);
        int start = from + brackets;
        int stop = to - brackets;
        int end = operandEnd(t, start, stop);
        Optional<List<Cast>> casts = end < 0 ? Optional.empty() : casts(t, end, stop);
        if (casts.isEmpty()) return Optional.empty();
        int name = SqlFilters.lastPart(t, start, end);
        Optional<Written> written;
        if (name < 0) {
            written = isPunct(t.get(start), "(") ? written(t, start, end, relations) : Optional.empty();
        } else if (name + 1 == end) {
            written = resolve(t, start, name, relations).map(column -> new Written(column, true));
        } else {
            List<int[]> arguments = items(t, name + 1, end);
            Cast cast = castTo(t, name, end);
            String function = SqlRelation.identifier(t.get(name));
            if (cast != null) written = written(t, name + 2, cast.from(), relations).map(w -> w.cast(cast));
            else if (arguments.size() != 2 || !Set.of("date_trunc", "to_char").contains(function)) written = Optional.empty();
            else {
                int[] of = arguments.get(function.equals("date_trunc") ? 1 : 0);
                int[] as = arguments.get(function.equals("date_trunc") ? 0 : 1);
                String unit = t.get(as[0]).kind() != Kind.STRING || as[1] - as[0] != 1 ? "" : function.equals("date_trunc") ? t.get(as[0]).text().toLowerCase(Locale.ROOT)
                    : FORMATS.getOrDefault(t.get(as[0]).text(), "");
                // date_trunc('month', m), to_char(m, 'YYYY-MM'): any two months are still two
                written = written(t, of[0], of[1], relations).filter(w -> w.kept() && held(t, of[0], of[1], columnsOf(relations)).isStartOf(unit));
            }
        }
        for (Cast cast : casts.get()) written = written.map(w -> w.cast(cast));
        return written;
    }

    /** The end of the operand written at {@code from}: a literal, what is in brackets, a call, a name; -1 for anything else. */
    private static int operandEnd(List<Token> t, int from, int to) {
        if (from >= to) return -1;
        if (isPunct(t.get(from), "(")) return close(t, from, to) + 1;
        if (t.get(from).kind() == Kind.STRING || t.get(from).kind() == Kind.NUMBER) return from + 1;
        int name = SqlFilters.lastPart(t, from, to);
        return name < 0 ? -1 : name + 1 < to && isPunct(t.get(name + 1), "(") ? close(t, name + 1, to) + 1 : name + 1;
    }

    /** A cast to {@code type}, what it casts ending at {@code from} and itself at {@code next}; {@code sized}: {@code varchar(3)}, which cuts. */
    private record Cast(String type, boolean sized, int from, int next) {}

    /** The casts written from {@code from} to {@code to}; empty when anything else is. */
    private static Optional<List<Cast>> casts(List<Token> t, int from, int to) {
        List<Cast> casts = new ArrayList<>();
        for (int i = from; i < to; i = casts.getLast().next()) {
            Cast cast = isOp(t.get(i), "::") ? cast(t, i, i + 1, to) : null;
            if (cast == null) return Optional.empty();
            casts.add(cast);
        }
        return Optional.of(casts);
    }

    /** The cast of what ends at {@code of} to the type written at {@code i}, null when none is: {@code numeric(12, 2)}, {@code timestamp with time zone}. */
    private static Cast cast(List<Token> t, int of, int i, int to) {
        int last = SqlFilters.lastPart(t, i, to);
        if (last < 0) return null;
        String name = SqlRelation.identifier(t.get(last));
        int next = last + 1;
        if (next < to && (name.equals("double") && isKeyword(t.get(next), "precision") || name.equals("character") && isKeyword(t.get(next), "varying")))
            name += " " + SqlRelation.identifier(t.get(next++));
        boolean sized = next < to && isPunct(t.get(next), "(");
        boolean one = !sized && Set.of("char", "character", "bit").contains(name);   // of one character
        if (sized) next = close(t, next, to) + 1;
        if (next + 2 < to && (isZone(t, next, "with") || isZone(t, next, "without"))) {
            name += isKeyword(t.get(next), "with") ? " with time zone" : " without time zone";
            next += 3;
        }
        return new Cast(Held.type(name), sized || one, of, next);
    }

    /** The cast the call at {@code name} is, {@code CAST(d AS date)} or {@code date(d)}; null when it is none. */
    private static Cast castTo(List<Token> t, int name, int end) {
        if (isKeyword(t.get(name), "date") && items(t, name + 1, end).size() == 1) return new Cast(Held.DATE, false, end - 1, end);
        if (!isKeyword(t.get(name), "cast")) return null;
        int as = clauseEnd(t, name + 2, end - 1, Set.of("as"));
        Cast cast = as + 1 < end ? cast(t, as, as + 1, end - 1) : null;
        return cast == null || cast.next() != end - 1 ? null : cast;
    }

    /** How many pairs of brackets hold everything from {@code from} to {@code to}. */
    private static int brackets(List<Token> t, int from, int to) {
        int pairs = 0;
        while (from + pairs < to - pairs && isPunct(t.get(from + pairs), "(")
                && close(t, from + pairs, to - pairs) == to - pairs - 1) pairs++;
        return pairs;
    }

    /** The name from {@code first} to {@code last} as a column of one of the tables; a bare one when a single table has it. */
    private static Optional<Column> resolve(List<Token> t, int first, int last, List<Relation> relations) {
        String column = SqlRelation.identifier(t.get(last));
        List<Relation> holders = last > first
            ? relations.stream().filter(r -> r.qualifier().equals(SqlRelation.identifier(t.get(last - 2)))).toList()
            : relations.stream().filter(r -> r.has(column)).toList();
        return holders.size() == 1 ? Optional.of(new Column(holders.getFirst(), column)) : Optional.empty();
    }

    /**
     * The columns whose values a sum adds, one of {@link #NOWHERE} for a name no table read has: what a {@code CASE} compares
     * chooses rows, it adds nothing.
     */
    private static List<Column> columns(List<Token> t, int from, int to, Level level) {
        List<Column> columns = new ArrayList<>();
        for (int i = from; i < to; i++) {
            if (isSubquery(t, i)) {
                if (i == 0 || !isAny(t.get(i - 1), Set.of("exists", "in", "any", "some", "all"))) columns.add(scalar(t, i, level));
                i = close(t, i, to);
            } else if (isKeyword(t.get(i), "case")) {
                while (i + 1 < to && !isKeyword(t.get(i + 1), "when")) i++;
            } else if (isKeyword(t.get(i), "when")) {
                while (i < to && !isKeyword(t.get(i), "then")) i++;
            } else if (isAny(t.get(i), CALL_ENDS) && i + 1 < to && (isPunct(t.get(i + 1), "(") || isKeyword(t.get(i + 1), "group"))) {
                i = isKeyword(t.get(i + 1), "group") ? i + 4 : close(t, i + 1, to);   // WITHIN GROUP (ORDER BY x): x is read next
            } else if (isOp(t.get(i), "::")) {
                i = Math.max(i, SqlFilters.castEnd(t, i, to) - 1);
            } else if (t.get(i).kind() == Kind.IDENT) {
                int last = SqlFilters.lastPart(t, i, to);
                if (last + 1 < to && isPunct(t.get(last + 1), "(")) continue;   // a function: its arguments are read next
                int first = i;
                i = last;
                Optional<Column> column = resolve(t, first, last, level.relations());
                if (column.isPresent()) columns.add(column.get());
                else if (last > first ? !isOuter(t, first, last, level) : !isWord(t, first, to)) columns.add(new Column(NOWHERE, SqlRelation.identifier(t.get(last))));
            }
        }
        return columns;
    }

    /** Whether the name from {@code first} to {@code last} is of a table of the query around: one value here. */
    private static boolean isOuter(List<Token> t, int first, int last, Level level) {
        for (Level around = level.outer(); around != null; around = around.outer()) if (resolve(t, first, last, around.relations()).isPresent()) return true;
        return false;
    }

    /** The subquery whose text goes from {@code from} to {@code to}; null when it is not read, nor while it is: a name that reads itself. */
    private static Subquery subquery(List<Token> t, int from, int to, SchemaCard card, Reading read, Level outer) {
        read.around().putIfAbsent(from, outer);
        Optional<Subquery> known = read.subqueries().putIfAbsent(from, Optional.empty());
        if (known != null) return known.orElse(null);
        Subquery subquery = asWritten(t, from, to, card, read, outer);
        read.subqueries().put(from, Optional.ofNullable(subquery));
        return subquery;
    }

    private static Subquery asWritten(List<Token> t, int from, int to, SchemaCard card, Reading known, Level outer) {
        if (from < to && isKeyword(t.get(from), "values") && clauseEnd(t, from, to, SET_OPERATION) == to) return values(t, from, to, nothing(t, card, known, outer));
        List<int[]> parts = parts(t, from, to);
        if (parts == null) return new Subquery(Level.nothing(), List.of(Output.UNTOLD), List.of(), false, false);
        if (parts.isEmpty()) return null;
        int start = parts.getFirst()[0] + 1;
        int end = parts.getFirst()[1];
        boolean bracket = isPunct(t.get(start - 1), "(");
        if (parts.size() == 1 && bracket) return asWritten(t, start, end - 1, card, known, outer);
        if (parts.size() > 1) {   // each row once over all its columns, unless the last operation keeps the doubles
            List<List<Output>> given = new ArrayList<>();
            List<Subquery> read = new ArrayList<>();
            for (int[] part : parts) {
                Subquery inside = asWritten(t, part[0], part[1], card, known, outer);
                read.add(inside);
                given.add(inside == null ? List.of(Output.UNTOLD) : inside.outputs());
                if (given.getLast().size() > MOST_OUTPUTS) return null;
            }
            List<Output> names = IntStream.range(0, given.getFirst().size()).mapToObj(i -> new Output(given.getFirst().get(i).name(), null, null, "", held(given, i))).toList();
            int last = -1;   // the operation done last: INTERSECT comes before the others, wherever it is written
            for (int i = clauseEnd(t, parts.getFirst()[1], to, SET_OPERATION); i < to; i = clauseEnd(t, i + 1, to, SET_OPERATION))
                if (last < 0 || !isKeyword(t.get(i), "intersect") || isKeyword(t.get(last), "intersect")) last = i;
            boolean doubles = last + 1 < t.size() && isKeyword(t.get(last + 1), "all");
            return new Subquery(Level.nothing(), names, doubles ? List.of() : List.of(names), false, false, read, false);
        }
        int read = from(t, start, end);
        List<int[]> groups = read < 0 ? List.of() : grouped(t, read, end);
        boolean oneRow = read < 0 || groups.isEmpty() && aggregates(t, start, read) || isLimitedToOne(t, read, end);
        Optional<Level> found = level(t, start, end, card, known, outer);
        Level level = found.orElseGet(() -> unread(t, start, end, card, known, outer));
        List<Output> outputs = outputs(t, start, read < 0 ? end : read, level);
        if (outputs.size() > MOST_OUTPUTS) return null;
        boolean distinct = start < end && isKeyword(t.get(start), "distinct");
        if (found.isEmpty() && (distinct || !groups.isEmpty())) return null;   // its columns are of tables not read
        boolean several = givesRows(t, start, read < 0 ? end : read);
        oneRow &= !several || isLimitedToOne(t, start, end);
        List<List<Output>> apart = several ? new ArrayList<>() : new ArrayList<>(numbered(t, start, read < 0 ? end : read, outputs, level));
        if (!several && !groups.isEmpty() && groups.stream().noneMatch(g -> isAny(t.get(g[0]), TOTALS))) apart.add(groups.stream().map(g -> group(t, g[0], g[1], outputs, level)).toList());
        if (distinct) {
            boolean on = start + 2 < end && isKeyword(t.get(start + 1), "on") && isPunct(t.get(start + 2), "(");
            apart.add(!on ? outputs : items(t, start + 2, close(t, start + 2, end) + 1).stream()
                .map(g -> group(t, g[0], g[1], outputs, level)).toList());
        }
        boolean rows = found.isPresent() && groups.isEmpty();
        return new Subquery(level, outputs, apart, rows && !several, oneRow, List.of(), rows && several);
    }

    /**
     * The parts of a query, past the {@code WITH} it may start with, each from its {@code SELECT} or its bracket; one, unless
     * a {@code UNION} joins them. Empty when it has none, null when one is neither: a {@code VALUES}.
     */
    private static List<int[]> parts(List<Token> t, int from, int to) {
        int first = from;
        while (first < to && !isKeyword(t.get(first), "select") && !(isPunct(t.get(first), "(") && (first == from || isPunct(t.get(first - 1), ")")))) {
            if (isAny(t.get(first), SET_OPERATION)) return null;
            first = isPunct(t.get(first), "(") ? close(t, first, to) + 1 : first + 1;
        }
        List<int[]> parts = new ArrayList<>();
        for (int start = first; start < to; ) {
            boolean bracket = isPunct(t.get(start), "(");
            if (!bracket && !isKeyword(t.get(start), "select")) return null;
            int next = clauseEnd(t, start + (bracket ? 0 : 1), to, SET_OPERATION);
            parts.add(new int[] {start, bracket ? close(t, start, to) + 1 : next});
            start = next + 1;
            if (start < to && isAny(t.get(start), Set.of("all", "distinct"))) start++;
            if (next < to && start >= to) return null;
        }
        return parts;
    }

    /** What the column at {@code place} holds when every part of a {@code UNION} tells the same of it. */
    private static Held held(List<List<Output>> parts, int place) {
        List<Held> held = new ArrayList<>();
        for (List<Output> part : parts) {
            if (place >= part.size() || part.subList(0, place + 1).stream().anyMatch(Output::isUntold)) return Held.UNTOLD;
            held.add(part.get(place).held());
        }
        return Held.common(held);
    }

    /** {@code ROW_NUMBER() OVER (PARTITION BY client …) AS rn}: one row per customer and number. */
    private static List<List<Output>> numbered(List<Token> t, int from, int to, List<Output> outputs, Level level) {
        List<List<Output>> numbered = new ArrayList<>();
        for (int i = from; i + 4 < to; i++) {
            if (!"row_number".equals(SqlFilters.calledFunction(t, i)) || !isKeyword(t.get(i + 3), "over") || !isPunct(t.get(i + 4), "(")) continue;
            int close = close(t, i + 4, to);
            int alias = close + 1 < to && isKeyword(t.get(close + 1), "as") ? close + 2 : close + 1;
            String name = alias < to && t.get(alias).kind() == Kind.IDENT ? SqlRelation.identifier(t.get(alias)) : "row_number";
            List<Output> apart = new ArrayList<>(List.of(new Output(name, null)));
            if (i + 6 < close && isKeyword(t.get(i + 5), "partition"))
                items(t, i + 7, clauseEnd(t, i + 7, close, Set.of("order", "rows", "range", "groups")))
                    .forEach(p -> apart.add(group(t, p[0], p[1], outputs, level)));
            numbered.add(apart);
        }
        return numbered;
    }

    /** What the {@code SELECT} list written from {@code from} to {@code to} gives. */
    private static List<Output> outputs(List<Token> t, int from, int to, Level level) {
        int start = from;
        if (start < to && isKeyword(t.get(start), "all")) start++;
        if (start < to && isKeyword(t.get(start), "distinct"))
            start = start + 2 < to && isKeyword(t.get(start + 1), "on") ? close(t, start + 2, to) + 1 : start + 1;
        List<Output> outputs = new ArrayList<>();
        int read = from(t, start, to);
        int listEnd = read >= 0 ? read : start;
        if (read < 0) while (listEnd < to && (!isAny(t.get(listEnd), ReaggregationGuard.FROM_END) || isKeyword(t.get(listEnd - 1), "within")))
            listEnd = isPunct(t.get(listEnd), "(") ? close(t, listEnd, to) + 1 : listEnd + 1;
        for (int[] item : items(t, start, listEnd)) {
            int last = item[1] - 1;
            if (isOp(t.get(last), "*")) {
                String of = last > item[0] ? SqlRelation.identifier(t.get(last - 2)) : null;
                List<Relation> given = level.relations().stream().filter(r -> of == null || r.qualifier().equals(of)).toList();
                if (given.isEmpty()) outputs.add(Output.UNTOLD);
                given.stream().flatMap(MultipliedSumGuard::all).forEach(outputs::add);
                continue;
            }
            boolean named = last > item[0] && t.get(last).kind() == Kind.IDENT && !isPunct(t.get(last - 1), ".")
                && t.get(last - 1).kind() != Kind.OP && !isAny(t.get(last), NO_COLUMN)
                && !(isAny(t.get(last), TYPE_ENDS) && isAny(t.get(last - 1), TYPE_STARTS));
            int end = !named ? item[1] : isKeyword(t.get(last - 1), "as") ? last - 1 : last;
            Output value = value(t, item[0], end, level);
            outputs.add(new Output(named ? SqlRelation.identifier(t.get(last)) : value.name(), value.column(), value.from(), value.text(), value.held(), value.terms()));
        }
        return outputs;
    }

    /** What a {@code *} gives of {@code relation}: of a table, the columns of its card, which may not be all it has. */
    private static Stream<Output> all(Relation relation) {
        if (relation.subquery() != null)
            return relation.subquery().outputs().stream().map(o -> o.isUntold() ? o : given(relation, o.name()));
        Stream<String> names = relation.table() == null ? Stream.empty() : relation.table().columns().stream().map(SchemaCard.Column::name);
        return Stream.concat(Stream.of(Output.UNTOLD), names.map(name -> given(relation, name)));
    }

    private static Output given(Relation relation, String name) {
        Column column = new Column(relation, name);
        return new Output(name, column, List.of(column), name, column.held(), List.of(Term.of(column)));
    }

    /** What a {@code GROUP BY} or a {@code PARTITION BY} names: by its place, its name, or written again as the {@code SELECT} has it. */
    private static Output group(List<Token> t, int from, int to, List<Output> outputs, Level level) {
        if (to - from == 1 && t.get(from).kind() == Kind.NUMBER) {
            String place = t.get(from).text();
            int at = place.matches("[1-9]\\d{0,2}") ? Integer.parseInt(place) : 0;
            return at > 0 && at <= outputs.size() && outputs.subList(0, at).stream().noneMatch(Output::isUntold) ? outputs.get(at - 1) : new Output("", place);
        }
        Output value = value(t, from, to, level);
        Output unnamed = new Output("", value.column(), value.from(), value.text(), value.held());
        if (value.column() != null) return unnamed;   // the table's, whatever the SELECT names so
        return outputs.stream().filter(o -> to - from == 1 && o.name().equals(value.name()) || o.text().equals(value.text()))
            .findFirst().orElse(unnamed);
    }

    /** The expression written from {@code from} to {@code to}; named as PostgreSQL names a column or a call. */
    private static Output value(List<Token> t, int from, int to, Level level) {
        Optional<Column> column = column(t, from, to, level.relations());
        String name = nameOf(t, from, to);
        StringBuilder text = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (t.get(i).kind() != Kind.IDENT) text.append(t.get(i).kind()).append(t.get(i).text()).append(' ');
            else if (i + 1 < to && isPunct(t.get(i + 1), ".")) i++;
            else text.append(SqlRelation.identifier(t.get(i))).append(' ');
        }
        return new Output(name, column.orElse(null), column.map(List::of).orElseGet(() -> read(t, from, to, level.relations())), text.toString(),
            held(t, from, to, level), isTotal(t, from, to) ? List.of(Term.CONSTANT) : terms(t, from, to, level));
    }

    /** The name PostgreSQL gives an expression without an alias: of a column or a call, cast or not; empty for any other, {@code lu + 1}. */
    private static String nameOf(List<Token> t, int from, int to) {
        int brackets = brackets(t, from, to);
        int start = from + brackets;
        int stop = to - brackets;
        int end = operandEnd(t, start, stop);
        if (end < 0) return "";
        int name = SqlFilters.lastPart(t, start, end);
        boolean call = name >= 0 && name + 1 < end;
        if (casts(t, call ? windowEnd(t, end, stop) : end, stop).isEmpty()) return "";
        if (name < 0) return isPunct(t.get(start), "(") ? nameOf(t, start, end) : "";
        Cast cast = call && isKeyword(t.get(name), "cast") ? castTo(t, name, end) : null;
        return cast != null ? nameOf(t, name + 2, cast.from()) : SqlRelation.identifier(t.get(name));
    }

    /** What follows a call that ends at {@code end} and is part of it: {@code FILTER (…)}, {@code WITHIN GROUP (…)}, {@code OVER (…)}. */
    private static int windowEnd(List<Token> t, int end, int to) {
        while (end + 1 < to && isAny(t.get(end), CALL_ENDS)) {
            int next = isKeyword(t.get(end), "within") && end + 2 < to ? end + 2 : end + 1;
            end = isPunct(t.get(next), "(") ? close(t, next, to) + 1 : next + 1;
        }
        return end;
    }

    /**
     * What the expression written from {@code from} to {@code to} holds, as PostgreSQL types it. Its operands are
     * taken one by one, those of {@code * / %} before those of {@code + -}.
     */
    private static Held held(List<Token> t, int from, int to, Level level) {
        int brackets = brackets(t, from, to);
        int start = from + brackets;
        int stop = to - brackets;
        if (start >= stop) return Held.UNTOLD;
        if (start > 0 && isQuery(t, start - 1)) {
            Subquery one = level.nested().apply(start - 1, level);
            return one == null || one.outputs().size() != 1 ? Held.UNTOLD : one.outputs().getFirst().held();
        }
        List<Integer> signs = new ArrayList<>();
        boolean text = false;
        boolean matches = false;
        boolean untold = false;
        for (int i = start; i < stop; i++) {
            Token token = t.get(i);
            if (isPunct(token, "(")) i = close(t, i, stop);
            else if (isKeyword(token, "case")) i = caseEnd(t, i, stop);
            else if (isAny(token, TESTS) || isAny(token, LOGIC)) return Held.of(Held.BOOLEAN);
            else if (numberEnd(t, i, stop) > i) i = numberEnd(t, i, stop) - 1;
            else if (token.kind() == Kind.OP && !isOp(token, "::")) {
                String operator = operator(t, i, stop);
                boolean before = i > start && t.get(i - 1).kind() != Kind.OP;
                if (before && COMPARISONS.contains(operator)) return Held.of(Held.BOOLEAN);
                if (before && SIGNS.contains(operator)) signs.add(i);
                else if (before && operator.equals("||")) text = true;
                else if (before && MATCHES.contains(operator)) matches = true;
                else if (!operator.equals("+") && !operator.equals("-")) untold = true;
                i += (int) t.subList(i, stop).stream().takeWhile(o -> o.end() <= token.start() + operator.length()).count() - 1;
            }
        }
        if (untold || text && matches) return Held.UNTOLD;
        if (text || matches) return Held.of(text ? Held.TEXT : Held.BOOLEAN);
        signs.add(stop);
        Held sum = null;
        Held term = null;
        String adds = null;
        String times = null;
        int termStart = start;
        int at = start;
        for (int sign : signs) {
            Held operand = operand(t, at, sign, level);
            term = times == null ? operand : term.with(times, operand, "");
            at = sign + 1;
            times = sign < stop ? t.get(sign).text() : "+";
            if (!times.equals("+") && !times.equals("-")) continue;
            sum = sum == null ? term : sum.with(adds, term, sign == termStart + 2 && isKeyword(t.get(termStart), "interval") ? t.get(termStart + 1).text() : "");
            adds = times;
            times = null;
            termStart = at;
        }
        return sum;
    }

    /**
     * The operator written at {@code i}, whose characters the lexer gives one by one: {@code |/}, {@code <->}. As PostgreSQL
     * does, a sign after one of arithmetic or a comparison is the next operand's: {@code 2*-1}.
     */
    private static String operator(List<Token> t, int i, int to) {
        StringBuilder run = new StringBuilder(t.get(i).text());
        for (int next = i + 1; next < to && t.get(next).kind() == Kind.OP && !isOp(t.get(next), "::") && t.get(next).start() == t.get(next - 1).end(); next++)
            run.append(t.get(next).text());
        if (run.chars().noneMatch(c -> "~!@#%^&|`?".indexOf(c) >= 0))
            while (run.length() > 1 && "+-".indexOf(run.charAt(run.length() - 1)) >= 0) run.setLength(run.length() - 1);
        return run.toString();
    }

    /** The end of the number written at {@code i}, in several tokens for {@code .5} and {@code 1.5e-3}; {@code i} when none is. */
    private static int numberEnd(List<Token> t, int i, int to) {
        int end = isPunct(t.get(i), ".") ? i + 1 : i;
        if (end >= to || t.get(end).kind() != Kind.NUMBER) return i;
        end++;
        if (end >= to || t.get(end).kind() != Kind.IDENT || t.get(end).quoted() || t.get(end).start() != t.get(end - 1).end()) return end;
        if (t.get(end).text().matches("[eE]\\d+")) return end + 1;
        boolean signed = isKeyword(t.get(end), "e") && end + 2 < to && (isOp(t.get(end + 1), "-") || isOp(t.get(end + 1), "+")) && t.get(end + 2).kind() == Kind.NUMBER;
        return signed ? end + 3 : end;
    }

    /** The same of one operand: a literal, a column, a call, what is in brackets, a {@code CASE}; cast or not, in a time zone or not. */
    private static Held operand(List<Token> t, int from, int to, Level level) {
        int start = from;
        while (start < to && (isOp(t.get(start), "-") || isOp(t.get(start), "+"))) start++;
        if (start >= to) return Held.UNTOLD;
        int zone = -1;
        for (int i = start; i < to; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, to);
            else if (isKeyword(t.get(i), "case")) i = caseEnd(t, i, to);
            else if (i > start && isZone(t, i, "at")) zone = i;
        }
        if (zone > 0) return operand(t, start, zone, level).turned();
        Token first = t.get(start);
        Cast typed = cast(t, start, start, to);
        boolean literal = typed != null && typed.next() < to && t.get(typed.next()).kind() == Kind.STRING;   // DATE '2026-03-01'
        boolean cases = isKeyword(first, "case");
        int number = numberEnd(t, start, to);
        int end = literal ? typed.next() + 1 : cases ? caseEnd(t, start, to) + 1 : number > start ? number : operandEnd(t, start, to);
        if (end < 0) return Held.UNTOLD;
        Held held;
        int name = SqlFilters.lastPart(t, start, end);
        if (literal) {
            held = Held.literal(typed.type(), t.get(typed.next()).text());
            while (typed.type().equals(Held.INTERVAL) && end < to && t.get(end).kind() == Kind.IDENT) end++;   // INTERVAL '1' DAY
        } else if (cases) held = cases(t, start, end, level);
        else if (number > start) held = Held.number(number > start + 1 ? "" : first.text());
        else if (isPunct(first, "(")) held = held(t, start, end, level);
        else if (first.kind() == Kind.STRING || isKeyword(first, "null")) held = Held.of(Held.LITERAL);
        else if (name + 1 < end) {
            held = isKeyword(t.get(Math.min(end, to - 1)), "within") ? within(t, name, end, to, level) : called(t, name, end, level);
            end = windowEnd(t, end, to);
        } else if (name == start && SqlFilters.isValueKeyword(first.text(), first.quoted())) held = Held.of(SqlRelation.identifier(first), List.of());
        else held = column(t, start, name, level);
        List<Cast> casts = casts(t, end, to).orElse(null);
        if (casts == null) return Held.UNTOLD;
        if (first.kind() == Kind.STRING && !casts.isEmpty() && !casts.getFirst().sized()) {   // '2026-03-01'::date
            held = Held.literal(casts.getFirst().type(), first.text());
            casts = casts.subList(1, casts.size());
        }
        for (Cast cast : casts) held = cast.sized() ? Held.of(cast.type()) : held.cast(cast.type());
        return start > from ? held.signed() : held;
    }

    /**
     * The same of the name from {@code first} to {@code last}: a bare one several tables have is the one a {@code USING} makes
     * of them; a qualified one of no table here is of the query around.
     */
    private static Held column(List<Token> t, int first, int last, Level level) {
        Optional<Column> column = resolve(t, first, last, level.relations());
        if (column.isPresent()) return column.get().held();
        String name = SqlRelation.identifier(t.get(last));
        if (last == first) {
            List<Held> held = level.relations().stream().filter(r -> r.has(name)).map(r -> new Column(r, name).held()).toList();
            return held.isEmpty() ? Held.UNTOLD : Held.common(held);
        }
        String qualifier = SqlRelation.identifier(t.get(last - 2));
        boolean here = level.outer() == null || level.relations().stream().anyMatch(r -> r.qualifier().equals(qualifier));
        return here ? Held.UNTOLD : column(t, first, last, level.outer());
    }

    /** The same of {@code percentile_disc(0.5) WITHIN GROUP (ORDER BY x)}: one of the values of {@code x}, or one between two. */
    private static Held within(List<Token> t, int name, int end, int to, Level level) {
        int open = end + 2;
        if (open + 2 >= to || !isPunct(t.get(open), "(") || !isKeyword(t.get(open + 1), "order")) return Held.UNTOLD;
        Held ordered = held(t, open + 3, clauseEnd(t, open + 3, close(t, open, to), Set.of("asc", "desc", "nulls", "using")), level);
        return switch (SqlRelation.identifier(t.get(name))) {
            case "percentile_disc", "mode" -> ordered;
            case "percentile_cont" -> ordered.between();
            default -> Held.UNTOLD;
        };
    }

    /** The same of the call at {@code name}, whose bracket closes before {@code end}. */
    private static Held called(List<Token> t, int name, int end, Level level) {
        Cast cast = castTo(t, name, end);
        if (cast != null) return cast.sized() ? Held.of(cast.type()) : held(t, name + 2, cast.from(), level).cast(cast.type());
        String function = SqlFilters.calledFunction(t, name);
        if (function == null) return Held.UNTOLD;
        List<Held> arguments = new ArrayList<>();
        List<int[]> items = items(t, name + 1, end);
        for (int[] item : items) {
            int stop = clauseEnd(t, item[0], item[1], Set.of("order"));
            arguments.add(held(t, isAny(t.get(item[0]), Set.of("distinct", "all")) ? item[0] + 1 : item[0], stop, level));
            if (stop < item[1]) break;   // string_agg(x, ',' ORDER BY a, b)
        }
        if (!function.equals("date_trunc")) return Held.of(function, arguments);
        if (items.size() == 3) return Held.of(Held.TIMESTAMPTZ);   // the days of a zone it names, not the session's
        if (items.size() != 2 || t.get(items.getFirst()[0]).kind() != Kind.STRING) return Held.UNTOLD;
        return arguments.getLast().truncated(t.get(items.getFirst()[0]).text().toLowerCase(Locale.ROOT));
    }

    /** The same of the {@code CASE} written from {@code from} to {@code end}: what its {@code THEN} and its {@code ELSE} give. */
    private static Held cases(List<Token> t, int from, int end, Level level) {
        List<Held> values = branches(t, from, end).stream().map(branch -> held(t, branch.value(), branch.end(), level)).toList();
        return values.isEmpty() ? Held.UNTOLD : Held.common(values);
    }

    /** A value a {@code CASE} gives, written from {@code value} to {@code end}, and its condition from {@code when} to {@code then}; -1 for the {@code ELSE}. */
    private record Branch(int when, int then, int value, int end) {}

    private static List<Branch> branches(List<Token> t, int from, int end) {
        List<Branch> branches = new ArrayList<>();
        int when = -1;
        int then = -1;
        int value = -1;
        for (int i = from + 1; i < end; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, end);
            else if (isKeyword(t.get(i), "case")) i = caseEnd(t, i, end);
            else if (i == end - 1 || isAny(t.get(i), Set.of("when", "then", "else"))) {
                if (value > 0) branches.add(new Branch(when, then, value, i));
                value = isKeyword(t.get(i), "when") ? -1 : i + 1;
                then = i;
                if (!isKeyword(t.get(i), "then")) when = isKeyword(t.get(i), "when") ? i + 1 : -1;
            }
        }
        return branches;
    }

    /** {@code AT TIME ZONE}, {@code WITH TIME ZONE} or {@code WITHOUT TIME ZONE}, written at {@code i}. */
    private static boolean isZone(List<Token> t, int i, String word) {
        return i + 2 < t.size() && isKeyword(t.get(i), word) && isKeyword(t.get(i + 1), "time") && isKeyword(t.get(i + 2), "zone");
    }

    /** The columns an expression is computed from; null when one is not told, or when an aggregate, a window or a {@code random()} gives it. */
    private static List<Column> read(List<Token> t, int from, int to, List<Relation> relations) {
        if (isVolatile(t, from, to)) return null;
        List<Column> columns = new ArrayList<>();
        for (int i = from; i < to; i++) {
            if (isSubquery(t, i) || isKeyword(t.get(i), "over") || aggregates(t, i, i + 1)) return null;
            if (isOp(t.get(i), "::")) {
                i = Math.max(i, SqlFilters.castEnd(t, i, to) - 1);
            } else if (t.get(i).kind() == Kind.IDENT && !SqlFilters.isSyntaxWord(t.get(i)) && !isAny(t.get(i), NO_COLUMN)) {
                int last = SqlFilters.lastPart(t, i, to);
                if (last + 1 < to && isPunct(t.get(last + 1), "(")) {   // a function: its arguments are read next
                    i = last;
                    continue;
                }
                Optional<Column> column = resolve(t, i, last, relations);
                if (column.isEmpty() && last == i && isWord(t, i, to) && !holds(relations, t.get(i))) continue;   // EXTRACT(YEAR FROM jour)
                if (column.isEmpty()) return null;
                columns.add(column.get());
                i = last;
            }
        }
        return columns;
    }

    private static boolean holds(List<Relation> relations, Token name) {
        return relations.stream().anyMatch(r -> r.has(SqlRelation.identifier(name)));
    }

    /** Whether a function of the {@code SELECT} list gives several rows for one: {@code unnest(…)}. */
    private static boolean givesRows(List<Token> t, int from, int to) {
        for (int i = from; i < to; i++) {
            if (isSubquery(t, i)) i = close(t, i, to);
            String function = SqlFilters.calledFunction(t, i);
            if (function != null && ROWS.matcher(function).matches()) return true;
        }
        return false;
    }

    /** {@code LIMIT 1}, {@code FETCH FIRST ROW ONLY}; never {@code LIMIT 1 + 1} nor {@code WITH TIES}. */
    private static boolean isLimitedToOne(List<Token> t, int from, int end) {
        for (int i = from; i + 1 < end; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, end);
            else if (isKeyword(t.get(i), "limit"))
                return t.get(i + 1).text().equals("1") && (i + 2 >= end || isKeyword(t.get(i + 2), "offset"));
            else if (isKeyword(t.get(i), "fetch")) {
                int rows = i + 2 < end && t.get(i + 2).text().equals("1") ? i + 3 : i + 2;
                return rows + 1 < end && isAny(t.get(rows), Set.of("row", "rows")) && isKeyword(t.get(rows + 1), "only");
            }
        }
        return false;
    }

    /** Whether an aggregate over the subquery's rows starts from {@code from} to {@code to}; over a window, each row keeps its own. */
    private static boolean aggregates(List<Token> t, int from, int to) {
        for (int i = from; i < to; i++) {
            if (isSubquery(t, i)) {
                i = close(t, i, t.size());
                continue;
            }
            String function = SqlFilters.calledFunction(t, i);
            if (function == null || !AGGREGATE.contains(function)) continue;
            int next = close(t, i + 1, t.size()) + 1;
            if (next + 1 < t.size() && isKeyword(t.get(next), "filter")) next = close(t, next + 1, t.size()) + 1;
            if (next >= t.size() || !isKeyword(t.get(next), "over")) return true;
        }
        return false;
    }

    /** The {@code END} of the {@code CASE} at {@code i}, those inside it read; the last token before {@code to} without one. */
    private static int caseEnd(List<Token> t, int i, int to) {
        int depth = 0;
        for (int at = i; at < to; at++) {
            if (isKeyword(t.get(at), "case")) depth++;
            else if (isKeyword(t.get(at), "end") && --depth == 0) return at;
        }
        return to - 1;
    }

    /** The {@code FROM} of the {@code SELECT}, at its own depth; never the one of {@code IS DISTINCT FROM}. */
    static int from(List<Token> t, int start, int end) {
        for (int i = start; i < end; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, end);
            else if (isKeyword(t.get(i), "from") && !(i > start && isKeyword(t.get(i - 1), "distinct"))) return i;
        }
        return -1;
    }

    /** Where a join's condition ends: at the next relation. */
    static int conditionEnd(List<Token> t, int start, int stop) {
        for (int i = start; i < stop; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, stop);
            else if (isPunct(t.get(i), ",") || isPunct(t.get(i), ")") || isKeyword(t.get(i), "natural") || isJoinWord(t, i, stop)) return i;
        }
        return stop;
    }

    /** A word that opens a join; {@code left(…)} and {@code right(…)} are functions. */
    private static boolean isJoinWord(List<Token> t, int i, int stop) {
        return isAny(t.get(i), JOIN_WORD) && !(i + 1 < stop && isPunct(t.get(i + 1), "(") && !isKeyword(t.get(i), "join"));
    }

    /** The first of {@code words} at this depth from {@code start}, or the bracket that closes it, or {@code end}. */
    static int clauseEnd(List<Token> t, int start, int end, Set<String> words) {
        for (int i = start; i < end; i++) {
            if (isPunct(t.get(i), "(")) i = close(t, i, end);
            else if (isPunct(t.get(i), ")") || isAny(t.get(i), words)) return i;
        }
        return end;
    }

    private static boolean isSubquery(List<Token> t, int i) {
        return isPunct(t.get(i), "(") && i + 1 < t.size()
            && (isKeyword(t.get(i + 1), "select") || isKeyword(t.get(i + 1), "with"));
    }

    /** The same where a relation is written: {@code ((SELECT …) UNION …)} too, never {@code ((SELECT …) a JOIN b …)}. */
    private static boolean isQuery(List<Token> t, int i) {
        if (isSubquery(t, i)) return true;
        if (!isPunct(t.get(i), "(") || i + 1 >= t.size() || !isPunct(t.get(i + 1), "(") || !isQuery(t, i + 1)) return false;
        int next = close(t, i + 1, t.size()) + 1;
        return next < t.size() && (isPunct(t.get(next), ")") || isAny(t.get(next), SET_OPERATION));
    }

    /** The bracket that closes the one at {@code open}, or the last token before {@code end} when none does. */
    private static int close(List<Token> t, int open, int end) {
        int close = SqlFilters.matchingParen(t, open);
        return close < 0 || close >= end ? end - 1 : close;
    }
}
