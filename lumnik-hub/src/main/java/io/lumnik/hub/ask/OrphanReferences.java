package io.lumnik.hub.ask;

import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isOp;
import static io.lumnik.hub.ask.SqlFilters.isPunct;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * #2883: an order that names no customer names none that is missing. For a question about a reference to a row that does
 * not exist ({@link OrphanReferenceIntent}) the prompt asks for {@code IS NOT NULL} beside the {@code NOT EXISTS}, and the
 * 7B left it out; the hub writes it, before any guard reads the SQL.
 *
 * <p>Three writings are read: {@code NOT EXISTS (… x.id = r.ref)}, {@code r.ref NOT IN (SELECT …)}, and
 * {@code LEFT JOIN … ON x.id = r.ref WHERE x.id IS NULL}. Any other is the model's own.
 */
final class OrphanReferences {

    /** What a condition joined by {@code AND} to its neighbours never goes past. */
    private static final Set<String> BRANCH_END = Set.of("or", "where", "on", "having", "when", "then", "else", "end", "case", "select",
        "from", "group", "order", "limit", "offset", "fetch", "window", "union", "intersect", "except", "join", "inner", "cross", "natural");

    /** A column as the query writes it, from the token {@code first} to {@code last}. */
    private record Name(int first, int last) {}

    private record Insert(int at, String text) {}

    private OrphanReferences() {}

    static String given(String sql, String question, SchemaCard card) {
        if (sql == null || !OrphanReferenceIntent.in(question)) return sql;
        List<Token> t = SqlLexer.tokenize(sql);
        List<Insert> inserts = new ArrayList<>();
        for (int i = 0; i + 2 < t.size(); i++) {
            if (isKeyword(t.get(i), "not") && isKeyword(t.get(i + 1), "exists") && isPunct(t.get(i + 2), "(")) {
                for (Name ref : outerColumns(t, i + 3, SqlFilters.matchingParen(t, i + 2), card))
                    before(inserts, sql, t, i, ref);
            } else if (isKeyword(t.get(i), "not") && isKeyword(t.get(i + 1), "in") && isPunct(t.get(i + 2), "(")
                    && i + 3 < t.size() && isKeyword(t.get(i + 3), "select")) {
                int first = SqlFilters.operand(t, i - 1);
                if (first >= 0 && SqlFilters.lastPart(t, first, i) == i - 1) before(inserts, sql, t, first, new Name(first, i - 1));
            } else if (isKeyword(t.get(i), "left")) {
                leftJoin(inserts, sql, t, isKeyword(t.get(i + 1), "outer") ? i + 2 : i + 1, card);
            }
        }
        inserts.sort(Comparator.comparingInt(Insert::at));   // a join's goes in after the conditions that follow it
        StringBuilder out = new StringBuilder(sql);
        for (Insert insert : inserts.reversed()) out.insert(insert.at(), insert.text());
        return out.toString();
    }

    private static void before(List<Insert> inserts, String sql, List<Token> t, int condition, Name ref) {
        if (!said(t, ref, condition)) inserts.add(new Insert(t.get(condition).start(), text(sql, t, ref) + " IS NOT NULL AND "));
    }

    /** {@code LEFT JOIN x ON x.id = r.ref … x.id IS NULL}: the row {@code x} does not have, said of a reference there is. */
    private static void leftJoin(List<Insert> inserts, String sql, List<Token> t, int join, SchemaCard card) {
        SqlRelation joined = join < t.size() && isKeyword(t.get(join), "join") ? SqlRelation.at(t, join + 1) : null;
        if (joined == null || joined.on(card) == null || joined.next() >= t.size() || !isKeyword(t.get(joined.next()), "on")) return;
        List<SqlRelation> only = List.of(joined);
        List<Name> refs = new ArrayList<>();
        int on = joined.next() + 1;
        int end = MultipliedSumGuard.conditionEnd(t, on, MultipliedSumGuard.clauseEnd(t, on, t.size(), ReaggregationGuard.FROM_END));
        for (int i = on; i < end; i++) {
            if (!isOp(t.get(i), "=")) continue;
            Name left = nameBefore(t, i);
            Name right = nameAfter(t, i, end);
            if (left == null || right == null || isOf(t, left, only, card) == isOf(t, right, only, card)) continue;
            refs.add(isOf(t, left, only, card) ? right : left);
        }
        int stop = MultipliedSumGuard.clauseEnd(t, on, t.size(), MultipliedSumGuard.SET_OPERATION);   // this SELECT's end
        for (int i = SqlRelation.selectOf(t, join); i + 2 < stop; i++) {
            int last = SqlFilters.lastPart(t, i, stop);
            if (last < 0) continue;
            if (last + 2 < stop && isKeyword(t.get(last + 1), "is") && isKeyword(t.get(last + 2), "null")
                && isOf(t, new Name(i, last), only, card)) {
                for (Name ref : refs)
                    if (!said(t, ref, i)) inserts.add(new Insert(t.get(last + 2).end(), " AND " + text(sql, t, ref) + " IS NOT NULL"));
            }
            i = last;
        }
    }

    /** The columns of the query around a subquery that the subquery compares one of its own with. */
    private static List<Name> outerColumns(List<Token> t, int from, int to, SchemaCard card) {
        List<SqlRelation> inner = relations(t.subList(from, Math.max(from, to)), card);
        List<SqlRelation> around = relations(t.subList(0, from), card);
        List<Name> outer = new ArrayList<>();
        for (int i = from; i < to; i++) {
            if (!isOp(t.get(i), "=")) continue;
            Name left = nameBefore(t, i);
            Name right = nameAfter(t, i, to);
            if (left == null || right == null) continue;
            boolean leftInner = isOf(t, left, inner, card);
            Name other = leftInner ? right : left;
            // a name of neither is one the subquery gives, a WITH's or a subquery's: it means nothing outside
            if (leftInner != isOf(t, right, inner, card) && isOf(t, other, around, card)) outer.add(other);
        }
        return outer;
    }

    private static List<SqlRelation> relations(List<Token> t, SchemaCard card) {
        return SqlRelation.in(t).stream().filter(r -> r.on(card) != null).toList();
    }

    /** Whether {@code name} is a column of one of {@code relations}. A subquery's own are asked first, as PostgreSQL reads it. */
    private static boolean isOf(List<Token> t, Name name, List<SqlRelation> relations, SchemaCard card) {
        String qualifier = qualifier(t, name);
        if (qualifier != null) return relations.stream().anyMatch(r -> r.qualifier().equals(qualifier));
        String column = SqlRelation.identifier(t.get(name.last()));
        return relations.stream().anyMatch(r -> r.on(card).columns().stream().anyMatch(c -> c.name().equals(column)));
    }

    private static Name nameBefore(List<Token> t, int op) {
        int first = SqlFilters.operand(t, op - 1);
        return first < 0 ? null : name(t, first, op);
    }

    private static Name nameAfter(List<Token> t, int op, int to) {
        int end = SqlFilters.operandEnd(t, op + 1);
        return name(t, op + 1, end < 0 ? to : Math.min(end, to));
    }

    /** The one column written from {@code from} to {@code to}: bare, cast, or in a function of it alone, {@code TRIM(client)}. */
    private static Name name(List<Token> t, int from, int to) {
        int last = SqlFilters.lastPart(t, from, to);
        if (last < 0) return null;
        if (SqlFilters.castEnd(t, last + 1, to) == to) return new Name(from, last);
        int close = isPunct(t.get(last + 1), "(") ? SqlFilters.matchingParen(t, last + 1) : -1;
        return close > 0 && close < to && SqlFilters.castEnd(t, close + 1, to) == to ? name(t, last + 2, close) : null;
    }

    private static String qualifier(List<Token> t, Name name) {
        return name.last() - name.first() >= 2 ? SqlRelation.identifier(t.get(name.last() - 2)) : null;
    }

    private static String text(String sql, List<Token> t, Name name) {
        return sql.substring(t.get(name.first()).start(), t.get(name.last()).end());
    }

    /**
     * Whether {@code ref IS NOT NULL} is one of the conditions {@code AND} joins to the one written at {@code at}: said in a
     * subquery, in another branch of an {@code OR} or in the {@code ON} of an outer join, it leaves the row there.
     */
    private static boolean said(List<Token> t, Name ref, int at) {
        int from = at;
        while (from > 0 && !isPunct(t.get(from - 1), "(") && !isPunct(t.get(from - 1), ",") && !SqlFilters.isAny(t.get(from - 1), BRANCH_END))
            from = isPunct(t.get(from - 1), ")") ? Math.max(0, SqlFilters.openingParen(t, from - 1)) : from - 1;
        int length = ref.last() - ref.first() + 1;
        for (int i = from; i + length + 2 < t.size() && !isPunct(t.get(i), ")") && !SqlFilters.isAny(t.get(i), BRANCH_END); i++) {
            int start = i;
            if (isPunct(t.get(i), "(")) {
                i = SqlFilters.matchingParen(t, i);
                if (i < 0) return false;
            } else if ((i == from || isKeyword(t.get(i - 1), "and")) && isKeyword(t.get(i + length), "is")
                && isKeyword(t.get(i + length + 1), "not") && isKeyword(t.get(i + length + 2), "null")
                && IntStream.range(0, length).allMatch(k -> SqlRelation.identifier(t.get(start + k))
                    .equals(SqlRelation.identifier(t.get(ref.first() + k))))) return true;
        }
        return false;
    }
}
