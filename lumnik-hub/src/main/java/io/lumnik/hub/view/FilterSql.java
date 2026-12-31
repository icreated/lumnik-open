package io.lumnik.hub.view;

import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.sql.TenantRlsScope;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * The SQL of one {@link ViewFilter}, in one place, written two ways over the same shape: {@link #bound}
 * leaves a {@code ?} for the value (a read binds it), {@link #inlined} writes it as a quoted literal
 * (DDL cannot bind a parameter). Both keep the same casts and the same CASE guard, so the rows a
 * filter keeps cannot depend on which form ran. The operand SQL is passed down to the shape, never
 * patched into its text: a shape's regex may itself hold a {@code ?}.
 */
public final class FilterSql {

    private FilterSql() {}

    /** A filter's fragment and what its {@code ?} are bound to, in order — from one render, so they cannot drift. */
    public record Bound(String sql, List<String> values) {
        public Bound {
            values = List.copyOf(values);
        }
    }

    /** {@link #bound(ViewFilter, String, String)} where the card's type is the live one (a metric's, a test's). */
    static Bound bound(ViewFilter f, String pgType) {
        return bound(f, pgType, pgType);
    }

    /**
     * The filter's fragment with a {@code ?} per value: today's expression, read in the card's type, and its native
     * companion (#2177), read in the column's live type — null when unknown, and then none. The values are the
     * {@code %value%} pattern for {@code ~}, the value otherwise, then the companion's; each is bound as a string,
     * and the SQL casts every companion placeholder to the column's type.
     */
    public static Bound bound(ViewFilter f, String cardType, String liveType) {
        List<String> values = new ArrayList<>();
        String sql = render(f, cardType, liveType, v -> "?", v -> "?", values);
        return new Bound(sql, values);
    }

    /** The same fragment with every value written in, quoted by {@link SqlIdentifiers#quoteLiteral} (and typed
     *  {@code ::varchar} where the bound form has a bare {@code ?}). The caller must
     *  call {@link #pinForInlining} in the same transaction before running DDL that holds it. */
    public static String inlined(ViewFilter f, String pgType) {
        // Where the bound form has a bare ?, the driver sends a varchar: the literal is typed the same.
        return render(f, pgType, pgType, SqlIdentifiers::quoteLiteral, v -> SqlIdentifiers.quoteLiteral(v) + "::varchar",
            new ArrayList<>());
    }

    /**
     * Pins the readers' literal settings ({@link TenantRlsScope#pinReaderSession}) before DDL that holds an
     * {@link #inlined} filter, so it keeps the rows its bound twin keeps: {@code standard_conforming_strings = on}
     * (the backslash rule, #1988) and a UTC {@code TimeZone} (a temporal literal is resolved when the view is
     * created, not when it is read). Both are {@code SET LOCAL}: a transaction is required, and the settings hold
     * for the rest of it. {@code search_path} is not pinned: the view's operators and casts resolve in
     * {@code pg_catalog}, which PostgreSQL searches first unless a {@code search_path} names it explicitly later.
     */
    public static void pinForInlining(Connection c) throws SQLException {
        TenantRlsScope.pinReaderSession(c);
    }

    /** The SQL fragment for one filter. The operator and shape come from closed internal sets; the value
     *  is the operand SQL passed in ({@code ?} for bound, a quoted literal for inlined);
     *  {@code textOperand} is the one used where the value stays a string.
     *  Ordering is {@link ColumnKind}'s call: the kind of the column's TYPE (a declared
     *  domain narrows what {@code =} accepts, not how the type orders) both gates the filter
     *  ({@link ColumnKind#orders(String)}) and builds the SQL, so the two cannot drift.
     *
     *  <p>A cast on the LEFT-hand side makes any btree index on that column unusable: equality on a text column has
     *  its own form, {@link #sameText}. A number against a
     *  number column (#1338) is equal by value, natively ({@code col::numeric = {operand}::numeric}, a float
     *  {@code col = {operand}::float8}): the numeric form is chosen only for a value {@link ViewFilter#equalsAsNumber} reads —
     *  the rule every reader's {@code =} shares — and the column is already a number, so no cast can fail;
     *  any other value keeps the exact-text comparison and matches nothing, no 22P02.
     *  ILIKE keeps its cast because it genuinely needs text semantics — and a
     *  {@code %value%} pattern cannot use a plain btree anyway, so there is nothing to win. */
    private static String render(ViewFilter f, String cardType, String liveType, Function<String, String> operandOf,
                                 Function<String, String> textOperandOf, List<String> values) {
        String value = "~".equals(f.op()) ? containsPattern(f.value()) : f.value();
        String col = quoteIdent(f.column());
        NativeFilter companion = NativeFilter.of(f, liveType);
        if (companion instanceof NativeFilter.Never) return "FALSE";
        if ("=".equals(f.op()) && ColumnKind.isTextual(cardType) && (liveType == null || ColumnKind.isTextual(liveType)))
            return sameText(col, value, textOperandOf, values);
        values.add(value);
        String today = today(f, cardType, liveType, col, operandOf.apply(value), textOperandOf.apply(value));
        return switch (companion) {
            case NativeFilter.Compare c -> "(" + today + ") AND " + col + " " + c.op() + " " + typed(c.value(), c.type(), operandOf, values);
            case NativeFilter.Between b -> "(" + today + ") AND " + col + " BETWEEN " + typed(b.low(), b.type(), operandOf, values)
                + " AND " + typed(b.high(), b.type(), operandOf, values);
            default -> today;
        };
    }

    /**
     * A text equal to the value but for the blanks at its end (#2867): a CHAR column pads its codes, and nobody types the
     * blanks — {@link ViewFilter#sameText}, in SQL. The range beside it is what the column's index serves, since no index
     * holds the trimmed text: in any collation the value followed by blanks sorts after the value alone and before the
     * value followed by a digit. Never against a run of blanks: the C library compares two of them in quadratic time.
     */
    private static String sameText(String col, String value, Function<String, String> textOperandOf, List<String> values) {
        String wanted = ViewFilter.withoutTrailingBlanks(value);
        String past = wanted + "0";
        values.addAll(List.of(wanted, wanted, past));
        return "(rtrim(" + col + ") = " + textOperandOf.apply(wanted) + " AND " + col + " BETWEEN "
            + textOperandOf.apply(wanted) + " AND " + textOperandOf.apply(past) + ")";
    }

    /** One companion value: its placeholder or literal, cast to the column's own type, and recorded in order. */
    private static String typed(String value, String type, Function<String, String> operandOf, List<String> values) {
        values.add(value);
        return operandOf.apply(value) + "::" + type;
    }

    private static String today(ViewFilter f, String pgType, String liveType, String col, String operand, String textOperand) {
        if ("~".equals(f.op())) return col + "::text ILIKE " + textOperand + " ESCAPE '\\'";
        if ("=".equals(f.op())) {
            // A date against a date or timestamp column is equal as an instant, as a process compares it (#1310).
            ColumnKind kind = ColumnKind.ofType(pgType);
            if (f.temporalOperand() && kind.temporal())
                return kind.orderingSql(col, "=", ViewFilter.OperandType.TEMPORAL, operand, liveType);
            // A number against a number column is equal by value, natively: 12.0 finds 12 (#1338).
            if (kind.number() && ViewFilter.equalsAsNumber(f.value()))
                return kind == ColumnKind.FLOAT ? col + " = " + operand + "::float8"
                                                : col + "::numeric = " + operand + "::numeric";
            return col + "::text = " + textOperand;
        }
        if (!f.ordering() || f.operandType() == null)
            throw new IllegalStateException("not a valid ordering filter: " + f.op() + " " + f.value());
        return ColumnKind.ofType(pgType).orderingSql(col, f.op(), f.operandType(), operand, liveType);
    }

    /** %value% with user \, %, _ escaped so they match literally. */
    private static String containsPattern(String v) {
        return "%" + v.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }
}
