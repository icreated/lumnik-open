package io.lumnik.hub.process;

import io.lumnik.hub.view.ClockOperand;
import io.lumnik.hub.view.ViewFilter;
import io.lumnik.hub.sql.TemporalText;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * In-memory evaluation of resolved when-conditions against one row (AND semantics).
 * A null/absent value never matches — honest: an unknown cannot satisfy a condition. The
 * ordering operators extend the same rule: an INCOMPARABLE row value (dirty text under a
 * numeric/temporal comparison — same conservative shapes as the SQL world) never matches.
 * `=` is exact text equality on String.valueOf; `~` is case-insensitive contains.
 * A native Number is compared by value (a Double whose text is 2.0E-5 is a legitimate 0.00002);
 * only a STRING is held to the strict numeric text shape, as a dirty CSV cell must not match.
 * {@code =} on a native Number against a numeric operand is equal by value too.
 *
 * <p>One rule, two readings (#2211). {@link #verdict} is three-valued: a filter with a null on either side is
 * unknown, so the conditions are false as soon as one filter is false, true when all are true, unknown otherwise; a
 * Process watching a metric reads it, where an unknown keeps a group's last state instead of reading as an exit. A
 * Process on landed rows reads {@link #matches}: only a true verdict matches, an unknown never does.
 */
public final class ProcessRuleEvaluator {

    /** What the conditions say of one row. */
    public enum Verdict { TRUE, FALSE, UNKNOWN }

    private static final Pattern NUMERIC_TEXT = Pattern.compile(ViewFilter.NUMERIC_SHAPE);

    private ProcessRuleEvaluator() {}

    /**
     * The conditions AND-ed in three-valued logic: one false filter is false, whatever the others are. A filter is
     * unknown when a side is null, or when its value cannot be compared at all (NaN, dirty text under a number, text
     * that is no date): the row says nothing about it either way.
     */
    public static Verdict verdict(Map<String, Object> row, List<ViewFilter> conditions) {
        return verdict(row, conditions, null);
    }

    /**
     * {@link #verdict(Map, List)} at the instant {@code now}, which a line reading the clock ({@code observed_at<now-12h},
     * #2409) compares with. A line reading it with no instant given is a bug of the caller: its readers refuse the
     * clock at apply.
     */
    public static Verdict verdict(Map<String, Object> row, List<ViewFilter> conditions, Instant now) {
        boolean unknown = false;
        for (ViewFilter f : conditions) {
            if (f.clock() != null && now == null)
                throw new IllegalStateException("'" + f.column() + f.op() + f.value() + "' reads the clock: judge it at an instant");
            Object v = row.get(f.column());
            Boolean holds = v == null || (f.operandColumn() != null && row.get(f.operandColumn()) == null) ? null
                : f.clock() != null ? beforeOrAfter(v, row, f, now) : satisfies(v, row, f);
            if (holds == null) unknown = true;
            else if (!holds) return Verdict.FALSE;
        }
        return unknown ? Verdict.UNKNOWN : Verdict.TRUE;
    }

    /**
     * A non-null value against one filter; an operand column's value is read from the same row. Null when the two
     * cannot be compared.
     */
    private static Boolean satisfies(Object v, Map<String, Object> row, ViewFilter f) {
        String other = f.operandColumn();
        if (other != null) return againstColumn(v, row.get(other), f.op());
        if ("~".equals(f.op()))
            return String.valueOf(v).toLowerCase(Locale.ROOT).contains(f.value().toLowerCase(Locale.ROOT));
        if ("=".equals(f.op())) return equalsValue(v, f);
        return ordered(v, f);
    }

    /**
     * A column against another column of the same row (#1830). {@code =} on two texts is exact text. Any
     * other pair is read as numbers, else as instants, else (for {@code =} only) as text; a pair that is
     * none of these is incomparable (null), and so is a null on either side. The shapes of a number and of a date are disjoint, so the first
     * reading that fits the left cell is the one the apply-time kind check announced.
     */
    private static Boolean againstColumn(Object left, Object right, String op) {
        if (right == null) return null;
        // Two texts are equal as text: "01" is not "1", whatever they would read as. Ordering still reads them.
        if ("=".equals(op) && left instanceof CharSequence && right instanceof CharSequence)
            return left.toString().equals(right.toString());
        Integer cmp = compareCells(left, right);
        if (cmp != null) return holds(op, cmp);
        if ("=".equals(op) && !(left instanceof Number) && !(right instanceof Number))
            return String.valueOf(left).equals(String.valueOf(right));
        return null;
    }

    /** Two cells as numbers, else as instants; null when the pair is neither. */
    private static Integer compareCells(Object left, Object right) {
        BigDecimal a = numberOf(left);
        BigDecimal b = a == null ? null : numberOf(right);
        if (b != null) return a.compareTo(b);
        Instant x = instantOf(left);
        Instant y = x == null ? null : instantOf(right);
        return y == null ? null : x.compareTo(y);
    }

    /**
     * A date or a timestamp against the clock (#2409): the instant {@code now} moved by the line's duration, the
     * subject's own when a column holds it. Null when the value is no instant, or the duration no number.
     */
    private static Boolean beforeOrAfter(Object v, Map<String, Object> row, ViewFilter f, Instant now) {
        Instant bound = bound(f.clock(), row, now);
        Instant left = instantOf(v);
        return bound == null || left == null ? null : holds(f.op(), left.compareTo(bound));
    }

    /**
     * {@code now} moved by {@code clock}'s duration, the row's own number of units when a column holds them; null when
     * that column holds no number. What a clock line (#2409) and a reading's validity (#2419) compare with.
     */
    static Instant bound(ClockOperand clock, Map<String, Object> row, Instant now) {
        Object units = clock.column() == null ? null : row.get(clock.column());
        return clock.bound(now, units == null ? null : numberOf(units));
    }

    /** cmp(row, operand) applied to the operator; an incomparable row value is null. */
    private static Boolean ordered(Object v, ViewFilter f) {
        if (f.operandType() == null) return false;   // not a valid ordering comparison → no match
        Integer cmp = f.operandType() == ViewFilter.OperandType.NUMERIC
            ? compareNumeric(v, f.value()) : compareTemporal(v, f.value());
        return cmp == null ? null : holds(f.op(), cmp);
    }

    private static boolean holds(String op, int cmp) {
        return switch (op) {
            case "="  -> cmp == 0;
            case ">"  -> cmp > 0;
            case ">=" -> cmp >= 0;
            case "<"  -> cmp < 0;
            case "<=" -> cmp <= 0;
            default   -> false;
        };
    }

    /** {@code =}: a native Number against a numeric operand is equal by VALUE (Double 5.0 = 5, BigDecimal
     *  5.00 = 5, 2.0E-5 = 0.00002); a DATE or timestamp column against a date is equal as an INSTANT, as
     *  the view's SQL compares it (#1310); anything else is an exact text comparison, the blanks a CHAR column
     *  adds at the end set aside, as the view's (#2867). NaN and
     *  ±Infinity against a number are incomparable: null. */
    private static Boolean equalsValue(Object v, ViewFilter f) {
        return switch (v) {
            case Timestamp t when f.temporalOperand() -> compareTemporal(t, f.value()) == 0;
            case java.sql.Date d when f.temporalOperand() -> compareTemporal(d, f.value()) == 0;
            case Number n when f.numericOperand() != null -> {
                BigDecimal left = nativeNumber(n);
                yield left == null ? null : left.compareTo(f.numericOperand()) == 0;
            }
            default -> ViewFilter.sameText(String.valueOf(v), f.value());
        };
    }

    /** A native Number by value. It has no dirty form, so it is NOT held to the text shape the SQL guard
     *  applies to stored text: Double.toString() is scientific for small and large magnitudes
     *  (2.0E-5, 1.0E20), and those are legitimate values. NaN and ±Infinity are incomparable; null. */
    private static BigDecimal nativeNumber(Number n) {
        if ((n instanceof Double d && !Double.isFinite(d)) || (n instanceof Float f && !Float.isFinite(f))) return null;
        try {
            return new BigDecimal(n.toString());   // a Float's shortest text, not its binary expansion
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer compareNumeric(Object v, String operand) {
        BigDecimal left = numberOf(v);
        return left == null ? null : left.compareTo(new BigDecimal(operand.strip()));
    }

    /** The cell as a number — a native Number by value, a STRING only when it has the strict text shape; else null. */
    private static BigDecimal numberOf(Object v) {
        if (v instanceof Number n) return nativeNumber(n);
        String s = String.valueOf(v);
        if (!NUMERIC_TEXT.matcher(s).matches()) return null;   // dirty text: the same shape as the SQL guard
        try {
            return new BigDecimal(s.strip());
        } catch (NumberFormatException e) {
            return null;   // an unparseable number is incomparable, never a thrown error
        }
    }

    private static Integer compareTemporal(Object v, String operand) {
        Instant left = instantOf(v);
        return left == null ? null : left.compareTo(TemporalText.parse(operand));
    }

    /** The cell as an instant, or null when it is not a date or a timestamp. */
    static Instant instantOf(Object v) {
        return switch (v) {
            // A DATE column: pgjdbc's midnight in the JVM's zone, read as the day it names at midnight
            // UTC — the rung TemporalText gives a date-only operand, whatever zone the hub runs in (#1301).
            case java.sql.Date d -> d.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
            case Timestamp t -> t.toInstant();   // keeps the microseconds getTime() would drop
            case Date d -> Instant.ofEpochMilli(d.getTime());   // not toInstant(): java.sql.Time throws on it
            case Instant i -> i;
            default -> TemporalText.parse(String.valueOf(v));
        };
    }
}
