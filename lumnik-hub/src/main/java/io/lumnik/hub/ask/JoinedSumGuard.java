package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * #2288: a column an Entity joins from a metric is its group's figure, the same on each of the group's rows. A
 * {@code sum} or an {@code avg} of it over rows that are not the groups counts each group once per row — a customer's
 * open total times its number of orders. Refused before it runs, naming the column, its metric and the Entity's columns
 * to ask by instead. Over the Entity's own rows when each is a group ({@link SchemaCard.Joined#rowPerGroup}) it is each
 * row's own figure — unless the query reads another table too, whose rows a join would multiply.
 *
 * <p>#2300: an Entity's formula ({@link SchemaCard.Composed}) is computed on each row from the columns it names — a
 * rate, a ratio, over figures that may be the row's group's. Its {@code sum} or {@code avg} over rows is never that
 * figure over them, so it is refused over any rows, the groups' own included, naming the metrics it reads.
 *
 * <p>#2304: a metric's periods entry formula, on its metric's own card entry, is computed for each group from its two
 * windows — a growth. Its {@code sum} or {@code avg} over the groups is no growth of them: refused, in a sentence of its
 * own ({@link Refusal.Period}) naming the metric by its title.
 *
 * <p><b>Lexical and coarse, on purpose</b>: an aggregate's brackets are read on {@link Token}s — its name as PostgreSQL
 * reads it, quoted ({@code "sum"}, its exact text) or not, qualified by its schema or not — and a column in them is
 * the joined one by its name alone, whatever qualifies it (a subquery's alias, a view's), as soon as an Entity that
 * joins it is read. A table of its own with a column of the same name is refused too: a stricter guard that sometimes
 * refuses a valid sum is the accepted cost.
 */
final class JoinedSumGuard {

    private static final Set<String> ADDING = Set.of("sum", "avg");

    private JoinedSumGuard() {}

    /** What is refused, said in the asker's language. */
    sealed interface Refusal {
        String message(String lang);

        /** A joined column: its metric's title, and the Entity's columns that meet the metric's keys. */
        record Joined(String column, String metric, List<String> by) implements Refusal {
            @Override
            public String message(String lang) {
                return AskSentences.joinedSum(lang, column, metric, by);
            }
        }

        /**
         * An Entity's formula (#2300): computed on each row, never added nor averaged. {@code metrics}: the titles of the
         * metrics it reads, transitively; empty for a formula over the row alone.
         */
        record Composed(String column, List<String> metrics) implements Refusal {
            @Override
            public String message(String lang) {
                return AskSentences.composedSum(lang, column, metrics);
            }
        }

        /**
         * A periods entry's formula on its metric's own entry (#2304): computed for each group from its two windows,
         * never added nor averaged over groups. {@code metric}: its metric's title.
         */
        record Period(String column, String metric) implements Refusal {
            @Override
            public String message(String lang) {
                return AskSentences.periodFormulaSum(lang, column, metric);
            }
        }
    }

    static Optional<Refusal> check(List<Token> t, SchemaCard card) {
        if (card.tables().stream().allMatch(table -> table.joined().isEmpty() && table.composed().isEmpty()))
            return Optional.empty();
        Set<String> read = LeakGuard.declaredReads(t, card);
        boolean alone = readOnceAlone(t);
        for (SchemaCard.Table table : card.tables()) {
            if (!read.contains(LeakGuard.withSchema(table.name()))) continue;
            for (SchemaCard.Joined joined : table.joined()) {
                if (joined.rowPerGroup() && alone) continue;
                if (added(t, joined.column()))
                    return Optional.of(new Refusal.Joined(joined.column(), joined.title(), joined.on()));
            }
            // a sum of rates is no rate, whether or not the rows are the groups; on a metric's own entry (the card's
            // mark of one: its measures), a period's formula (#2304), whose rows are the metric's groups
            boolean metric = !table.measures().isEmpty();
            for (SchemaCard.Composed composed : table.composed())
                if (added(t, composed.column()))
                    return Optional.of(metric ? new Refusal.Period(composed.column(), table.label())
                        : new Refusal.Composed(composed.column(), titles(table, composed.metrics())));
        }
        return Optional.empty();
    }

    /** Each metric's title as {@code table}'s joined columns carry it; its name when none does. */
    private static List<String> titles(SchemaCard.Table table, List<String> metrics) {
        return metrics.stream().map(metric -> table.joined().stream().filter(j -> j.metric().equals(metric))
            .map(SchemaCard.Joined::title).findFirst().orElse(metric)).toList();
    }

    /**
     * Whether the query reads one relation, once, and nothing multiplies its rows: no join (to itself either), no set
     * operation, no {@code LATERAL}, no second item in its {@code FROM} (a function's rows). Anything else: its rows
     * are not the groups any more.
     */
    private static boolean readOnceAlone(List<Token> t) {
        int relations = 0;
        for (int i = 0; i < t.size(); i++) {
            Token k = t.get(i);
            if (k.kind() == Kind.IDENT && !k.quoted() && MULTIPLYING.contains(k.text().toLowerCase(Locale.ROOT)))
                return false;
            SqlRelation relation = SqlRelation.at(t, i);
            if (relation == null) continue;
            if (++relations > 1 || relation.next() < t.size() && ",".equals(t.get(relation.next()).text())) return false;
        }
        return relations == 1;
    }

    private static final Set<String> MULTIPLYING = Set.of("join", "union", "intersect", "except", "lateral");

    /** Whether a {@code sum(…)} or an {@code avg(…)} names {@code column} in its brackets. */
    private static boolean added(List<Token> t, String column) {
        for (int i = 0; i + 1 < t.size(); i++) {
            Token f = t.get(i);
            // the function's name as PostgreSQL reads it: a quoted one is its exact text ("sum"), a bare one folded
            if (f.kind() != Kind.IDENT || !ADDING.contains(f.quoted() ? f.text() : f.text().toLowerCase(Locale.ROOT))
                || !"(".equals(t.get(i + 1).text())) continue;
            int depth = 0;
            for (int j = i + 1; j < t.size(); j++) {
                String x = t.get(j).text();
                if ("(".equals(x)) depth++;
                else if (")".equals(x) && --depth == 0) break;
                else if (TotalForRowsGuard.names(t.get(j), column)) return true;
            }
        }
        return false;
    }
}
