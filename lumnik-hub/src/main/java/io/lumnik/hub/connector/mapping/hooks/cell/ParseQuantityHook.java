package io.lumnik.hub.connector.mapping.hooks.cell;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.unit.Lookup;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.connector.mapping.MappingState;
import io.lumnik.hub.connector.mapping.MappingValidationException;
import io.lumnik.hub.connector.mapping.ScalarParams;
import io.lumnik.hub.connector.mapping.hooks.CellHook;
import io.lumnik.hub.connector.mapping.hooks.ColumnEffect;
import io.lumnik.hub.connector.mapping.hooks.HookId;
import io.lumnik.hub.json.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a quantity typed with its unit in one cell (#2520, step 6 of #2458): {@code 12,5 kg}, {@code 3 pce}. {@code
 * column} is read, {@code value} gets the number — read by parse-number's rules ({@code decimal-separator}) — and
 * {@code unit} the unit: one the catalogue knows as its symbol ({@code €} is {@code EUR}), one it does not as typed, an
 * opaque unit. With {@code units}, any other unit is refused. A near miss of a unit the catalogue knows, or a symbol
 * that reads several ways, is refused too: nothing is guessed. #2542: a unit is read as the connector's tenant reads it
 * ({@link MappingState#vocabulary}) — the catalogue's and its own, {@code 12 tonneaux} a quantity of its tonneau. A
 * refused cell empties both columns and counts ONE cell error, so {@code on-error} decides; its reason says the
 * structure, never the value. An Entity then converts the unit per row ({@code units: { qty: "{unit}" }}).
 */
@ApplicationScoped
@HookId("parse-quantity")
public class ParseQuantityHook implements CellHook {

    private static final String OWNER = "parse-quantity hook";

    private static final List<String> SEPARATORS = List.of("auto", ".", ",");

    /**
     * A number — digits, its separators and grouping spaces — then a unit, which starts with no digit, sign nor space;
     * a space is an ASCII one or a no-break one ({@link #space}). Matched on the cell stripped, and only when it is no
     * longer than {@link #LONGEST}: its reading never grows with what a source wrote (#2520 security review — a lazy
     * unit before trailing spaces read a long cell in quadratic time).
     */
    private static final Pattern QUANTITY = Pattern.compile("([+-]?(?:\\d|[.,]\\d)(?:[\\d.,\\u00A0\\u2007\\u202F ]*\\d)?)"
        + "[\\s\\u00A0\\u2007\\u202F]*([^\\d\\s\\u00A0\\u2007\\u202F.,+\\-].*)");

    /** Longer than any quantity is written ({@code 1 234 567,89 US gal} is 21): refused unread. */
    private static final int LONGEST = 64;

    static final String NOT_A_QUANTITY = "not a number followed by its unit";
    static final String NEAR_MISS = "a unit written as no unit the hub knows, but nearly one: write it as the hub does";
    static final String SEVERAL_WAYS = "a unit symbol that reads several ways: write one of them";
    static final String NOT_LISTED = "a unit not in units";

    @Override
    public void validateParams(JsonNode params) {
        validateParams(params, () -> Vocabulary.CATALOGUE);
    }

    /** #2547 review: {@code units} listed as the connector's tenant writes them, its cells' units ({@link #listed}). */
    @Override
    public void validateParams(JsonNode params, Supplier<Vocabulary> units) {
        String column = ScalarParams.columnName(OWNER, "column", params.path("column"));
        String value = ScalarParams.columnName(OWNER, "value", params.path("value"));
        String unit = ScalarParams.columnName(OWNER, "unit", params.path("unit"));
        if (value.equals(unit)) throw refusal("'value' and 'unit' must name two different columns");
        if (unit.equals(column)) throw refusal("'unit' must name a column other than 'column'");
        ScalarParams.optionalWord(OWNER, "decimal-separator", params.path("decimal-separator"), "auto", SEPARATORS);
        if (!JsonNodes.absent(params.path("units"))) listed(params.path("units"), units.get());
    }

    /**
     * The units {@code units} lists, each as {@code vocabulary} writes it — the catalogue's and the connector's tenant's
     * own (#2542) — or as listed for one it does not know; null when absent. A near miss or a symbol that reads several
     * ways is refused: the list would never match it. Judged in the units the cells are read in, at the connector's apply
     * as before each chunk of a run (#2547 review): the tenant may define a unit after its connector listed a near miss.
     */
    private static Set<String> listed(JsonNode units, Vocabulary vocabulary) {
        if (JsonNodes.absent(units)) return null;
        if (!units.isArray() || units.isEmpty()) throw refusal("'units' must be a list of units");
        Set<String> listed = new HashSet<>();
        for (JsonNode u : units) {
            if (!u.isTextual() || u.asText().isBlank()) throw refusal("'units' must be a list of units");
            String written = u.asText().strip();
            switch (vocabulary.lookup(written)) {
                case Lookup.Known k -> listed.add(k.unit().symbol());
                case Lookup.Unknown unknown -> listed.add(written);
                case Lookup.NearMiss n -> throw refusal("'units': " + written + " is not as the hub writes it — "
                    + "did you mean " + String.join(" or ", n.suggestions()) + "?");
                case Lookup.Ambiguous a -> throw refusal("'units': " + written + " reads several ways (" + a.reads()
                    + "): write one of them");
            }
        }
        return listed;
    }

    private static MappingValidationException refusal(String what) {
        return new MappingValidationException(OWNER + ": " + what);
    }

    @Override
    public void apply(Map<String, Object> row, JsonNode params, MappingState state) {
        String value = params.path("value").asText();
        String unit = params.path("unit").asText();
        String column = params.path("column").asText();
        Object cell = row.get(column);
        if (cell == null || cell instanceof CharSequence text && stripped(text).isEmpty()) {
            if (cell != null) row.put(column, null);   // a blank cell is an empty one
            row.putIfAbsent(value, null);   // nothing typed: nothing read, nothing counted, nothing overwritten
            row.putIfAbsent(unit, null);
            return;
        }
        switch (read(cell, params, state.vocabulary())) {
            case Quantity(BigDecimal number, String symbol) -> {
                row.put(value, number);
                row.put(unit, symbol);
            }
            case Refused(String reason) -> {
                row.put(value, null);
                row.put(unit, null);
                state.refuseCell(reason);
            }
        }
    }

    /** What a cell holds: a quantity, or why it is none. */
    private sealed interface Reading {}

    private record Quantity(BigDecimal number, String unit) implements Reading {}

    private record Refused(String reason) implements Reading {}

    private static Reading read(Object cell, JsonNode params, Vocabulary vocabulary) {
        String text = cell instanceof CharSequence chars ? stripped(chars) : null;
        if (text == null || text.length() > LONGEST) return new Refused(NOT_A_QUANTITY);   // a number read has no unit
        Matcher m = QUANTITY.matcher(text);
        if (!m.matches()) return new Refused(NOT_A_QUANTITY);
        String written = m.group(2);
        String symbol;
        switch (vocabulary.lookup(written)) {
            case Lookup.Known k -> symbol = k.unit().symbol();
            case Lookup.Unknown unknown -> {
                // a word after the unit (1 kg 500 g, 4 kg env.) is no unit: every unit of several words is the catalogue's
                if (written.chars().anyMatch(c -> space((char) c))) return new Refused(NOT_A_QUANTITY);
                symbol = written;
            }
            case Lookup.NearMiss n -> {
                return new Refused(NEAR_MISS);
            }
            case Lookup.Ambiguous a -> {
                return new Refused(SEVERAL_WAYS);
            }
        }
        Set<String> listed = listed(params.path("units"), vocabulary);   // judged before the chunk, in these units
        if (listed != null && !listed.contains(symbol)) return new Refused(NOT_LISTED);
        try {
            return new Quantity(ParseNumberHook.decimal(m.group(1), params), symbol);
        } catch (ParseNumberHook.AmbiguousSeparator e) {
            return new Refused(ParseNumberHook.AMBIGUOUS_SEPARATOR);
        } catch (NumberFormatException e) {
            return new Refused(NOT_A_QUANTITY);
        }
    }

    /** A space as a spreadsheet writes one: an ASCII one, or the no-break ones French grouping uses (#1878). */
    private static boolean space(char c) {
        return Character.isWhitespace(c) || c == '\u00A0' || c == '\u2007' || c == '\u202F';
    }

    /** {@code text} without the spaces at its edges, walked once: no expression over a cell a source may make long. */
    private static String stripped(CharSequence text) {
        int from = 0;
        int to = text.length();
        while (from < to && space(text.charAt(from))) from++;
        while (to > from && space(text.charAt(to - 1))) to--;
        return text.subSequence(from, to).toString();
    }

    @Override
    public Set<String> params() {
        return Set.of("column", "value", "unit", "decimal-separator", "units");
    }

    @Override
    public ColumnEffect columns(JsonNode params) {
        return ColumnEffect.builder().reads("column", params.path("column")).adds(params.path("value"))
            .adds(params.path("unit")).build();
    }
}
