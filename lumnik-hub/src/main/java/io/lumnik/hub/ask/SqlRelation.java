package io.lumnik.hub.ask;

import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isPunct;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * One relation of a {@code FROM} list written {@code schema.table [[AS] alias]} (#1978): the ask guards that need the
 * query's tables ({@link DisputedRows}, {@link PointGuard}) read it here, against one list of the words that are never
 * an alias. A name is read as PostgreSQL reads it ({@link #identifier}). A relation written any other way — a bare table, a sub-query, a function, a
 * column-alias list {@code s(a, b)} — is not read, and each guard decides what that means.
 */
record SqlRelation(String schema, String name, String alias, int next) {

    /** The words a bare alias never is: each opens what may follow a relation — a clause, a join, a set operation. */
    static final Set<String> NOT_AN_ALIAS = Set.of("where", "join", "inner", "left", "right", "full", "cross",
        "natural", "on", "using", "group", "order", "limit", "offset", "having", "union", "intersect", "except",
        "window", "fetch", "lateral", "for", "tablesample", "as");

    /** The relation written at {@code at}, {@code next} the token after it; null when it is not written that way. */
    static SqlRelation at(List<Token> t, int at) {
        if (at + 2 >= t.size() || t.get(at).kind() != Kind.IDENT || !isPunct(t.get(at + 1), ".")
                || t.get(at + 2).kind() != Kind.IDENT) {
            return null;
        }
        int next = at + 3;
        String alias = null;
        if (next + 1 < t.size() && isKeyword(t.get(next), "as") && t.get(next + 1).kind() == Kind.IDENT) {
            alias = identifier(t.get(next + 1));
            next += 2;
        } else if (next < t.size() && t.get(next).kind() == Kind.IDENT
                && (t.get(next).quoted() || !NOT_AN_ALIAS.contains(identifier(t.get(next))))) {
            alias = identifier(t.get(next));
            next++;
        }
        if (alias != null && next < t.size() && isPunct(t.get(next), "(")) return null;   // s(a, b): columns renamed
        return new SqlRelation(identifier(t.get(at)), identifier(t.get(at + 2)), alias, next);
    }

    /** Every relation written in the tokens, in order. */
    static List<SqlRelation> in(List<Token> t) {
        List<SqlRelation> relations = new ArrayList<>();
        for (int i = 0; i < t.size(); i++) {
            SqlRelation relation = at(t, i);
            if (relation != null) relations.add(relation);
        }
        return relations;
    }

    String fqn() {
        return schema + "." + name;
    }

    /** Its table on the card, or null when the card does not hold it. */
    SchemaCard.Table on(SchemaCard card) {
        String fqn = fqn();
        return card.tables().stream().filter(x -> x.name().equalsIgnoreCase(fqn)).findFirst().orElse(null);
    }

    private static final Set<String> BEFORE_RELATION = Set.of("from", "join", "lateral", "only");

    /**
     * Where a value is read from: a column of a table of the card, {@code table} null for one the card does not hold;
     * {@link #ANOTHER} for anything else, or one of several.
     */
    record Source(SchemaCard.Table table, String column) {
        static final Source ANOTHER = new Source(null, null);
    }

    /**
     * What the column at {@code column}, the last part of its name, is read from, as PostgreSQL looks for it: in its own
     * {@code SELECT}, then in those around; through a subquery or a name of a {@code WITH}, the column it projects under that
     * name. Null when no relation is told to give it.
     */
    static Source sourceOf(List<Token> t, int column, SchemaCard card) {
        String qualifier = column >= 2 && isPunct(t.get(column - 1), ".") ? identifier(t.get(column - 2)) : null;
        String name = identifier(t.get(column));
        for (int i = column; i >= 0; ) {
            int select = selectOf(t, i);
            if (select == 0) return null;
            Set<Source> sources = sources(t, select, qualifier, name, card, new HashMap<>());
            if (!sources.isEmpty()) return sources.size() == 1 ? sources.iterator().next() : Source.ANOTHER;
            i = select - 2;   // the SELECT around: past the bracket that opens this one
            while (i >= 0 && !isPunct(t.get(i), "(")) i = isPunct(t.get(i), ")") ? SqlFilters.openingParen(t, i) - 1 : i - 1;
        }
        return null;
    }

    /** A name asked of a body that starts at {@code body}: read once, and nothing while it is: a name of a {@code WITH} may read itself. */
    private record Asked(int body, String name) {}

    /**
     * A relation of a {@code FROM}: {@code called} by its alias, or else its name; {@code table}: of the card, null for none;
     * {@code body}: the bracket of the subquery or the {@code WITH} it reads, -1 for neither; {@code told}: whether its columns
     * are; {@code is}: equal for two that have the same columns in the same order.
     */
    private record Read(String called, SchemaCard.Table table, int body, boolean told, Object is) {}

    /** The relations the {@code SELECT} that starts at {@code select} reads, in order, up to one that is not closed. */
    private static List<Read> reads(List<Token> t, int select, SchemaCard card) {
        List<Read> reads = new ArrayList<>();
        int end = MultipliedSumGuard.clauseEnd(t, select, t.size(), MultipliedSumGuard.SET_OPERATION);
        int from = MultipliedSumGuard.from(t, select, end);
        int stop = from < 0 ? from : MultipliedSumGuard.clauseEnd(t, from + 1, end, ReaggregationGuard.FROM_END);
        for (int i = from + 1; i < stop; i++) {
            boolean bracket = isPunct(t.get(i), "(");
            boolean here = SqlFilters.isAny(t.get(i - 1), BEFORE_RELATION) && !(i > 1 && isKeyword(t.get(i - 2), "distinct")) || isPunct(t.get(i - 1), ",");
            if (!here || !bracket && (t.get(i).kind() != Kind.IDENT || SqlFilters.isAny(t.get(i), BEFORE_RELATION))) {
                if (bracket) i = SqlFilters.matchingParen(t, i);
                if (i < 0) return reads;
                continue;
            }
            int last = bracket ? SqlFilters.matchingParen(t, i) : SqlFilters.lastPart(t, i, stop);
            if (last < 0) return reads;
            int alias = last + 1 < stop && isKeyword(t.get(last + 1), "as") ? last + 2 : last + 1;
            boolean aliased = alias < stop && t.get(alias).kind() == Kind.IDENT
                && (t.get(alias).quoted() || !NOT_AN_ALIAS.contains(identifier(t.get(alias))));
            String called = aliased ? identifier(t.get(alias)) : bracket ? null : identifier(t.get(last));
            boolean renamed = aliased ? alias + 1 < stop && isPunct(t.get(alias + 1), "(") : last + 1 < stop && isPunct(t.get(last + 1), "(");
            SqlRelation relation = bracket || renamed ? null : at(t, i);
            int body = bracket ? i : last == i ? MultipliedSumGuard.with(t, i, identifier(t.get(i))) : -1;
            boolean told = !renamed && (bracket || body != 0) && (body < 0 || firstSelect(t, body) >= 0);
            Object is = !told || bracket ? (Object) i : body > 0 ? (Object) body : relation != null ? relation.fqn() : identifier(t.get(last));
            reads.add(new Read(called, relation == null ? null : relation.on(card), body, told, is));
            i = last;
        }
        return reads;
    }

    /** What may give {@code name}, of {@code qualifier} when it is not null, to the {@code SELECT} that starts at {@code select}. */
    private static Set<Source> sources(List<Token> t, int select, String qualifier, String name, SchemaCard card,
            Map<Asked, Set<Source>> read) {
        Set<Source> sources = new HashSet<>();
        Set<Source> unknown = new HashSet<>();   // of a relation whose columns are not told
        for (Read from : reads(t, select, card)) {
            if (qualifier != null && !qualifier.equals(from.called())) continue;
            if (!from.told()) {
                unknown.add(Source.ANOTHER);
            } else if (from.table() != null) {
                if (from.table().columns().stream().anyMatch(c -> c.name().equals(name))) sources.add(new Source(from.table(), name));
                else if (qualifier != null) unknown.add(new Source(from.table(), name));
            } else if (from.body() < 0) {
                unknown.add(new Source(null, name));
            } else {
                Asked asked = new Asked(from.body(), name);
                if (read.putIfAbsent(asked, Set.of()) == null) read.put(asked, projected(t, firstSelect(t, from.body()) + 1, name, card, read));
                sources.addAll(read.get(asked));
            }
        }
        return sources.isEmpty() ? unknown : sources;
    }

    /** The {@code SELECT} of the subquery whose bracket opens at {@code body}, past the {@code WITH} it may start with; -1 without one, or when its first part is in brackets or a {@code VALUES}. */
    private static int firstSelect(List<Token> t, int body) {
        for (int i = body + 1; i > 0 && i < t.size() && !isPunct(t.get(i), ")"); i++) {
            if (isKeyword(t.get(i), "select")) return i;
            if (SqlFilters.isAny(t.get(i), MultipliedSumGuard.SET_OPERATION)) return -1;
            if (isPunct(t.get(i), "(")) i = SqlFilters.matchingParen(t, i);
            if (i < 0) return -1;
        }
        return -1;
    }

    /**
     * What the subquery whose first {@code SELECT} starts at {@code select} gives as {@code name}. A {@code UNION} goes by
     * place: each other part gives the column at the same one, {@link Source#ANOTHER} when a {@code *} before it may move it.
     */
    private static Set<Source> projected(List<Token> t, int select, String name, SchemaCard card, Map<Asked, Set<Source>> read) {
        Set<Source> sources = new HashSet<>();
        List<Object> place = null;
        for (int start = select; ; ) {
            int end = MultipliedSumGuard.clauseEnd(t, start, t.size(), MultipliedSumGuard.SET_OPERATION);
            int from = MultipliedSumGuard.from(t, start, end);
            int first = start;
            if (first < end && isKeyword(t.get(first), "all")) first++;
            if (first < end && isKeyword(t.get(first), "distinct")) first = first + 2 < end && isKeyword(t.get(first + 1), "on")
                ? SqlFilters.matchingParen(t, first + 2) + 1 : first + 1;
            List<int[]> items = MultipliedSumGuard.items(t, first, from < 0 ? end : from);
            if (place == null) {
                for (int k = 0; k < items.size() && place == null; k++) {
                    Set<Source> its = given(t, start, items.get(k), name, true, card, read);
                    if (!its.isEmpty()) place = place(t, start, items.subList(0, k + 1), card);
                    sources.addAll(its);
                }
                if (place == null) return sources;   // no such name, whatever the other parts hold
            } else if (items.size() >= place.size() && place(t, start, items.subList(0, place.size()), card).equals(place)) {
                sources.addAll(given(t, start, items.get(place.size() - 1), name, false, card, read));
            } else {
                sources.add(Source.ANOTHER);
            }
            if (end >= t.size() || isPunct(t.get(end), ")")) return sources;
            start = end + 1;
            if (start < t.size() && SqlFilters.isAny(t.get(start), Set.of("all", "distinct"))) start++;
            if (start >= t.size() || !isKeyword(t.get(start), "select")) {   // in brackets, VALUES: not read
                sources.add(Source.ANOTHER);
                return sources;
            }
            start++;
        }
    }

    /** What the last of {@code items} comes after: each one a column, or the relations a {@code *} gives the columns of. */
    private static List<Object> place(List<Token> t, int select, List<int[]> items, SchemaCard card) {
        List<Object> place = new ArrayList<>();
        for (int[] item : items) {
            String of = isStar(t, item) && item[1] - 1 > item[0] ? identifier(t.get(item[0])) : null;
            List<Read> reads = isStar(t, item) ? reads(t, select, card) : List.of();
            // USING gives the column the two share once, and first
            boolean moved = of == null && reads.size() > 1 && IntStream.range(select, MultipliedSumGuard.clauseEnd(t, select, t.size(), MultipliedSumGuard.SET_OPERATION))
                .anyMatch(i -> SqlFilters.isAny(t.get(i), Set.of("using", "natural")));
            place.add(!isStar(t, item) ? "column" : moved || reads.isEmpty() ? (Object) item[0]
                : reads.stream().filter(r -> of == null || of.equals(r.called())).map(Read::is).toList());
        }
        return place;
    }

    private static boolean isStar(List<Token> t, int[] item) {
        int last = item[1] - 1;
        return SqlFilters.isOp(t.get(last), "*") && last <= item[0] + 2;
    }

    /** What {@code item} of a {@code SELECT} list gives; {@code named}: as {@code name} only, none when it is called otherwise. */
    private static Set<Source> given(List<Token> t, int select, int[] item, String name, boolean named, SchemaCard card, Map<Asked, Set<Source>> read) {
        int last = item[1] - 1;
        if (isStar(t, item)) {
            Set<Source> all = sources(t, select, last > item[0] ? identifier(t.get(item[0])) : null, name, card, read);
            // a column its table does not have on the card: what follows gives it
            return all.stream().anyMatch(s -> s.table() != null && s.table().columns().stream().noneMatch(c -> c.name().equals(s.column()))) ? Set.of() : all;
        }
        if (named && !(t.get(last).kind() == Kind.IDENT && identifier(t.get(last)).equals(name))) return Set.of();
        int column = SqlFilters.lastPart(t, item[0], item[1]);
        int written = column < 0 ? -1 : SqlFilters.castEnd(t, column + 1, item[1]);
        boolean alone = isKept(t, column + 1, written) && (written == item[1] || written == last || written == last - 1 && isKeyword(t.get(written), "as"));
        Set<Source> its = alone ? sources(t, select, column > item[0] ? identifier(t.get(column - 2)) : null, identifier(t.get(column)), card, read) : Set.of();
        return its.isEmpty() ? Set.of(Source.ANOTHER) : its;
    }

    /** Whether the casts written from {@code from} to {@code to} leave a text as it is: {@code ::text}, never {@code ::varchar(3)}. */
    private static boolean isKept(List<Token> t, int from, int to) {
        return IntStream.range(from, to).allMatch(i -> SqlFilters.isOp(t.get(i), "::") || SqlFilters.isAny(t.get(i), Set.of("text", "varchar")));
    }

    /** The token after the {@code SELECT} the token at {@code i} is written in; 0 without one. */
    static int selectOf(List<Token> t, int i) {
        for (int at = i; at >= 0; at--) {
            if (isPunct(t.get(at), ")")) at = Math.max(0, SqlFilters.openingParen(t, at));
            else if (isKeyword(t.get(at), "select")) return at + 1;
        }
        return 0;
    }

    /** What its columns are qualified by: the alias, or else the table's own name. */
    String qualifier() {
        return alias != null ? alias : name;
    }

    /**
     * A name as PostgreSQL reads it: a bare one folded to lower case, a quoted one exactly. {@code "S"} and {@code s} are
     * two relations — folded alike, a guard would check one while the database reads the other.
     */
    static String identifier(Token t) {
        return t.quoted() ? t.text() : t.text().toLowerCase(Locale.ROOT);
    }
}
