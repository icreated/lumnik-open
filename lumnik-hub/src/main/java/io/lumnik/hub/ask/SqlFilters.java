package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Extracts the lexical shapes the ask pipeline reasons about — the bare-column filters that
 * {@link DomainGuard} and
 * {@link UndocumentedColumnGuard} both inspect: {@code col = 'v'} / {@code col <> 'v'} /
 * {@code col != 'v'} / {@code col IN ('a','b')} / {@code col NOT IN ('a','b')}. Purely LEXICAL — no policy: the guards apply their own
 * semantic checks (declared? in-domain? a niladic keyword?). A numeric RHS never yields a LITERAL filter —
 * {@link #columnNumberFilters} reads those apart (#1338); a qualified or cast column, a function-wrapped
 * column, and a non-clean IN list never yield a filter (the deliberate fail-opens).
 * A QUOTED name is not among them: {@code SchemaCard} renders every column quoted, since that is the only
 * form a model can copy for a name carrying a dot, a space or a currency sign — so excluding quoted
 * identifiers would blind both guards to the filters the model actually writes.
 */
final class SqlFilters {

    private SqlFilters() {}

    /**
     * A column filter against one or more string literals. {@code column} is the original-case text with
     * any quotes stripped; {@code quoted} says how the query spelled it, which is the only thing that
     * separates a column NAMED like a keyword from the keyword itself — Postgres draws that line at the
     * quotes, and so must every reader of this record.
     */
    record Filter(String column, List<String> values, boolean quoted) {}

    /**
     * The parenthesised {@code SELECT} that follows an {@code =}, returned as its ORIGINAL text so
     * the caller can run it — {@code AmbiguousFilterGuard} uses it to say which rows a filter
     * matched when PostgreSQL refused a multi-row scalar subquery.
     *
     * <p>Token offsets are what make this a slice rather than a re-serialisation: {@code Token}
     * carries {@code [start, end)} precisely "so a caller can rewrite one token without re-scanning
     * the text". An earlier version hand-scanned instead, on the written claim that no offsets
     * existed — they do, and the scanner it justified had no idea what a comment was, so it read
     * {@code -- id = (SELECT …)} as code and offered ids from a query nobody ran.
     *
     * <p>Fail-open like the rest of this class: an unrecognised shape returns empty.
     */
    static Optional<String> scalarSubquery(String sql) {
        if (sql == null) return Optional.empty();
        List<Token> tokens = SqlLexer.tokenize(sql);
        for (int i = 0; i + 2 < tokens.size(); i++) {
            if (!isOp(tokens.get(i), "=") || !isPunct(tokens.get(i + 1), "(")) continue;
            if (!isKeyword(tokens.get(i + 2), "select")) continue;
            int close = matchingParen(tokens, i + 1);
            if (close < 0) continue;
            return Optional.of(sql.substring(tokens.get(i + 1).end(), tokens.get(close).start()).trim());
        }
        return Optional.empty();
    }

    /** The index of the {@code )} closing the {@code (} at {@code open}, or -1 when unbalanced. */
    static int matchingParen(List<Token> tokens, int open) {
        int depth = 0;
        for (int i = open; i < tokens.size(); i++) {
            if (isPunct(tokens.get(i), "(")) depth++;
            else if (isPunct(tokens.get(i), ")") && --depth == 0) return i;
        }
        return -1;
    }

    /** The {@code (} the {@code )} at {@code close} closes; -1 when unbalanced. */
    static int openingParen(List<Token> t, int close) {
        int depth = 0;
        for (int j = close; j >= 0; j--) {
            if (isPunct(t.get(j), ")")) depth++;
            else if (isPunct(t.get(j), "(") && --depth == 0) return j;
        }
        return -1;
    }

    /** The end of the casts written from {@code i}: {@code ::numeric(12, 2)}, {@code ::pg_catalog.text}; -1 for a broken one. */
    static int castEnd(List<Token> t, int i, int to) {
        while (i + 1 < to && isOp(t.get(i), "::")) {
            i = lastPart(t, i + 1, to) + 1;
            if (i == 0) return -1;
            if (i < to && isPunct(t.get(i), "(")) i = matchingParen(t, i) + 1;
            if (i == 0) return -1;
        }
        return i;
    }

    /** The last part of the name written at {@code from}, {@code c} in {@code a.b.c}; -1 when no name is there. */
    static int lastPart(List<Token> t, int from, int to) {
        if (from < 0 || from >= to || t.get(from).kind() != Kind.IDENT) return -1;
        int i = from;
        while (i + 2 < to && isPunct(t.get(i + 1), ".") && t.get(i + 2).kind() == Kind.IDENT) i += 2;
        return i;
    }

    /** Past the column or the call written at {@code from}, its casts included; -1 when something else is there, or nothing after. */
    static int operandEnd(List<Token> t, int from) {
        int last = lastPart(t, from, t.size());
        if (last < 0 || isSyntaxWord(t.get(from))) return -1;
        int end = last + 1 < t.size() && isPunct(t.get(last + 1), "(") ? matchingParen(t, last + 1) + 1 : last + 1;
        end = end == 0 ? -1 : castEnd(t, end, t.size());
        return end < t.size() ? end : -1;
    }

    /** What stands before a whole operand: after any other token, only its end was read. */
    static final Set<String> BEFORE_OPERAND = Set.of("where", "and", "or", "not", "on", "having", "when", "select");

    /** What may stand after a whole literal: a type of several words, {@code AT TIME ZONE} go on with it. */
    static final Set<String> AFTER_LITERAL = Set.of("and", "or", "group", "order", "having", "limit", "offset", "then",
        "as", "union", "window", "fetch");

    /** Where the operand that ends at {@code end} starts: a column, a call, either one cast; -1 when it is anything else. */
    static int operand(List<Token> t, int end) {
        int i = end;
        while (i >= 2 && isOp(t.get(i - 1), "::")) i -= 2;
        if (i >= 0 && isPunct(t.get(i), ")")) {
            int depth = 1;
            while (depth > 0 && --i >= 0) {
                if (isPunct(t.get(i), ")")) depth++;
                else if (isPunct(t.get(i), "(")) depth--;
            }
            if (i > 0 && calledFunction(t, i - 1) != null) i--;
        } else if (i < 0 || t.get(i).kind() != Kind.IDENT || isSyntaxWord(t.get(i))) {
            return -1;
        }
        while (i >= 2 && isPunct(t.get(i - 1), ".")) i -= 2;
        if (i < 1) return -1;
        Token before = t.get(i - 1);
        boolean whole = isPunct(before, "(") || isPunct(before, ",")
            || isAny(before, BEFORE_OPERAND);
        return whole ? i : -1;
    }

    /** Whether nothing goes on at {@code i} with the literal before it. */
    static boolean ends(List<Token> t, int i) {
        return i >= t.size() || isPunct(t.get(i), ")") || isPunct(t.get(i), ",")
            || isOp(t.get(i), ";") || isAny(t.get(i), AFTER_LITERAL);
    }

    /** Every literal filter the domain guard can enforce. (S3776: a guard chain plus two shapes.) */
    static List<Filter> columnLiteralFilters(List<Token> tokens) {
        return filters(tokens, Kind.STRING);
    }

    /**
     * Every filter against number literals (#1338) — {@code col = 5}, {@code col IN (1, 2.0)} — its values in
     * the canonical text a fused number column is written in ({@link #canonicalNumber}). Kept apart from
     * {@link #columnLiteralFilters}: a number on the right is as often an aggregate alias ({@code HAVING n = 3})
     * as a column, so only a reader that checks a DECLARED column's domain may use these.
     */
    static List<Filter> columnNumberFilters(List<Token> tokens) {
        return filters(tokens, Kind.NUMBER);
    }

    /**
     * A number literal as a fused number column writes it — {@code trim_scale} in the view: {@code 7.0} is
     * {@code 7}, {@code 12.50} is {@code 12.5}. Null when it is not a number by {@link ViewFilter#isNumeric}, the rule
     * every {@code =} shares (a bounded plain decimal): the literal is the model's, so a question can put
     * {@code 1e999999999} there, which {@code toPlainString} would spell out in a billion digits. Null is the guards'
     * fail-open — no filter read — never an exhausted heap.
     */
    static String canonicalNumber(String literal) {
        if (!ViewFilter.isNumeric(literal)) return null;
        return new BigDecimal(literal.strip()).stripTrailingZeros().toPlainString();
    }

    private static List<Filter> filters(List<Token> tokens, Kind literal) {
        List<Filter> filters = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            if (!isColumnRef(tokens, i)) continue;
            filterAt(tokens, i, literal).ifPresent(filters::add);
        }
        return filters;
    }

    /**
     * Every {@code col [NOT] LIKE|ILIKE 'pattern'} (#1047): the text-containment shape the SQL prompt asks for.
     * The pattern is not a value of the column's domain, so {@link DomainGuard} never reads these; they exist so
     * {@link UndocumentedColumnGuard} still sees which column was searched. The same fail-opens as the equality
     * filters: a qualified or function-wrapped column, or a non-string pattern, yields nothing.
     */
    static List<Filter> columnPatternFilters(List<Token> tokens) {
        List<Filter> filters = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            if (!isColumnRef(tokens, i)) continue;
            int op = i + 1 < tokens.size() && isKeyword(tokens.get(i + 1), "not") ? i + 2 : i + 1;
            if (op + 1 >= tokens.size()) continue;
            if ((isKeyword(tokens.get(op), "like") || isKeyword(tokens.get(op), "ilike"))
                    && tokens.get(op + 1).kind() == Kind.STRING) {
                Token col = tokens.get(i);
                filters.add(new Filter(col.text(), List.of(tokens.get(op + 1).text()), col.quoted()));
            }
        }
        return filters;
    }

    /**
     * An identifier naming a column: quoted or not, but not qualified ({@code a.b}), not a cast target
     * ({@code ::type}), and not a BARE {@code NOT} — the logical operator lexes as an identifier, and
     * reading it as one made {@code segment NOT IN (…)} refuse a DECLARED column under the name "NOT".
     * Quoted, {@code "not"} is an ordinary column name to Postgres, so the exclusion tests
     * {@code !quoted()} — the shape {@link #isKeyword} two methods below has always used.
     *
     * <p>Quoted was excluded until the card started advertising quoted names (see the class comment).
     * Postgres resolves {@code "col"} to the same column as {@code col} for a lower-case name, both
     * guards fold case before comparing, and the lexer hands over the UNQUOTED text — so inspecting it
     * needs nothing else. Function-wrapping stays excluded, but by the token that FOLLOWS the name
     * ({@code lower(col)} is followed by {@code )}, never by an operator), not by this predicate.
     */
    static boolean isColumnRef(List<Token> tokens, int i) {
        Token col = tokens.get(i);
        if (col.kind() != Kind.IDENT) return false;
        if (!col.quoted() && col.text().equalsIgnoreCase("not")) return false;
        Token prev = i > 0 ? tokens.get(i - 1) : null;
        return prev == null || !(isPunct(prev, ".") || isOp(prev, "::"));
    }

    /** {@code col = 'lit'} (or {@code <>}, {@code !=}, {@code IS DISTINCT FROM}), or {@code col IN ('a', 'b', …)} — literals of one kind. */
    private static Optional<Filter> filterAt(List<Token> tokens, int i, Kind literal) {
        if (i + 1 >= tokens.size()) return Optional.empty();
        Token col = tokens.get(i);
        Token op = tokens.get(i + 1);
        if (isComparison(op)) {
            if (i + 2 < tokens.size() && tokens.get(i + 2).kind() == literal) {
                return Optional.ofNullable(valueOf(tokens.get(i + 2))).map(v -> new Filter(col.text(), List.of(v), col.quoted()));
            }
            return Optional.empty();
        }
        if (isKeyword(op, "in") && i + 2 < tokens.size() && isPunct(tokens.get(i + 2), "(")) {
            return cleanList(tokens, i + 3, literal).map(values -> new Filter(col.text(), values, col.quoted()));
        }
        // `col NOT IN ('a','b')` — the same filter, negated. The guards treat it like `<>` already does:
        // a value outside a declared domain is a value the model invented, whichever way the test runs.
        if (isKeyword(op, "not") && i + 3 < tokens.size() && isKeyword(tokens.get(i + 2), "in")
                && isPunct(tokens.get(i + 3), "(")) {
            return cleanList(tokens, i + 4, literal).map(values -> new Filter(col.text(), values, col.quoted()));
        }
        // `col IS [NOT] DISTINCT FROM 'lit'`: `<>` and `=` that read an empty cell as a value (#2883)
        int distinct = isKeyword(op, "is") && i + 2 < tokens.size() && isKeyword(tokens.get(i + 2), "not") ? i + 3 : i + 2;
        if (isKeyword(op, "is") && distinct + 2 < tokens.size() && isKeyword(tokens.get(distinct), "distinct")
                && isKeyword(tokens.get(distinct + 1), "from") && tokens.get(distinct + 2).kind() == literal) {
            return Optional.ofNullable(valueOf(tokens.get(distinct + 2)))
                .map(v -> new Filter(col.text(), List.of(v), col.quoted()));
        }
        return Optional.empty();
    }

    // SQL niladic value keywords that can appear bare on the left of an operator but are NOT columns
    // (incl. bare `user`, a synonym of current_user). BARE is the operative word: Postgres promotes no
    // quoted token to a keyword, so `"user"` names a column, and the card hands the model every name quoted.
    private static final Set<String> VALUE_KEYWORDS = Set.of(
        "true", "false", "null", "user", "current_user", "session_user", "current_role",
        "current_catalog", "current_schema", "current_date", "current_time", "current_timestamp",
        "localtime", "localtimestamp");

    /** A name that, written bare, is a value — {@code current_date}, {@code null} — and not a column. */
    static boolean isValueKeyword(String name, boolean quoted) {
        return !quoted && VALUE_KEYWORDS.contains(name.toLowerCase(Locale.ROOT));
    }

    static boolean isKeyword(Token t, String word) {
        return t.kind() == Kind.IDENT && !t.quoted() && t.text().equalsIgnoreCase(word);
    }

    /** One of {@code words}, written in lower case, as a bare word of the query. */
    static boolean isAny(Token t, Set<String> words) {
        return t.kind() == Kind.IDENT && !t.quoted() && words.contains(t.text().toLowerCase(Locale.ROOT));
    }

    /**
     * The bare words of SQL's own syntax that an opening bracket may follow ({@code IN (…)}, {@code AS (…)},
     * {@code EXISTS (…)}, {@code OVER (…)}): no function. A word missing here reads as a call, the coarse side.
     */
    private static final Set<String> SYNTAX = Set.of("all", "and", "any", "as", "between", "by", "case", "distinct",
        "else", "except", "exists", "filter", "from", "group", "having", "ilike", "in", "intersect", "is", "join",
        "lateral", "like", "limit", "materialized", "not", "offset", "on", "or", "over", "select", "some", "then",
        "union", "using", "values", "when", "where", "with");

    /** A bare word of SQL's own syntax ({@link #SYNTAX}): never a column, a function nor a type. */
    static boolean isSyntaxWord(Token t) {
        return t.kind() == Kind.IDENT && !t.quoted() && SYNTAX.contains(t.text().toLowerCase(Locale.ROOT));
    }

    /**
     * The function the token at {@code i} calls, or null when it calls none: a name followed by its opening bracket,
     * as PostgreSQL reads it (a bare name folded to lower case, a quoted one exactly). Never a word of {@link #SYNTAX},
     * nor a type or an alias ({@code ::numeric(12, 2)}, {@code AS numeric(12, 2)}, {@code AS m(a, b)}).
     * {@code pg_catalog.max(…)} calls {@code max}; another qualifier is part of the name ({@code public.max}), never a
     * built-in.
     */
    static String calledFunction(List<Token> tokens, int i) {
        Token t = tokens.get(i);
        if (t.kind() != Kind.IDENT || i + 1 >= tokens.size() || !isPunct(tokens.get(i + 1), "(")) return null;
        if (isSyntaxWord(t)) return null;
        Token before = i > 0 ? tokens.get(i - 1) : null;
        if (before != null && (isOp(before, "::") || isKeyword(before, "as"))) return null;
        String name = SqlRelation.identifier(t);
        if (before == null || !isPunct(before, ".") || i < 2) return name;
        String qualifier = SqlRelation.identifier(tokens.get(i - 2));
        return qualifier.equals("pg_catalog") ? name : qualifier + "." + name;
    }

    private static boolean isComparison(Token op) {
        return op.kind() == Kind.OP
            && (op.text().equals("=") || op.text().equals("<>") || op.text().equals("!="));
    }

    /** A string literal's text, or a number literal's canonical text. */
    private static String valueOf(Token t) {
        return t.kind() == Kind.NUMBER ? canonicalNumber(t.text()) : t.text();
    }

    /** From the token after {@code (}, read {@code LIT (, LIT)* )} with every LIT of {@code literal}'s kind — the
     *  values, or empty if not a clean list (another kind, a mix, or unterminated). */
    static Optional<List<String>> cleanList(List<Token> tokens, int start, Kind literal) {
        List<String> values = new ArrayList<>();
        int i = start;
        while (i < tokens.size()) {
            Token t = tokens.get(i);
            String value = t.kind() == literal ? valueOf(t) : null;
            if (value == null) return Optional.empty();
            values.add(value);
            i++;
            if (i >= tokens.size()) return Optional.empty();
            Token sep = tokens.get(i);
            if (isPunct(sep, ")")) return Optional.of(values);
            if (!isPunct(sep, ",")) return Optional.empty();
            i++;
        }
        return Optional.empty();
    }

    static boolean isPunct(Token t, String s) { return t.kind() == Kind.PUNCT && t.text().equals(s); }
    static boolean isOp(Token t, String s) { return t.kind() == Kind.OP && t.text().equals(s); }
}
