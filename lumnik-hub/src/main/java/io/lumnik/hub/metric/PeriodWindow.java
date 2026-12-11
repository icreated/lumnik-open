package io.lumnik.hub.metric;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.json.JsonNodes;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The window one {@code periods} entry was cut at (#2304): the current and previous intervals (ends exclusive), the
 * current window's complete days and the coverage it was cut at. A generation stores one per entry
 * ({@code core.metric_generation.windows}); a decision cites it as a {@code window} object and as the suffix of a
 * definition, both written here so a point and a stored window say the same thing.
 */
public record PeriodWindow(LocalDate currentStart, LocalDate currentEnd, LocalDate previousStart, LocalDate previousEnd,
                           int days, Instant coverageAsOf) {

    /**
     * A window's fields, in the order it is stored and cited, each named as the suffix of its entry's column: the four
     * bounds (the ends exclusive), the current window's complete days, the coverage.
     */
    public static final List<String> FIELDS =
        List.of("current_start", "current_end", "previous_start", "previous_end", "days", "coverage_as_of");

    /** The window a stored object holds; empty when it is no object or misses a field, never a window of nulls. */
    public static Optional<PeriodWindow> of(JsonNode window) {
        if (window == null || !window.isObject()) return Optional.empty();
        for (String field : FIELDS) {
            JsonNode value = window.path(field);
            // the days a whole number, every other field a text
            if (field.equals("days") ? !value.isIntegralNumber() : !value.isTextual()) return Optional.empty();
        }
        try {
            return Optional.of(new PeriodWindow(LocalDate.parse(window.path("current_start").asText()),
                LocalDate.parse(window.path("current_end").asText()),
                LocalDate.parse(window.path("previous_start").asText()),
                LocalDate.parse(window.path("previous_end").asText()), window.path("days").asInt(),
                Instant.parse(window.path("coverage_as_of").asText())));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    /** The stored object, each of {@link #FIELDS}: the coverage an instant in UTC; the entry is its key. */
    public ObjectNode json() {
        ObjectNode window = JsonNodeFactory.instance.objectNode();
        List<Object> values = List.of(currentStart, currentEnd, previousStart, previousEnd, days, coverageAsOf);
        for (int i = 0; i < FIELDS.size(); i++) {
            if (values.get(i) instanceof Integer whole) window.put(FIELDS.get(i), whole);
            else window.put(FIELDS.get(i), values.get(i).toString());
        }
        return window;
    }

    /** The {@code window} object of a decision's evidence: {@link #json()} behind the {@code entry} it names. */
    public ObjectNode json(String entry) {
        ObjectNode window = JsonNodeFactory.instance.objectNode();
        window.put("entry", entry);
        window.setAll(json());
        return window;
    }

    /** {@link #json(String)} as the plain tree an evidence is: a map, its fields in order. */
    public Map<String, Object> object(String entry) {
        return JsonNodes.mapper().convertValue(json(entry), new TypeReference<LinkedHashMap<String, Object>>() {});
    }

    /**
     * This window, {@code entry}'s, cited on a decision's {@code value}: its {@code definition} followed by the window
     * as said ({@link #said}) — no definition stays none — then the {@code window} object ({@link #object}). The one
     * writer of a cited window: a metric's periodic value, a joined one, a formula over one.
     */
    public void cite(Map<String, Object> value, String entry, String definition) {
        value.put("definition", definition == null ? null : after(definition));
        value.put("window", object(entry));
    }

    /** {@code definition} followed by this window as said ({@link #said}): the one writer of the words after a rule. */
    public String after(String definition) {
        return definition + said();
    }

    /** What an Ask's citation says of this window after {@code definition}; the words alone when it has none (#2319). */
    public String citedAfter(String definition) {
        return definition == null ? said().substring(SEPARATOR.length()) : after(definition);
    }

    /** What an Ask's citation says of a coverage after {@code definition}; the words alone when it has none (#2319). */
    public static String coverageCitedAfter(String definition, Instant coverageAsOf) {
        return definition == null ? coverageSaid("", coverageAsOf) : definition + coverageSaid(SEPARATOR, coverageAsOf);
    }

    private static final String SEPARATOR = "; ";

    /** How a definition says a coverage (#2319): the word, then the instant. */
    public static final String COVERAGE = "coverage ";

    /** {@code coverageAsOf} as a definition says it after {@code separator}: a window's tail, an {@code over_time}'s words. */
    public static String coverageSaid(String separator, Instant coverageAsOf) {
        return separator + COVERAGE + coverageAsOf;
    }

    /** A window as a definition says it, after its rule: both intervals (ends exclusive), the days, the coverage. */
    public String said() {
        // appended last and opening with "; current [": DecisionExplainer.WINDOW_SAID cuts it there for the model;
        // ending with ", coverage <instant>": ExplanationCheck.COVERAGE_SAID cuts that UTC instant from its corpus
        return SEPARATOR + "current [" + currentStart + ", " + currentEnd + "), previous [" + previousStart + ", " + previousEnd
            + "), " + days + (days == 1 ? " complete day" : " complete days") + coverageSaid(", ", coverageAsOf);
    }
}
