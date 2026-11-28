package io.lumnik.hub.metric;

import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Call;
import io.lumnik.hub.metric.MetricExpr.Column;
import io.lumnik.hub.metric.MetricExpr.Literal;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricExpr.Neg;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The formula text of a kind:Metric measure, parsed into a {@link MetricExpr}: numbers, identifiers,
 * {@code + - * /}, unary minus, parentheses and a closed list of functions. A hand-written recursive descent, so
 * nothing outside that alphabet can reach the tree; every refusal says where it stopped and never quotes more than
 * one character of the text.
 */
public final class MetricExprParser {

    static final int MAX_LENGTH = 200;
    static final int MAX_DEPTH = 8;
    static final int MAX_LITERAL = 30;
    private static final int MAX_ROUND_DIGITS = 10;

    /** Function name to {min, max} arity. */
    private static final Map<String, int[]> FUNCTIONS = Map.of(
        "round", new int[] {1, 2},
        "abs", new int[] {1, 1},
        "coalesce", new int[] {2, 4},
        "least", new int[] {2, 4},
        "greatest", new int[] {2, 4});
    private static final String FUNCTION_LIST = "round, abs, coalesce, least, greatest";

    private final String text;
    private final boolean formula;
    private int pos;
    private int depth;

    private MetricExprParser(String text, boolean formula) {
        this.text = text;
        this.formula = formula;
    }

    /** Identifiers become {@link Column} when {@code formula} is false, {@link MeasureRef} when true. */
    public static MetricExpr parse(String text, boolean formula) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("the expression is empty");
        if (text.length() > MAX_LENGTH)
            throw new IllegalArgumentException("the expression is longer than " + MAX_LENGTH + " characters");
        MetricExprParser p = new MetricExprParser(text, formula);
        MetricExpr e = p.additive();
        p.skipSpaces();
        if (p.pos < text.length()) throw p.unexpected();
        return e;
    }

    private MetricExpr additive() {
        MetricExpr left = multiplicative();
        while (true) {
            skipSpaces();
            char c = peek();
            if (c != '+' && c != '-') return left;
            pos++;
            left = new Binary(c, left, multiplicative());
        }
    }

    private MetricExpr multiplicative() {
        MetricExpr left = unary();
        while (true) {
            skipSpaces();
            char c = peek();
            if (c != '*' && c != '/') return left;
            pos++;
            left = new Binary(c, left, unary());
        }
    }

    private MetricExpr unary() {
        skipSpaces();
        if (peek() == '-') {
            pos++;
            return new Neg(unary());
        }
        return primary();
    }

    private MetricExpr primary() {
        skipSpaces();
        char c = peek();
        if (c == '(') {
            pos++;
            MetricExpr inner = nested(this::additive);
            expect(')');
            return inner;
        }
        if (isDigit(c)) return number();
        if (isIdentStart(c)) {
            int start = pos;
            while (isIdentPart(peek())) pos++;
            String name = text.substring(start, pos);
            skipSpaces();
            if (peek() == '(') return call(name);
            return formula ? new MeasureRef(name) : new Column(name);
        }
        throw unexpected();
    }

    private MetricExpr call(String name) {
        int[] arity = FUNCTIONS.get(name);
        if (arity == null)
            throw new IllegalArgumentException("unexpected function '" + name + "' at position " + (pos - name.length())
                + ": the functions are " + FUNCTION_LIST);
        pos++; // (
        List<MetricExpr> args = nested(() -> {
            List<MetricExpr> list = new ArrayList<>();
            skipSpaces();
            if (peek() == ')') return list; // no argument: the arity check below says so
            list.add(additive());
            skipSpaces();
            while (peek() == ',') {
                pos++;
                list.add(additive());
                skipSpaces();
            }
            return list;
        });
        expect(')');
        if (args.size() < arity[0] || args.size() > arity[1])
            throw new IllegalArgumentException(name + " takes " + (arity[0] == arity[1] ? "" + arity[0]
                : arity[0] + " to " + arity[1]) + " arguments, not " + args.size());
        if (name.equals("round") && args.size() == 2) checkRoundDigits(args.get(1));
        return new Call(name, List.copyOf(args));
    }

    private static void checkRoundDigits(MetricExpr n) {
        boolean ok = n instanceof Literal(BigDecimal v) && v.scale() == 0
            && v.signum() >= 0 && v.compareTo(BigDecimal.valueOf(MAX_ROUND_DIGITS)) <= 0; // intValue() would wrap
        if (!ok) throw new IllegalArgumentException(
            "round's second argument must be a whole number from 0 to " + MAX_ROUND_DIGITS);
    }

    private MetricExpr number() {
        int start = pos;
        while (isDigit(peek())) pos++;
        if (peek() == '.') {
            pos++;
            if (!isDigit(peek())) throw unexpected();
            while (isDigit(peek())) pos++;
        }
        if (peek() == 'e' || peek() == 'E')
            throw new IllegalArgumentException("a number literal takes no exponent, at position " + pos);
        if (pos - start > MAX_LITERAL)
            throw new IllegalArgumentException("a number literal is longer than " + MAX_LITERAL
                + " characters, at position " + start);
        return new Literal(new BigDecimal(text.substring(start, pos)));
    }

    private <T> T nested(Supplier<T> body) {
        if (++depth > MAX_DEPTH)
            throw new IllegalArgumentException("the expression is nested more than " + MAX_DEPTH + " levels deep");
        T result = body.get();
        depth--;
        return result;
    }

    private void expect(char c) {
        skipSpaces();
        if (peek() != c) throw unexpected();
        pos++;
    }

    private IllegalArgumentException unexpected() {
        if (pos >= text.length()) return new IllegalArgumentException("unexpected end of the expression");
        return new IllegalArgumentException("unexpected '" + text.charAt(pos) + "' at position " + pos);
    }

    private void skipSpaces() {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
    }

    /** NUL at the end of the text, which no branch accepts. */
    private char peek() {
        return pos < text.length() ? text.charAt(pos) : '\0';
    }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    private static boolean isIdentStart(char c) { return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }

    private static boolean isIdentPart(char c) { return isIdentStart(c) || isDigit(c); }
}
