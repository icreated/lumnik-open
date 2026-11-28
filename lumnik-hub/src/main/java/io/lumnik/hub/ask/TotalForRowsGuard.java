package io.lumnik.hub.ask;

import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A metric's per-group sum is never the answer to a question about the rows it adds up (#2186). "Les commandes de plus
 * de 1500 EUR" read as the codes whose order value is over 1500 names a code none of whose orders is: a wrong answer,
 * said with confidence. Refused before it runs when the question compares with no total word beside it
 * ({@link AggregateFilterIntent#comparesRows}), the SQL compares a metric's measure that is the sum of a column with a
 * number, and the card holds a table of rows carrying that column and the metric's keys: the chat cannot tell each row
 * from the total, so it says so, and "au total" picks the total. A count, an average, a minimum or a maximum is never
 * refused ("plus de 3 commandes" is a count of rows), nor a sum over an expression ({@code sum(qty * price)}), which no
 * row carries. The measure's words are read as {@link MetricSchemaBuilder} writes them, pinned by its test.
 */
final class TotalForRowsGuard {

    /** A measure's words on its card entry, as {@link MetricSchemaBuilder} writes them: its expression, then its unit. */
    private static final Pattern SUM_OF_A_COLUMN = Pattern.compile("sum\\(([^()\\s]+)\\)(?: \\(.*\\))?");

    /** Every comparison, the ordering ones too: {@code SqlFilters}' equalities are only the first three of them. */
    private static final Set<String> COMPARISONS = Set.of("=", "<>", "!=", "<", ">", "<=", ">=");

    /** What is refused: the metric's title, its measure, the column it sums, and the label of the rows carrying it. */
    record Refusal(String metric, String measure, String column, String rows) {
        String message(String lang) {
            return AskSentences.totalForRows(lang, metric, measure, column, rows);
        }
    }

    private TotalForRowsGuard() {}

    /** The refusal of the SQL's tokens for this question; none unless every condition of the class holds. */
    static Optional<Refusal> check(List<Token> t, SchemaCard card, Set<String> metricViews, String question) {
        if (metricViews.isEmpty() || !AggregateFilterIntent.comparesRows(question)) return Optional.empty();
        for (SchemaCard.Table metric : card.tables()) {
            if (!metricViews.contains(LeakGuard.withSchema(metric.name()))) continue;
            for (SchemaCard.Column measure : metric.columns()) {
                if (!metric.measures().contains(measure.name())) continue;
                String summed = summed(measure.description());
                if (summed == null || !comparedWithANumber(t, measure.name(), qualifiers(t, metric))) continue;
                Optional<SchemaCard.Table> rows = rowsOf(card, metric, summed);
                if (rows.isEmpty()) continue;
                // named like the column it sums, with the rows read too: the name may be the rows' own column
                if (measure.name().equals(summed)
                    && LeakGuard.declaredReads(t, card).contains(LeakGuard.withSchema(rows.get().name()))) continue;
                String label = Text.present(rows.get().label()) ? rows.get().label() : rows.get().name();
                return Optional.of(new Refusal(metric.label(), measure.name(), summed, label));
            }
        }
        return Optional.empty();
    }

    /** The column a measure sums, from its words; {@code null} for any other measure. */
    private static String summed(String words) {
        if (words == null) return null;
        Matcher m = SUM_OF_A_COLUMN.matcher(words);
        return m.matches() ? m.group(1) : null;
    }

    /**
     * The rows a metric's sum adds up: the first table of rows on the card holding every key of the metric and the
     * summed column ({@link AskToSqlAgent#rowsHoldingTheKeys}, an entity view first, so the refusal names the rows the
     * asker knows). A table without the key (invoices beside a sum of orders) is not its rows.
     */
    private static Optional<SchemaCard.Table> rowsOf(SchemaCard card, SchemaCard.Table metric, String column) {
        List<String> held = new ArrayList<>(AskToSqlAgent.keys(metric));
        held.add(column);
        return AskToSqlAgent.rowsHoldingTheKeys(card, held);
    }

    /**
     * What the SQL qualifies the metric's columns by: each {@code schema.view [[AS] alias]} it reads the metric through
     * ({@link SqlRelation}), its alias, or else the view's own name.
     */
    private static Set<String> qualifiers(List<Token> t, SchemaCard.Table metric) {
        String view = LeakGuard.withSchema(metric.name()).toLowerCase(Locale.ROOT);
        Set<String> qualifiers = new HashSet<>();
        for (int i = 0; i < t.size(); i++) {
            SqlRelation relation = SqlRelation.at(t, i);
            if (relation != null && relation.fqn().toLowerCase(Locale.ROOT).equals(view))
                qualifiers.add(relation.qualifier());
        }
        return qualifiers;
    }

    /**
     * Whether the SQL compares the metric's column with a number: either side of a comparison, a {@code [NOT] BETWEEN},
     * the column cast ({@code ::numeric}), the number in brackets ({@code > (1500)}, {@code (1500) <}). A column
     * qualified by anything but one of the metric's {@code qualifiers} is another table's, whatever its name; a bare
     * one is the metric's.
     */
    private static boolean comparedWithANumber(List<Token> t, String column, Set<String> qualifiers) {
        for (int i = 0; i < t.size(); i++) {
            if (!names(t.get(i), column)) continue;
            boolean qualified = i >= 2 && SqlFilters.isPunct(t.get(i - 1), ".") && t.get(i - 2).kind() == Kind.IDENT;
            if (qualified && !qualifiers.contains(SqlRelation.identifier(t.get(i - 2)))) continue;   // another table's
            int next = i + 1;
            while (next + 1 < t.size() && SqlFilters.isOp(t.get(next), "::")) next += 2;   // a cast to a plain type
            if (next < t.size() && SqlFilters.isKeyword(t.get(next), "not")) next++;
            if (op(t, next) && number(t, next + 1)
                || next < t.size() && SqlFilters.isKeyword(t.get(next), "between") && number(t, next + 1)) return true;
            int first = qualified ? i - 2 : i;
            if (op(t, first - 1) && numberEndingAt(t, first - 2)) return true;
        }
        return false;
    }

    /** A number ending at {@code i}, in brackets or not: {@code 1500}, {@code (1500)}. */
    private static boolean numberEndingAt(List<Token> t, int i) {
        while (i >= 0 && SqlFilters.isPunct(t.get(i), ")")) i--;
        return i >= 0 && t.get(i).kind() == Kind.NUMBER;
    }

    /** An identifier naming the column: as written when quoted, folded to lower case when not, as PostgreSQL reads it. */
    private static boolean names(Token k, String column) {
        return k.kind() == Kind.IDENT && (k.quoted() ? k.text() : k.text().toLowerCase(Locale.ROOT)).equals(column);
    }

    private static boolean op(List<Token> t, int i) {
        return i >= 0 && i < t.size() && t.get(i).kind() == Kind.OP && COMPARISONS.contains(t.get(i).text());
    }

    /** A number at {@code i}, signed or not, in brackets or not. */
    private static boolean number(List<Token> t, int i) {
        while (i < t.size() && SqlFilters.isPunct(t.get(i), "(")) i++;
        if (i < t.size() && (SqlFilters.isOp(t.get(i), "-") || SqlFilters.isOp(t.get(i), "+"))) i++;
        return i < t.size() && t.get(i).kind() == Kind.NUMBER;
    }
}
