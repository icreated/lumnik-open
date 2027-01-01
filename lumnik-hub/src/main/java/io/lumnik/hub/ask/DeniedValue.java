package io.lumnik.hub.ask;

import static io.lumnik.hub.ask.SqlFilters.isAny;
import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isOp;
import static io.lumnik.hub.ask.SqlFilters.isPunct;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * #2883: « Combien de commandes ne sont pas livrées ? » is every order but the delivered ones. The 7B kept one other
 * status, {@code statut = 'EN_COURS'}, and 15 orders were told for 45. When the question denies a value its column
 * declares, the hub writes the condition that leaves it out. When it denies in words no declared value has ("not
 * delivered") and the query leaves nothing out, a value the question never named is refused.
 */
final class DeniedValue {

    private static final Set<String> DENIAL = Set.of("pas", "jamais", "non", "not", "never");
    /** « sauf les livrées », "except": they leave out the value right after them, and nothing more is read of them. */
    private static final Set<String> EXCEPTION = Set.of("sauf", "hors", "hormis", "excepte", "except", "excluding");
    /** A flag's no. */
    private static final Set<String> NO = Set.of("non", "n", "no", "false", "faux", "f", "0", "off");
    private static final Set<String> BOUNDS = Set.of("<", "<=", ">", ">=");
    private static final Set<String> TESTS = Set.of("is", "not", "in", "like", "ilike", "between");
    /** The words that stand beside a table's name and say nothing of its rows. */
    private static final Set<String> AROUND = Set.of("de", "du", "des", "d", "la", "le", "les", "l", "un", "une", "nos", "mes", "vos",
        "quel", "quels", "quelle", "quelles", "combien", "toutes", "tous", "liste", "qui", "que", "dont", "ne", "n", "sont", "est", "ont",
        "a", "en", "au", "aux", "avec", "sans", "sauf", "hors", "hormis", "excepte", "non", "pas", "depuis", "avant", "apres", "entre", "par", "pour",
        "et", "ou", "y", "the", "our", "all", "any", "which", "what", "many", "of", "my", "how", "every", "each", "list", "show", "number",
        "are", "is", "were", "was", "have", "has", "do", "does", "did", "not", "that", "from", "since", "before", "after", "in",
        "with", "without", "for", "by", "to", "except", "excluding", "and", "or", "between");
    /** The words between a denial and its value: « pas encore livrées », « pas au statut LIVREE ». */
    private static final Set<String> BETWEEN = Set.of("encore", "yet", "been", "ete", "de", "d", "au", "a", "l", "le", "la", "the",
        "in", "etat", "statut", "status", "les", "celles", "ceux", "those");

    private DeniedValue() {}

    /** The query keeps {@code kept}, values of {@code column} the question never named; {@code known}: what it declares. */
    record Refusal(String column, List<String> kept, List<String> known) {
        String message(String lang) {
            return AskSentences.deniedValue(lang, column, kept, known);
        }
    }

    /** A column with declared values of a table the query reads. */
    private record Declared(SchemaCard.Table table, SchemaCard.Column column) {}

    /** {@code column = 'x'} or {@code column IN ('x', 'y')}: the values, from the column's token to {@code end}. */
    private record Kept(List<String> values, int column, int end) {}

    /** {@code sql} with the one condition on a column whose value the question denies written {@code IS DISTINCT FROM} it. */
    static String leftOut(String sql, String question, SchemaCard card) {
        if (sql == null || Text.blank(question)) return sql;
        List<String> words = words(question);
        List<Token> t = SqlLexer.tokenize(sql);
        if (countsTheRest(t) || EmptyCells.hasOuterJoin(t) || isQualified(words, t, card)) return sql;
        for (Declared column : declared(t, card)) {
            List<String> named = column.column().allowedValues().stream().filter(v -> names(words, v)).toList();
            if (named.size() != 1 || !denied(words, named.getFirst())) continue;
            List<Kept> kept = kept(t, column, card);
            if (kept.size() != 1 || comparisons(t, column, card) != 1) continue;
            Kept one = kept.getFirst();
            if (Negations.around(t, one.column(), one.end() - 1) != Negations.Sense.AS_WRITTEN) continue;
            return sql.substring(0, t.get(one.column()).end()) + " IS DISTINCT FROM " + quoteLiteral(named.getFirst())
                + sql.substring(t.get(one.end() - 1).end());
        }
        return sql;
    }

    /**
     * Whether the token at {@code i} is {@code column}, its alias resolved: another table may have a column of that name, with
     * values of its own, and a subquery may give that name to anything. When nothing of the query is told to give it, it is
     * the column if no other table read has one so named.
     */
    private static boolean is(List<Token> t, int i, Declared column, SchemaCard card) {
        String name = column.column().name();
        if (!TotalForRowsGuard.names(t.get(i), name)) return false;
        SqlRelation.Source source = SqlRelation.sourceOf(t, i, card);
        if (source != null) return source.table() != null && source.table().name().equals(column.table().name()) && source.column().equals(name);
        return LeakGuard.tablesRead(t, card).stream().filter(r -> r.columns().stream().anyMatch(c -> c.name().equals(name))).count() == 1;
    }

    /** How many conditions the query sets on {@code column}, a negation of its own included. */
    private static long comparisons(List<Token> t, Declared column, SchemaCard card) {
        return IntStream.range(0, t.size() - 1).filter(i -> is(t, i, column, card)
            && (t.get(i + 1).kind() == Kind.OP && !isOp(t.get(i + 1), "::") || isAny(t.get(i + 1), TESTS))).count();
    }

    /**
     * Whether a word of the question's own qualifies the rows beside the table's name: « les commandes ouvertes ne sont pas
     * livrées », "open orders". The value kept may be that word's, whatever the denial leaves out.
     */
    private static boolean isQualified(List<String> words, List<Token> t, SchemaCard card) {
        Set<String> rows = LeakGuard.tablesRead(t, card).stream()
            .flatMap(table -> stems(words(table.label() == null ? table.name() : table.label())).stream()).collect(Collectors.toSet());
        return IntStream.range(0, words.size()).filter(i -> rows.contains(stems(List.of(words.get(i))).getFirst()))
            .anyMatch(i -> i > 0 && !AROUND.contains(words.get(i - 1)) || i + 1 < words.size() && !AROUND.contains(words.get(i + 1)));
    }

    /**
     * Refuses a value kept that the question never named, when the question denies and nothing in the query leaves rows out.
     * Silent when the value kept may be the denial: a flag's no, a value that holds the word denied ({@code INACTIF}), all
     * the values but one.
     */
    static Optional<Refusal> check(List<Token> t, String question, SchemaCard card) {
        if (Text.blank(question)) return Optional.empty();
        List<String> words = words(question);
        if (!denies(words) || leavesOut(t) || boundsANumber(t) || isQualified(words, t, card)) return Optional.empty();
        for (Declared declared : declared(t, card)) {
            SchemaCard.Column column = declared.column();
            for (Kept kept : kept(t, declared, card))
                if (column.allowedValues().size() - kept.values().size() > 1
                    && kept.values().stream().noneMatch(v -> names(words, v) || saysNo(words, v)))
                    return Optional.of(new Refusal(column.name(), kept.values(), column.allowedValues()));
        }
        return Optional.empty();
    }

    /** « ne dépassent pas 1000 € »: the bound is the denial. */
    private static boolean boundsANumber(List<Token> t) {
        return IntStream.range(1, t.size()).anyMatch(i -> t.get(i).kind() == Kind.NUMBER && BOUNDS.contains(t.get(i - 1).text()));
    }

    private static boolean saysNo(List<String> words, String value) {
        String said = String.join("", words(value));
        return NO.contains(said) || IntStream.range(0, words.size()).filter(i -> isDenial(words, i))
            .mapToObj(i -> words.stream().skip(i + 1).filter(w -> !BETWEEN.contains(w)).findFirst())
            .flatMap(Optional::stream).map(w -> stems(List.of(w)).getFirst()).anyMatch(w -> w.length() > 2 && said.contains(w));
    }

    /** The columns with declared values of the tables the query reads. */
    private static List<Declared> declared(List<Token> t, SchemaCard card) {
        return LeakGuard.tablesRead(t, card).stream().flatMap(table -> table.columns().stream()
            .filter(c -> c.allowedValues() != null && !c.allowedValues().isEmpty()).map(c -> new Declared(table, c))).toList();
    }

    private static List<Kept> kept(List<Token> t, Declared column, SchemaCard card) {
        List<Kept> kept = new ArrayList<>();
        for (int i = 0; i + 2 < t.size(); i++) {
            if (!is(t, i, column, card)) continue;
            if (isOp(t.get(i + 1), "=") && t.get(i + 2).kind() == Kind.STRING) {
                kept.add(new Kept(List.of(t.get(i + 2).text()), i, i + 3));
            } else if (isKeyword(t.get(i + 1), "in") && isPunct(t.get(i + 2), "(")) {
                int at = i;
                SqlFilters.cleanList(t, i + 3, Kind.STRING)
                    .ifPresent(values -> kept.add(new Kept(values, at, SqlFilters.matchingParen(t, at + 2) + 1)));
            }
        }
        return kept;
    }

    /** Whether the query leaves any row out by itself: a negation, an empty cell asked for, or the rest of a count. */
    private static boolean leavesOut(List<Token> t) {
        if (countsTheRest(t)) return true;
        for (int i = 0; i < t.size(); i++) {
            Token token = t.get(i);
            Token next = i + 1 < t.size() ? t.get(i + 1) : null;
            if (isOp(token, "<>") || isOp(token, "!=") || isKeyword(token, "except")) return true;
            if (isKeyword(token, "not") && !(next != null && isKeyword(next, "null"))) return true;
            if (next != null && isKeyword(token, "is") && (isKeyword(next, "null") || isKeyword(next, "distinct") || isKeyword(next, "false")))
                return true;
        }
        return false;
    }

    /**
     * What a query counts or tests to say the rest of it: a {@code CASE}, whose {@code ELSE} is the other answer, a count
     * taken from a count, {@code = 0}, {@code = false}.
     */
    private static boolean countsTheRest(List<Token> t) {
        for (int i = 0; i + 1 < t.size(); i++) {
            Token next = t.get(i + 1);
            if (isKeyword(t.get(i), "case")) return true;
            if (isOp(t.get(i), "=") && (next.text().equals("0") && next.kind() == Kind.NUMBER || isKeyword(next, "false"))) return true;
            if (isOp(t.get(i), "-") && (isPunct(next, "(") || SqlFilters.calledFunction(t, i + 1) != null)) return true;
        }
        return false;
    }

    private static boolean denies(List<String> words) {
        for (int i = 0; i < words.size(); i++) if (isDenial(words, i)) return true;
        return false;
    }

    /** « plus » denies after « ne » only: « ne sont plus en cours », never « les plus livrées ». */
    private static boolean isDenial(List<String> words, int i) {
        return DENIAL.contains(words.get(i)) || words.get(i).equals("plus")
            && words.subList(Math.max(0, i - 4), i).stream().anyMatch(w -> w.equals("ne") || w.equals("n"));
    }

    /** Whether the question names {@code value} to leave it out, each time it names it: « livrées et non livrées » asks for both. */
    private static boolean denied(List<String> words, String value) {
        List<String> said = stems(words(value));
        int[] at = IntStream.range(0, words.size()).filter(i -> startsWith(words, i, said)).toArray();
        return at.length > 0 && Arrays.stream(at).allMatch(i -> isLeftOut(words, i));
    }

    /** Whether what the question says at {@code i} comes right after a denial or an exception. */
    private static boolean isLeftOut(List<String> words, int i) {
        int before = i - 1;
        while (before >= 0 && BETWEEN.contains(words.get(before))) before--;
        return before >= 0 && (isDenial(words, before) || EXCEPTION.contains(words.get(before)));
    }

    /** Whether the question names {@code value}, its accents, case, gender and number aside. */
    private static boolean names(List<String> words, String value) {
        List<String> said = stems(words(value));
        return IntStream.range(0, words.size()).anyMatch(i -> startsWith(words, i, said));
    }

    private static boolean startsWith(List<String> words, int from, List<String> stems) {
        return !stems.isEmpty() && from + stems.size() <= words.size()
            && stems(words.subList(from, from + stems.size())).equals(stems);
    }

    private static List<String> words(String text) {
        return Arrays.stream(QuestionWords.fold(text).replace("n't", " not ").split("[^\\p{L}\\p{N}]+")).filter(Text::present).toList();
    }

    /** « livrées », « livré » and {@code LIVREE} are one word. */
    private static List<String> stems(List<String> words) {
        return words.stream().map(w -> {
            String stem = w.replaceFirst("[es]+$", "");
            return stem.length() < 3 ? w : stem;
        }).toList();
    }
}
