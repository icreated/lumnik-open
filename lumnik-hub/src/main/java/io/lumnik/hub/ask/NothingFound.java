package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The one row a query returns whatever it matched, when it matched nothing (#2842). « Avons-nous un client nommé
 * Etancheite Krakow 1004 ? » ran {@code CASE WHEN COUNT(*) > 0 THEN 'Oui' ELSE 'Non' END} and was answered « Non »: the
 * customer is there, written with its accents. Read per item of the select list:
 * <ul>
 *   <li>{@code NULL}: nothing was read;</li>
 *   <li>{@code false}, or a word for no the query itself wrote in its {@code ELSE}: when the condition, read whole, asks
 *       only whether something is there — {@code EXISTS}, or a count compared with none ({@code > 0}, {@code >= 1},
 *       {@code <> 0});</li>
 *   <li>0: when the item counts, or falls back ({@code COALESCE}).</li>
 * </ul>
 *
 * <p>Any other row stands: one looked up ({@code FROM} with no aggregate), a threshold missed ({@code > 5}), a total of 0
 * or below it ({@code SUM(balance) > 0}: the rows were found, and added), a « no » that means rows were found
 * ({@code NOT EXISTS}, {@code = 0}, {@code THEN 'Non'}).
 */
final class NothingFound {

    private static final Pattern NO = Pattern.compile("(?:non?|false|faux|aucune?|none)(?![\\p{L}\\p{N}]).*", Pattern.DOTALL);

    private NothingFound() {}

    /** {@code values}: the row's, in the select list's order. */
    static boolean in(List<Token> t, List<Object> values) {
        List<List<Token>> items = alwaysOneRow(t);
        if (items.isEmpty() || items.size() != values.size()) return false;
        for (int i = 0; i < items.size(); i++)
            if (!empty(items.get(i), values.get(i))) return false;
        return true;
    }

    private static boolean empty(List<Token> item, Object value) {
        return switch (value) {
            case null -> true;
            case Boolean b -> !b && (asksPresence(unnamed(item)) || noOf(unnamed(item), "false"));
            case String word -> NO.matcher(QuestionWords.fold(word.strip())).matches() && noOf(unnamed(item), word);
            case Number n -> n.doubleValue() == 0 && counts(item);
            default -> false;
        };
    }

    /**
     * The items of a select list that yields one row whatever the rest matches: every one without a {@code FROM}, or an
     * aggregate among them and no grouping. Empty for any other query.
     */
    private static List<List<Token>> alwaysOneRow(List<Token> t) {
        int select = 0;
        if (!t.isEmpty() && SqlFilters.isKeyword(t.get(0), "with"))
            while (select < t.size() && !SqlFilters.isKeyword(t.get(select), "select")) select = after(t, select);
        if (select >= t.size() || !SqlFilters.isKeyword(t.get(select), "select")) return List.of();
        List<List<Token>> items = new ArrayList<>(List.of(new ArrayList<>()));
        boolean from = false;
        for (int i = select + 1; i < t.size(); i = after(t, i)) {
            Token k = t.get(i);
            if (word(k) && DisputedRows.NOT_ONE_ROW.contains(lower(k)) || SqlFilters.isKeyword(k, "over")) return List.of();
            if (SqlFilters.isKeyword(k, "from")) from = true;
            else if (!from && SqlFilters.isPunct(k, ",")) items.add(new ArrayList<>());
            else if (!from) items.getLast().addAll(t.subList(i, after(t, i)));
        }
        return !from || items.stream().anyMatch(item -> calls(outer(item, false), DisputedRows.AGGREGATES)) ? items : List.of();
    }

    /**
     * Whether {@code condition}, read whole, is false only when nothing is there: {@code EXISTS}, a count compared with none,
     * or several of them joined by {@code OR}. Anything else in it — another test, a {@code NOT}, an {@code AND}, false as
     * soon as one side is — says something of rows that may well be there.
     */
    private static boolean asksPresence(List<Token> condition) {
        List<Token> t = bare(condition);
        if (t.isEmpty()) return false;
        if (t.size() < condition.size() && SqlFilters.isKeyword(t.getFirst(), "select")) return asksPresence(unnamed(selected(t, 1)));
        for (int i = 0; i < t.size(); i = after(t, i))
            if (SqlFilters.isKeyword(t.get(i), "or"))
                return asksPresence(t.subList(0, i)) && asksPresence(t.subList(i + 1, t.size()));
        if (SqlFilters.isKeyword(t.getFirst(), "exists")) return after(t, 1) == t.size();
        int size = t.size();
        if (size < 3 || t.getLast().kind() != Kind.NUMBER || t.get(size - 2).kind() != Kind.OP) return false;
        String op = t.get(size - 2).text();
        String to = t.getLast().text();
        boolean withNone = to.equals("0") && Set.of(">", "<>", "!=").contains(op) || to.equals("1") && op.equals(">=");
        return withNone && isCount(t.subList(0, size - 2));
    }

    /** Whether {@code item} is {@code CASE WHEN <presence> THEN … ELSE word END}: the « no » of its one test. */
    private static boolean noOf(List<Token> named, String word) {
        List<Token> item = bare(named);
        if (item.size() < 4 || !SqlFilters.isKeyword(item.getFirst(), "case") || !SqlFilters.isKeyword(item.get(1), "when")
            || !SqlFilters.isKeyword(item.getLast(), "end")) return false;
        int then = 2;
        while (then < item.size() && !SqlFilters.isKeyword(item.get(then), "then")) then = after(item, then);
        int otherwise = then;
        while (otherwise < item.size() && !SqlFilters.isKeyword(item.get(otherwise), "else")) {
            if (SqlFilters.isKeyword(item.get(otherwise), "when")) return false;
            otherwise = after(item, otherwise);
        }
        if (otherwise >= item.size()) return false;
        List<Token> no = bare(item.subList(otherwise + 1, item.size() - 1));
        return no.size() == 1 && no.getFirst().text().equalsIgnoreCase(word) && asksPresence(item.subList(2, then));
    }

    /** {@code t} out of the brackets and the casts around it: {@code (…)}, {@code …::text}, {@code CAST(… AS text)}. */
    private static List<Token> bare(List<Token> t) {
        int size = t.size();
        if (size >= 3 && SqlFilters.isOp(t.get(size - 2), "::")) return bare(t.subList(0, size - 2));
        if (size >= 2 && SqlFilters.isPunct(t.getFirst(), "(") && SqlFilters.matchingParen(t, 0) == size - 1)
            return bare(t.subList(1, size - 1));
        if (size >= 3 && SqlFilters.isKeyword(t.getFirst(), "cast") && after(t, 1) == size)
            return bare(unnamed(t.subList(2, size - 1)));
        return t;
    }

    /** {@code item} without the name it is given: {@code AS found}, or {@code found} after a bracket, a figure, END or a cast. */
    private static List<Token> unnamed(List<Token> item) {
        for (int i = 0; i < item.size(); i = after(item, i))
            if (SqlFilters.isKeyword(item.get(i), "as")) return item.subList(0, i);
        int size = item.size();
        if (size < 2 || item.getLast().kind() != Kind.IDENT) return item;
        Token before = item.get(size - 2);
        boolean named = SqlFilters.isPunct(before, ")") || before.kind() == Kind.NUMBER || SqlFilters.isKeyword(before, "end")
            || size >= 3 && SqlFilters.isOp(item.get(size - 3), "::");
        return named ? item.subList(0, size - 1) : item;
    }

    /**
     * A count, and nothing but one: {@code COUNT(…)}, filtered, cast or in a {@code COALESCE}, the count a sub-select returns,
     * or a sum of ones and zeros. Any other figure of the rows says something of them, whatever its sign.
     */
    private static boolean isCount(List<Token> operand) {
        List<Token> t = withoutCastNorFilter(operand);
        if (t.size() < 2 || !SqlFilters.isPunct(t.getLast(), ")")) return false;
        int open = SqlFilters.openingParen(t, t.size() - 1);
        List<Token> inside = t.subList(open + 1, t.size() - 1);
        if (open == 0) {
            boolean select = !inside.isEmpty() && SqlFilters.isKeyword(inside.getFirst(), "select");
            return isCount(select ? selected(inside, 1) : inside);
        }
        if (open != 1) return false;   // a figure made of several
        Token call = t.getFirst();
        if (SqlFilters.isKeyword(call, "count")) return true;
        if (SqlFilters.isKeyword(call, "coalesce")) {
            int comma = 0;
            while (comma < inside.size() && !SqlFilters.isPunct(inside.get(comma), ",")) comma = after(inside, comma);
            return isCount(inside.subList(0, Math.min(comma, inside.size())));
        }
        return SqlFilters.isKeyword(call, "sum") && onesAndZeros(inside);
    }

    /** {@code CASE WHEN … THEN 1 ELSE 0 END}, and nothing around it. */
    private static boolean onesAndZeros(List<Token> t) {
        boolean oneCase = t.stream().filter(k -> SqlFilters.isKeyword(k, "case")).count() == 1;
        if (!oneCase || !SqlFilters.isKeyword(t.getFirst(), "case") || !SqlFilters.isKeyword(t.getLast(), "end"))
            return false;
        for (int i = 0; i + 1 < t.size(); i = after(t, i)) {
            if (!SqlFilters.isKeyword(t.get(i), "then") && !SqlFilters.isKeyword(t.get(i), "else")) continue;
            Token value = t.get(i + 1);
            boolean whole = i + 2 < t.size() && (SqlFilters.isKeyword(t.get(i + 2), "when")
                || SqlFilters.isKeyword(t.get(i + 2), "else") || SqlFilters.isKeyword(t.get(i + 2), "end"));
            if (value.kind() != Kind.NUMBER || !Set.of("0", "1").contains(value.text()) || !whole) return false;
        }
        return true;
    }

    /** {@code COUNT(*) FILTER (WHERE …)::int}: the count alone. */
    private static List<Token> withoutCastNorFilter(List<Token> operand) {
        List<Token> t = operand;
        while (t.size() >= 2 && SqlFilters.isOp(t.get(t.size() - 2), "::")) t = t.subList(0, t.size() - 2);
        if (!t.isEmpty() && SqlFilters.isPunct(t.getLast(), ")")) {
            int open = SqlFilters.openingParen(t, t.size() - 1);
            if (open > 0 && SqlFilters.isKeyword(t.get(open - 1), "filter")) return t.subList(0, open - 1);
        }
        return t;
    }

    /**
     * A count, however wrapped, or a fallback around an aggregate; never a difference nor a share, whose 0 says something
     * of the rows, nor a fallback inside an aggregate, whose 0 is a total of theirs. A sub-select is read as the item it is.
     */
    private static boolean counts(List<Token> item) {
        List<Token> outer = outer(item, true);
        for (int i = 0; i < outer.size(); i++) {
            Token k = outer.get(i);
            if (SqlFilters.isOp(k, "-") || SqlFilters.isOp(k, "+")
                    || SqlFilters.isOp(k, "/") && !(i + 1 < outer.size() && outer.get(i + 1).kind() == Kind.NUMBER)) return false;
        }
        for (int i = 0; i < item.size(); i++) {
            Token k = item.get(i);
            if (!outer.contains(k)) continue;
            boolean cases = i + 2 < item.size() && SqlFilters.isKeyword(item.get(i + 2), "case");
            boolean select = i + 1 < item.size() && SqlFilters.isKeyword(item.get(i + 1), "select");
            if (SqlFilters.isKeyword(k, "count") || SqlFilters.isKeyword(k, "coalesce") || SqlFilters.isKeyword(k, "sum") && cases
                    || SqlFilters.isPunct(k, "(") && select && counts(selected(item, i + 2))) return true;
        }
        return false;
    }

    /** The select list that starts at {@code first}, up to its {@code FROM} or the bracket that ends it. */
    private static List<Token> selected(List<Token> t, int first) {
        int i = first;
        while (i < t.size() && !SqlFilters.isKeyword(t.get(i), "from") && !SqlFilters.isPunct(t.get(i), ")")) i = after(t, i);
        return t.subList(first, Math.min(i, t.size()));
    }

    /**
     * {@code item} without what stands inside a sub-select, and, with {@code calls}, inside an aggregate or its
     * {@code FILTER}: their conditions choose rows, they do not say what the figure is compared with.
     */
    private static List<Token> outer(List<Token> item, boolean calls) {
        List<Token> kept = new ArrayList<>();
        for (int i = 0; i < item.size(); i++) {
            kept.add(item.get(i));
            if (!SqlFilters.isPunct(item.get(i), "(")) continue;
            boolean select = i + 1 < item.size() && SqlFilters.isKeyword(item.get(i + 1), "select");
            boolean call = calls && i > 0 && word(item.get(i - 1))
                && (DisputedRows.AGGREGATES.contains(lower(item.get(i - 1))) || SqlFilters.isKeyword(item.get(i - 1), "filter"));
            if (select || call) i = Math.max(i, after(item, i) - 2);   // on to its closing bracket
        }
        return kept;
    }

    private static boolean calls(List<Token> item, Set<String> functions) {
        for (int i = 0; i + 1 < item.size(); i++)
            if (word(item.get(i)) && functions.contains(lower(item.get(i))) && SqlFilters.isPunct(item.get(i + 1), "(")) return true;
        return false;
    }

    /** The index past the token at {@code i}, or past the bracket it opens. */
    private static int after(List<Token> t, int i) {
        int close = SqlFilters.isPunct(t.get(i), "(") ? SqlFilters.matchingParen(t, i) : i;
        return close < 0 ? t.size() : close + 1;
    }

    private static boolean word(Token k) {
        return k.kind() == Kind.IDENT && !k.quoted();
    }

    private static String lower(Token k) {
        return k.text().toLowerCase(Locale.ROOT);
    }
}
