package io.lumnik.hub.view;

import io.lumnik.hub.sql.TemporalText;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Set;

/**
 * #2177: the native companion of one filter, in the column's own type, beside the expression that decides it.
 * Today's expression casts the column to text ({@link ColumnKind#orderingSql}) or to {@code numeric}: PostgreSQL cannot
 * estimate it nor serve it from an index. The companion can, because under RLS — every reader's — its operator is
 * {@code LEAKPROOF}: whole numbers against {@code bigint}, a date against a {@code date}, a naive timestamp against a
 * {@code timestamp}, an instant against a {@code timestamptz}. {@code numeric}'s operators are not, so it gets none.
 *
 * <p>The companion is a necessary condition: every row the expression keeps, it keeps. It may be wider, never
 * narrower, and the expression keeps the last word — so {@code NaN}, the infinities and the years the text shape
 * refuses stay out. A whole number rounds the operand the way the operator needs; a date or a naive timestamp is
 * widened by one day on each side, a deliberate over-approximation: the expression reads them in the session's zone,
 * and no zone is a whole day from UTC. A date's bound is also inclusive, since a day is the smallest step it has.
 */
sealed interface NativeFilter {

    /** No companion: the expression stands alone. */
    record None() implements NativeFilter {}

    /** No row can match: the fragment is {@code FALSE}. */
    record Never() implements NativeFilter {}

    /** {@code col <op> value::type}. */
    record Compare(String op, String type, String value) implements NativeFilter {}

    /** {@code col BETWEEN low::type AND high::type}. */
    record Between(String type, String low, String high) implements NativeFilter {}

    /** The live types it reads, exactly — an array ({@code bigint[]}) or a domain is none of them. */
    Set<String> WHOLE = Set.of("smallint", "integer", "bigint", "int2", "int4", "int8");
    Set<String> NAIVE = Set.of("timestamp", "timestamp without time zone");
    Set<String> ZONED = Set.of("timestamptz", "timestamp with time zone");
    /** The years today's text shape reads ({@code [0-9]{4}}, no era): a widened bound past them is dropped. */
    LocalDate FIRST = LocalDate.of(1, 1, 1);
    LocalDate LAST = LocalDate.of(9999, 12, 31);
    BigDecimal MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    BigDecimal MAX = BigDecimal.valueOf(Long.MAX_VALUE);

    /** The companion of {@code f} on a column whose live catalog type is {@code liveType} (null when unknown). */
    static NativeFilter of(ViewFilter f, String liveType) {
        if (liveType == null || !(f.ordering() || "=".equals(f.op()))) return new None();
        // format_type writes a precision inside the name ("timestamp(3) with time zone"): it is dropped, not the rest.
        String type = liveType.toLowerCase(Locale.ROOT).replaceAll("\\s*\\(\\d+\\)", "").strip();
        if (WHOLE.contains(type)) return whole(f);
        if (ZONED.contains(type)) return f.temporalOperand() ? new Compare(f.op(), "timestamptz", f.value().strip()) : new None();
        if (type.equals("date") || NAIVE.contains(type)) return temporal(f, type.equals("date"));
        return new None();
    }

    private static NativeFilter whole(ViewFilter f) {
        // = compares a number by value only through isNumeric (#1338); any other value stays the text comparison.
        BigDecimal v = "=".equals(f.op()) ? (ViewFilter.isNumeric(f.value()) ? new BigDecimal(f.value().strip()) : null)
            : f.numericOperand();
        if (v == null) return new None();
        return switch (f.op()) {
            case "=" -> v.stripTrailingZeros().scale() > 0 || v.compareTo(MIN) < 0 || v.compareTo(MAX) > 0
                ? new Never() : new Compare("=", "bigint", v.toBigIntegerExact().toString());
            case "<", ">=" -> bounded(f.op(), v.setScale(0, RoundingMode.CEILING));
            default -> bounded(f.op(), v.setScale(0, RoundingMode.FLOOR));
        };
    }

    /** A rounded bound past {@code bigint}'s range: always true one way, never the other. */
    private static NativeFilter bounded(String op, BigDecimal v) {
        boolean below = op.startsWith("<");
        if (v.compareTo(MAX) > 0) return below ? new None() : new Never();
        if (v.compareTo(MIN) < 0) return below ? new Never() : new None();
        return new Compare(op, "bigint", v.toBigIntegerExact().toString());
    }

    private static NativeFilter temporal(ViewFilter f, boolean day) {
        if (!f.temporalOperand()) return new None();
        LocalDateTime clock = LocalDateTime.ofInstant(TemporalText.parse(f.value()), ZoneOffset.UTC);
        String target = day ? "date" : "timestamp";
        String low = bound(clock.minusDays(1), day);
        String high = bound(clock.plusDays(1), day);
        // A date is read at its midnight in the session's zone, anywhere from UTC-12 to UTC+14: the day it lands on is
        // the operand's UTC day give or take one, inclusive — a strict bound on a date would miss the day beside it.
        return switch (f.op()) {
            case "=" -> low == null && high == null ? new None() : low == null ? new Compare("<=", target, high)
                : high == null ? new Compare(">=", target, low) : new Between(target, low, high);
            case "<", "<=" -> high == null ? new None() : new Compare(day ? "<=" : f.op(), target, high);
            default -> low == null ? new None() : new Compare(day ? ">=" : f.op(), target, low);
        };
    }

    /** A widened bound as PostgreSQL reads it, or null past the years the expression reads: that side is dropped. */
    private static String bound(LocalDateTime clock, boolean day) {
        LocalDate date = clock.toLocalDate();
        if (date.isBefore(FIRST) || date.isAfter(LAST)) return null;
        return day ? date.toString() : clock.toString();
    }

}
