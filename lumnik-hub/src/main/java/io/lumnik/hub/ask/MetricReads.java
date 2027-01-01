package io.lumnik.hub.ask;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.hub.metric.Availability;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricObservation;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.view.ColumnKind;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The metric views an answer cites, and what its own transaction saw of each (#2150): the citation's facts, never the
 * model's. The SQL only names the candidates ({@link #viewsRead}); a citation is witnessed by the answer's rows
 * ({@link #witnessed}, #2180): every non-null scalar of a row is a claim, and a row is the metrics' only when all of
 * its claims sit together on one row of a cited view, each in the column its answer column is bound to
 * ({@link #binding}), so no reading of the SQL has to guess what it computed.
 * {@link #probe} runs on the Ask's connection, in the transaction of the main {@code SELECT}, whose
 * {@code ACCESS SHARE} lock on each view keeps a re-apply's {@code DROP VIEW} waiting until the commit: the version,
 * the disputes, the rows and the answer come from one definition and one snapshot.
 */
final class MetricReads {

    private static final Logger LOG = Logger.getLogger(MetricReads.class);

    private static final String DISPUTED = SqlIdentifiers.quoteIdent(MetricCompiler.DISPUTED_COLUMN);

    /** A plain SQL numeric literal: optionally signed, optionally decimal, optionally with an exponent. */
    private static final Pattern NUMERIC_TEXT = Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");

    /**
     * The widest number the witness checks: a text of at most 64 characters, a precision and a scale of at most 1000
     * either way. The model writes the SQL, so a text such as {@code 1e999999999} is its to choose: past these bounds a
     * number is never normalised nor bound, and cancels every citation.
     */
    private static final int MAX_TEXT = 64;

    /** The longest text the probe binds: a code, never a description. Past it, every citation goes. */
    private static final int MAX_CODE = 256;

    /** Below what is left of the probe budget, a probe would only time out: the budget is spent. */
    private static final long MIN_PROBE_NANOS = 50_000_000L;
    private static final int MAX_DIGITS = 1000;

    private MetricReads() {}

    /**
     * The metric views of {@link LeakGuard#declaredReads}, in its order; none, without reading the SQL, when the card
     * lists no metric view. The candidates of a citation: the SQL is read for this, and nothing else.
     */
    static Set<String> viewsRead(String sql, SchemaCard card) {
        return sql == null ? Set.of() : viewsRead(SqlLexer.tokenize(sql), card);
    }

    /** {@link #viewsRead(String, SchemaCard)} of SQL already lexed: the Ask lexes its SQL once for this and the guard. */
    static Set<String> viewsRead(List<SqlLexer.Token> tokens, SchemaCard card) {
        if (card == null || card.tables().stream()
                .noneMatch(t -> MetricCompiler.metricNameFromView(LeakGuard.withSchema(t.name())) != null))
            return Set.of();
        Set<String> views = new LinkedHashSet<>();
        for (String view : LeakGuard.declaredReads(tokens, card))
            if (MetricCompiler.metricNameFromView(view) != null) views.add(view);
        return views;
    }

    /** The kind of a claim: two claims are the same only within one family. */
    enum Family { NUMBER, TEXT, DATE, WALL_CLOCK, INSTANT, BOOLEAN, UUID }

    /**
     * One claim of an answer row, normalised to the text the probe compares: a number is its plain decimal without
     * trailing zeros, a date {@code yyyy-MM-dd}, a wall clock and an instant {@code yyyy-MM-dd'T'HH:mm:ss.SSSSSS} (an
     * instant in UTC), a boolean {@code true}/{@code false}, a uuid in lower case, a text as it is. The SQL of the probe
     * renders a view's values the same way, so both sides compare the same text.
     */
    record Claim(Family family, String value) {}

    /**
     * Per answer row, its claims: {@code claims.get(k)} is the forms of the row's k-th claim (one form is enough), shown
     * in the answer column {@code columns.get(k)} (from 0, a NULL's column skipped).
     */
    record RowClaims(List<Integer> columns, List<List<Claim>> claims) {}

    /**
     * An answer column as the witness binds it (#2180): its label as the SQL wrote it (a repeated one too, which the
     * row's key numbers: {@code customer_id_2}) and, for a plain column reference, the column of a relation it is read
     * from as it is, which PostgreSQL sends with the result:
     * {@code relation} as {@code schema.relname}, and {@code column}. Both {@code null} for a computed column (an
     * aggregate, an expression, a constant, a {@code UNION}'s output).
     */
    record AnswerColumn(String label, String relation, String column) {
        static AnswerColumn computed(String label) {
            return new AnswerColumn(label, null, null);
        }
    }

    private static final DateTimeFormatter CLOCK_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS");

    /**
     * What an answer brings to the witness: the claims of its rows and its columns (one per column of a row, in their
     * order), or a veto ({@code vetoed}: one of its cells can never be checked, so no citation is witnessed, and the
     * disputes are still probed).
     */
    record Answer(List<RowClaims> rows, List<AnswerColumn> columns, boolean vetoed) {
        static final Answer NONE = new Answer(List.of(), List.of(), false);

        /** A claim, or a veto: the candidates are probed. */
        boolean anything() {
            return vetoed || rows.stream().anyMatch(r -> !r.claims().isEmpty());
        }
    }

    private static final Answer VETOED = new Answer(List.of(), List.of(), true);

    /**
     * The claims of an answer: every non-null scalar of every row. A number is a claim; a text is a claim as it is, and
     * when it is entirely a plain numeric literal once trimmed ({@code (x * 1.2)::text}) it is also a number, one claim
     * of two forms; a boolean, a uuid, a date, a timestamp (a wall clock and the instant it would be in UTC) or an
     * instant are claims of their family. A NULL is none, and a row of NULLs has no claim. Vetoed when one of its cells
     * can never be checked: a NaN or an infinity, a number past the witness's bounds ({@link #MAX_TEXT},
     * {@link #MAX_DIGITS}), a text past {@link #MAX_CODE} characters, a time of day, or any value that is no plain
     * scalar (a json, an array, an xml, a record...), whose content is not read. A veto cancels every witnessed
     * citation, never the disputes: the candidates are still probed for those. Each claim keeps its answer column,
     * which {@code columns} describes ({@link AnswerColumn}, one per column of a row, in their order).
     */
    static Answer answer(List<Map<String, Object>> rows, List<AnswerColumn> columns) {
        List<RowClaims> answer = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            List<Integer> shown = new ArrayList<>();
            List<List<Claim>> claims = new ArrayList<>();
            int column = 0;
            for (Object cell : row.values()) {
                List<Claim> forms = claim(cell);
                if (forms == null) return VETOED;
                if (!forms.isEmpty()) {
                    shown.add(column);
                    claims.add(forms);
                }
                column++;
            }
            answer.add(new RowClaims(shown, claims));
        }
        return new Answer(answer, columns, false);
    }

    /** The forms of one cell's claim: none for a NULL; {@code null} when the cell vetoes. */
    private static List<Claim> claim(Object cell) {
        return switch (cell) {
            case null -> List.of();
            case Number n -> {
                BigDecimal value = number(n);
                yield value == null || !bounded(value) ? null : List.of(plain(value));
            }
            case String text -> {
                if (text.length() > MAX_CODE) yield null;   // too long to check, never bound
                Claim asText = new Claim(Family.TEXT, text);
                String t = text.strip();
                if (!NUMERIC_TEXT.matcher(t).matches()) yield List.of(asText);   // linear: no nested repetition
                if (t.length() > MAX_TEXT) yield null;                           // a number too long to check
                BigDecimal value = numericText(t);
                yield value == null || !bounded(value) ? null : List.of(plain(value), asText);
            }
            case Character ch -> List.of(new Claim(Family.TEXT, ch.toString()));
            case Boolean b -> List.of(new Claim(Family.BOOLEAN, b.toString()));
            case UUID u -> List.of(new Claim(Family.UUID, u.toString().toLowerCase(Locale.ROOT)));
            case Timestamp ts -> List.of(new Claim(Family.WALL_CLOCK, TemporalText.clock(ts).format(CLOCK_FORMAT)),
                instant(ts.toInstant()));
            case Date d -> List.of(new Claim(Family.DATE, d.toLocalDate().toString()));
            case LocalDate d -> List.of(new Claim(Family.DATE, d.toString()));
            case LocalDateTime dt -> List.of(new Claim(Family.WALL_CLOCK, dt.format(CLOCK_FORMAT)));
            case OffsetDateTime odt -> List.of(instant(odt.toInstant()));
            default -> null;   // a time of day, a json, an array, an xml, a record, bytes...: never vouched for
        };
    }

    private static Claim plain(BigDecimal value) {
        return new Claim(Family.NUMBER, value.stripTrailingZeros().toPlainString());
    }

    private static Claim instant(Instant instant) {
        return new Claim(Family.INSTANT, LocalDateTime.ofInstant(instant, ZoneOffset.UTC).format(CLOCK_FORMAT));
    }

    /** A short numeric literal's value; {@code null} when its exponent is past what a {@link BigDecimal} holds. */
    private static BigDecimal numericText(String literal) {
        try {
            return new BigDecimal(literal);   // at most 64 characters: cheap whatever the exponent
        } catch (NumberFormatException e) {
            return null;   // 1e99999999999: unchecked
        }
    }

    /** A precision and a scale the witness checks: at most {@link #MAX_DIGITS} each, the scale either way. */
    private static boolean bounded(BigDecimal value) {
        return Math.abs(value.scale()) <= MAX_DIGITS && value.precision() <= MAX_DIGITS;
    }

    /**
     * The number a JDBC cell or array element holds, whatever type the driver gave it ({@code Integer},
     * {@code Long}, {@code BigDecimal}, {@code Double}...): compared with {@link BigDecimal#compareTo}, {@code 30},
     * {@code 30L}, {@code 30.0} and {@code 30.00} are one value. A {@code double} or a {@code float} is read as
     * PostgreSQL casts it to {@code numeric}: its exact value rounded half-even to 15 significant digits
     * ({@code DBL_DIG}), 6 for a {@code float} ({@code FLT_DIG}), which is what the probe compares a {@code double
     * precision} or {@code real} column as. {@code null} for a NaN or an infinity, which no decimal holds.
     */
    static BigDecimal number(Number n) {
        return switch (n) {
            case BigDecimal d -> d;
            case BigInteger i -> new BigDecimal(i);
            case Double d -> Double.isFinite(d) ? new BigDecimal(d).round(DBL_DIG) : null;
            case Float f -> Float.isFinite(f) ? new BigDecimal(f.doubleValue()).round(FLT_DIG) : null;
            default -> BigDecimal.valueOf(n.longValue());   // Long, Integer, Short, Byte
        };
    }

    private static final MathContext DBL_DIG = new MathContext(15, RoundingMode.HALF_EVEN);
    private static final MathContext FLT_DIG = new MathContext(6, RoundingMode.HALF_EVEN);

    /**
     * What one view's probe found, row by row: {@code rows} maps each answer row index that one row of the view holds
     * whole (every claim of the answer row sits together on it, each in a cell of its own, in the column its answer
     * column is bound to) to the view's measure columns that held a claim there (empty: only dimensions matched); the
     * families of the view's measures
     * ({@code kinds}, as the card declares them); the version its comment carries ({@code null}: none); and whether a
     * group counts a disputed row. It is the SQL's verdict, never a value-by-value reading.
     */
    record Held(Map<Integer, Set<String>> rows, Set<Family> kinds, Integer version, boolean disputed) {}

    /**
     * The views an answer cites, each with the union of its measures over the answer rows it holds whole and passes,
     * in the order of {@code held}. A view passes a row it holds when one of its measures held a claim there, or when
     * the row shows nothing of a measure's kind ({@link #ofKind}): a row of dimensions only. A row showing a value of a
     * measure's kind that only its dimensions hold (a warehouse number read as a quantity) gives that view nothing, and
     * a measure it recognises on another row, or another view recognises on this one, never makes up for it. A view is
     * cited when one of its measures held a claim on a row it passes. The answer is cited when every row holding a
     * claim is passed by a cited view: one claimed row no cited view passes (a mis-association of values that each
     * exist elsewhere, a constant, a pivot) cites nothing at all. A row with no claim is skipped; none at all, or a
     * veto, cites nothing.
     */
    static Map<String, Set<String>> witnessed(Answer answer, Map<String, Held> held) {
        if (answer.vetoed()) return Map.of();
        BitSet claimed = new BitSet(answer.rows().size());
        for (int i = 0; i < answer.rows().size(); i++)
            if (!answer.rows().get(i).claims().isEmpty()) claimed.set(i);
        if (claimed.isEmpty()) return Map.of();
        Map<String, Set<String>> cited = new LinkedHashMap<>();
        BitSet covered = new BitSet(answer.rows().size());
        held.forEach((view, h) -> {
            Set<String> measures = new LinkedHashSet<>();
            BitSet passed = new BitSet(answer.rows().size());
            h.rows().forEach((row, found) -> {
                if (found.isEmpty() && showsAMeasuresKind(answer.rows().get(row), h.kinds())) return;
                passed.set(row);
                measures.addAll(found);
            });
            if (measures.isEmpty()) return;   // a view no measure witnessed is not cited, nor does it cover a row
            cited.put(view, measures);
            covered.or(passed);
        });
        BitSet missing = (BitSet) claimed.clone();
        missing.andNot(covered);
        return missing.isEmpty() ? cited : Map.of();
    }

    /** Whether one of a row's claims is of the kind of one of a view's measures. */
    private static boolean showsAMeasuresKind(RowClaims row, Set<Family> kinds) {
        return row.claims().stream().anyMatch(forms -> kinds.stream().anyMatch(kind -> ofKind(forms, kind)));
    }

    private static final Set<Family> TEMPORAL = EnumSet.of(Family.DATE, Family.WALL_CLOCK, Family.INSTANT);

    /**
     * Whether a claim could be a value of a measure of family {@code measure}, by the witness's families, never by a
     * JDBC class: for a number, a number or a text holding a digit (a formatted number, {@code 36.00 EUR},
     * {@code 79.8 %}); for a text, a text; for a date, a wall clock or an instant, any of the three; for a boolean or
     * a uuid, the same.
     */
    static boolean ofKind(List<Claim> forms, Family measure) {
        return forms.stream().anyMatch(form -> switch (measure) {
            case NUMBER -> form.family() == Family.NUMBER
                || form.family() == Family.TEXT && form.value().chars().anyMatch(Character::isDigit);
            case TEXT -> form.family() == Family.TEXT;
            case DATE, WALL_CLOCK, INSTANT -> TEMPORAL.contains(form.family());
            case BOOLEAN, UUID -> form.family() == measure;
        });
    }

    /**
     * What a candidate view brings to the witness, as the card declares it, never the model's SQL: every column a claim
     * can sit in, in the card's order, by its family ({@link #family}), its measures and its across columns among them,
     * and every name the card gives a column of the view, with its dispute column, which the card does not list. Empty
     * when the card holds no such view, or when none of its measures or across columns is such a column (nothing to
     * cite).
     */
    static Optional<Columns> columns(SchemaCard card, String view) {
        for (SchemaCard.Table table : card.tables()) {
            if (!LeakGuard.withSchema(table.name()).equals(view)) continue;
            Map<String, Family> family = new LinkedHashMap<>();
            Set<String> names = new LinkedHashSet<>();
            for (SchemaCard.Column column : table.columns()) {
                names.add(column.name());
                family(column.pgType()).ifPresent(f -> family.put(column.name(), f));
            }
            names.add(MetricCompiler.DISPUTED_COLUMN);   // a name of the view: total AS _disputed is a swap
            Set<String> measures = new LinkedHashSet<>(table.measures());
            measures.retainAll(family.keySet());
            Set<String> across = new LinkedHashSet<>(table.across());
            across.retainAll(family.keySet());
            return measures.isEmpty() && across.isEmpty() ? Optional.empty()
                : Optional.of(new Columns(family, measures, across, names));
        }
        return Optional.empty();
    }

    /**
     * A view's columns a claim can sit in, in the card's order, each by its family, its measures and its across columns
     * among them, and every name of one of its columns ({@code names}: the card's and the dispute column), a claim can
     * sit in it or not: what an answer column's label is read against ({@link #binding}). A value computed under a name
     * of its own sits in a measure only: an across column (a class size, a population, a rank) holds the same number on
     * many rows, by coincidence (#2187). Never rendered into SQL.
     */
    record Columns(Map<String, Family> family, Set<String> measures, Set<String> across, Set<String> names) {
        /** No column: the probe reads the version and the dispute only. */
        static final Columns NONE = new Columns(Map.of(), Set.of(), Set.of(), Set.of());

        /** Whether a claim held in this column cites it: a measure or an across column. */
        boolean cites(String column) {
            return measures.contains(column) || across.contains(column);
        }

        /** The families of the columns it cites. */
        Set<Family> kinds() {
            Set<Family> kinds = EnumSet.noneOf(Family.class);
            family.forEach((column, f) -> {
                if (cites(column)) kinds.add(f);
            });
            return kinds;
        }

        /** A column's position among those a claim can sit in, from 1; {@link #ELSEWHERE} when no claim sits in it. */
        int position(String column) {
            int position = 1;
            for (String name : family.keySet()) {
                if (name.equals(column)) return position;
                position++;
            }
            return ELSEWHERE;
        }
    }

    /** Where a claim of a name of its own may sit (#2180): in any measure no answer column is bound to. */
    static final int ANY_MEASURE = 0;

    /** Where a claim sits that the view does not hold (#2180): nowhere, so the view holds no row claiming it. */
    static final int ELSEWHERE = -1;

    /**
     * A column of the view shown under the name of another of its columns (#2180): the SQL misreads the view, which
     * then holds none of the answer's rows, even one where that column is NULL.
     */
    static final int SWAPPED = -2;

    /**
     * Where a claim shown in an answer column may sit in a view (#2180): at one position of its {@code columns} (from
     * 1), in any measure ({@link #ANY_MEASURE}), or nowhere ({@link #ELSEWHERE}). A column read as it is from the view
     * is checked in that column only; named like another column of the view, the dispute column included, it is an
     * alias swap ({@link #SWAPPED}); read from one no claim sits in ({@code _disputed}, which the card does not list), it
     * is none of the view's. A column read from another relation (an entity, another metric, a table) is none of the
     * view's. A computed column is checked in the column of the view it is named after, never an across column, whose
     * name it only borrows (#2187: a rank, a class size hold the same number on many rows); under a name of its own
     * ({@code sum}, {@code nb_commandes}), it must be a measure's value, never a dimension's. A name of its own over a
     * column read as it is ({@code warehouse_id AS stock}) is not checked: the value is that column's, and the citation
     * names the measures only. The label is the SQL's own: a repeated one is read as it is written.
     */
    static int binding(AnswerColumn shown, String view, Columns columns) {
        if (shown.relation() == null) {
            if (columns.across().contains(shown.label())) return ELSEWHERE;   // a computed value borrows the name (#2187)
            return columns.names().contains(shown.label()) ? columns.position(shown.label()) : ANY_MEASURE;
        }
        if (!shown.relation().equals(view)) return ELSEWHERE;
        if (!shown.label().equals(shown.column()) && columns.names().contains(shown.label())) return SWAPPED;
        return columns.position(shown.column());
    }

    /**
     * One view's binding of an answer's columns (#2180): per answer column ({@code shown}), where its claims may sit
     * ({@link #binding}); per column of the view a claim can sit in, in their order ({@code cells}), what its cells may
     * hold: its own position when an answer column is bound to it, {@link #ANY_MEASURE} for a measure none is bound
     * to, {@link #ELSEWHERE} for any other, which the probe never compares. So a claim bound to a column is compared
     * with that column's cell only, and a claim of a name of its own with the free measures only: no cell serves both.
     * {@code free}: a measure is left for a claim of a name of its own; {@code swapped}: an answer column is an alias
     * swap, so the view holds none of the rows.
     */
    record Binding(int[] shown, int[] cells, boolean free, boolean swapped) {

        static Binding of(List<AnswerColumn> answer, String view, Columns columns) {
            int[] shown = answer.stream().mapToInt(column -> binding(column, view, columns)).toArray();
            Set<Integer> bound = new HashSet<>();
            for (int position : shown) if (position > 0) bound.add(position);
            int[] cells = new int[columns.family().size()];
            int position = 1;
            for (String column : columns.family().keySet()) {
                cells[position - 1] = bound.contains(position) ? position
                    : columns.measures().contains(column) ? ANY_MEASURE : ELSEWHERE;
                position++;
            }
            return new Binding(shown, cells, Arrays.stream(cells).anyMatch(cell -> cell == ANY_MEASURE),
                Arrays.stream(shown).anyMatch(slot -> slot == SWAPPED));
        }

        /**
         * Where each claim of a row may sit, in its order; {@code null} when the view cannot hold the row: an answer
         * column is an alias swap, the row has no claim, one of its claims is none of the view's, or of a name of its
         * own with no free measure to sit in, or two of them are bound to one column (one cell, one claim: a total
         * shown twice).
         */
        int[] slots(RowClaims row) {
            if (swapped || row.claims().isEmpty()) return null;
            int[] slots = new int[row.columns().size()];
            Set<Integer> taken = new HashSet<>();
            for (int n = 0; n < slots.length; n++) {
                int slot = shown[row.columns().get(n)];
                if (slot < 0 || slot == ANY_MEASURE && !free || slot > 0 && !taken.add(slot)) return null;
                slots[n] = slot;
            }
            return slots;
        }
    }

    /**
     * The family of the claims a column of this type holds, the type as {@code format_type} names it: a number (a
     * float included) and a text as the hub classifies a column, a date, a wall clock ({@code timestamp}), an instant
     * ({@code timestamptz}), a boolean, a uuid. None for any other type (a json, an interval, a time of day, an array
     * of any of them...), which no claim is compared with.
     */
    static Optional<Family> family(String pgType) {
        if (pgType == null) return Optional.empty();
        String type = pgType.toLowerCase(Locale.ROOT).strip();
        if (type.endsWith("[]")) return Optional.empty();   // an array holds no scalar: timestamp[] is no wall clock
        return Optional.ofNullable(switch (ColumnKind.ofType(type)) {
            case NUMBER, FLOAT -> Family.NUMBER;
            case TEXT -> Family.TEXT;
            case DATE -> Family.DATE;
            case DATETIME -> type.startsWith("timestamptz") || type.endsWith(" with time zone") ? Family.INSTANT
                : Family.WALL_CLOCK;
            case CHOICE, OPAQUE -> switch (type) {
                case "boolean", "bool" -> Family.BOOLEAN;
                case "uuid" -> Family.UUID;
                default -> null;
            };
        });
    }

    /**
     * The answer's rows of claims as one view's probe binds them: each distinct row once (500 rows of one count are one
     * question), as three parallel arrays with one entry per form: the distinct row, the claim's index in it, and the
     * fact it claims, {@code slot:FAMILY:value}, its slot where its {@link Binding} lets it sit. {@code distinct[row]}
     * is the distinct row an answer row is asked as; -1 for a row the view cannot hold ({@link Binding#slots}), never
     * asked.
     */
    private record Asked(int[] distinct, Integer[] i, Integer[] k, String[] fact) {

        static Asked of(List<RowClaims> rows, Binding binding) {
            Map<RowClaims, Integer> seen = new HashMap<>();
            int[] distinct = new int[rows.size()];
            List<Integer> i = new ArrayList<>();
            List<Integer> k = new ArrayList<>();
            List<String> fact = new ArrayList<>();
            int ids = 0;
            for (int row = 0; row < rows.size(); row++) {
                RowClaims claims = rows.get(row);
                Integer id = seen.get(claims);
                if (id == null) {
                    int[] slots = binding.slots(claims);
                    id = slots == null ? -1 : ids++;   // -1: nothing to look for, the view holds no such row
                    seen.put(claims, id);
                    for (int n = 0; slots != null && n < slots.length; n++) {
                        for (Claim form : claims.claims().get(n)) {
                            i.add(id);
                            k.add(n);
                            fact.add(slots[n] + ":" + form.family() + ":" + form.value());
                        }
                    }
                }
                distinct[row] = id;
            }
            return new Asked(distinct, i.toArray(Integer[]::new), k.toArray(Integer[]::new),
                fact.toArray(String[]::new));
        }

        /** Per answer row, what the probe found for the distinct row it was asked as; none where nothing was. */
        Map<Integer, Set<String>> answerRows(Map<Integer, Set<String>> byDistinct) {
            Map<Integer, Set<String>> rows = new LinkedHashMap<>();
            for (int row = 0; row < distinct.length; row++) {
                Set<String> measures = byDistinct.get(distinct[row]);
                if (measures != null) rows.put(row, measures);
            }
            return rows;
        }
    }

    /**
     * The citations an answer earns: for each candidate view ({@link #viewsRead} of the same SQL), one statement over
     * its columns ({@link #columns}), then {@link #witnessed} over the answer's rows. No statement for an answer with
     * no claim and no veto. A vetoed answer ({@link Answer#vetoed}) witnesses nothing, and every candidate is still
     * probed for its version and its dispute, with nothing to look for; so is a view with no measure a claim can sit
     * in. A view of {@code counted} ({@link ReaggregationGuard#counted}) is probed and witnesses nothing, and any such
     * count cancels every witness of the answer: a count of groups is never a metric's figure, whatever it equals, and
     * another metric could hold it by chance. In the candidates' order: a view whose probe failed, or that the deadline
     * left unprobed, as one that could not tell ({@link MetricObservation#unknown}); a view witnessed, with its
     * measures; a view probed, disputed and not witnessed, by its name, disputed, with no measure: a disputed figure
     * never reads as clean.
     *
     * <p>Each probe is ONE statement, under one savepoint ({@link Jdbc#underSavepoint}), reading the view once: the
     * version its comment carries ({@code lumnik metric v<N>}), whether a group counts a disputed row, and, per answer
     * row one of its rows holds whole, the columns that hold its claims there ({@link Held}). Each answer column is
     * bound to the view first ({@link Binding}): a row with a claim the view cannot hold is never asked, and the others
     * are asked with each claim where it may sit. Each value of the view is written as a claim of its family is
     * ({@link Claim}: {@code trim_scale(x::numeric)::text}, {@code to_char} to the microsecond, an instant in UTC),
     * behind the slot of its column, so a value is compared in its column, within its family, as text, with a bound
     * claim: never a pattern, never folded. Each distinct row of the answer is bound once ({@link Asked}), anchored on
     * its rarest claim: only the view's rows holding that one where it may sit are checked for the others, so a value
     * every group shares (a count of one) never multiplies the work. The server compares, and only the rows held come
     * back, however many groups the metric has. Every probe of the Ask shares one {@code budget}: each runs under the
     * {@code statement_timeout} left of it (the read's own set back before its savepoint is released), and none starts
     * once less than 50 ms is left. A failure (an error, a timeout) is rolled back alone, the main rows stand and the
     * transaction goes on (the disputed-row probe after it); the view could not tell, so its metric is named as
     * possibly disputed.
     */
    static List<MetricObservation> probe(Connection c, SchemaCard card, Set<String> views, Answer answer,
                                         Set<String> counted, Duration budget) {
        if (!answer.anything() || views.isEmpty()) return List.of();
        long deadline = System.nanoTime() + budget.toNanos();
        Map<String, Held> held = new LinkedHashMap<>();
        Set<String> unknown = new LinkedHashSet<>();
        for (String view : views) {
            Columns columns = answer.vetoed() ? Columns.NONE : columns(card, view).orElse(Columns.NONE);
            Binding binding = Binding.of(answer.columns(), view, columns);
            Asked asked = Asked.of(answer.rows(), binding);
            long left = deadline - System.nanoTime();
            if (left < MIN_PROBE_NANOS) {
                unknown.add(view);   // the budget is spent: this view could not tell
                continue;
            }
            probe(c, view, columns, binding, asked, left / 1_000_000)
                .ifPresentOrElse(h -> held.put(view, h), () -> unknown.add(view));
        }
        // a count at a metric's depth is a number no witness may vouch for: another metric could hold it by chance
        Map<String, Set<String>> witnessed = counted.isEmpty() ? witnessed(answer, held) : Map.of();
        List<MetricObservation> seen = new ArrayList<>();
        for (String view : views) {
            Held h = held.get(view);
            if (unknown.contains(view)) seen.add(MetricObservation.unknown(view));
            else if (witnessed.containsKey(view))
                seen.add(new MetricObservation(view, witnessed.get(view), h.version(), h.disputed()));
            else if (h != null && h.disputed()) seen.add(new MetricObservation(view, Set.of(), h.version(), true));
        }
        return seen;
    }

    private static Optional<Held> probe(Connection c, String view, Columns columns, Binding binding, Asked asked,
                                        long timeoutMs) {
        String compiled = compiled(view);
        List<String> names = List.copyOf(columns.family().keySet());
        // nothing to look for (every row is another's, or a veto): the version and the dispute only, no fact written
        String sql = statement(compiled, asked.i().length == 0 ? Columns.NONE : columns, binding);
        // one row per distinct row held whole, the version and the dispute on each; one with no row when none is
        record Found(String comment, boolean disputed, Integer row, Object[] positions) {}
        try {
            return Optional.of(Jdbc.underSavepoint(c, "MetricReads.probe", cx -> {
                // what is left of the Ask's probe budget, on the server; rolled back with the savepoint on a failure
                Jdbc.update(cx, "MetricReads.timeout", "SET LOCAL statement_timeout = '" + timeoutMs + "ms'", ps -> {});
                List<Found> found = Jdbc.query(cx, "MetricReads.probe", sql, ps -> {
                    ps.setQueryTimeout((int) Math.min(AskToSqlAgent.TIMEOUT_S, (timeoutMs + 999) / 1000));
                    ps.setArray(1, cx.createArrayOf("int4", asked.i()));
                    ps.setArray(2, cx.createArrayOf("int4", asked.k()));
                    ps.setArray(3, cx.createArrayOf("text", asked.fact()));
                    ps.setString(4, compiled);
                }, rs -> new Found(rs.getString(1), rs.getBoolean(2), (Integer) rs.getObject(3),
                    array(rs.getArray(4))));
                // the read's own limit back before the savepoint is released: what follows (the next probe, the #874
                // probe) never runs under this probe's remainder
                Jdbc.update(cx, "MetricReads.timeout", AskToSqlAgent.STATEMENT_TIMEOUT, ps -> {});
                Map<Integer, Set<String>> byDistinct = new HashMap<>();
                for (Found f : found) {
                    if (f.row() == null) continue;
                    Set<String> measures = new LinkedHashSet<>();
                    for (Object position : f.positions()) {
                        String column = names.get(((Number) position).intValue() - 1);   // an ordinality: from 1
                        if (columns.cites(column)) measures.add(column);
                    }
                    byDistinct.put(f.row(), measures);
                }
                Found first = found.get(0);
                return new Held(asked.answerRows(byDistinct), columns.kinds(), version(first.comment(), compiled),
                    first.disputed());
            }));
        } catch (RuntimeException e) {
            LOG.warn("metric probe failed; its metric is named as possibly disputed", e);
            return Optional.empty();
        }
    }

    /** A wall clock to the microsecond, as a claim writes it ({@link #CLOCK_FORMAT}). */
    private static final String CLOCK = "'YYYY-MM-DD\"T\"HH24:MI:SS.US'";

    /**
     * The statement of one probe ({@link #probe}). {@code v} reads the view once: each of its rows as the array of its
     * facts, one per column in {@code columns}' order ({@code slot:FAMILY:value}, the slot its {@link Binding} gives
     * the column; NULL for a NULL, and for a column no claim may sit in), and its dispute; {@code cell} is each fact
     * beside its row's. The claims come bound, written {@code slot:FAMILY:value} too: a claim bound to a column equals
     * a fact of that column only, a claim of a name of its own a fact of a free measure only. A claim's rarity is how
     * many facts equal one of its forms, and each answer row is anchored on its rarest claim; a candidate (a view row
     * holding the anchor; none when the anchor is held nowhere) holds the answer row whole when each of its claims has
     * a form among the candidate's facts, each in a cell of its own: no fact it holds is a form of more claims than it
     * has cells holding that fact. So 30 shown twice needs two cells holding 30, and a second metric, a pivot or a
     * constant never rides on one cell. The check can lose a row (a text {@code '30'} beside a number {@code 30}, over
     * one text and one number cell), never cite one. The columns of the facts equal to a claim are the ones that held
     * it. The answer rows held come back with their columns (as positions, from 1), beside the version and the
     * dispute, which always come back.
     */
    private static String statement(String compiled, Columns columns, Binding binding) {
        StringJoiner facts = new StringJoiner(", ", "ARRAY[", "]::text[]");
        int position = 0;
        for (Map.Entry<String, Family> column : columns.family().entrySet()) {
            int slot = binding.cells()[position++];
            facts.add(slot == ELSEWHERE ? "NULL" : "'" + slot + ":" + column.getValue() + ":' || "
                + rendered(column.getValue(), SqlIdentifiers.quoteIdent(column.getKey())));
        }
        return "WITH v AS MATERIALIZED (SELECT " + facts + " AS facts, " + DISPUTED + " AS disputed FROM " + compiled
            + "), cell AS (SELECT v.facts, f.fact FROM v CROSS JOIN LATERAL unnest(v.facts) AS f(fact) "
            + "WHERE f.fact IS NOT NULL), "
            + "claim AS (SELECT c.i, c.k, c.fact FROM unnest(?::int[], ?::int[], ?::text[]) AS c(i, k, fact)), "
            + "rarity AS (SELECT c.i, c.k, coalesce(sum(h.n), 0) AS n FROM claim c "
            + "LEFT JOIN (SELECT fact, count(*) AS n FROM cell GROUP BY fact) h ON h.fact = c.fact GROUP BY c.i, c.k), "
            + "anchor AS (SELECT DISTINCT ON (i) i, k FROM rarity ORDER BY i, n, k), "
            // one order for both arrays: unnest(ks, claims) pairs each claim with its own form
            + "asked AS (SELECT i, array_agg(k ORDER BY k, fact) AS ks, array_agg(fact ORDER BY k, fact) AS claims, "
            + "count(DISTINCT k) AS n FROM claim GROUP BY i), "
            + "candidate AS (SELECT a.i, s.facts FROM anchor a JOIN claim c ON c.i = a.i AND c.k = a.k "
            + "JOIN cell s ON s.fact = c.fact), "
            + "whole AS (SELECT w.i, w.facts, q.claims FROM candidate w JOIN asked q ON q.i = w.i "
            + "WHERE (SELECT count(DISTINCT u.k) FROM unnest(q.ks, q.claims) AS u(k, fact) "
            + "WHERE u.fact = ANY (w.facts)) = q.n "
            // one cell, one claim: no fact the candidate holds is a form of more claims than it has cells holding it
            // (only the facts it holds: a claim's other form, a number's text, need not be there)
            + "AND NOT EXISTS (SELECT 1 FROM unnest(q.ks, q.claims) AS u(k, fact) WHERE u.fact = ANY (w.facts) "
            + "GROUP BY u.fact HAVING count(DISTINCT u.k) > "
            + "(SELECT count(*) FROM unnest(w.facts) AS x(fact) WHERE x.fact = u.fact))), "
            + "held AS (SELECT w.i, array_agg(DISTINCT x.position) AS positions FROM whole w "
            + "CROSS JOIN LATERAL unnest(w.facts) WITH ORDINALITY AS x(fact, position) WHERE x.fact = ANY (w.claims) "
            + "GROUP BY w.i), "
            + "meta AS (SELECT pg_catalog.obj_description(?::pg_catalog.regclass, 'pg_class') AS comment, "
            + "(SELECT coalesce(bool_or(disputed > 0), false) FROM v) AS disputed) "
            + "SELECT meta.comment, meta.disputed, held.i, held.positions FROM meta LEFT JOIN held ON true";
    }

    /**
     * A column's value written as a claim of its family is ({@link Claim}): a number as {@code trim_scale} prints it
     * (a {@code real} or a {@code double} cast as PostgreSQL casts it), a text, a boolean or a uuid as text, a date
     * {@code YYYY-MM-DD}, a wall clock to the microsecond, an instant the same in UTC.
     */
    private static String rendered(Family family, String column) {
        return switch (family) {
            case NUMBER -> "trim_scale(" + column + "::numeric)::text";
            case TEXT, BOOLEAN, UUID -> column + "::text";
            case DATE -> "to_char(" + column + ", 'YYYY-MM-DD')";
            case WALL_CLOCK -> "to_char(" + column + ", " + CLOCK + ")";
            case INSTANT -> "to_char(" + column + " AT TIME ZONE 'UTC', " + CLOCK + ")";
        };
    }

    /**
     * Locks each candidate view ({@code ACCESS SHARE}, which its {@code SELECT} grant allows) before the Ask's first
     * query, each under its own savepoint: {@code LOCK} and {@code SAVEPOINT} take no snapshot, so the read's
     * {@code REPEATABLE READ} snapshot is taken once every lock is held (#2156). Without it the snapshot was taken by
     * the {@code SELECT} before it waited on a re-apply's {@code DROP VIEW}, and read the new view through it: its
     * comment and its points unseen, an empty metric. Only a view that is gone ({@code undefined_table}: a stale card)
     * is passed over, left to the {@code SELECT}, which names it if it reads it. Any other failure (the statement
     * timeout of a lock a DDL holds too long, a deadlock, a connection outside a transaction) fails the read, which the
     * Ask says as a refusal: passed over, the {@code SELECT} would take its snapshot before waiting on that same lock.
     * The statement is {@link MetricReader#lockShared}; the timeout, the savepoint and what is passed over are the
     * Ask's. The timeout bounds each {@code LOCK} on its own, not their sum: {@code N} views may wait up to {@code N}
     * times {@link AskToSqlAgent#TIMEOUT_S} seconds before the {@code SELECT}, which has its own.
     */
    static void lock(Connection c, Set<String> views) {
        if (views.isEmpty()) return;
        // the read's own limit, set before a lock may wait on a DDL; the SELECT sets it again
        Jdbc.update(c, "MetricReads.lock timeout", AskToSqlAgent.STATEMENT_TIMEOUT, ps -> {});
        // in metric name order, the order dropOver and recompileOver take their locks (MetricStore.overEntity): an
        // Ask and an entity apply over the same metrics never each hold one view the other waits for
        TreeSet<String> ordered = new TreeSet<>(Comparator.comparing(MetricCompiler::metricNameFromView));
        ordered.addAll(views);
        for (String view : ordered) {
            try {
                Jdbc.underSavepoint(c, "MetricReads.lock", cx -> {
                    MetricReader.lockShared(cx, "MetricReads.lock", compiled(view));
                    return null;
                });
            } catch (RuntimeException e) {
                if (!MetricReader.UNDEFINED_TABLE.equals(Jdbc.sqlStateOf(e))) throw e;   // only a view that is gone
                LOG.debugf("metric view %s is gone; not locked before the read", view);
            }
        }
    }

    /**
     * The state of each materialised candidate (#2156), in the candidates' order, read on the Ask's connection in the
     * snapshot of its rows: one catalogue statement for every candidate (its version and whether it is materialised,
     * {@link MetricReader#materialisedOver}), then the generation of each materialised one
     * ({@link MetricReader#inSnapshot}).
     * A live candidate, or one that is gone, has none.
     */
    static Map<String, Availability> availability(Connection c, long tenant, Set<String> views) {
        if (views.isEmpty()) return Map.of();
        List<String> candidates = List.copyOf(views);
        String[] compiled = candidates.stream().map(MetricReads::compiled).toArray(String[]::new);
        record Materialised(int index, String comment) {}
        List<Materialised> materialised = Jdbc.query(c, "MetricReads.availability", "SELECT v.i, "
            + "pg_catalog.obj_description(r, 'pg_class') FROM pg_catalog.unnest(?::text[]) WITH ORDINALITY v(name, i) "
            + "CROSS JOIN LATERAL pg_catalog.to_regclass(v.name) r WHERE " + MetricReader.materialisedOver("r")
            + " ORDER BY v.i", ps -> ps.setArray(1, ps.getConnection().createArrayOf("text", compiled)),
            rs -> new Materialised(rs.getInt(1) - 1, rs.getString(2)));
        Map<String, Availability> states = new LinkedHashMap<>();
        for (Materialised m : materialised) {
            String view = candidates.get(m.index());
            states.put(view, MetricReader.inSnapshot(c, tenant, MetricCompiler.metricNameFromView(view),
                version(m.comment(), compiled[m.index()]), true));
        }
        return states;
    }

    /** A candidate's view as SQL names it: the card's unquoted {@code schema.relname}, compiled again. */
    private static String compiled(String view) {
        return MetricCompiler.viewName(MetricCompiler.metricNameFromView(view));
    }

    private static Object[] array(Array a) throws SQLException {
        return a == null ? null : (Object[]) a.getArray();
    }

    /** The version a comment carries; {@code null}, said as a possible dispute, when it carries none. */
    private static Integer version(String comment, String compiled) {
        try {
            return MetricReader.version(comment, compiled);
        } catch (RuntimeException e) {
            LOG.warn("metric probe (version) unreadable; its citation says it may be disputed", e);
            return null;
        }
    }
}
