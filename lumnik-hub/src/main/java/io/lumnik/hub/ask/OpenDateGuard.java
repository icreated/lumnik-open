package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import io.lumnik.hub.ask.DateIntent.Mention;
import io.lumnik.hub.ask.Negations.Sense;
import io.lumnik.hub.ask.OpenDates.Open;
import io.lumnik.hub.ask.OpenDates.Reading;
import io.lumnik.hub.ask.OpenDates.Side;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * #2841: a question that opens a date on one side ({@link OpenDates}) is never answered with another bound. « Depuis
 * mars 2026 » read {@code >= '2026-03-01' AND < '2026-04-01'} answers for March alone, and nothing in the answer says
 * so. Every comparison of the SQL with a day or a month written as a literal must be a bound the question gives; a
 * negation (« qui n'ont pas commandé depuis mars ») may take the other side of the same bound.
 *
 * <p>A day compared with a timestamp is its midnight: {@code > '2026-02-28'} holds the afternoon of the 28th, {@code <=
 * '2026-09-30'} leaves the last day out. So {@link #canonical} first writes such a bound from the next day, right on a date
 * as on a timestamp, and the guard accepts no other form: the column's type is never asked.
 *
 * <p>Lexical, on purpose: a period read by {@code EXTRACT} or by numbers is not judged, and passes.
 */
final class OpenDateGuard {

    /** A day or a month, a time after it or not. */
    private static final Pattern PERIOD = Pattern.compile("(\\d{4})-(\\d{2})(?:-(\\d{2})(?:[ T](.*))?)?");

    /** Ask reads in UTC, whatever zone the hub runs in: a midnight elsewhere starts another day. */
    private static final String UTC = "\\s?(?:Z|UTC|\\+00(?::?00)?)?";
    private static final Pattern MIDNIGHT = Pattern.compile("00:00(?::00(?:\\.0+)?)?" + UTC);
    private static final Pattern LAST_INSTANT = Pattern.compile("23:59(?::59(?:\\.\\d+)?)?" + UTC);

    private static final Set<String> COMPARISONS = Set.of("=", "<", ">", "<=", ">=");

    private static final Set<String> DATE_TYPES = Set.of("date", "timestamp", "timestamptz");

    /** What stands before a whole operand: after any other token, only its end was read. */
    private static final Set<String> BEFORE_OPERAND = Set.of("where", "and", "or", "not", "on", "having", "when", "select");

    /** What may stand after a whole literal: a type of several words, {@code AT TIME ZONE} go on with it. */
    private static final Set<String> AFTER_LITERAL = Set.of("and", "or", "group", "order", "having", "limit", "offset", "then",
        "as", "union", "window", "fetch");

    private static final Pattern NEGATION = Pattern.compile("(?<![\\p{L}\\p{N}])(?:n'|(?:ne|pas|sans|aucune?|jamais|not|no|"
        + "never|without|none)(?![\\p{L}\\p{N}]))|n't\\b");

    /** The words that leave some rows out: a query may then hold the date inside a negation, never the other side of it. */
    private static final Pattern LEAVES_OUT = Pattern.compile("(?<![\\p{L}\\p{N}])(?:non|sauf|hors|hormis|excepte|except|excluding|"
        + "other than)(?![\\p{L}\\p{N}])");

    /** What the question opened, and the query closed. */
    record Refusal(Open asked) {
        String message(String lang) {
            return AskSentences.openDateBounded(lang, asked);
        }
    }

    private record Bound(Side side, LocalDate day) {
        /** What {@code NOT} makes of it. */
        Bound turned() {
            return new Bound(side == Side.FROM ? Side.BEFORE : Side.FROM, day);
        }
    }

    /** The days a literal stands for, {@code first} to {@code next}, excluded, and the time it writes: null for none. */
    private record Period(LocalDate first, LocalDate next, boolean month, String time) {
        boolean starts() {
            return time == null || MIDNIGHT.matcher(time).matches();
        }

        boolean ends() {
            return time == null || LAST_INSTANT.matcher(time).matches();
        }
    }

    /**
     * One comparison with the literal at {@code literal}, read {@code column op literal}: the operator's token at
     * {@code at} ({@code BETWEEN}, or its {@code AND}, for {@code between}), whether arithmetic moves the literal, and what the
     * negations around it make of it.
     */
    private record Compared(int at, String op, int literal, Period period, boolean between, boolean moved, Sense sense) {

        /** The bounds it sets on a date and on a timestamp alike; empty when it sets none that both read. */
        Set<Bound> bounds() {
            if (sense == Sense.TURNED)   // a range turned round is no range
                return op.equals("=") || between ? Set.of() : written().stream().map(Bound::turned).collect(Collectors.toSet());
            return written();
        }

        private Set<Bound> written() {
            return switch (op) {
                case ">=" -> period.starts() ? Set.of(new Bound(Side.FROM, period.first())) : Set.of();
                case "<" -> period.starts() ? Set.of(new Bound(Side.BEFORE, period.first())) : Set.of();
                case "=" -> Set.of(new Bound(Side.FROM, period.first()), new Bound(Side.BEFORE, period.next()));
                default -> Set.of();
            };
        }

        /** The bound {@code >} or {@code <=} means when the literal is its whole day or month; null for any other. */
        Bound wholeDays() {
            if (moved || !period.ends() || !op.equals(">") && !op.equals("<=")) return null;
            Bound whole = new Bound(op.equals(">") ? Side.FROM : Side.BEFORE, period.next());
            return sense == Sense.TURNED ? whole.turned() : whole;
        }
    }

    private record Edit(int start, int end, String text) {}

    private OpenDateGuard() {}

    /**
     * {@code sql} with every bound of an open date that ends a day written from the next one: {@code > '2026-02-28'} as
     * {@code >= '2026-03-01'}, {@code BETWEEN '2026-03-01' AND '2026-06-30'} as {@code >= … AND < '2026-07-01'}. Only a
     * bound the question gives; the rest is left to {@link #check}. Before the guards, so the SQL shown is the one that ran.
     */
    static String canonical(String sql, String question) {
        if (sql == null) return null;
        Reading read = OpenDates.read(question);
        if (read.opens().isEmpty()) return sql;
        Set<Bound> given = given(read, question);
        List<Token> t = SqlLexer.tokenize(sql);
        List<Compared> all = compared(t);
        List<Edit> edits = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            Compared c = all.get(i);
            if (!given.contains(c.wholeDays()) || c.between() && c.sense() == Sense.TURNED) continue;
            Token op = t.get(c.at());
            if (!c.between()) {
                edits.add(new Edit(op.start(), op.end(), op.text().length() == 1 ? op.text() + "=" : op.text().substring(0, 1)));
            } else {
                Compared lower = i == 0 ? null : all.get(i - 1);   // a BETWEEN whose first literal is no day keeps its form
                if (lower == null || !lower.between() || !lower.op().equals(">=") || lower.moved()) continue;
                int operand = operand(t, lower.at() - 1);
                int after = cast(t, c.literal() + 1);
                if (operand < 0 || !ends(t, after) || bracketed(t, c)) continue;
                String column = sql.substring(t.get(operand).start(), t.get(lower.at() - 1).end());
                edits.add(new Edit(t.get(operand).start(), t.get(operand).start(), "("));
                edits.add(new Edit(t.get(lower.at()).start(), t.get(lower.at()).end(), ">="));
                edits.add(new Edit(op.end(), op.end(), " " + column + " <"));
                int end = t.get(after - 1).end();
                edits.add(new Edit(end, end, ")"));
            }
            LocalDate next = c.period().next();
            Token literal = t.get(c.literal());
            edits.add(new Edit(literal.start(), literal.end(),
                "'" + (c.period().month() ? YearMonth.from(next) : next) + "'"));
        }
        StringBuilder out = new StringBuilder(sql);
        // right to left, so the offsets still to use stay valid; at one offset, what closes a literal goes in before it is replaced
        edits.sort(Comparator.comparingInt(Edit::end).thenComparingInt(Edit::start).reversed());
        edits.forEach(e -> out.replace(e.start(), e.end(), e.text()));
        return out.toString();
    }

    static Optional<Refusal> check(List<Token> t, String question) {
        Reading read = OpenDates.read(question);
        if (read.opens().isEmpty()) return Optional.empty();
        Set<Bound> given = given(read, question);
        // « qui n'ont pas commandé depuis mars », « sauf ceux qui ont commandé »: NOT EXISTS is the answer
        boolean leavesOut = negated(question) || LEAVES_OUT.matcher(QuestionWords.fold(question)).find();
        return compared(t).stream().anyMatch(c -> c.moved() || c.bounds().isEmpty() || !given.containsAll(c.bounds())
                || c.sense() == Sense.UNREAD && !leavesOut)
            ? Optional.of(new Refusal(read.opens().getFirst())) : Optional.empty();
    }

    /** The bounds the question gives. */
    private static Set<Bound> given(Reading read, String question) {
        boolean negated = negated(question);
        Set<Bound> given = new HashSet<>();
        for (Open open : read.opens()) {
            given.add(new Bound(open.side(), open.bound()));
            if (negated) given.add(new Bound(open.side(), open.bound()).turned());
        }
        for (Mention date : read.others()) {
            given.add(new Bound(Side.FROM, date.first()));
            given.add(new Bound(Side.BEFORE, date.next()));
        }
        return given;
    }

    private static boolean negated(String question) {
        return NEGATION.matcher(QuestionWords.fold(question)).find();
    }

    /** Every comparison with a day or a month, in the order the SQL writes them; a {@code BETWEEN} is two. */
    private static List<Compared> compared(List<Token> t) {
        List<Compared> all = new ArrayList<>();
        int from = -1;   // the BETWEEN whose AND comes next, or -1
        for (int i = 0; i < t.size(); i++) {
            Period period = period(t.get(i));
            if (period == null) continue;
            int left = i - 1;
            while (left >= 0 && (SqlFilters.isPunct(t.get(left), "(") || isDateType(t.get(left)))) left--;
            int right = cast(t, i + 1);
            boolean moved = right < t.size() && (SqlFilters.isOp(t.get(right), "+") || SqlFilters.isOp(t.get(right), "-"));
            if (left >= 0 && SqlFilters.isKeyword(t.get(left), "between")) {
                all.add(new Compared(left, ">=", i, period, true, moved, Negations.around(t, left, i)));
                from = left;
            } else if (from >= 0 && left >= 0 && SqlFilters.isKeyword(t.get(left), "and")) {
                all.add(new Compared(left, "<=", i, period, true, moved, Negations.around(t, from, right - 1)));
                from = -1;
            } else if (comparison(t, left)) {
                all.add(new Compared(left, t.get(left).text(), i, period, false, moved, Negations.around(t, left, right - 1)));
            } else if (comparison(t, right)) {
                all.add(new Compared(right, mirrored(t.get(right).text()), i, period, false, moved,
                    Negations.around(t, left + 1, operandEnd(t, right + 1))));
            }   // else compared with nothing: a value shown, an argument
        }
        return all;
    }

    /** Where the operand that starts at {@code i} ends: before what closes, separates or follows a condition. */
    private static int operandEnd(List<Token> t, int i) {
        int end = i;
        while (end < t.size()) {
            Token token = t.get(end);
            if (SqlFilters.isPunct(token, "(")) end = Math.max(end, SqlFilters.matchingParen(t, end));
            else if (SqlFilters.isPunct(token, ")") || SqlFilters.isPunct(token, ",") || SqlFilters.isKeyword(token, "is")
                || AFTER_LITERAL.stream().anyMatch(word -> SqlFilters.isKeyword(token, word))) break;
            end++;
        }
        return end - 1;
    }

    /** Past the casts ({@code ::date}) that start at {@code i}. */
    private static int cast(List<Token> t, int i) {
        while (i + 1 < t.size() && SqlFilters.isOp(t.get(i), "::")) i += 2;
        return i;
    }

    /** Whether nothing goes on at {@code i} with the literal before it. */
    private static boolean ends(List<Token> t, int i) {
        return i >= t.size() || SqlFilters.isPunct(t.get(i), ")") || SqlFilters.isPunct(t.get(i), ",")
            || SqlFilters.isOp(t.get(i), ";") || AFTER_LITERAL.stream().anyMatch(word -> SqlFilters.isKeyword(t.get(i), word));
    }

    /** Whether a bracket opens between the operator and its literal: what closes it may go on with a cast. */
    private static boolean bracketed(List<Token> t, Compared c) {
        return t.subList(c.at(), c.literal()).stream().anyMatch(token -> SqlFilters.isPunct(token, "("));
    }

    /** Where the operand that ends at {@code end} starts: a column, a call, either one cast; -1 when it is anything else. */
    private static int operand(List<Token> t, int end) {
        int i = end;
        while (i >= 2 && SqlFilters.isOp(t.get(i - 1), "::")) i -= 2;
        if (i >= 0 && SqlFilters.isPunct(t.get(i), ")")) {
            int depth = 1;
            while (depth > 0 && --i >= 0) {
                if (SqlFilters.isPunct(t.get(i), ")")) depth++;
                else if (SqlFilters.isPunct(t.get(i), "(")) depth--;
            }
            if (i > 0 && SqlFilters.calledFunction(t, i - 1) != null) i--;
        } else if (i < 0 || t.get(i).kind() != Kind.IDENT || SqlFilters.isSyntaxWord(t.get(i))) {
            return -1;
        }
        while (i >= 2 && SqlFilters.isPunct(t.get(i - 1), ".")) i -= 2;
        if (i < 1) return -1;
        Token before = t.get(i - 1);
        boolean whole = SqlFilters.isPunct(before, "(") || SqlFilters.isPunct(before, ",")
            || BEFORE_OPERAND.stream().anyMatch(word -> SqlFilters.isKeyword(before, word));
        return whole ? i : -1;
    }

    private static String mirrored(String op) {
        return switch (op) {
            case ">=" -> "<=";
            case ">" -> "<";
            case "<" -> ">";
            case "<=" -> ">=";
            default -> op;
        };
    }

    private static boolean comparison(List<Token> t, int i) {
        return i >= 0 && i < t.size() && t.get(i).kind() == Kind.OP && COMPARISONS.contains(t.get(i).text());
    }

    private static boolean isDateType(Token token) {
        return DATE_TYPES.stream().anyMatch(type -> SqlFilters.isKeyword(token, type));
    }

    /** The day or the month a literal writes; null for any other token. */
    private static Period period(Token token) {
        if (token.kind() != Kind.STRING) return null;
        Matcher m = PERIOD.matcher(token.text().strip());
        if (!m.matches()) return null;
        try {
            YearMonth month = YearMonth.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
            if (m.group(3) == null) return new Period(month.atDay(1), month.plusMonths(1).atDay(1), true, null);
            LocalDate day = month.atDay(Integer.parseInt(m.group(3)));
            return new Period(day, day.plusDays(1), false, m.group(4));
        } catch (DateTimeException notADate) {
            return null;
        }
    }
}
