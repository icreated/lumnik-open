package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import io.lumnik.hub.metric.MetricExpr;
import io.lumnik.hub.metric.MetricExpr.Binary;
import io.lumnik.hub.metric.MetricExpr.Call;
import io.lumnik.hub.metric.MetricExpr.Literal;
import io.lumnik.hub.metric.MetricExpr.MeasureRef;
import io.lumnik.hub.metric.MetricExpr.Neg;
import io.lumnik.hub.metric.MetricExprParser;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;
import org.jboss.logging.Logger;

import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isOp;
import static io.lumnik.hub.ask.SqlFilters.isSyntaxWord;
import static io.lumnik.hub.ask.SqlFilters.isPunct;

/**
 * #2315: an Entity declares a figure as a formula (#2300) and the chat reads that column; it never builds the figure
 * again from the formula's operands. An arithmetic expression that combines exactly the operand columns of a declared
 * formula, under the formula's top operator, is refused before it runs, naming the column to read instead.
 *
 * <p>The match is by column and on the formula's <em>declared</em> operands (never unfolded to the metrics under them),
 * after what does not change the figure is set aside: brackets, casts, {@code NULLIF}/{@code COALESCE} with a constant,
 * {@code ROUND}/{@code TRUNC}, a table qualifier, a factor of 1 anywhere in a product, and a factor of 100 around the
 * whole figure (at its top, or as a factor of the whole quotient: {@code 100 * a / b}, {@code a / b * 100},
 * {@code a * 100 / b}; never inside a divisor: {@code a / (b * 100)} is another figure). A {@code +} or {@code *} chain
 * is a multiset of terms, in any order, and matches a formula of that operator when the formula's terms are a part of
 * it ({@code open + fee + ordered} contains {@code open + ordered}); {@code -} and {@code /} keep their roles. A column
 * qualified by another relation than the Entity's view is another column, and all the operands of a match come from
 * <em>one</em> row: the same qualifier, or none with a single relation of the view in that select (a self-join is two
 * rows). A name the query itself defines as the alias of an expression other than the bare column
 * ({@code sum(open_amount) AS open_amount}) is not the Entity's column. It is <b>row-level only</b>: the operands inside
 * aggregates ({@code sum(a) / sum(b)}) are a group's ratio of sums, a different figure, and pass; so does any other use
 * of an operand (a filter, a select, another arithmetic).
 *
 * <p>Known misses, which pass: a column qualified by a derived table's alias ({@code s.open_amount} over
 * {@code (SELECT * FROM v) s}); an alias defined in one select and read as the Entity's column in another; an expression
 * nested deeper than {@link #MAX_DEPTH}.
 *
 * <p>The formula is the one the card carries as the manifest wrote it ({@link SchemaCard.Composed#formula}); the SQL
 * is read on {@link Token}s by a small arithmetic reader, the lexer being all the guards have.
 * Lexical and coarse on purpose, as {@link JoinedSumGuard} is: a query it cannot read passes, it never refuses what it
 * did not understand, and nothing it reads can fail the Ask ({@link #check}).
 */
final class DeclaredFormulaGuard {

    private static final Logger LOG = Logger.getLogger(DeclaredFormulaGuard.class);

    /** The nesting and the height of an expression the reader follows, as {@code MetricExprParser}'s own bound: past it, unreadable. */
    static final int MAX_DEPTH = 64;

    private static final Set<String> ARITHMETIC = Set.of("+", "-", "*", "/");

    private DeclaredFormulaGuard() {}

    /**
     * The refusal: the formula's column, to read in place of the figure rebuilt from its operands; or a duration's
     * ({@code duration}, #2399), to read in place of the days counted again from its two dates.
     */
    record Refusal(String column, boolean duration) {
        Refusal(String column) {
            this(column, false);
        }

        String message(String lang) {
            return duration ? AskSentences.declaredDuration(lang, column) : AskSentences.declaredFormula(lang, column);
        }
    }

    /**
     * The one entry point, and it never throws: whatever goes wrong while reading (a shape the reader did not foresee, a
     * stack too deep) means the SQL cannot be read, so it passes.
     */
    static Optional<Refusal> check(List<Token> t, SchemaCard card) {
        try {
            return find(t, card);
        } catch (RuntimeException | StackOverflowError e) {
            LOG.debugf(e, "DeclaredFormulaGuard could not read the query; it passes");
            return Optional.empty();
        }
    }

    private static Optional<Refusal> find(List<Token> t, SchemaCard card) {
        if (t == null || card == null || t.isEmpty()) return Optional.empty();
        // the fast path: most cards declare no formula and no duration
        if (card.tables().stream().allMatch(table -> table.composed().isEmpty() && table.durations().isEmpty()))
            return Optional.empty();
        Set<String> read = LeakGuard.declaredReads(t, card);
        Set<String> aliases = computedAliases(t);
        int[] groups = groups(t);
        for (SchemaCard.Table table : card.tables()) {
            if (!read.contains(LeakGuard.withSchema(table.name()))) continue;
            Set<String> own = new HashSet<>();
            table.columns().forEach(c -> own.add(c.name()));
            Scope scope = new Scope(TotalForRowsGuard.qualifiers(t, table), own, otherColumns(card, table, read), aliases,
                rowAt(t, table, groups));
            Figures figures = new Figures(true);
            for (MetricExpr e : expressions(t, scope)) figures.add(e);
            for (SchemaCard.Composed composed : table.composed()) {
                MetricExpr formula = declared(composed.formula());
                if (formula != null && figures.has(formula)) return Optional.of(new Refusal(composed.column()));
            }
            // #2399: a duration is the figure to - from of its two dates; either order counts its days again
            for (SchemaCard.Duration d : table.durations()) {
                MetricExpr forward = declared(d.to() + " - " + d.from());
                MetricExpr backward = declared(d.from() + " - " + d.to());
                if (forward != null && (figures.has(forward) || figures.has(backward)))
                    return Optional.of(new Refusal(d.column(), true));
            }
        }
        return Optional.empty();
    }

    /** The columns the other card tables the SQL reads declare: an unqualified name of theirs is not the Entity's. */
    private static Set<String> otherColumns(SchemaCard card, SchemaCard.Table table, Set<String> read) {
        Set<String> names = new HashSet<>();
        for (SchemaCard.Table other : card.tables())
            if (other != table && read.contains(LeakGuard.withSchema(other.name())))
                other.columns().forEach(c -> names.add(c.name()));
        return names;
    }

    /**
     * The formula as the manifest wrote it, normalised; null when there is none (a metric's own, a card stored before
     * it) or when it is not a figure of an operator over columns (it does not parse, or is a column alone).
     */
    static MetricExpr declared(String written) {
        if (written == null) return null;
        try {
            MetricExpr formula = topped(normalised(MetricExprParser.parse(written, true)));
            return formula instanceof Binary && hasColumn(formula) ? formula : null;
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    private static boolean hasColumn(MetricExpr e) {
        return e instanceof MeasureRef || e.children().stream().anyMatch(DeclaredFormulaGuard::hasColumn);
    }

    // ---- the arithmetic of the SQL ----------------------------------------------------------------------------

    /**
     * What the reader needs of the query for one Entity's table: how a column name is read. {@code aliases}: the names
     * the query gives to an expression other than the bare column. {@code rowAt}: the row an unqualified column at a
     * token position belongs to, or null when it is no row's (two relations of the view in its select).
     */
    record Scope(Set<String> qualifiers, Set<String> own, Set<String> others, Set<String> aliases,
                 IntFunction<String> rowAt) {}

    /** The row of an operand is kept after its name, so a match can ask that all come from one. */
    private static final char ROW = '\u0000';

    private static String refName(String column, String row) {
        return column + ROW + row;
    }

    private static String plain(String name) {
        int at = name.indexOf(ROW);
        return at < 0 ? name : name.substring(0, at);
    }

    /** The row of an operand the reader took for the Entity's column; null for any other. */
    private static String rowOf(String name) {
        int at = name.indexOf(ROW);
        return at < 0 ? null : name.substring(at + 1);
    }

    /** Each token's innermost sub-select: a select and the relations it reads share one; a call's brackets are no group. */
    private static int[] groups(List<Token> t) {
        int[] groups = new int[t.size()];
        Deque<Integer> open = new ArrayDeque<>();
        int next = 0;
        int current = 0;
        for (int i = 0; i < t.size(); i++) {
            if (isPunct(t.get(i), ")") && !open.isEmpty()) current = open.pop();
            groups[i] = current;
            if (isPunct(t.get(i), "(")) {
                open.push(current);
                boolean subSelect = i + 1 < t.size() && (isKeyword(t.get(i + 1), "select") || isKeyword(t.get(i + 1), "with"));
                if (subSelect) current = ++next;
            }
        }
        return groups;
    }

    /**
     * An unqualified column's row: the qualifier of the one relation of the table's view in its select; "" when the
     * select reads none (a derived table or a CTE passes the column on), and null with two or more (a self-join).
     */
    private static IntFunction<String> rowAt(List<Token> t, SchemaCard.Table table, int[] groups) {
        String view = LeakGuard.qualified(table.name());
        Map<Integer, List<String>> byGroup = new HashMap<>();
        for (int i = 0; i < t.size(); i++) {
            SqlRelation relation = SqlRelation.at(t, i);
            if (relation != null && relation.fqn().toLowerCase(Locale.ROOT).equals(view))
                byGroup.computeIfAbsent(groups[i], g -> new ArrayList<>()).add(relation.qualifier());
        }
        return at -> {
            List<String> relations = byGroup.getOrDefault(groups[at], List.of());
            return relations.isEmpty() ? "" : relations.size() == 1 ? relations.get(0) : null;
        };
    }

    /**
     * The names the SQL defines as the output alias of an expression other than the bare column of that name
     * ({@code sum(a) AS a}, {@code sum(a) a}, {@code b AS a}); {@code a AS a} and {@code t.a a} stay the column. Read on
     * the whole query: an alias of one select also hides the column in another, which passes (a miss, never a refusal).
     */
    private static Set<String> computedAliases(List<Token> t) {
        Set<String> aliases = new HashSet<>();
        Deque<Boolean> inCast = new ArrayDeque<>();
        for (int i = 0; i < t.size(); i++) {
            Token k = t.get(i);
            if (isPunct(k, "(")) {
                inCast.push(i > 0 && isKeyword(t.get(i - 1), "cast"));
            } else if (isPunct(k, ")")) {
                if (!inCast.isEmpty()) inCast.pop();
            } else if (isKeyword(k, "as") && (inCast.isEmpty() || !inCast.peek()) && i > 0 && i + 1 < t.size()
                    && t.get(i + 1).kind() == Kind.IDENT) {
                addAlias(t, i - 1, t.get(i + 1), aliases);
            } else if (k.kind() == Kind.IDENT && !isSyntaxWord(k) && i > 0 && endsAnExpression(t.get(i - 1))
                    && (i + 1 == t.size() || isPunct(t.get(i + 1), ",") || isPunct(t.get(i + 1), ")")
                        || isKeyword(t.get(i + 1), "from"))) {
                addAlias(t, i - 1, k, aliases);   // a bare alias; a relation's own alias lands here too, harmlessly
            }
        }
        return aliases;
    }

    private static boolean endsAnExpression(Token k) {
        return isPunct(k, ")") || k.kind() == Kind.NUMBER || k.kind() == Kind.STRING
            || k.kind() == Kind.IDENT && !isSyntaxWord(k);
    }

    /** {@code name} is the alias of the expression ending at {@code end}, unless that is the bare column {@code name}. */
    private static void addAlias(List<Token> t, int end, Token name, Set<String> aliases) {
        String alias = SqlRelation.identifier(name);
        Token last = t.get(end);
        if (last.kind() == Kind.IDENT && !isSyntaxWord(last) && SqlRelation.identifier(last).equals(alias)) {
            int start = end;
            if (start >= 2 && isPunct(t.get(start - 1), ".") && t.get(start - 2).kind() == Kind.IDENT) start -= 2;
            Token before = start > 0 ? t.get(start - 1) : null;
            if (before == null || isPunct(before, ",") || isKeyword(before, "select") || isKeyword(before, "distinct"))
                return;
        }
        aliases.add(alias);
    }

    /**
     * Each maximal arithmetic expression the SQL writes, normalised. One is read from every token that can start one —
     * not right after an operator or a dot, where it would be the tail of another — and the next one starts past the
     * tokens a read consumed: what lies inside is reached by the tree.
     */
    static List<MetricExpr> expressions(List<Token> t, Scope scope) {
        List<MetricExpr> found = new ArrayList<>();
        int i = 0;
        while (i < t.size()) {
            if (i > 0 && (isArithmetic(t.get(i - 1)) || isPunct(t.get(i - 1), ".") || isOp(t.get(i - 1), "::"))) {
                i++;
                continue;
            }
            Reader reader = new Reader(t, i, scope);
            MetricExpr e = reader.expression();
            if (e == null) {
                i = reader.tooDeep ? Math.max(reader.i, i + 1) : i + 1;
            } else {
                found.add(normalised(e));
                i = Math.max(reader.i, i + 1);
            }
        }
        return found;
    }

    private static boolean isArithmetic(Token k) {
        return k.kind() == Kind.OP && ARITHMETIC.contains(k.text());
    }

    /** A recursive descent over tokens for the arithmetic the formulas speak; null on anything else. */
    private static final class Reader {
        private final List<Token> t;
        private final Scope scope;
        private int i;
        private int depth;
        private int height;   // of the expression last returned
        private boolean tooDeep;

        Reader(List<Token> t, int start, Scope scope) {
            this.t = t;
            this.scope = scope;
            this.i = start;
        }

        MetricExpr expression() {
            try {
                return additive();
            } catch (Unreadable e) {
                tooDeep = e instanceof TooDeep;
                return null;
            }
        }

        private static class Unreadable extends RuntimeException {
            Unreadable() {
                super(null, null, false, false);
            }
        }

        /** Nested or chained past {@link #MAX_DEPTH}: unreadable, so it passes. */
        private static final class TooDeep extends Unreadable {}

        private void grown(int h) {
            height = h;
            if (h > MAX_DEPTH) throw new TooDeep();
        }

        private Token peek() {
            return i < t.size() ? t.get(i) : null;
        }

        private boolean op(String s) {
            Token k = peek();
            return k != null && isOp(k, s);
        }

        private boolean punct(String s) {
            Token k = peek();
            return k != null && isPunct(k, s);
        }

        private MetricExpr additive() {
            if (++depth > MAX_DEPTH) throw new TooDeep();
            MetricExpr left = multiplicative();
            int h = height;
            while (op("+") || op("-")) {
                char c = t.get(i++).text().charAt(0);
                MetricExpr right = multiplicative();
                h = Math.max(h, height) + 1;
                grown(h);
                left = new Binary(c, left, right);
            }
            depth--;
            height = h;
            return left;
        }

        private MetricExpr multiplicative() {
            MetricExpr left = unary();
            int h = height;
            while (op("*") || op("/")) {
                char c = t.get(i++).text().charAt(0);
                MetricExpr right = unary();
                h = Math.max(h, height) + 1;
                grown(h);
                left = new Binary(c, left, right);
            }
            height = h;
            return left;
        }

        private MetricExpr unary() {
            if (++depth > MAX_DEPTH) throw new TooDeep();
            try {
                if (op("-")) {
                    i++;
                    MetricExpr e = new Neg(unary());
                    grown(height + 1);
                    return e;
                }
                if (op("+")) {
                    i++;
                    return unary();
                }
                MetricExpr e = primary();
                while (op("::")) {
                    i++;
                    skipType();
                }
                return e;
            } finally {
                depth--;
            }
        }

        /** A type name after {@code ::} or {@code AS}: words, then an optional bracket of sizes. */
        private void skipType() {
            Token k = peek();
            if (k == null || k.kind() != Kind.IDENT) throw new Unreadable();
            i++;
            if (isKeyword(k, "double") && peek() != null && isKeyword(peek(), "precision")) i++;
            if (punct("(")) skipBrackets();
        }

        private void skipBrackets() {
            int depth = 0;
            do {
                if (punct("(")) depth++;
                else if (punct(")")) depth--;
                i++;
            } while (depth > 0 && i < t.size());
            if (depth > 0) throw new Unreadable();
        }

        private MetricExpr primary() {
            Token k = peek();
            if (k == null) throw new Unreadable();
            switch (k.kind()) {
                case NUMBER -> {
                    i++;
                    height = 1;
                    try {
                        return new Literal(new BigDecimal(k.text()));
                    } catch (NumberFormatException e) {
                        throw new Unreadable();
                    }
                }
                case STRING -> {
                    i++;
                    height = 1;
                    return UNREAD;
                }
                case PUNCT -> {
                    if (!"(".equals(k.text())) throw new Unreadable();
                    i++;
                    if (peek() != null && isKeyword(peek(), "select")) throw new Unreadable();
                    MetricExpr inner = additive();
                    if (!punct(")")) throw new Unreadable();
                    i++;
                    return inner;
                }
                case IDENT -> {
                    return identifier(k);
                }
                default -> throw new Unreadable();
            }
        }

        private MetricExpr identifier(Token k) {
            String word = SqlRelation.identifier(k);
            if (isKeyword(k, "null")) {
                i++;
                height = 1;
                return UNREAD;
            }
            if (isSyntaxWord(k)) throw new Unreadable();
            if (i + 1 < t.size() && isPunct(t.get(i + 1), "(")) return call(k, word);
            // a column, qualified by its relation or not
            int at = i;
            List<String> parts = new ArrayList<>();
            parts.add(word);
            i++;
            while (punct(".") && i + 1 < t.size() && t.get(i + 1).kind() == Kind.IDENT) {
                parts.add(SqlRelation.identifier(t.get(i + 1)));
                i += 2;
            }
            height = 1;
            String column = parts.get(parts.size() - 1);
            if (parts.size() == 1) {
                String row = scope.own().contains(column) && !scope.others().contains(column)
                    && !scope.aliases().contains(column) ? scope.rowAt().apply(at) : null;
                return new MeasureRef(row == null ? "?" + column : refName(column, row));
            }
            String qualifier = parts.get(parts.size() - 2);
            boolean entity = scope.qualifiers().contains(qualifier) && scope.own().contains(column);
            return new MeasureRef(entity ? refName(column, qualifier) : "?" + qualifier + "." + column);
        }

        private MetricExpr call(Token k, String name) {
            i += 2;
            if ("cast".equals(name) && !k.quoted()) {
                MetricExpr e = additive();
                int inner = height;
                if (peek() == null || !isKeyword(peek(), "as")) throw new Unreadable();
                i++;
                skipType();
                if (!punct(")")) throw new Unreadable();
                i++;
                height = inner;
                return e;
            }
            int deepest = 0;
            List<MetricExpr> args = new ArrayList<>();
            if (op("*") && i + 1 < t.size() && isPunct(t.get(i + 1), ")")) {   // count(*)
                i++;
                args.add(new Literal(BigDecimal.ZERO));
                deepest = 1;
            } else if (!punct(")")) {
                if (peek() != null && isKeyword(peek(), "distinct")) i++;
                args.add(additive());
                deepest = height;
                while (punct(",")) {
                    i++;
                    args.add(additive());
                    deepest = Math.max(deepest, height);
                }
            }
            if (!punct(")")) throw new Unreadable();
            i++;
            grown(deepest + 1);
            return new Call(name, args);
        }
    }

    // ---- normal form --------------------------------------------------------------------------------------------

    /**
     * What does not change the figure, set aside: {@code ROUND}/{@code TRUNC}, {@code NULLIF}/{@code COALESCE} against a
     * constant, a factor of 1 (and a divisor of 1) anywhere, a term of 0 added or taken away anywhere (#2399).
     */
    private static MetricExpr normalised(MetricExpr e) {
        return switch (e) {
            case Neg n -> {
                MetricExpr inner = normalised(n.e());
                if (zero(inner)) yield inner;
                yield inner instanceof Neg twice ? twice.e() : new Neg(inner);
            }
            case Call c -> normalisedCall(c);
            case Binary b -> {
                MetricExpr l = normalised(b.l());
                MetricExpr r = normalised(b.r());
                if (b.op() == '*' && one(l)) yield r;
                if ((b.op() == '*' || b.op() == '/') && one(r)) yield l;
                if (b.op() == '+' && zero(l)) yield r;
                if ((b.op() == '+' || b.op() == '-') && zero(r)) yield l;
                yield new Binary(b.op(), l, r);
            }
            default -> e;
        };
    }

    private static MetricExpr normalisedCall(Call c) {
        List<MetricExpr> args = c.args().stream().map(DeclaredFormulaGuard::normalised).toList();
        String fn = c.fn().toLowerCase(Locale.ROOT);
        boolean constants = args.size() > 1 && args.subList(1, args.size()).stream().allMatch(Literal.class::isInstance);
        boolean transparent = !args.isEmpty() && switch (fn) {
            case "round", "trunc" -> true;
            case "nullif", "coalesce" -> constants;
            case "date" -> args.size() == 1;   // a cast (#2399)
            default -> false;
        };
        if (transparent) return args.get(0);
        // #2399: what a day is read through, and a difference spelled as a call
        if (fn.equals("date_trunc") && args.size() == 2 && args.get(0) instanceof Literal) return args.get(1);
        if (fn.equals("age") && args.size() == 2) return new Binary('-', args.get(0), args.get(1));
        return new Call(fn, args);
    }

    private static boolean one(MetricExpr e) {
        return e instanceof Literal n && n.value().compareTo(BigDecimal.ONE) == 0;
    }

    /**
     * A string or NULL: a constant whose value the guard does not read. Keyed as a 0, it counts as a constant where a
     * call is judged against one, but it is never the zero a term of 0 is: {@code x + '1'} is not {@code x}.
     */
    private static final Literal UNREAD = new Literal(BigDecimal.ZERO);

    /** A written 0, whatever its sign or its decimals; never {@link #UNREAD}. */
    private static boolean zero(MetricExpr e) {
        return e instanceof Literal n && e != UNREAD && n.value().signum() == 0;
    }

    private static boolean hundred(MetricExpr e) {
        return e instanceof Literal n && n.value().compareTo(BigDecimal.valueOf(100)) == 0;
    }

    /**
     * A factor of 100 set aside where it multiplies the whole figure: a factor of a product, or of a quotient's
     * numerator, never inside a divisor. {@code e} itself when there is none.
     */
    static MetricExpr topped(MetricExpr e) {
        if (!(e instanceof Binary b)) return e;
        if (b.op() == '*') {
            if (hundred(b.l())) return topped(b.r());
            if (hundred(b.r())) return topped(b.l());
            MetricExpr l = topped(b.l());
            MetricExpr r = topped(b.r());
            return l == b.l() && r == b.r() ? b : new Binary('*', l, r);
        }
        if (b.op() == '/') {
            MetricExpr l = topped(b.l());
            return l == b.l() ? b : new Binary('/', l, b.r());
        }
        return e;
    }

    /** A canonical text: {@code +} and {@code *} chains as sorted sets of operands, {@code -} and {@code /} in order. */
    static String key(MetricExpr e) {
        return new Figures(false).add(e).key();
    }

    /** A node's canonical text, and the rows of the operands under it. */
    private record Walked(String key, Set<String> rows) {}

    /**
     * Every figure an expression writes, each part of it keyed once, bottom-up. A {@code +} or {@code *} chain is
     * flattened into its terms. A figure is kept only when all its operands come from one row. When {@code collect} is
     * off it only keys, for the formula's side.
     */
    private static final class Figures {
        private record Chain(char op, List<String> terms) {}

        private final boolean collect;
        private final Set<String> keys = new HashSet<>();
        private final List<Chain> chains = new ArrayList<>();

        Figures(boolean collect) {
            this.collect = collect;
        }

        Walked add(MetricExpr e) {
            return switch (e) {
                case MeasureRef r -> operand(r.name());
                case MetricExpr.Column c -> operand(c.name());   // never read here: the grammar of a formula has none
                case Literal n -> new Walked(n.value().stripTrailingZeros().toPlainString(), Set.of());
                case Neg n -> {
                    Walked w = add(n.e());
                    yield kept(new Walked("neg(" + w.key() + ")", w.rows()));
                }
                case Call c -> {
                    List<Walked> args = c.args().stream().map(this::add).toList();
                    yield kept(new Walked(c.fn() + "(" + String.join(",", args.stream().map(Walked::key).toList()) + ")",
                        union(args)));
                }
                case Binary b when b.op() == '+' || b.op() == '*' -> chain(b);
                case Binary b -> {
                    Walked l = add(b.l());
                    Walked r = add(b.r());
                    Walked w = kept(new Walked("(" + l.key() + b.op() + r.key() + ")", union(List.of(l, r))));
                    yield b.op() == '/' ? withoutHundred(b, w) : w;
                }
            };
        }

        private static Walked operand(String name) {
            String row = rowOf(name);
            return new Walked(plain(name), row == null ? Set.of() : Set.of(row));
        }

        private Walked chain(Binary b) {
            List<MetricExpr> terms = new ArrayList<>();
            flatten(b, b.op(), terms);
            List<Walked> walked = terms.stream().map(this::add).toList();
            Walked w = kept(new Walked(b.op() + walked.stream().map(Walked::key).sorted().toList().toString(),
                union(walked)));
            if (collect) {
                Set<String> rows = new LinkedHashSet<>();
                walked.stream().filter(x -> x.rows().size() == 1).forEach(x -> rows.addAll(x.rows()));
                if (rows.isEmpty()) rows.add("");
                for (String row : rows) {
                    chains.add(new Chain(b.op(), walked.stream().filter(x -> x.rows().isEmpty() || x.rows().equals(Set.of(row)))
                        .map(Walked::key).sorted().toList()));
                }
            }
            return b.op() == '*' ? withoutHundred(b, w) : w;
        }

        /** The same figure with a factor of 100 around the whole of it set aside, when it has one. */
        private Walked withoutHundred(Binary b, Walked w) {
            MetricExpr top = topped(b);
            if (top != b) kept(new Figures(false).add(top));
            return w;
        }

        private Walked kept(Walked w) {
            if (collect && w.rows().size() <= 1) keys.add(w.key());
            return w;
        }

        private static Set<String> union(List<Walked> parts) {
            Set<String> rows = new HashSet<>();
            parts.forEach(p -> rows.addAll(p.rows()));
            return rows;
        }

        /** Whether the expressions added hold {@code formula} (already normalised) as a figure of one row. */
        boolean has(MetricExpr formula) {
            if (formula instanceof Binary b && (b.op() == '+' || b.op() == '*')) {
                List<MetricExpr> terms = new ArrayList<>();
                flatten(b, b.op(), terms);
                Figures reader = new Figures(false);
                List<String> needed = terms.stream().map(x -> reader.add(x).key()).toList();
                return chains.stream().anyMatch(c -> c.op() == b.op() && contains(c.terms(), needed));
            }
            return keys.contains(key(formula));
        }

        private static boolean contains(List<String> terms, List<String> needed) {
            List<String> left = new ArrayList<>(terms);
            return needed.stream().allMatch(left::remove);
        }
    }

    private static void flatten(MetricExpr e, char op, List<MetricExpr> into) {
        if (e instanceof Binary b && b.op() == op) {
            flatten(b.l(), op, into);
            flatten(b.r(), op, into);
        } else {
            into.add(e);
        }
    }
}
