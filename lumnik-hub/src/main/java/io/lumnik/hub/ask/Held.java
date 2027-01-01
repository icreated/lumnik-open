package io.lumnik.hub.ask;

import java.math.BigInteger;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What a value of a query is, for {@link MultipliedSumGuard}: its {@code type}, by one name whoever writes it, and the
 * {@code period} each one is the start of in the session's own time zone, a day for a date; null when not told. Two values
 * PostgreSQL compares become one type first, and two of them may become one there: a type that is not told proves nothing.
 *
 * <p>An alias tells neither: {@code date_trunc('hour', d) AS month} is no month. Nor is a day of another zone one: two days
 * of London start in the one UTC day of 29 March 2026.
 */
record Held(String type, String period) {

    static final Held UNTOLD = new Held(null, null);
    static final String DATE = "date";
    static final String TIMESTAMP = "timestamp without time zone";
    static final String TIMESTAMPTZ = "timestamp with time zone";
    static final String INTERVAL = "interval";
    private static final String TIME = "time without time zone";
    private static final String TIMETZ = "time with time zone";
    static final String TEXT = "text";
    /** Kept apart from a text: compared with a {@code char(n)}, its trailing blanks count no more. */
    private static final String VARCHAR = "character varying";
    private static final String CHAR = "character";
    static final String BOOLEAN = "boolean";
    /** A literal in quotes or a NULL: it takes the type of what it is compared with. */
    static final String LITERAL = "unknown";
    /** A metric's period column is named by its grain. */
    static final Set<String> PERIODS = Set.of("day", "week", "month", "quarter", "year");

    private static final String BIGINT = "bigint";
    private static final String NUMERIC = "numeric";
    private static final String DOUBLE = "double precision";
    private static final Set<String> INTEGERS = Set.of("smallint", "integer", BIGINT);
    private static final Set<String> FLOATS = Set.of("real", DOUBLE);
    /** Each one turns into those after it. */
    private static final List<String> NUMBERS = List.of("smallint", "integer", BIGINT, NUMERIC, "real", DOUBLE);
    private static final List<String> TEXTS = List.of(TEXT, VARCHAR);
    private static final List<String> MOMENTS = List.of(DATE, TIMESTAMP, TIMESTAMPTZ);
    /** The types that leave the values compared with one of them as they are. */
    private static final Set<String> EXACT = Set.of(LITERAL, DATE, TIMESTAMP, "smallint", "integer", BIGINT, NUMERIC, TEXT, VARCHAR, BOOLEAN);
    /** The types whose values stay apart whatever they are compared with. */
    private static final Set<String> SAFE = Set.of(LITERAL, DATE, TIMESTAMPTZ, "smallint", "integer", "real", DOUBLE, TEXT, CHAR, BOOLEAN, INTERVAL, TIME, TIMETZ, "uuid");
    private static final List<String> MONTH_UNITS = List.of("month", "quarter", "year");
    private static final Pattern MIDNIGHT = Pattern.compile("\\s*\\d{4}-\\d{2}-\\d{2}(?:[ T]00:00(?::00)?)?\\s*");
    private static final Pattern HOURS = Pattern.compile("\\s*[-+]?\\d+\\s*(?:hour|minute|second)s?\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern DAYS = Pattern.compile("\\s*[-+]?\\d+\\s*(?:day|week)s?\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern MONTHS = Pattern.compile("\\s*[-+]?\\d+\\s*(?:month|year)s?\\s*", Pattern.CASE_INSENSITIVE);
    /** What a function gives whatever it is given; one missing here is not told. */
    private static final Map<String, String> RESULTS = results(Map.of(
        BIGINT, "count row_number rank dense_rank",
        "integer", "ntile char_length character_length octet_length position strpos ascii width_bucket cardinality array_length",
        NUMERIC, "extract to_number div",
        DOUBLE, "date_part percent_rank cume_dist",
        DATE, "to_date make_date current_date",
        TIMESTAMP, "make_timestamp localtimestamp",
        TIMESTAMPTZ, "now current_timestamp transaction_timestamp statement_timestamp clock_timestamp to_timestamp make_timestamptz timestamptz",
        INTERVAL, "age make_interval justify_days justify_hours justify_interval",
        BOOLEAN, "true false bool_and bool_or every starts_with",
        TEXT, "initcap trim btrim ltrim rtrim concat concat_ws substring substr left right replace translate split_part"
            + " lpad rpad regexp_replace regexp_substr reverse repeat overlay format md5 chr to_char string_agg"));

    /** The functions of {@link #of(String, List)} whose type follows their arguments', aggregates aside. */
    private static final Set<String> ONE = Set.of("lower", "upper", "length", "abs", "coalesce", "greatest", "least", "nullif", "mod", "power", "pow",
        "date_bin", "date_trunc", "round", "trunc", "ceil", "ceiling", "floor", "sign", "sqrt", "exp", "ln", "random");

    Held {
        if (DATE.equals(type) && period == null) period = "day";
    }

    private static Map<String, String> results(Map<String, String> functions) {
        Map<String, String> results = new TreeMap<>();
        functions.forEach((type, names) -> List.of(names.split(" ")).forEach(name -> results.put(name, type)));
        return results;
    }

    static Held of(String type) {
        return new Held(type, null);
    }

    /** What {@code DATE '2026-03-01'} is: the start of a day, and of a month on its first. */
    static Held literal(String type, String text) {
        if (!type.equals(DATE) && !type.equals(TIMESTAMP) || !MIDNIGHT.matcher(text).matches()) return of(type);
        return new Held(type, text.strip().startsWith("01", 8) ? "month" : "day");
    }

    /** What a number written as {@code digits} is, a numeric when they are not digits alone or do not fit. */
    static Held number(String digits) {
        if (!digits.matches("\\d{1,19}")) return of(NUMERIC);
        BigInteger value = new BigInteger(digits);
        return of(value.bitLength() < 32 ? "integer" : value.bitLength() < 64 ? BIGINT : NUMERIC);
    }

    /** A type by one name, whether a card, a cast or PostgreSQL writes it. */
    static String type(String written) {
        String name = written.toLowerCase(Locale.ROOT);
        return switch (name) {
            case "timestamp" -> TIMESTAMP;
            case "timestamptz" -> TIMESTAMPTZ;
            case "time" -> TIME;
            case "timetz" -> TIMETZ;
            case "int2" -> "smallint";
            case "int", "int4" -> "integer";
            case "int8" -> BIGINT;
            case "decimal", "dec" -> NUMERIC;
            case "float4" -> "real";
            case "float", "float8" -> DOUBLE;
            case "varchar" -> VARCHAR;
            case "char", "bpchar" -> CHAR;
            case "bool" -> BOOLEAN;
            default -> name;
        };
    }

    boolean isMoment() {
        return type != null && MOMENTS.contains(type);
    }

    boolean isFloat() {
        return type != null && FLOATS.contains(type);
    }

    /**
     * Whether two of them are still two once cast to {@code to}: '1' and '01' are one integer, two moments one day. A text
     * tells any two values apart; an integer that does not fit is an error, never another value. A day is always an instant
     * of its own, but in a zone that left a whole one out (Samoa, 30 December 2011).
     */
    boolean isKeptBy(String to) {
        if (TEXTS.contains(to) || period != null && MOMENTS.contains(to)) return true;
        if (type == null) return false;
        boolean integer = INTEGERS.contains(type);
        return INTEGERS.contains(to) ? integer : NUMERIC.equals(to) && integer || to.equals(type);
    }

    /**
     * Whether two of them are still two once compared with a value of type {@code other}, which PostgreSQL turns them into:
     * 01:30 and 02:30 are one instant the night the clock skips an hour, two long integers one float. A type that is not told,
     * or not of {@link #EXACT}, may do either.
     */
    boolean isExactAgainst(String other) {
        return period != null || type != null && SAFE.contains(type) || other != null && (EXACT.contains(other) || other.equals(type));
    }

    /**
     * Whether {@code interval} added to two of them gives two. A day does not to two instants, whose clock may skip an hour
     * between; months do to a period's first day only: 30 and 31 January both give the end of February.
     */
    boolean takes(String interval) {
        return HOURS.matcher(interval).matches()
            || DAYS.matcher(interval).matches() && (period != null || type != null && !type.equals(TIMESTAMPTZ))
            || MONTHS.matcher(interval).matches() && isMonths(period);
    }

    /** What a cast to {@code to} makes of it. */
    Held cast(String to) {
        return new Held(to, MOMENTS.contains(to) ? period : null);
    }

    /** What it is once {@code interval} is added or taken off: a day's start some days or months away is one too, never some hours away. */
    Held plus(String interval) {
        boolean months = MONTHS.matcher(interval).matches();
        String moved = period == null || !months && !DAYS.matcher(interval).matches() ? null : months && isMonths(period) ? "month" : "day";
        return new Held(DATE.equals(type) ? TIMESTAMP : type, moved);
    }

    /** What {@code + - * / %} makes of it and {@code other}; {@code interval}: that one as written, empty when it is computed. */
    Held with(String sign, Held other, String interval) {
        if (type == null || other.type == null) return UNTOLD;
        boolean adds = sign.equals("+") || sign.equals("-");
        boolean moment = MOMENTS.contains(type);
        if (adds && moment && other.type.equals(INTERVAL)) return plus(interval);
        if (adds && (MOMENTS.contains(other.type) || other.type.equals(TIME)) && Set.of(INTERVAL, TIME).contains(type)) return type.equals(other.type) ? of(INTERVAL) : other.plus("");
        if (adds && (moment && other.type.equals(TIME) || type.equals(TIME) && other.type.equals(INTERVAL))) return plus("");
        if (adds && type.equals(DATE) && other.type.equals(TIMETZ)) return of(TIMESTAMPTZ);
        if (sign.equals("-") && type.equals(LITERAL) && MOMENTS.contains(other.type)) return other.with(sign, other, "");
        if (moment && other.type.equals(LITERAL)) return sign.equals("-") ? with(sign, this, "") : type.equals(DATE) ? UNTOLD : plus("");
        if (adds && type.equals(DATE) && INTEGERS.contains(other.type) || sign.equals("+") && INTEGERS.contains(type) && other.type.equals(DATE)) return of(DATE);
        if (sign.equals("-") && moment && MOMENTS.contains(other.type)) return of(type.equals(DATE) && other.type.equals(DATE) ? "integer" : INTERVAL);
        int left = type.equals(LITERAL) ? NUMBERS.indexOf(other.type) : NUMBERS.indexOf(type);
        int right = other.type.equals(LITERAL) ? left : NUMBERS.indexOf(other.type);
        if (left < 0 || right < 0) return type.equals(INTERVAL) || other.type.equals(INTERVAL) ? of(INTERVAL) : UNTOLD;
        return of(left != right && (isFloat() || other.isFloat()) ? DOUBLE : NUMBERS.get(Math.max(left, right)));
    }

    /** What {@code AT TIME ZONE} makes of it: an instant of a wall clock, a wall clock of an instant. */
    Held turned() {
        return type == null ? UNTOLD : of(type.equals(TIMESTAMP) ? TIMESTAMPTZ : TIMESTAMP);
    }

    /** Whether {@code date_trunc(unit, …)} gives each period it is the start of as it is. */
    boolean isStartOf(String unit) {
        return period != null && (unit.equals("day") || unit.equals(period)
            || isMonths(period) && isMonths(unit) && MONTH_UNITS.indexOf(unit) < MONTH_UNITS.indexOf(period));
    }

    /** What {@code date_trunc(unit, …)} makes of it, in the session's time zone: an instant, but of a wall clock. */
    Held truncated(String unit) {
        return new Held(type == null || type.equals(TIMESTAMP) || type.equals(INTERVAL) ? type : TIMESTAMPTZ, PERIODS.contains(unit) ? unit : null);
    }

    /** What a {@code COALESCE}, a {@code CASE} or a {@code UNION} gives of {@code values}: the type each one turns into. */
    static Held common(List<Held> values) {
        List<String> types = values.stream().map(Held::type).filter(type -> !LITERAL.equals(type)).distinct().toList();
        String period = values.stream().map(Held::period).distinct().count() == 1 ? values.getFirst().period() : null;
        return new Held(types.isEmpty() ? LITERAL : types.size() == 1 ? types.getFirst() : widest(types), period);
    }

    private static String widest(List<String> types) {
        for (List<String> kind : List.of(NUMBERS, MOMENTS, TEXTS))
            if (types.stream().allMatch(type -> type != null && kind.contains(type))) return kind.get(types.stream().mapToInt(kind::indexOf).max().orElseThrow());
        return null;
    }

    /** Whether {@code function} gives one value for one row, as far as this class knows it. */
    static boolean isOne(String function) {
        return RESULTS.containsKey(function) || ONE.contains(function);
    }

    /**
     * What {@code generate_series} gives of its {@code arguments}, {@code step} as written: days apart from a day's start, each
     * is one, unless a fourth argument names another zone.
     */
    static Held series(List<Held> arguments, String step) {
        Held start = arguments.getFirst();
        boolean number = start.type != null && NUMBERS.contains(start.type);
        Held both = common(arguments.subList(0, number ? Math.min(3, arguments.size()) : 2));
        if (!DATE.equals(both.type) && !TIMESTAMP.equals(both.type) && !TIMESTAMPTZ.equals(both.type)) return both;
        return new Held(DATE.equals(both.type) ? TIMESTAMPTZ : both.type, arguments.size() > 3 ? null : start.plus(step).period);
    }

    /** What {@code function} gives of {@code arguments}. */
    static Held of(String function, List<Held> arguments) {
        String known = RESULTS.get(function);
        if (known != null) return of(known);
        if (arguments.isEmpty()) return of(function.equals("random") ? DOUBLE : null);
        Held first = arguments.getFirst();
        boolean number = first.type != null && NUMBERS.contains(first.type);
        boolean integer = number && INTEGERS.contains(first.type);
        return switch (function) {
            case "lower", "upper" -> of(isText(first.type) ? TEXT : null);   // of a range, its bound
            case "length" -> of(isText(first.type) ? "integer" : null);
            case "min", "max", "any_value", "first_value", "last_value", "nth_value" -> first;
            case "abs" -> LITERAL.equals(first.type) ? of(DOUBLE) : first;
            case "nullif" -> first.nullIf(arguments.getLast());
            case "lag", "lead" -> arguments.size() == 3 ? common(List.of(first, arguments.getLast())) : first;
            case "coalesce", "greatest", "least", "mod", "random" -> common(arguments);
            case "sum" -> integer ? of(first.type.equals(BIGINT) ? NUMERIC : BIGINT) : of(first.type);
            case "avg" -> !number ? of(Objects.equals(first.type, INTERVAL) ? INTERVAL : null) : of(first.isFloat() ? DOUBLE : NUMERIC);
            case "power", "pow" -> first.with("*", arguments.getLast(), "").raised();
            case "date_bin" -> arguments.size() == 3 ? common(arguments.subList(1, 3)).truncated("") : UNTOLD;
            case "round", "trunc", "ceil", "ceiling", "floor", "sign", "sqrt", "exp", "ln" -> arguments.size() == 2 || NUMERIC.equals(first.type) ? of(NUMERIC) : of(number || LITERAL.equals(first.type) ? DOUBLE : null);
            default -> UNTOLD;
        };
    }

    /** A power: a numeric where one of its numbers is, else a float. */
    private Held raised() {
        return NUMERIC.equals(type) || type == null || !NUMBERS.contains(type) ? this : of(DOUBLE);
    }

    /** What a percentile between two of them is. */
    Held between() {
        return type != null && NUMBERS.contains(type) ? of(DOUBLE) : Objects.equals(type, INTERVAL) ? this : UNTOLD;
    }

    /** What a sign written before it makes of it: a literal becomes a number. */
    Held signed() {
        return LITERAL.equals(type) ? of(DOUBLE) : of(type);
    }

    /** {@code NULLIF(this, other)}: what the {@code =} of the two reads on its left, as it is when one exists for both types. */
    private Held nullIf(Held other) {
        boolean asIs = type != null && other.type != null && (other.type.equals(type) || other.type.equals(LITERAL)
            || Stream.of(INTEGERS, FLOATS, MOMENTS).anyMatch(kind -> kind.contains(type) && kind.contains(other.type)));
        return asIs ? of(type) : with("*", other, "");
    }

    private static boolean isText(String type) {
        return type != null && (TEXTS.contains(type) || type.equals(CHAR) || type.equals(LITERAL));
    }

    private static boolean isMonths(String period) {
        return period != null && MONTH_UNITS.contains(period);
    }
}
