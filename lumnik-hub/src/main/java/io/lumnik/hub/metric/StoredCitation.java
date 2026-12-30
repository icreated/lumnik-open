package io.lumnik.hub.metric;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.common.text.Text;
import io.lumnik.hub.metric.AcrossColumns.Role;
import io.lumnik.hub.metric.MetricValidator.Validated;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What one compilation of a metric says of itself ({@code core.metric_definition.citation}, written by
 * {@link MetricCompiler#citation}), read in one place: the card builds its entry from it, the Ask its citation (#2150).
 * {@code description} and {@code grain} are null when the metric has none; {@code grouped} is null when the citation
 * predates it (unknown). A measure's {@code unit} is null for a count or a date. {@code across} is empty when the
 * metric declares none (the key is then absent, #2161); so is {@code overTime} (#2248), {@code periods} (#2304) and
 * {@code durations} (#2330). {@code rules}: what its compilation did that an earlier hub's did not ({@link CompiledRules}).
 * The JSON of a materialised metric also holds {@code computes}, a hash of its SQL that only
 * {@link MetricViewCompiler#sameDefinition} reads (#2839).
 */
public record StoredCitation(String title, String description, Grain grain, Boolean grouped, List<Measure> measures,
                             List<AcrossEntry> across, List<OverTimeEntry> overTime, List<PeriodsEntry> periods,
                             List<CitedDuration> durations, List<String> rules) {

    public StoredCitation {
        durations = durations == null ? List.of() : List.copyOf(durations);
        rules = rules == null ? List.of() : List.copyOf(rules);
    }

    /**
     * One {@code spec.durations} entry (#2330), as written: its name, its {@code from} and {@code to} columns, what an
     * open line means ({@code open}, null for a mode this hub does not know), the entity's zone, and its rule in words.
     */
    public record CitedDuration(String name, String from, String to, Durations.Open open, String zone,
                                String definition) {}

    /**
     * The clauses the durations {@code names} add to words (#2330): {@code ; <name> = <rule>} for each, once, in
     * declared order, as a definition ends with them; empty for none. A name the citation does not hold says nothing.
     */
    public String durationClauses(Collection<String> names) {
        return durationsNamed(names).map(d -> MetricCompiler.durationClause(d.name(), d.definition()))
            .collect(Collectors.joining());
    }

    /** The same durations, each a definition's part (#2362): {@code <name> = <rule>}. */
    private List<String> durationParts(Collection<String> names) {
        return durationsNamed(names).map(d -> MetricCompiler.durationPart(d.name(), d.definition())).toList();
    }

    /** The durations {@code names} holds, in declared order: what a definition's clauses and its parts both say. */
    private Stream<CitedDuration> durationsNamed(Collection<String> names) {
        return durations.stream().filter(d -> names.contains(d.name()));
    }

    /**
     * One {@code spec.periods} entry (#2304), as its readers use it: its name, its rule in words (both windows of its
     * {@code on} column, never a date), its formulas and its output columns in view order. The citation states more
     * (its {@code on}, period, comparison, span and zone), which REST forwards as stored.
     */
    public record PeriodsEntry(String entry, String definition, List<PeriodsFormula> formulas,
                               List<PeriodsColumn> columns) {

        /** Its formula written to {@code column}; null when none is. */
        public PeriodsFormula formula(String column) {
            return formulas.stream().filter(f -> f.column().equals(column)).findFirst().orElse(null);
        }
    }

    /**
     * One formula of a periods entry: its column, its unit, its expression over the entry's columns, its definition
     * (that expression, the rows, the entry's rule) and the entry's columns it reads, in its order, each once.
     */
    public record PeriodsFormula(String column, String unit, String expression, String definition, List<String> reads) {

        public PeriodsFormula {
            reads = reads == null ? List.of() : List.copyOf(reads);
        }
    }

    /**
     * One output column of a periods entry; {@code unit} is null for a count's side, a bound and the coverage (the days' is {@code days});
     * {@code role} is null for a role this hub does not know; {@code of} is the measure a side reads, null for any
     * other column; {@code definition} is its own rule (null in a citation that predates it, and for a formula, which
     * is cited by its {@link PeriodsFormula}'s).
     */
    public record PeriodsColumn(String column, String unit, PeriodColumns.Role role, String of, String meaning,
                                String definition) {

        /**
         * The column as a decision cites it, one text wherever it is cited: its own rule, then its meaning. A citation
         * that predates the column's own rule gives its entry's.
         */
        String rule(PeriodsEntry in) {
            return CitedColumn.words(definition != null ? definition : in.definition(), meaning);
        }

        /** The column as an answer cites it: a formula by its definition, any other by its entry's rule, then its meaning. */
        public CitedMeasure cited(PeriodsEntry in) {
            PeriodsFormula formula = in.formula(column);
            return new CitedMeasure(column, unit,
                formula != null ? formula.definition() : CitedColumn.words(in.definition(), meaning));
        }
    }

    /** The periods entry (#2304) whose output columns hold {@code column}; empty when none does. */
    public Optional<PeriodsEntry> periodsEntryOf(String column) {
        return periods.stream().filter(e -> e.columns().stream().anyMatch(c -> c.column().equals(column))).findFirst();
    }

    /** The output columns of every periods entry, in view order (#2304). */
    public Set<String> periodsColumns() {
        Set<String> columns = new LinkedHashSet<>();
        for (PeriodsEntry entry : periods)
            for (PeriodsColumn column : entry.columns()) columns.add(column.column());
        return columns;
    }

    /**
     * One {@code spec.over_time} entry (#2248), as its readers use it: its name, the measure its series follows, its
     * rule in words, its preset's class labels (#2249; empty without one) and its output columns. The citation states
     * more (the period, the horizon), which REST forwards as stored.
     */
    public record OverTimeEntry(String entry, String of, String definition, List<String> labels,
                                List<SeriesColumn> columns) {

        /** Its class column (#2249), the one whose role is {@code class}; null when it has none. */
        public String classColumn() {
            return columns.stream().filter(c -> c.role() == OverTimeColumns.Role.CLASS).map(SeriesColumn::column)
                .findFirst().orElse(null);
        }
    }

    /**
     * One output column of an over_time entry; {@code unit} is the measure's for a column in its unit, null otherwise;
     * {@code role} is null for a role this hub does not know.
     */
    public record SeriesColumn(String column, String unit, OverTimeColumns.Role role, String meaning) {

        /** The column as an answer cites it: its entry's rule, then what it holds. */
        public CitedMeasure cited(OverTimeEntry of) {
            return new CitedMeasure(column, unit, CitedColumn.words(of.definition(), meaning));
        }
    }

    /**
     * One {@code spec.across} entry: its name, its definition in the expanded form, the keys it is taken within
     * ({@code within}, empty: over every group), a cut's class labels ({@code labels}, empty for the others) and its
     * output columns. A citation written before #2161's card has no {@code within} nor {@code labels}.
     */
    public record AcrossEntry(String entry, String definition, List<String> within, List<String> labels,
                              List<CitedColumn> columns) {

        /** The measure it reads: its expanded definition starts {@code <primitive>(<m>,} or {@code <primitive>(<m>)}. */
        public String measure() {
            int open = definition.indexOf('(');
            int end = open + 1;
            while (open >= 0 && end < definition.length() && ",)".indexOf(definition.charAt(end)) < 0) end++;
            if (open < 0 || end >= definition.length())
                throw new IllegalStateException("an across definition names no measure");
            return definition.substring(open + 1, end);
        }

        /** Whether a class of it carries a share of its measure: a cut over a measure that adds up (#2392). */
        public boolean carriesClassShare() {
            return columns.stream().anyMatch(c -> c.role() == Role.CLASS_SHARE);
        }
    }

    /**
     * One output column of an across entry; {@code unit} is null for none, {@code role} and {@code meaning} are null
     * in a citation that predates them (or names a role this hub does not know).
     */
    public record CitedColumn(String column, String unit, Role role, String meaning) {

        /** The column as an answer cites it: its entry's definition, then what it holds when that is known. */
        public CitedMeasure cited(AcrossEntry of) {
            return new CitedMeasure(column, unit, words(of.definition()));
        }

        /** What it holds after {@code definition}: {@code definition: meaning}, or whichever of the two is given. */
        public String words(String definition) {
            return words(definition, meaning);
        }

        /** The same rule, for a column the caller holds apart: a decision cites it as the Ask does (#2213). */
        public static String words(String definition, String meaning) {
            if (!Text.present(definition)) return meaning;
            return meaning == null ? definition : definition + ": " + meaning;
        }
    }

    /** The time grain: its unit ({@code month}…), the column it is taken of, and the entity's zone. */
    public record Grain(String unit, String column, String zone) {}

    /**
     * Each of {@code columns} the citation cites, as an answer cites it: the measures first, then the across columns,
     * then the over_time ones (#2248), then the periods ones (#2304), each in the order the citation holds them.
     */
    public List<CitedMeasure> cited(Collection<String> columns) {
        return cited(columns, null, entry -> Optional.empty());
    }

    /**
     * {@link #cited(Collection)}, with where the generation read was cut (#2319), said after the rule as a decision
     * says it: a periods column with the window of its entry ({@code windows} resolves an entry's, empty for none), an
     * over_time column with the coverage of {@code at}. A generation that keeps none of it, and {@code at} null, cite
     * the rule alone; so does any other column. The windows are asked for a cited periods entry only.
     */
    public List<CitedMeasure> cited(Collection<String> columns, Availability at,
                                    Function<String, Optional<PeriodWindow>> windows) {
        List<CitedMeasure> cited = new ArrayList<>(measures.stream().filter(m -> columns.contains(m.column()))
            .map(Measure::cited).toList());
        for (AcrossEntry entry : across)
            for (CitedColumn column : entry.columns())
                if (columns.contains(column.column())) cited.add(column.cited(entry));
        Instant coverage = at == null ? null : at.coverageAsOf();
        for (OverTimeEntry entry : overTime)
            for (SeriesColumn column : entry.columns())
                if (columns.contains(column.column())) {
                    CitedMeasure c = column.cited(entry);
                    cited.add(coverage == null ? c : new CitedMeasure(c.column(), c.unit(),
                        PeriodWindow.coverageCitedAfter(c.definition(), coverage)));
                }
        for (PeriodsEntry entry : periods) {
            List<PeriodsColumn> read = entry.columns().stream().filter(c -> columns.contains(c.column())).toList();
            if (read.isEmpty()) continue;
            Optional<PeriodWindow> window = windows.apply(entry.entry());
            for (PeriodsColumn column : read) {
                CitedMeasure c = column.cited(entry);
                cited.add(window.isEmpty() ? c : new CitedMeasure(c.column(), c.unit(),
                    window.get().citedAfter(c.definition())));
            }
        }
        return cited;
    }

    /**
     * One measure: its output column, unit, own expression ({@code sum(amount)}) and definition (the expression, then
     * the rows it is taken over). A citation that predates the expression gives its definition in its place.
     * {@code reads} (#2303) are the measures a formula names, in its order, each once; empty for any other measure, and
     * in a citation that predates them. {@code durations} (#2330) are the durations it reads, in declared order; empty
     * when it reads none, and in a citation that predates them. {@code over} is the rows it is taken over, as its
     * definition writes them between its expression and its duration clauses ({@code where …, by …}): empty for every
     * row. A measure that reads a duration states it; any other's is its definition's tail after its expression, and
     * null when its definition does not start with its expression (its tail cannot be told).
     */
    public record Measure(String column, String unit, String expression, String definition, List<String> reads,
                          List<String> durations, String over) {

        public Measure {
            reads = reads == null ? List.of() : List.copyOf(reads);
            durations = durations == null ? List.of() : List.copyOf(durations);
            // a citation states the rows only beside duration clauses: without, they are the definition's whole tail
            if (over == null && definition != null && expression != null && definition.startsWith(expression))
                over = definition.substring(expression.length()).replaceFirst("^(, | )", "");
        }

        /** The measure as an answer cites it. */
        public CitedMeasure cited() {
            return new CitedMeasure(column, unit, definition);
        }
    }

    /**
     * A measure's definition as a decision cites it (#2303): a formula unfolded into one text — its expression, then
     * each measure it reads, breadth first (its references in the formula's order, then theirs), each once, as
     * {@code name = expression} (an intermediate formula too, unfolded in turn; a measure's own filter is part of its
     * expression), then, set apart as {@code over: where …, by …}, the rows they are all taken over, once, then the
     * rules of the durations they read (#2330), once, in declared order. Any other measure, a formula of a citation
     * that names no {@code reads}, and one whose tail cannot be told from its expression: its definition as the Ask
     * cites it.
     * A periods entry's formula (#2304) unfolds the same way, its entry's rule last. A periods entry's other column is
     * cited as the Ask cites it: its entry's rule, then what it holds. Null when {@code column} is none of these.
     */
    public String unfolded(String column) {
        Unfolded unfolded = unfolding(column);
        return unfolded == null ? null : unfolded.definition();
    }

    /**
     * A definition as a decision cites it ({@link #unfolded}) and, when it is unfolded, the parts it joins with
     * {@code ; } (#2362), in its order: its own expression, each name it reads as {@code name = text}, {@code over: …},
     * each duration's rule as {@code name = rule}, a periods entry's rule. A reader tells the parts apart without
     * cutting the text, where a filter's literal may hold a {@code ;}. {@code parts} is empty when the definition is
     * cited whole.
     */
    public record Unfolded(String definition, List<String> parts) {

        /** The key a cited value's parts are written under, beside its definition (#2362, #2369). */
        public static final String PARTS = "parts";

        public Unfolded {
            parts = List.copyOf(parts);
        }

        /** A definition cited whole; null for none. */
        static Unfolded whole(String definition) {
            return definition == null ? null : new Unfolded(definition, List.of());
        }

        static Unfolded joined(List<String> parts) {
            return new Unfolded(String.join("; ", parts), parts);
        }

        /**
         * {@link #parts}, a periodic value's {@code window} (null: none) after the last one, its entry's rule (#2362):
         * one part, so one entry's window is never taken for another's. A metric's value and a joined one (#2369).
         */
        public List<String> partsAfter(PeriodWindow window) {
            if (window == null || parts.isEmpty()) return parts;
            List<String> after = new ArrayList<>(parts);
            after.add(window.after(after.removeLast()));
            return List.copyOf(after);
        }
    }

    /** {@link #unfolded}, with its parts; null when it says nothing of {@code column}. */
    public Unfolded unfolding(String column) {
        Map<String, Measure> byColumn = new HashMap<>();
        for (Measure m : measures) byColumn.putIfAbsent(m.column(), m);
        Measure cited = byColumn.get(column);
        if (cited == null) {
            for (PeriodsEntry entry : periods) {
                PeriodsFormula formula = entry.formula(column);
                if (formula != null) return unfolding(entry, formula, byColumn);
                for (PeriodsColumn side : entry.columns())
                    if (side.column().equals(column)) return Unfolded.whole(side.rule(entry));
            }
            return null;
        }
        String over = cited.over();
        if (cited.reads().isEmpty() || over == null) return Unfolded.whole(cited.definition());
        // the rows they are all taken over, the formula's own, set apart: a `where` written last would read as the last
        // measure's own
        Set<String> read = new HashSet<>(cited.durations());
        List<String> parts = unfold(column, cited.expression(), cited.reads(), over, read, name -> {
            Measure measure = byColumn.get(name);   // null: a citation that does not hold what it names, as written
            return measure == null ? null : new Read(measure.expression(), measure.reads(), null, measure.durations());
        });
        if (parts == null) return Unfolded.whole(cited.definition());
        parts.addAll(durationParts(read));
        return Unfolded.joined(parts);
    }

    /**
     * A periods entry's formula unfolded as a metric's formula is (#2303): its expression, then each column it reads,
     * breadth first, each once — an earlier formula by its expression, a side by what it holds, then the measure that
     * side reads by its expression — then, set apart as {@code over:}, the rows the measures are taken over, the rules
     * of the durations any of them reads (#2330), once, in declared order, and the entry's rule last, which a
     * decision's window follows. As written when it reads nothing, or a name the citation does not hold.
     */
    private Unfolded unfolding(PeriodsEntry entry, PeriodsFormula cited, Map<String, Measure> measures) {
        if (cited.reads().isEmpty() || cited.expression() == null) return Unfolded.whole(cited.definition());
        Set<String> read = new HashSet<>();
        List<String> parts = unfold(cited.column(), cited.expression(), cited.reads(), "", read, name -> {
            PeriodsFormula formula = entry.formula(name);
            if (formula != null && formula.expression() != null)
                return new Read(formula.expression(), formula.reads(), null, List.of());
            PeriodsColumn side = entry.columns().stream().filter(c -> c.column().equals(name) && c.of() != null)
                .findFirst().orElse(null);
            if (side != null) return new Read(side.meaning(), List.of(side.of()), null, List.of());
            Measure measure = measures.get(name);
            String over = measure == null ? null : measure.over();
            // every measure of the metric is taken over the same rows
            return over != null ? new Read(measure.expression(), List.of(), over, measure.durations()) : null;
        });
        if (parts == null) return Unfolded.whole(cited.definition());
        parts.addAll(durationParts(read));
        parts.add(entry.definition());
        return Unfolded.joined(parts);
    }

    /**
     * What an unfolding says of a name it reaches: its text ({@code name = text}), the names it reads in turn, the
     * rows it is taken over when it says so (null: it does not), and the durations it reads (#2330).
     */
    private record Read(String text, List<String> reads, String over, List<String> durations) {}

    /**
     * {@code expression}, then each name it {@code reads}, breadth first (its reads in their order, then theirs), each
     * once and never {@code self}, as {@code name = text} by what {@code read} says of it; then, set apart as
     * {@code over: …}, the rows they are taken over — {@code over}, or the last a name read says — when there are
     * some. Each name's durations join {@code durations}, whose rules the caller adds once. Null when {@code read}
     * cannot say a name (null): the caller cites as written.
     */
    private static List<String> unfold(String self, String expression, List<String> reads, String over,
                                       Set<String> durations, Function<String, Read> read) {
        List<String> parts = new ArrayList<>(List.of(expression));
        Set<String> seen = new HashSet<>(Set.of(self));
        Deque<String> todo = new ArrayDeque<>(reads);
        while (!todo.isEmpty()) {
            String name = todo.removeFirst();
            if (!seen.add(name)) continue;
            Read said = read.apply(name);
            if (said == null) return null;
            parts.add(name + " = " + said.text());
            todo.addAll(said.reads());
            durations.addAll(said.durations());
            if (said.over() != null) over = said.over();
        }
        if (!over.isEmpty()) parts.add("over: " + over);
        return parts;
    }

    /**
     * The over_time entries that class each group (#2249), in manifest order: those with labels and a class column.
     */
    public List<OverTimeEntry> seriesClasses() {
        return overTime.stream().filter(e -> !e.labels().isEmpty() && e.classColumn() != null).toList();
    }

    /** The cuts (pareto, quantile) among the across entries, in manifest order: the entries with class labels. */
    public List<AcrossEntry> cuts() {
        return across.stream().filter(a -> !a.labels().isEmpty()).toList();
    }

    /** The output columns of every across entry, in view order. */
    public Set<String> acrossColumns() {
        Set<String> columns = new LinkedHashSet<>();
        for (AcrossEntry entry : across)
            for (CitedColumn column : entry.columns()) columns.add(column.column());
        return columns;
    }

    /** The output columns of every over_time entry, in view order. */
    public Set<String> overTimeColumns() {
        Set<String> columns = new LinkedHashSet<>();
        for (OverTimeEntry entry : overTime)
            for (SeriesColumn column : entry.columns()) columns.add(column.column());
        return columns;
    }

    private static final ObjectMapper JSON = Mappers.reading().build();

    /** The citation of {@code metric}; refused, naming the metric only, when it is not one (an object with measures). */
    public static StoredCitation parse(String metric, String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw refused(metric, e);
        }
        return parse(metric, root);
    }

    /** A compilation's citation ({@link MetricCompiler#citation}) read as it will be stored: one reader for both. */
    public static StoredCitation of(Validated v) {
        return parse(v.m().name(), JSON.<JsonNode>valueToTree(MetricCompiler.citation(v)));
    }

    private static StoredCitation parse(String metric, JsonNode root) {
        if (root == null || !root.isObject() || !root.path("measures").isArray()) throw refused(metric, null);
        List<Measure> measures = new ArrayList<>();
        for (JsonNode m : root.path("measures")) {
            String definition = m.path("definition").asText();
            measures.add(new Measure(m.path("column").asText(), m.path("unit").textValue(),
                m.path("expression").asText(definition), definition, strings(m.path("reads")),
                strings(m.path("durations")), m.path("over").textValue()));
        }
        JsonNode g = root.path("grain");
        Grain grain = g.isObject()
            ? new Grain(g.path("unit").asText(null), g.path("column").asText(null), g.path("zone").asText(null))
            : null;
        JsonNode grouped = root.path("grouped");
        List<AcrossEntry> across = new ArrayList<>();
        for (JsonNode a : root.path("across")) {
            List<CitedColumn> columns = new ArrayList<>();
            for (JsonNode c : a.path("columns"))
                columns.add(new CitedColumn(c.path("column").asText(), c.path("unit").textValue(),
                    Role.ofStored(c.path("role").textValue()), c.path("meaning").textValue()));
            across.add(new AcrossEntry(a.path("entry").asText(), a.path("definition").asText(),
                strings(a.path("within")), strings(a.path("labels")), List.copyOf(columns)));
        }
        List<OverTimeEntry> overTime = new ArrayList<>();
        for (JsonNode o : root.path("overTime")) {
            List<SeriesColumn> columns = new ArrayList<>();
            for (JsonNode c : o.path("columns"))
                columns.add(new SeriesColumn(c.path("column").asText(), c.path("unit").textValue(),
                    OverTimeColumns.Role.ofStored(c.path("role").textValue()), c.path("meaning").textValue()));
            overTime.add(new OverTimeEntry(o.path("entry").asText(), o.path("of").asText(), o.path("definition").asText(),
                strings(o.path("labels")), List.copyOf(columns)));
        }
        List<PeriodsEntry> periods = new ArrayList<>();
        for (JsonNode p : root.path("periods")) {
            List<PeriodsFormula> formulas = new ArrayList<>();
            for (JsonNode f : p.path("formulas"))
                formulas.add(new PeriodsFormula(f.path("column").asText(), f.path("unit").textValue(),
                    f.path("expression").textValue(), f.path("definition").asText(), strings(f.path("reads"))));
            List<PeriodsColumn> columns = new ArrayList<>();
            for (JsonNode c : p.path("columns"))
                columns.add(new PeriodsColumn(c.path("column").asText(), c.path("unit").textValue(),
                    PeriodColumns.Role.ofStored(c.path("role").textValue()), c.path("of").textValue(),
                    c.path("meaning").textValue(), c.path("definition").textValue()));
            periods.add(new PeriodsEntry(p.path("entry").asText(), p.path("definition").asText(), List.copyOf(formulas),
                List.copyOf(columns)));
        }
        List<CitedDuration> durations = new ArrayList<>();
        for (JsonNode d : root.path("durations"))
            durations.add(new CitedDuration(d.path("name").asText(), d.path("from").asText(), d.path("to").asText(),
                Durations.Open.ofStored(d.path("open").textValue()), d.path("zone").asText(null),
                d.path("definition").asText()));
        return new StoredCitation(root.path("title").asText(null), root.path("description").asText(null), grain,
            grouped.isBoolean() ? grouped.booleanValue() : null, List.copyOf(measures), List.copyOf(across),
            List.copyOf(overTime), List.copyOf(periods), durations, strings(root.path("rules")));
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : array) out.add(n.asText());
        return List.copyOf(out);
    }

    private static IllegalStateException refused(String metric, Exception cause) {
        return new IllegalStateException("the stored citation of metric " + metric + " did not parse", cause);
    }
}
