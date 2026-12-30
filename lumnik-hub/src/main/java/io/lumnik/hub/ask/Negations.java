package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isOp;
import static io.lumnik.hub.ask.SqlFilters.isPunct;

/**
 * What the negations around a comparison make of it (#2841): {@code NOT (d >= '2026-03-01')} keeps the rows before March.
 * Lexical, from the comparison outwards: a {@code NOT} that holds it alone turns it round, and any other negation around it
 * — over several conditions, a subquery, {@code EXCEPT}, a {@code CASE} that answers no — is not read, and says so.
 */
final class Negations {

    enum Sense { AS_WRITTEN, TURNED, UNREAD }

    /** A word that ends an operand: what stands before it is another condition, or another clause. */
    private static final Set<String> ANOTHER_CONDITION = Set.of("and", "or", "where", "on", "having", "when", "then", "else",
        "select", "from", "join", "by", "union", "intersect", "except", "using", "filter");

    private Negations() {}

    /** The sense of the comparison written from the token {@code first}, one of its operands', to {@code last}. */
    static Sense around(List<Token> t, int first, int last) {
        boolean turned = false;
        boolean alone = true;   // nothing else between the comparison and where the reading stands
        int end = last;
        boolean crossed = false;
        if (answersNo(t, end + 1)) return Sense.UNREAD;
        for (int i = first - 1; i >= 0; i--) {
            Token token = t.get(i);
            if (isPunct(token, ")")) {
                i = Math.max(0, SqlFilters.openingParen(t, i));
            } else if (isPunct(token, "(")) {
                int close = SqlFilters.matchingParen(t, i);
                alone &= !crossed && !anotherConditionBefore(t, end + 1, close);
                crossed = false;
                end = close < 0 ? t.size() : close;
                if (answersNo(t, end + 1)) return Sense.UNREAD;
            } else if (isKeyword(token, "except")) {
                return Sense.UNREAD;
            } else if (isPunct(token, ",") || isAnotherCondition(token)) {
                crossed = true;
            } else if (isKeyword(token, "not") && !crossed) {
                // over one condition: the comparison turned round; over more, or over a subquery: no single bound
                if (!alone) return Sense.UNREAD;
                turned = !turned;
            }
        }
        return turned ? Sense.TURNED : Sense.AS_WRITTEN;
    }

    /** Whether the condition that ends before {@code i} is taken for its contrary: {@code IS FALSE}, {@code THEN 0}. */
    private static boolean answersNo(List<Token> t, int i) {
        if (i >= t.size()) return false;
        if (isKeyword(t.get(i), "is")) {
            boolean not = i + 1 < t.size() && isKeyword(t.get(i + 1), "not");
            int value = not ? i + 2 : i + 1;
            return value < t.size() && isKeyword(t.get(value), not ? "true" : "false");
        }
        if (i + 1 >= t.size()) return false;
        Token value = t.get(i + 1);
        if (isOp(t.get(i), "=")) return isKeyword(value, "false");
        if (isOp(t.get(i), "<>") || isOp(t.get(i), "!=")) return isKeyword(value, "true");
        return isKeyword(t.get(i), "then") && (isKeyword(value, "false") || isKeyword(value, "null")
            || value.kind() == Kind.NUMBER && value.text().equals("0"));
    }

    private static boolean anotherConditionBefore(List<Token> t, int from, int close) {
        int stop = close < 0 ? t.size() : close;
        for (int i = from; i < stop; i++) {
            if (isPunct(t.get(i), "(")) {
                int inner = SqlFilters.matchingParen(t, i);
                if (inner < 0) return true;
                i = inner;
            } else if (isAnotherCondition(t.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAnotherCondition(Token token) {
        return token.kind() == Kind.IDENT && !token.quoted()
            && ANOTHER_CONDITION.contains(token.text().toLowerCase(Locale.ROOT));
    }
}
