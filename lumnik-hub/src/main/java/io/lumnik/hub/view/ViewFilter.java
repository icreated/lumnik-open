package io.lumnik.hub.view;

import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.sql.TemporalText;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One runtime filter on a kind:View list or a kind:Process when-condition:
 * {@code col=value} (exact), {@code col~text} (substring, case-insensitive), or an ordering
 * comparison {@code col>value col<value col>=value col<=value} whose value MUST be a number
 * or an ISO-8601 date/timestamp — refused loudly otherwise. A value is a BARE literal:
 * {@code city=Lyon}, never {@code city='Lyon'}. Honesty line: a malformed filter, a quoted
 * value, a column the view does not show, or an out-of-domain {@code =} value on an
 * {@code allowedValues} column is REFUSED — never a lying zero-row table. {@code ~} and the
 * ordering operators are exempt from the domain check: a search / a threshold is not a
 * membership assertion. The comparable shapes below are shared verbatim by the SQL world
 * (PG {@code ~} guard) and the in-memory evaluator, so the two can never disagree on a row.
 * {@code operandColumn} is the column the value names ({@code \{column\}}), and {@code clock} the clock it reads
 * ({@code now-12h}, #2409), each set by {@link #parseProcessCondition} only; null for a literal and for every view
 * filter. Pure: no DB, no HTTP.
 */
public record ViewFilter(String column, String op, String value, String operandColumn, ClockOperand clock) {

    /** A literal filter: the value is the operand. */
    public ViewFilter(String column, String op, String value) {
        this(column, op, value, null, null);
    }

    /** A literal filter, or one whose value names {@code operandColumn}. */
    public ViewFilter(String column, String op, String value, String operandColumn) {
        this(column, op, value, operandColumn, null);
    }

    /** Two-char operators FIRST — a naive scan would split "montant>=10" on the '='. */
    private static final String[] OPS = {">=", "<=", ">", "<", "=", "~"};
    /** The grammar's operators, as both refusals name them. */
    private static final String THE_OPERATORS =
            "col=value (exact), col~text (contains), or col>value col<value col>=value col<=value (ordered)";
    private static final Set<String> OP_SET = Set.of(OPS);
    private static final Set<String> ORDERING = Set.of(">", "<", ">=", "<=");

    /** Plain decimal — scientific notation is "dirty" in BOTH worlds. PG-~ and Java-Pattern compatible. */
    public static final String NUMERIC_SHAPE = "^\\s*-?[0-9]+(\\.[0-9]+)?\\s*$";
    /**
     * An ordering OPERAND: a plain decimal, optionally in scientific notation ({@code 1e-5},
     * {@code 6.022e23}) — the natural way to write a bound on a float. The exponent is capped at four
     * digits so nothing absurd reaches the parser. This is NOT {@link #NUMERIC_SHAPE}: the operand is
     * parsed by {@code BigDecimal} and bound as a parameter, while the stored text a row holds must stay
     * plain (a scientific STORED value remains "dirty" in both worlds, as that shape documents).
     */
    private static final String OPERAND_SHAPE = "^\\s*-?[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]{1,4})?\\s*$";
    /** ISO date, optionally followed by a T- or space-separated well-formed ISO time. */
    public static final String TEMPORAL_SHAPE =
        "^\\s*[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])"
        + "([ T]([01][0-9]|2[0-3]):[0-5][0-9](:[0-5][0-9](\\.[0-9]+)?)?([+-]([01][0-9]|2[0-3])(:[0-5][0-9])?|Z)?)?"
        + "\\s*$";

    public enum OperandType { NUMERIC, TEMPORAL }

    /** The operator at {@code i}, two-char forms first ({@code >=} before {@code >}), or null. */
    private static String opAt(String raw, int i) {
        for (String op : OPS) if (raw.startsWith(op, i)) return op;
        return null;
    }

    /**
     * A column operand, {@code \{column\}}: any name without a brace, spaces around it shed. The parser does not judge
     * the name — a hyphenated column is a column — {@code ProcessConditionResolver} checks it exists (#1830).
     */
    private static final Pattern COLUMN_OPERAND = Pattern.compile("^\\{([^{}]+)}$");

    public static ViewFilter parse(String raw) {
        return parse(raw, false);
    }

    /**
     * A kind:Process {@code when:} condition: the {@link #parse} grammar, plus a right-hand side that
     * names another column of the same row — {@code measured_at<\{calib_valid_from\}}. The braces are the
     * marker, so a bare {@code operator=reviewer} keeps comparing with the literal text, whatever the
     * table's columns are called. {@code =} and the ordering operators take one; {@code ~} does not.
     * An ordering operator also takes the clock, {@code observed_at<now-12h} ({@link ClockOperand}, #2409); {@code =}
     * and {@code ~} keep reading {@code now} as a text, as before.
     * Views keep the literal-only {@link #parse}: their filters become SQL with a bound operand.
     */
    public static ViewFilter parseProcessCondition(String raw) {
        return parse(raw, true);
    }

    private static ViewFilter parse(String raw, boolean columnOperand) {
        // Scan left-to-right and build from the first match in the same scope — so the operator
        // is never a nullable sentinel.
        for (int i = 0; i < raw.length(); i++) {
            refuseMissingOperatorAt(raw, i);
            String op = opAt(raw, i);
            if (op != null) {
                String column = raw.substring(0, i).strip();
                String value = raw.substring(i + op.length()).strip();
                if (column.isBlank() || value.isBlank())
                    throw new IllegalArgumentException(
                        "filter '" + raw + "' needs a column and a value — col=value, col~text, or col>value");
                Matcher braced = COLUMN_OPERAND.matcher(value);
                String operand = columnOperand && braced.matches() ? braced.group(1).strip() : "";
                if (!operand.isEmpty()) {
                    if ("~".equals(op))
                        throw new IllegalArgumentException("'" + value + "' names a column — a column operand "
                            + "needs = or an ordering operator (> < >= <=), ~ takes a text");
                    return new ViewFilter(column, op, value, operand);
                }
                if (columnOperand && ORDERING.contains(op) && ClockOperand.means(value))
                    return new ViewFilter(column, op, value, null, ClockOperand.parse(value));
                ViewFilter f = new ViewFilter(column, op, value);
                f.requireLiteral();
                return f;
            }
        }
        throw new IllegalArgumentException(
            "filter '" + raw + "' has no operator — use " + THE_OPERATORS);
    }

    /**
     * The grammar has no negation (#2393): {@code type!=X} split at the {@code =} would blame a column {@code type!},
     * and {@code type<>X} a value {@code >X}. An operator the grammar lacks — a {@code !} before one it has (spaces allowed between), or
     * SQL's {@code <>} — is named instead, with the ones it has. Called before the first operator only, so a
     * {@code !} in a value, or inside a name, stays text.
     */
    private static void refuseMissingOperatorAt(String raw, int i) {
        String glued = raw.charAt(i) == '!' ? opAt(raw, afterSpaces(raw, i + 1)) : null;
        String missing = glued != null ? "!" + glued : raw.startsWith("<>", i) ? "<>" : null;
        if (missing != null)
            throw new IllegalArgumentException("'" + missing + "' is not an operator — use " + THE_OPERATORS);
    }

    private static int afterSpaces(String raw, int i) {
        while (i < raw.length() && Character.isWhitespace(raw.charAt(i))) i++;
        return i;
    }

    /**
     * The same filter with SQL quotes shed from its value — {@code segment='GOLD'} becomes
     * {@code segment=GOLD}. A value in this grammar is a bare literal, so a quoted one is refused
     * by the domain check and, on a column with no domain, silently matches nothing: the lying
     * zero-row table this class exists to prevent. Only a MODEL-generated filter is passed through
     * here; a hand-written manifest means what it writes.
     *
     * <p>Bounded on purpose: SQL escaping ({@code 'O''Brien'}) is a shape this grammar does not
     * model, so a value carrying its own quote is left whole for {@link #parse} to refuse, never
     * half-decoded into a value nobody wrote.
     */
    public static String withUnquotedValue(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            String op = opAt(raw, i);
            if (op == null) continue;
            String tail = raw.substring(i + op.length());
            String value = tail.strip();
            String bare = shedQuotes(value);
            if (bare.equals(value)) return raw;
            // Splice into the tail's own spacing rather than rebuilding: the generated filter is
            // shown to a human on the manifest's first line, so `city ~ 'Lyon'` comes back as
            // `city ~ Lyon`, keeping what the model wrote apart from the quotes.
            int at = tail.indexOf(value);
            return raw.substring(0, i + op.length())
                + tail.substring(0, at) + bare + tail.substring(at + value.length());
        }
        return raw;   // no operator: parse() owns that refusal, not this normalisation
    }

    private static String shedQuotes(String value) {
        String inner = quotedInner(value);
        if (inner == null) return value;
        // 'O''Brien' keeps its quotes here and is refused by parse — see quotedInner.
        return inner.indexOf(value.charAt(0)) >= 0 ? value : inner;
    }

    /**
     * The text between matching outer quotes, or null when the value carries none. One place
     * recognises a quoted value, because the two readers must never disagree about what one is:
     * {@link #shedQuotes} strips them off a MODEL's filter, {@link #refuseQuotedValue} refuses
     * them in a HUMAN's.
     *
     * <p><b>Balanced only, on purpose.</b> {@code city='Lyon} and {@code city=Lyon'} are still
     * accepted, and still match nothing — the same silence, half-closed. They stay accepted because
     * a lone apostrophe IS data in this domain ({@code l'ecole}, {@code O'Brien}), and a rule that
     * refused every value carrying one would refuse more real filters than slips. A BALANCED pair is
     * the shape no value legitimately has, which is why it is the one this refuses.
     */
    private static String quotedInner(String value) {
        if (value.length() < 2) return null;
        char quote = value.charAt(0);
        if ((quote != '\'' && quote != '"') || value.charAt(value.length() - 1) != quote) return null;
        return value.substring(1, value.length() - 1);
    }

    /**
     * A value in this grammar is a BARE literal: {@code city=Lyon}, not {@code city='Lyon'}.
     * Quotes are ordinary characters here, so a quoted value used to be compared quotes and all —
     * accepted at apply, matching nothing for ever, saying nothing. That silence is the one thing
     * this class exists to prevent, so the quotes are refused at the door instead (#503).
     *
     * <p>Refused, not rewritten: a hand-written manifest means what it writes, and silently
     * changing a human's text is how a filter comes to mean something nobody declared. The
     * model's own filter never reaches here quoted — {@link #withUnquotedValue} sheds them first,
     * because echoing SQL syntax is the model's mistake to absorb, not the operator's to read.
     *
     * <p>The bare form is only suggested when it is unambiguous: {@code 'O''Brien'} would become
     * {@code O''Brien}, a value nobody wrote, so that one gets the rule and no rewrite.
     */
    private static void refuseQuotedValue(String column, String op, String value) {
        String inner = quotedInner(value);
        if (inner == null) return;
        String bare = inner.isEmpty() || inner.indexOf(value.charAt(0)) >= 0
            ? "" : " — write " + column + op + inner;
        throw new IllegalArgumentException("filter value " + value + " is quoted; a value here is a"
            + " bare literal, so the quotes would be compared to " + column + " too" + bare);
    }

    /** A literal value {@link #parse} accepts: bare, never quoted, and ordered under an ordering operator. */
    private void requireLiteral() {
        refuseQuotedValue(column, op, value);
        if (ordering() && operandType() == null)
            throw new IllegalArgumentException(
                "'" + value + "' is not a number or ISO date — " + op + " needs an ordered value");
    }

    /** True for the four comparison operators. */
    public boolean ordering() {
        return ORDERING.contains(op);
    }

    /** The operand as a number — null when the value is not one (plain decimal or scientific notation), whatever the operator. */
    public BigDecimal numericOperand() {
        if (!value.matches(OPERAND_SHAPE)) return null;
        try {
            return new BigDecimal(value.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The ordered operand's type — null when the value is neither (or the op is =/~). */
    public OperandType operandType() {
        if (!ordering()) return null;
        if (numericOperand() != null) return OperandType.NUMERIC;
        if (temporalOperand()) return OperandType.TEMPORAL;
        return null;
    }

    /** Whether a cell and a filter's value are one text, the blanks at the end set aside: a CHAR column adds them (#2867). */
    public static boolean sameText(String cell, String value) {
        return withoutTrailingBlanks(cell).equals(withoutTrailingBlanks(value));
    }

    /** {@code text} without the spaces it ends with, and no other blank: PostgreSQL's {@code rtrim}. */
    public static String withoutTrailingBlanks(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ' ') end--;
        return text.substring(0, end);
    }

    /** Whether the value is a date or date-time, whatever the operator. */
    public boolean temporalOperand() {
        return isTemporal(value);
    }

    /** {@link #NUMERIC_SHAPE} with JoinKeys' bound: at most 38 digits each side of the point. */
    private static final Pattern NUMERIC = Pattern.compile("^\\s*-?[0-9]{1,38}([.][0-9]{1,38})?\\s*$");

    /**
     * The plain numbers {@code =} compares by value (#1338), {@link #equalsAsNumber} adding the scientific ones — and
     * Ask's canonical text ({@code SqlFilters.canonicalNumber}): a plain decimal of at most 38 digits each side of
     * the point. A longer value would cost the database a cast and, past numeric's own range, fail the read instead of
     * matching nothing; it keeps the exact-text comparison.
     */
    public static boolean isNumeric(String value) {
        return value != null && NUMERIC.matcher(value).matches();
    }

    /** {@link #NUMERIC} with an exponent of three digits at most, which a double needs. */
    private static final Pattern SCIENTIFIC =
        Pattern.compile("^\\s*-?[0-9]{1,38}([.][0-9]{1,38})?[eE][+-]?[0-9]{1,3}\\s*$");

    /**
     * Whether {@code =} on a number column compares {@code value} by value: {@link #isNumeric}, or a number in scientific
     * notation a double can hold — the app sends back {@code 0.0000001} as JavaScript writes it, {@code 1e-7} (#2867). No
     * cast of either can fail. Ask reads the model's literals by {@link #isNumeric} alone.
     */
    public static boolean equalsAsNumber(String value) {
        return isNumeric(value) || value != null && SCIENTIFIC.matcher(value).matches() && fitsADouble(value);
    }

    /** The shape first, so nothing absurd reaches the parser, then the parser: a date or a date-time. */
    public static boolean isTemporal(String value) {
        return value.matches(TEMPORAL_SHAPE) && TemporalText.parse(value) != null;
    }

    /** How long a day is written: {@code 2026-07-01}, the start of every temporal value. */
    public static final int DAY_LENGTH = "2026-07-01".length();

    /** A date with no time: a day, which an entity's zone bounds (#1912). */
    public static boolean isDayOnly(String value) {
        return isTemporal(value) && value.strip().length() == DAY_LENGTH;
    }

    /** A float column is compared natively ({@code ?::float8}); Postgres raises on a value it cannot hold
     *  (overflow, or a non-zero value that underflows to zero) — refuse it here, spoken, never a 500. */
    private static boolean fitsADouble(String operand) {
        BigDecimal bd = new BigDecimal(operand.strip());
        double d = bd.doubleValue();
        return !Double.isInfinite(d) && (d != 0 || bd.signum() == 0);
    }

    /** Parse + validate all filters against the resolved view and its card table. */
    public static List<ViewFilter> resolveAll(List<String> raw, ResolvedView rv, SchemaCard.Table table) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<ViewFilter> out = new ArrayList<>();
        for (String r : raw) out.add(resolveParsed(parse(r), rv, table));
        return out;
    }

    /**
     * Validates one filter already built, as {@link #resolveAll} validates each it parses, in the same words: a
     * caller holding the parsed filter never glues it back into text, which could read as another operator
     * ({@code a< =x} is {@code <} with {@code =x}; {@code a<=x} is {@code <=}). A filter built by hand is first
     * checked by {@link #requireWellFormed}. Returns {@code f}.
     */
    public static ViewFilter resolve(ViewFilter f, ResolvedView rv, SchemaCard.Table table) {
        requireWellFormed(f);
        return resolveParsed(f, rv, table);
    }

    /**
     * A filter built by hand, checked as {@link #parse} would build it: one of the six operators, a column and a value
     * neither blank nor padded, no column operand, a bare literal.
     */
    public static void requireWellFormed(ViewFilter f) {
        if (f.op() == null || !OP_SET.contains(f.op()))
            throw new IllegalArgumentException("the filter's op must be one of = ~ > < >= <=");
        requireStripped("column", f.column());
        requireStripped("value", f.value());
        if (f.operandColumn() != null)
            throw new IllegalArgumentException("the filter's operandColumn must be null: column operands are not "
                + "accepted here");
        if (f.clock() != null)
            throw new IllegalArgumentException("the filter's clock must be null: now is not accepted here");
        f.requireLiteral();
    }

    /** What {@link #parse} guarantees of a column and a value: present, not blank, not padded. */
    private static void requireStripped(String field, String s) {
        if (s == null) throw new IllegalArgumentException("the filter's " + field + " is required");
        if (Text.blank(s)) throw new IllegalArgumentException("the filter's " + field + " must not be blank");
        if (!s.equals(s.strip()))
            throw new IllegalArgumentException("the filter's " + field + " must not start or end with spaces (padded)");
    }

    /** The domain, range and ordering checks of a filter {@link #parse} built or {@link #requireWellFormed} checked. */
    private static ViewFilter resolveParsed(ViewFilter f, ResolvedView rv, SchemaCard.Table table) {
        ResolvedView.Column shown = rv.columns().stream()
                .filter(c -> c.name().equals(f.column())).findFirst().orElse(null);
        if (shown == null)
            throw new IllegalArgumentException("cannot filter on '" + f.column()
                + "' — the view does not show it; declare it in spec.columns to filter on it");
        if (f.operandType() == OperandType.NUMERIC && ColumnKind.ofType(shown.pgType()) == ColumnKind.FLOAT
                && !fitsADouble(f.value()))
            throw new IllegalArgumentException("'" + f.value().strip() + "' is outside the range of a double precision number "
                + "(about 5e-324 to 1.8e308), which is how a " + shown.pgType() + " column is compared — use a value within it");
        if (f.ordering() && !ColumnKind.orders(shown.pgType()))
            throw new IllegalArgumentException("cannot order '" + f.column() + "' with " + f.op() + " — a "
                + shown.pgType() + " column cannot be compared that way; use = or ~ instead");
        if (f.ordering() && !ColumnKind.ofType(shown.pgType()).accepts(f.operandType()))
            throw new IllegalArgumentException("cannot compare '" + f.column() + "' (" + shown.pgType() + ") with '"
                + f.value().strip() + "' — a " + (f.operandType() == OperandType.NUMERIC ? "number" : "date")
                + " does not order a " + shown.pgType() + " column");
        if ("=".equals(f.op())) {
            SchemaCard.Column card = table.columns().stream()
                    .filter(c -> c.name().equals(f.column())).findFirst().orElse(null);
            if (card != null && card.allowedValues() != null && !card.allowedValues().isEmpty()
                    && !card.allowedValues().contains(f.value()))
                throw new IllegalArgumentException("'" + f.value() + "' is not an allowed value for "
                    + f.column() + " (allowed: " + String.join(", ", card.allowedValues()) + ")");
        }
        return f;
    }
}
