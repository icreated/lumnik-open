package io.lumnik.hub.sql;

import com.fasterxml.jackson.annotation.JsonValue;
import io.lumnik.hub.connector.mapping.Infinity;
import org.postgresql.util.PGobject;

import java.math.BigDecimal;

import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How this platform reads a timestamp written as text — one rule, for every door that has to —
 * and how it writes one ({@link #render}), with every row cell a door serves as JSON ({@link #wire}).
 *
 * <p>It was written for the view filter, where the reason to accept everything was that the SQL
 * guard and the in-memory evaluator must never disagree on a row. The ingestion side needs the
 * same rule for a harder reason: the two meet on the same column. A run promotes
 * {@code ordered_at} from an ERP's {@code 2008-04-18T00:00:00}, and an operator later filters
 * {@code ordered_at > 2008-04-18T00:00:00}. If the write side and the read side resolve that text
 * to different instants, the operator filters on the value shown on screen and gets nothing back —
 * a silence with no error anywhere to explain it.
 *
 * <p>Naive forms are read as UTC. That is a choice, and it is the one the platform already states
 * everywhere else it converts: {@code from_epoch} documents "→ timestamp (UTC)", and the date-only
 * rung below has meant midnight UTC since the filter was written. The view's SQL reads them the
 * same way ({@link #utcSession}, #1304). Refusing them instead would be
 * defensible in isolation and wrong here — it would leave the most common ERP export unreadable
 * while the very same string stays filterable.
 */
public final class TemporalText {

    private TemporalText() {}

    /**
     * The text a row value is shown as, null staying null. A timestamp is its UTC instant
     * ({@code 2026-07-01T00:00:00Z}, microseconds kept): its own {@code toString()} is the wall
     * clock in the hub JVM's zone with no offset (#1303, #1310). A date keeps its {@code yyyy-MM-dd};
     * {@code infinity} is itself, and a year before 1 or past 9999 is ISO's: {@code -4711} is 4712 BC (#2878);
     * anything else is {@code String.valueOf}.
     */
    public static String render(Object value) {
        return switch (value) {
            case null -> null;
            case java.util.Date d when Infinity.is(d) -> Infinity.text(d);
            case Timestamp t -> t.toInstant().toString();
            case Date d -> d.toLocalDate().toString();
            default -> String.valueOf(value);
        };
    }

    /**
     * Cell {@code i} of {@code rs}'s row, a date or a time being what PostgreSQL holds (#2878). The driver's own reading builds
     * it in the calendar and the zone of this JVM: a day of the ten Rome skipped in October 1582 comes out ten days later,
     * and one its zone skipped, 30 December 2011 in Samoa, the day after. A {@code timestamp} is read in UTC, as the session
     * compares it ({@link #utcSession}). {@code infinity} stays the driver's, which {@link Infinity} knows.
     */
    public static Object read(ResultSet rs, int i) throws SQLException {
        Object held = switch (rs.getMetaData().getColumnTypeName(i)) {
            case "date" -> {
                LocalDate day = rs.getObject(i, LocalDate.class);
                yield day == null || day.equals(LocalDate.MAX) || day.equals(LocalDate.MIN) ? null : date(day);
            }
            case "timestamptz" -> {
                OffsetDateTime at = rs.getObject(i, OffsetDateTime.class);
                yield at == null || at.equals(OffsetDateTime.MAX) || at.equals(OffsetDateTime.MIN) ? null : Timestamp.from(at.toInstant());
            }
            case "timestamp" -> {
                LocalDateTime at = rs.getObject(i, LocalDateTime.class);
                yield at == null || at.equals(LocalDateTime.MAX) || at.equals(LocalDateTime.MIN) ? null
                    : Timestamp.from(at.toInstant(ZoneOffset.UTC));
            }
            case null, default -> null;
        };
        return held == null ? rs.getObject(i) : held;
    }

    /** The clock of a {@code timestamp} that {@link #read} gave: in UTC, never in this JVM's zone. */
    public static LocalDateTime clock(Timestamp read) {
        return LocalDateTime.ofInstant(read.toInstant(), ZoneOffset.UTC);
    }

    private static Date date(LocalDate day) {
        Date built = Date.valueOf(day);
        return built.toLocalDate().equals(day) ? built : new HeldDate(built, day);
    }

    /** A day this JVM's calendar or zone does not have: its own, whatever {@code java.sql.Date} makes of it. */
    private static final class HeldDate extends Date {

        private final LocalDate day;

        HeldDate(Date built, LocalDate day) {
            super(built.getTime());
            this.day = day;
        }

        @Override
        public LocalDate toLocalDate() {
            return day;
        }

        /** Jackson writes a {@code java.sql.Date}'s text for that exact class only. */
        @JsonValue
        @Override
        public String toString() {
            return day.toString();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Date date && day.equals(date.toLocalDate());
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    /**
     * The value a row cell is written into JSON as: a timestamp, a date, a {@link PGobject} or an array is the text
     * {@link #render} gives it, every other value is left for the serializer, so numbers and booleans stay JSON
     * scalars.
     * Jackson would write a timestamp as {@code 2026-07-01T00:00:00.000+00:00}, milliseconds only,
     * or as epoch millis without the Quarkus defaults (#1314); and a date, which the driver builds at
     * midnight in the hub JVM's zone, as epoch millis or, by Jackson 3's defaults, as that midnight's
     * instant: the day before on a hub east of Greenwich (#2499). A {@code PGobject} (a {@code jsonb} or {@code json}
     * as PostgreSQL writes it, an {@code interval}, an {@code inet}) it would write as its properties, and an array's
     * getters reach into its connection: a 500 (#2555).
     */
    public static Object wire(Object value) {
        return switch (value) {
            case Timestamp t -> render(t);
            case Date d -> render(d);
            case PGobject o -> render(o);
            case Array a -> render(a);
            case null, default -> value;
        };
    }

    /**
     * {@code rows} as JSON writes them, each cell by {@link #wire}: a copy, in the rows' column order, so a reader that
     * still needs the cells' own types (a unit conversion, a guard) reads the rows untouched (#2556).
     */
    public static List<Map<String, Object>> wired(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> copy = new LinkedHashMap<>();
            row.forEach((column, cell) -> copy.put(column, wire(cell)));
            out.add(copy);
        }
        return out;
    }

    /**
     * The value an entity's cell is written into JSON as (#1338): a timestamp or a date as {@link #wire}, and a number as
     * its text too — an entity says every value as a string (docs/entities.md), and a fused number now keeps its
     * type in the view only so that it orders and compares as one. A decimal is fused without trailing zeros, so
     * its plain text is {@code 999.5}, never {@code 9.995E+2}; a bigint past 2^53 keeps every digit.
     */
    public static Object entityWire(Object value) {
        return switch (value) {
            case BigDecimal d -> d.toPlainString();
            case Number n -> String.valueOf(n);
            case null, default -> wire(value);
        };
    }

    /**
     * The same rule on the database's side, for one transaction. PostgreSQL reads a naive date or time
     * (a filter's operand, a literal in Ask's SQL, a date cast to a timestamp) and writes a timestamp as
     * text in the session's TimeZone, which pgjdbc takes from the hub JVM's zone. Every read that shows
     * or compares dates sets UTC (#1304, #1325) — the readonly readers through
     * {@link TenantRlsScope#applyTo} — so the same filter picks the same rows and the same value reads
     * the same text whatever zone the hub runs in. {@code SET LOCAL}: bound to the transaction like the
     * tenant, never left on the pooled connection — so it needs one.
     */
    public static void utcSession(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL TimeZone = 'UTC'");
        }
    }

    /**
     * ISO date / datetime (T or space) / offset datetime → Instant; date-only = midnight UTC.
     * Returns {@code null} when the text is not a timestamp at all — callers decide whether that
     * is a refusal (ingestion) or simply "not a temporal operand" (a filter).
     */
    public static Instant parse(String s) {
        return switch (read(s)) {
            case LocalDateTime clock -> clock.toInstant(ZoneOffset.UTC);
            case OffsetDateTime at -> at.toInstant();
            case null, default -> null;
        };
    }

    /** A date (its midnight) or a date-time written with no offset, as its clock; {@code null} for any other text. */
    public static LocalDateTime clock(String s) {
        return read(s) instanceof LocalDateTime clock ? clock : null;
    }

    /** The one reading: a {@link LocalDateTime} without an offset, an {@link OffsetDateTime} with one, else null. */
    private static Temporal read(String s) {
        if (s == null) return null;
        // Normalize the space date/time separator, the first of two PG-isms vs strict ISO.
        String t = s.strip().replace(' ', 'T');
        int timeAt = t.indexOf('T');
        try {
            if (timeAt < 0) return LocalDate.parse(t).atStartOfDay();
            if (!hasZone(t, timeAt)) return LocalDateTime.parse(t);
            // PG renders a whole-hour offset as "+00" / "-05"; OffsetDateTime reads that as it stands (#1727).
            return OffsetDateTime.parse(t);
        } catch (DateTimeParseException notATimestamp) {
            return null;
        }
    }

    /**
     * Whether the time part carries a zone — the classification that lets each shape reach its own
     * parser directly. Unambiguous because it starts past the {@code T}: a time has no sign of its
     * own, so a {@code +} or {@code -} there can only open an offset, while the hyphens of the date
     * are already behind us.
     *
     * <p>This exists for speed, and the shape of the speed was not the expected one. The ladder
     * this replaced tried {@code OffsetDateTime.parse} first and caught its refusal, which made
     * the throw part of the SUCCESS path for every naive ERP timestamp — the common case in
     * ingestion, run once per row. Measured on 21.0.10, best of seven, 150 000 values per pass:
     *
     * <pre>
     *   naive "2008-04-18T00:00:00"    1427 ns -> 369 ns   (3.9x)
     *   date only "2008-04-18"         1481 ns -> 121 ns   (12.2x, it threw twice)
     *   with offset                     785 ns -> 783 ns   (unchanged: it already hit first)
     * </pre>
     *
     * <p>The obvious alternative — {@code ISO_DATE_TIME.parseBest}, which resolves offset-or-not
     * without throwing — was measured too and is SLOWER than the exception it removes: 0.68x on
     * the naive shape, 0.88x with an offset. Avoiding a throw is only worth what the avoidance
     * costs, and this one costs a char scan.
     */
    private static boolean hasZone(String t, int timeAt) {
        for (int i = timeAt + 1; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == 'Z' || c == '+' || c == '-') return true;
        }
        return false;
    }
}
