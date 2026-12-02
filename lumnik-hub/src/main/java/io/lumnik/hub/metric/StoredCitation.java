package io.lumnik.hub.metric;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.common.text.Text;
import io.lumnik.hub.metric.AcrossColumns.Role;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What one compilation of a metric says of itself ({@code core.metric_definition.citation}, written by
 * {@link MetricCompiler#citation}), read in one place: the card builds its entry from it, the Ask its citation (#2150).
 * {@code description} and {@code grain} are null when the metric has none; {@code grouped} is null when the citation
 * predates it (unknown). A measure's {@code unit} is null for a count or a date. {@code across} is empty when the
 * metric declares none (the key is then absent, #2161); so is {@code overTime} (#2248).
 */
public record StoredCitation(String title, String description, Grain grain, Boolean grouped, List<Measure> measures,
                             List<AcrossEntry> across, List<OverTimeEntry> overTime) {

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
                              List<CitedColumn> columns) {}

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
     * One measure: its output column, unit, own expression ({@code sum(amount)}) and definition (the expression, then
     * the rows it is taken over). A citation that predates the expression gives its definition in its place.
     */
    public record Measure(String column, String unit, String expression, String definition) {

        /** The measure as an answer cites it. */
        public CitedMeasure cited() {
            return new CitedMeasure(column, unit, definition);
        }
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

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The citation of {@code metric}; refused, naming the metric only, when it is not one (an object with measures). */
    public static StoredCitation parse(String metric, String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw refused(metric, e);
        }
        if (root == null || !root.isObject() || !root.path("measures").isArray()) throw refused(metric, null);
        List<Measure> measures = new ArrayList<>();
        for (JsonNode m : root.path("measures")) {
            String definition = m.path("definition").asText();
            measures.add(new Measure(m.path("column").asText(), m.path("unit").textValue(),
                m.path("expression").asText(definition), definition));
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
        return new StoredCitation(root.path("title").asText(null), root.path("description").asText(null), grain,
            grouped.isBoolean() ? grouped.booleanValue() : null, List.copyOf(measures), List.copyOf(across),
            List.copyOf(overTime));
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
