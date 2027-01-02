package io.lumnik.hub.ask;

import static io.lumnik.hub.ask.SqlFilters.isAny;
import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isOp;
import static io.lumnik.hub.ask.SqlFilters.isPunct;

import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * #2883: « Combien de clients ne sont pas à Lyon ? » counts the customer without a city too. SQL's {@code <>},
 * {@code NOT ILIKE} and {@code NOT IN} drop a row whose cell is empty, so when the question leaves a value out the hub
 * writes them so that they keep it: {@code IS DISTINCT FROM 'Lyon'}, {@code (note NOT ILIKE '%x%' OR note IS NULL)}.
 * Before any guard reads the SQL, so the one shown is the one that ran.
 *
 * <p>Only against a text the query writes: two columns compared, a number, a subquery stay as they are, and so does
 * {@code <> ''}, which asks for a filled cell — as a question may (« dont la ville est renseignée »). A query with an outer
 * join stays as written: an empty cell of its second table is a row that table does not have.
 */
final class EmptyCells {

    private static final Set<String> OUTER = Set.of("left", "right", "full");
    /** The question wants another value: « une autre ville que Lyon », another city than Lyon. */
    private static final Pattern ANOTHER = Pattern.compile(
        "\\bautres? (?:\\S+ ){0,3}que\\b|\\b(?:another|other) (?:\\S+ ){0,3}than\\b");
    /** The question wants a cell filled: « renseignée », a known city. */
    private static final Pattern FILLED = Pattern.compile("(?<!non )(?<!pas )(?:renseigne|rempli)|\\bconnue?\\b|\\bknown\\b"
        + "|\\bfilled\\b|\\b(?:pas|non|not) (?:vides?|nulle?s?|empty|blank|null|missing)\\b");

    /** A word of the question, or a comma. */
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+|[,;:]");
    /** What opens or closes a group of words: past it, another thing is told of. */
    private static final Set<String> BETWEEN_GROUPS = Set.of(",", ";", ":", "et", "ou", "avec", "dont", "qui", "and", "or", "with", "whose",
        "who", "that", "which");
    /** What makes the name before it a column a condition is set on. */
    private static final Set<String> TESTS = Set.of("is", "not", "in", "like", "ilike", "between");

    private EmptyCells() {}

    static String kept(String sql, String question, SchemaCard card) {
        if (sql == null || Text.blank(question) || !OpenDateGuard.leavesOut(question)) return sql;
        String asked = QuestionWords.fold(question);
        List<Token> t = SqlLexer.tokenize(sql);
        if (hasOuterJoin(t) || ANOTHER.matcher(asked).find()) return sql;
        Optional<Set<String>> filled = askedFilled(asked, t, card);
        if (filled.isEmpty()) return sql;
        Set<String> listed = listed(t);
        // a column whose empty cells the question does not want
        IntPredicate left = i -> isColumn(t, i) && (listed.contains(name(t.get(i))) || isOf(filled.get(), t, i, card));
        StringBuilder out = new StringBuilder(sql);
        // right to left, so the offsets still to use stay valid
        for (int i = t.size() - 2; i > 0; i--) {
            Token token = t.get(i);
            if ((isOp(token, "<>") || isOp(token, "!=")) && isValue(t.get(i + 1))
                    && SqlFilters.ends(t, SqlFilters.castEnd(t, i + 2, t.size())) && operand(t, i).noneMatch(left)) {
                String before = t.get(i - 1).end() == token.start() ? " " : "";
                String after = t.get(i + 1).start() == token.end() ? " " : "";
                out.replace(token.start(), token.end(), before + "IS DISTINCT FROM" + after);
            } else if (isKeyword(token, "not")) {
                int column = SqlFilters.operand(t, i - 1);
                if (column >= 0 && operand(t, i).noneMatch(left)) keep(out, sql, t, column, column, i, predicateEnd(t, i + 1));
                else if (column < 0) denied(out, sql, t, i, left);
            }
        }
        return out.toString();
    }

    /** Whether the name at {@code i} may be a column's: no table's, function's nor type's. */
    private static boolean isColumn(List<Token> t, int i) {
        return t.get(i).kind() == Kind.IDENT && !isOp(t.get(i - 1), "::")
            && !(i + 1 < t.size() && (isPunct(t.get(i + 1), ".") || isPunct(t.get(i + 1), "(")));
    }

    /** The tokens of the operand that ends before {@code end}. */
    private static IntStream operand(List<Token> t, int end) {
        int from = SqlFilters.operand(t, end - 1);
        return IntStream.range(from < 0 ? end - 1 : from, end);
    }

    /** Whether the column at {@code i} is one of {@code columns}, whatever its table: by its name, or by what a subquery renamed. */
    private static boolean isOf(Set<String> columns, List<Token> t, int i, SchemaCard card) {
        if (columns.isEmpty()) return false;
        SqlRelation.Source source = SqlRelation.sourceOf(t, i, card);
        return columns.contains(name(t.get(i))) || source != null && (source.column() == null || columns.contains(source.column()));
    }

    /**
     * The columns whose cells the question wants filled, by their name or their label: « dont l'email est renseigné », "a
     * known email". Their conditions stay as written: on which table's row a query fills one, or on which branch of an
     * {@code OR}, is not to be guessed. Empty when a word names none of the query's, or one it never says {@code IS NOT NULL}
     * of: the cell may then be any of them.
     */
    private static Optional<Set<String>> askedFilled(String asked, List<Token> t, SchemaCard card) {
        Set<String> filled = new HashSet<>();
        Set<String> compared = new HashSet<>();
        for (int i = 0; i + 1 < t.size(); i++) {
            if (t.get(i).kind() != Kind.IDENT || SqlFilters.isSyntaxWord(t.get(i)) || t.get(i + 1).kind() != Kind.OP && !isAny(t.get(i + 1), TESTS)) continue;
            compared.add(name(t.get(i)));
            if (i + 3 < t.size() && isKeyword(t.get(i + 1), "is") && isKeyword(t.get(i + 2), "not") && isKeyword(t.get(i + 3), "null"))
                filled.add(name(t.get(i)));
        }
        Set<String> wanted = new HashSet<>();
        for (MatchResult said : FILLED.matcher(asked).results().toList()) {
            List<String> before = group(WORD.matcher(asked.substring(0, said.start())).results().map(MatchResult::group).toList().reversed());
            List<String> after = group(WORD.matcher(asked.substring(said.end())).results().map(MatchResult::group).toList());
            boolean english = said.group().equals("known") || said.group().equals("filled");   // "a known email"
            List<String> named = Stream.concat((english ? after : before).stream(), (english ? before : after).stream())
                .map(word -> compared.stream().filter(column -> names(word, column, card)).toList())
                .filter(columns -> !columns.isEmpty()).findFirst().orElse(List.of());
            if (named.isEmpty() || !filled.containsAll(named)) return Optional.empty();
            wanted.addAll(named);
        }
        return Optional.of(wanted);
    }

    /** The words of the group the first one is in. */
    private static List<String> group(List<String> words) {
        return words.stream().takeWhile(w -> !BETWEEN_GROUPS.contains(w)).toList();
    }

    /** Whether {@code word} is a word of {@code column} or of its label, its plural aside: « emails », {@code email_pro}. */
    private static boolean names(String word, String column, SchemaCard card) {
        Stream<String> labels = card.tables().stream().flatMap(table -> table.columns().stream())
            .filter(c -> c.name().equals(column) && c.label() != null).map(SchemaCard.Column::label);
        return Stream.concat(Stream.of(column), labels).flatMap(said -> Arrays.stream(QuestionWords.fold(said).split("[^\\p{L}\\p{N}]+")))
            .anyMatch(part -> part.length() > 1 && (word.equals(part) || word.equals(part + "s")));
    }

    /**
     * The columns whose values the query lists, by a {@code GROUP BY} or a {@code SELECT DISTINCT}: « les 3 villes qui ont le
     * plus de clients, hors Lyon » wants cities, and an empty cell is none.
     */
    private static Set<String> listed(List<Token> t) {
        Set<String> listed = new HashSet<>();
        for (int i = 1; i < t.size(); i++) {
            boolean groups = isKeyword(t.get(i), "by") && isKeyword(t.get(i - 1), "group");
            if (!groups && !(isKeyword(t.get(i), "distinct") && isKeyword(t.get(i - 1), "select"))) continue;
            for (int j = i + 1; j < t.size() && !isPunct(t.get(j), ")") && !isKeyword(t.get(j), "from")
                && !isAny(t.get(j), ReaggregationGuard.FROM_END); j++) if (isColumn(t, j)) listed.add(name(t.get(j)));
        }
        return listed;
    }

    private static String name(Token token) {
        return SqlRelation.identifier(token);
    }

    static boolean hasOuterJoin(List<Token> t) {
        for (int i = 0; i + 1 < t.size(); i++)
            if (isAny(t.get(i), OUTER) && (isKeyword(t.get(i + 1), "join") || isKeyword(t.get(i + 1), "outer"))) return true;
        return false;
    }

    /** {@code NOT ville = 'Lyon'}, {@code NOT (ville = 'Lyon')}: one condition alone, denied from outside. */
    private static void denied(StringBuilder out, String sql, List<Token> t, int not, IntPredicate left) {
        boolean bracket = isPunct(t.get(not + 1), "(");
        int column = bracket ? not + 2 : not + 1;
        int next = SqlFilters.operandEnd(t, column);
        if (next < 0 || IntStream.range(column, next).anyMatch(left)) return;
        int end = isOp(t.get(next), "=") && isValueAt(t, next + 1) ? next + 2 : predicateEnd(t, next);
        if (bracket) end = end >= 0 && end < t.size() && isPunct(t.get(end), ")") ? end + 1 : -1;
        keep(out, sql, t, not, column, next, end);
    }

    /** Writes {@code (… OR column IS NULL)} around the condition from {@code start} to {@code end}, -1 for none read. */
    private static void keep(StringBuilder out, String sql, List<Token> t, int start, int column, int columnEnd, int end) {
        if (end < 0 || !SqlFilters.ends(t, end)) return;
        String name = sql.substring(t.get(column).start(), t.get(columnEnd - 1).end());
        out.insert(t.get(end - 1).end(), " OR " + name + " IS NULL)");
        out.insert(t.get(start).start(), "(");
    }

    /** Past the {@code LIKE 'x' [ESCAPE 'y']} or the {@code IN ('a', 'b')} written at {@code i}; -1 for anything else. */
    private static int predicateEnd(List<Token> t, int i) {
        if (i + 1 >= t.size()) return -1;
        if (isKeyword(t.get(i), "like") || isKeyword(t.get(i), "ilike")) {
            if (t.get(i + 1).kind() != Kind.STRING || t.get(i + 1).text().replaceAll("(?<!\\\\)[%_]", "").isBlank()) return -1;
            boolean escape = i + 3 < t.size() && isKeyword(t.get(i + 2), "escape") && t.get(i + 3).kind() == Kind.STRING;
            return escape ? i + 4 : i + 2;
        }
        if (!isKeyword(t.get(i), "in") || !isPunct(t.get(i + 1), "(")) return -1;
        boolean values = SqlFilters.cleanList(t, i + 2, Kind.STRING).filter(l -> l.stream().allMatch(Text::present)).isPresent();
        return values ? SqlFilters.matchingParen(t, i + 1) + 1 : -1;
    }

    private static boolean isValueAt(List<Token> t, int i) {
        return i < t.size() && isValue(t.get(i));
    }

    /** A text a cell can hold; never {@code ''}: what is not empty is what the query asks for then. */
    private static boolean isValue(Token token) {
        return token.kind() == Kind.STRING && !token.text().isBlank();
    }
}
