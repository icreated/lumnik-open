package io.lumnik.hub.view;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The clock on the right-hand side of a Process condition (#2409): {@code now}, moved by a duration, written
 * {@code now-12h} or {@code now-\{column\}h} — the column holding the subject's own number of units. A whole number
 * when written, any number when read from a column. Units: {@code m}, {@code h}, {@code d} (24 hours). Pure.
 *
 * @param sign   {@code 1} after now, {@code -1} before it
 * @param amount the units written; null when {@code column} holds them
 * @param column the column holding the units; null when written
 */
public record ClockOperand(int sign, BigDecimal amount, String column, ChronoUnit unit) {

    private static final Pattern FORM = Pattern.compile(
        "^now(?:\\s*([+-])\\s*(?:([0-9]{1,9})|\\{([^{}]+)})\\s*([mhd]))?$");

    private static final Map<String, ChronoUnit> UNITS =
        Map.of("m", ChronoUnit.MINUTES, "h", ChronoUnit.HOURS, "d", ChronoUnit.DAYS);

    /** #2419: how long a reading stays valid, as an Entity's column writes it: no sign, no space. */
    private static final Pattern AGE = Pattern.compile("^(?:([0-9]{1,9})|\\{([^{}\\s]+)})([mhd])$");

    /** What a refusal shows a validity can be: never none, which no reading would ever meet. */
    public static final String AGES = "a duration such as 12h, 90m, 2d or {column}h (units m, h, d)";

    /**
     * #2419: {@code duration} ({@code 12h}, {@code {column}h}) as the clock that long before now — the instant a reading
     * measured earlier is no longer attested at; null when it is out of its grammar ({@link #AGES}).
     */
    public static ClockOperand ago(String duration) {
        Matcher m = AGE.matcher(duration);
        if (!m.matches() || m.group(1) != null && new BigDecimal(m.group(1)).signum() == 0) return null;
        return new ClockOperand(-1, m.group(1) == null ? null : new BigDecimal(m.group(1)), m.group(2),
            UNITS.get(m.group(3)));
    }

    /** What a refusal shows the clock can be. */
    static final String FORMS = "now, now-12h, now+3d or now-{column}h (units m, h, d)";

    /** The word, alone or followed by a space or a sign: a value that only starts with it ({@code nowhere}) is a literal. */
    private static final Pattern MEANT = Pattern.compile("^(?i)now($|[\\s+-].*)", Pattern.DOTALL);

    /** Whether a right-hand side means the clock: then it is refused unless it is one, naming the forms. */
    public static boolean means(String value) {
        return MEANT.matcher(value).matches();
    }

    /** The clock {@code value} writes; refused, naming the forms, when it is out of the grammar. */
    static ClockOperand parse(String value) {
        Matcher m = FORM.matcher(value);
        if (!m.matches())
            throw new IllegalArgumentException("'" + value + "' is not a clock — write " + FORMS);
        if (m.group(1) == null) return new ClockOperand(1, BigDecimal.ZERO, null, ChronoUnit.MINUTES);
        int sign = "-".equals(m.group(1)) ? -1 : 1;
        String column = m.group(3) == null ? null : m.group(3).strip();
        if (column != null && column.isEmpty())
            throw new IllegalArgumentException("'" + value + "' is not a clock — write " + FORMS);
        return new ClockOperand(sign, column == null ? new BigDecimal(m.group(2)) : null, column, UNITS.get(m.group(4)));
    }

    /** The clock written one way, whatever spaces or zeros the manifest put: {@code now}, {@code now-12h}, {@code now-\{v\}h}. */
    public String text() {
        if (column == null && amount.signum() == 0) return "now";
        String units = column != null ? "{" + column + "}" : amount.toPlainString();
        return "now" + (sign < 0 ? "-" : "+") + units + switch (unit) {
            case MINUTES -> "m";
            case HOURS -> "h";
            default -> "d";
        };
    }

    /** The unit as a reader says it: minutes, hours, days. */
    public String unitWord() {
        return unit.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * {@code now} moved by the duration: the written amount, or {@code fromColumn} when a column holds it. Null when there
     * is no amount, or the instant would be out of range.
     */
    public Instant bound(Instant now, BigDecimal fromColumn) {
        BigDecimal units = column == null ? amount : fromColumn;
        if (units == null) return null;
        try {
            long seconds = units.multiply(BigDecimal.valueOf(unit.getDuration().getSeconds()))
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
            return now.plusSeconds(Math.multiplyExact(sign, seconds));
        } catch (ArithmeticException | DateTimeException e) {
            return null;
        }
    }
}
