package io.lumnik.hub.ask;

import static io.lumnik.hub.ask.SqlFilters.calledFunction;
import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isPunct;
import static io.lumnik.hub.ask.SqlFilters.matchingParen;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * #2150: a declared metric with no {@code by} and no grain is one row, already aggregated. Counting that row answers 1
 * (or 0) whatever the metric holds, and the citation would lend that number the metric's authority: a {@code count}
 * ({@code *}, a column, {@code DISTINCT}, any case) whose own {@code SELECT} reads such a view is refused before it
 * runs, naming the measures to ask for instead. A {@code sum}, {@code avg}, {@code min} or {@code max} of one row is
 * that row's own value, the metric's number: left alone, and cited.
 *
 * <p>A metric is one row when its card entry says so ({@link SchemaCard.Table#oneRow}, from the citation of the
 * compilation the card was built from). A card that does not say so (built before the field, or from a citation that
 * predates it) is left alone.
 *
 * <p><b>Lexical.</b> It reads {@link SqlLexer} tokens, not a tree. A count's own {@code SELECT} is the innermost
 * bracket around it that opens a {@code SELECT} (or a {@code WITH}), else the whole query; it reads the view when a
 * {@code FROM} at that depth names it, directly, aliased, through a subquery that names it, or through a CTE whose body
 * reads it. So a count of another table in a scalar subquery beside a read of the metric is left alone. Coarse where it
 * cannot tell: every {@code FROM} at that depth counts (a set operation's other branch too), and a query whose brackets
 * do not balance is refused when it counts at all. A metric with groups is never touched: counting its groups is a
 * question of its own.
 */
final class ReaggregationGuard {

    /** The words that end a {@code FROM} list at its own depth. */
    private static final Set<String> FROM_END = Set.of("where", "group", "having", "order", "limit", "offset", "fetch",
        "union", "intersect", "except", "window", "for");

    private ReaggregationGuard() {}

    /** The metric's title, as its card entry carries it, and its measure columns. */
    record Refusal(String title, List<String> measures) {
        String message(String lang) {
            return AskSentences.metricAlreadyAggregated(lang, title, measures);
        }
    }

    /**
     * What one reading of the Ask's SQL says: the refusal of a count over a metric of one row (before it runs), and
     * every metric view a {@code count} stands over at its {@code FROM} depth, a metric with groups too (a veto on the
     * citation only: the query runs, and its count is never shown as the metric, even when it equals one of its
     * values).
     */
    record Reading(Optional<Refusal> refusal, Set<String> counted) {}

    /**
     * {@link Reading} of the SQL's tokens, lexed once per Ask; {@code metricViews}: the metric views it reads
     * ({@link MetricReads#viewsRead}). The query's structure is read once, and only when it reads a metric view.
     */
    static Reading read(List<Token> t, SchemaCard card, Set<String> metricViews) {
        if (metricViews.isEmpty()) return new Reading(Optional.empty(), Set.of());
        Query q = Query.of(t);
        Optional<Refusal> refusal = Optional.empty();
        Set<String> counted = new HashSet<>();
        for (String view : metricViews) {
            if (!q.countsOver(view)) continue;
            counted.add(view);
            for (SchemaCard.Table table : card.tables()) {
                if (refusal.isEmpty() && table.oneRow() && LeakGuard.withSchema(table.name()).equals(view))
                    refusal = Optional.of(new Refusal(table.label(), table.measures()));
            }
        }
        return new Reading(refusal, counted);
    }

    /**
     * The query as each view's question reads it, found once per {@link #read}: whether its brackets balance, the
     * span of each {@code count}'s own {@code SELECT} (none when they do not balance: any count is refused), and its
     * CTEs in the order written.
     */
    private record Query(List<Token> t, boolean balanced, List<Span> counts, List<Cte> ctes) {

        static Query of(List<Token> t) {
            boolean balanced = ReaggregationGuard.balanced(t);
            List<Span> counts = new ArrayList<>();
            Deque<Integer> open = new ArrayDeque<>();
            for (int i = 0; i < t.size(); i++) {
                if ("count".equals(calledFunction(t, i))) counts.add(balanced ? ownSelect(t, open) : null);
                if (!balanced) continue;
                if (isPunct(t.get(i), "(")) open.push(i);
                else if (isPunct(t.get(i), ")")) open.pop();
            }
            return new Query(t, balanced, counts, ReaggregationGuard.ctes(t));
        }

        /** Some {@code count(} stands in a {@code SELECT} that reads the view; any count, when the brackets do not balance. */
        boolean countsOver(String view) {
            if (counts.isEmpty()) return false;
            if (!balanced) return true;
            Set<String> readers = readers(view);
            for (Span s : counts) if (fromReads(t, s.start(), s.end(), view, readers)) return true;
            return false;
        }

        /** The CTEs that read the view: a body that names it, or names a CTE before it that does. */
        private Set<String> readers(String view) {
            Set<String> readers = new HashSet<>();
            for (Cte cte : ctes) {
                for (int j = cte.body() + 1; j < cte.close(); j++) {
                    if (names(t, j, view, readers)) {
                        readers.add(cte.name());
                        break;
                    }
                }
            }
            return readers;
        }
    }

    /** The tokens {@code [start, end)} of one {@code SELECT}. */
    private record Span(int start, int end) {}

    /** A CTE: its name, the {@code (} opening its body and the {@code )} closing it. */
    private record Cte(String name, int body, int close) {}

    private static boolean balanced(List<Token> t) {
        int depth = 0;
        for (Token tok : t) {
            if (isPunct(tok, "(")) depth++;
            else if (isPunct(tok, ")") && --depth < 0) return false;
        }
        return depth == 0;
    }

    /**
     * The {@code SELECT} a token stands in, given the brackets {@code open} before it (innermost first): inside the
     * innermost that opens a {@code SELECT} (or a {@code WITH}), else the whole query.
     */
    private static Span ownSelect(List<Token> t, Deque<Integer> open) {
        for (int o : open)
            if (isKeyword(t.get(o + 1), "select") || isKeyword(t.get(o + 1), "with"))
                return new Span(o + 1, matchingParen(t, o));
        return new Span(0, t.size());
    }

    /**
     * A {@code FROM} at the depth of {@code [start, end)} reads the view: names it, or a CTE of {@code readers}, in its
     * list (its subqueries included) up to the word that ends it at that depth.
     */
    private static boolean fromReads(List<Token> t, int start, int end, String view, Set<String> readers) {
        int depth = 0;
        boolean inFrom = false;
        for (int j = start; j < end; j++) {
            Token tok = t.get(j);
            if (isPunct(tok, "(")) depth++;
            else if (isPunct(tok, ")")) depth--;
            if (depth == 0 && tok.kind() == Kind.IDENT && !tok.quoted()) {
                String word = tok.text().toLowerCase(Locale.ROOT);
                if (word.equals("from")) inFrom = true;
                else if (FROM_END.contains(word)) inFrom = false;
            }
            if (inFrom && names(t, j, view, readers)) return true;
        }
        return false;
    }

    /** The view ({@code schema.name}), or a bare relation name of {@code readers}, at {@code j}. */
    private static boolean names(List<Token> t, int j, String view, Set<String> readers) {
        if (namesView(t, j, view)) return true;
        Token tok = t.get(j);
        boolean qualified = (j > 0 && isPunct(t.get(j - 1), ".")) || (j + 1 < t.size() && isPunct(t.get(j + 1), "."));
        return tok.kind() == Kind.IDENT && !qualified && readers.contains(SqlRelation.identifier(tok));
    }

    /** {@code schema.table} at {@code i} is this view, as {@link LeakGuard} compares names. */
    private static boolean namesView(List<Token> t, int i, String view) {
        return i + 2 < t.size() && t.get(i).kind() == Kind.IDENT && isPunct(t.get(i + 1), ".")
            && t.get(i + 2).kind() == Kind.IDENT && (t.get(i).text() + "." + t.get(i + 2).text()).equalsIgnoreCase(view);
    }

    /** The CTEs of the query, in the order written: {@code name [(columns)] AS [NOT] [MATERIALIZED] (body)}. */
    private static List<Cte> ctes(List<Token> t) {
        List<Cte> ctes = new ArrayList<>();
        for (int i = 1; i < t.size(); i++) {
            if (!isKeyword(t.get(i), "as")) continue;
            int body = i + 1;
            while (body < t.size() && (isKeyword(t.get(body), "not") || isKeyword(t.get(body), "materialized"))) body++;
            if (body >= t.size() || !isPunct(t.get(body), "(")) continue;
            int close = matchingParen(t, body);
            int name = isPunct(t.get(i - 1), ")") ? openingParen(t, i - 1) - 1 : i - 1;
            if (close < 0 || name < 0 || t.get(name).kind() != Kind.IDENT) continue;
            ctes.add(new Cte(SqlRelation.identifier(t.get(name)), body, close));
        }
        return ctes;
    }

    /** The {@code (} the {@code )} at {@code close} closes; -1 when unbalanced. */
    private static int openingParen(List<Token> t, int close) {
        int depth = 0;
        for (int j = close; j >= 0; j--) {
            if (isPunct(t.get(j), ")")) depth++;
            else if (isPunct(t.get(j), "(") && --depth == 0) return j;
        }
        return -1;
    }
}
