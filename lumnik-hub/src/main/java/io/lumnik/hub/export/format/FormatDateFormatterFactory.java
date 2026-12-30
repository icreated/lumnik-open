package io.lumnik.hub.export.format;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.text.Text;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code format-date}: a canonical date or timestamp, written in the partner's {@code pattern}.
 * Reads {@code yyyy-MM-dd}, and a timestamp with a space or a {@code T}, optional fraction and
 * optional offset ({@code +00}, {@code +05:30}, {@code +00:09:21}, {@code Z}), surrounding
 * whitespace ignored — the shapes PostgreSQL's text and ISO
 * give. A timestamp with an offset is moved to {@code zone} (default UTC) first; one without is
 * written as it reads. {@link Locale#ROOT}, never the hub's default locale.
 */
@ApplicationScoped
public class FormatDateFormatterFactory implements ColumnFormatterFactory {

    private static final Set<String> PARAMS = Set.of("pattern", "zone");

    private static final DateTimeFormatter READ = new DateTimeFormatterBuilder()
        .append(DateTimeFormatter.ISO_LOCAL_DATE)
        .optionalStart()
        .appendLiteral('T')
        .append(DateTimeFormatter.ISO_LOCAL_TIME)
        .optionalStart()
        .appendOffset("+HH:mm:ss", "Z")
        .optionalEnd()
        .optionalEnd()
        .toFormatter(Locale.ROOT)
        // STRICT: the default SMART resolver turns 2019-02-30 into 2019-02-28 and 24:00 into the
        // next day — a wrong date delivered, where the contract is a failed run.
        .withResolverStyle(ResolverStyle.STRICT);

    private static final Pattern QUOTED = Pattern.compile("'[^']*'");

    /** What stands for a quoted text, but for the sign of an hour ({@code HH'h'mm}), which says nothing. */
    private static final String TEXT = "\"";

    /** Minutes that do not follow an hour: {@code dd/mm/yyyy HH:mm}. */
    private static final Pattern MINUTES_AS_MONTH =
        Pattern.compile("(?:^|[\\p{Alpha}&&[^HhKm]])[^\\p{Alpha}]*m|m[^\\p{Alpha}]+m");

    /** A month in figures right after an hour, what is between them, and the letter that follows. */
    private static final Pattern MONTH_AFTER_HOUR =
        Pattern.compile("[HhK]([^\\p{Alpha}]*)M{1,2}(?!M)(?=[^\\p{Alpha}]*(\\p{Alpha})?)");

    /** Letters of a date written as one, minutes among them: {@code dd/mm/yyyy}, {@code yyyy-MM-dd-mm}. */
    private static final Pattern DATE_GROUP = Pattern.compile("[dyuMLm]+(?:[-/.][dyuMLm]+)*|[dyu]\\s*m{1,2}\\s*[dyu]");

    private static final Pattern BEFORE_SECONDS = Pattern.compile("^[^\\p{Alpha}]*s");
    private static final Pattern AFTER_HOUR = Pattern.compile("[HhK][^\\p{Alpha}]*$");

    /** {@code DD} beside the month, where the day goes; {@code DDD} is meant. */
    private static final Pattern DAY_OF_YEAR_AS_DAY =
        Pattern.compile("(?<!D)D{1,2}[-/.\\s]?M|M[-/.\\s]?D{1,2}(?!D)");

    @Override
    public String kind() {
        return "format-date";
    }

    @Override
    public ColumnFormatter compile(JsonNode params) {
        FormatterParams.refuseUnknown(params, PARAMS);
        String pattern = FormatterParams.text(params, "pattern");
        if (Text.blank(pattern)) throw new IllegalArgumentException("pattern is required");
        DateTimeFormatter write;
        try {
            write = DateTimeFormatter.ofPattern(pattern, Locale.ROOT);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("pattern: " + e.getMessage(), e);
        }
        String misread = misreadLetter(pattern);
        if (misread != null) throw new IllegalArgumentException("pattern: " + misread);
        String zoneText = FormatterParams.text(params, "zone");
        ZoneId zone;
        try {
            zone = zoneText == null ? ZoneId.of("UTC") : ZoneId.of(zoneText);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("zone: '" + zoneText + "' is not a time zone", e);
        }
        return value -> write(read(value), write, zone);
    }

    /**
     * The letter that writes a wrong date without a word (#2844), and the one meant; null when there is none. Java reads
     * {@code YYYY} as the year of the week — 28/12/2026 leaves as 28/12/2027 — {@code DD} as the day of the year,
     * {@code hh} as the hour on twelve, {@code mm} as the minutes. Each is refused where it cannot be what the partner
     * reads: a day of the year alone ({@code yyyyDDD}) or beside {@code dd}, {@code hh a}, and minutes before their hour when
     * the month is written pass. {@code Y} never does: beside {@code ww} it counts weeks from Sunday, not the ISO weeks a
     * partner expects.
     */
    private static String misreadLetter(String pattern) {
        String letters = QUOTED.matcher(pattern).replaceAll(quoted -> {
            String sign = quoted.group().replaceAll("[' hH]", "");
            return sign.chars().anyMatch(Character::isLetter) ? TEXT : Matcher.quoteReplacement(sign);
        });
        if (has(letters, "Y"))
            return "'Y' is the year of the week, another year around 1 January — write yyyy";
        if (has(letters, "D") && has(letters, "ML") && !has(letters, "d") || DAY_OF_YEAR_AS_DAY.matcher(letters).find())
            return "'D' is the day of the year — write dd";
        if (has(letters, "hK") && !has(letters, "aB"))
            return "'h' and 'K' count hours on twelve, with nothing to say morning or afternoon — write HH, or add a";
        if (has(letters, "k")) return "'k' writes midnight as 24 — write HH";
        if (monthForMinutes(letters)) return "'M' is the month, after the hour — write mm for the minutes";
        if (minutesForMonth(letters))
            return "'m' is the minutes — write MM for the month";
        return null;
    }

    /**
     * Whether minutes stand where the month does. With no month written, and no {@code DDD} that makes a whole date: beside a
     * day and a year, or where they follow no hour, but for a length of time ({@code mm:ss}). With one: the minutes of a date
     * that has no month of its own, {@code dd/mm/yyyy (MMM)}, never {@code yyyy-MM-dd-mm:ss}.
     */
    private static boolean minutesForMonth(String letters) {
        if (!has(letters, "m")) return false;
        if (!has(letters, "ML") && !letters.contains("DDD")) {
            if (has(letters, "d") && has(letters, "yu")) return true;   // a day and a year, and no other month
            return (has(letters, "dyu") || !has(letters, "s")) && MINUTES_AS_MONTH.matcher(letters).find();
        }
        return dateWithItsMonthInMinutes(letters);
    }

    private static boolean dateWithItsMonthInMinutes(String letters) {
        return DATE_GROUP.matcher(letters).results().anyMatch(date -> has(date.group(), "m") && has(date.group(), "dyu")
            && !has(date.group(), "ML") && !AFTER_HOUR.matcher(letters.substring(0, date.start())).find()
            && !BEFORE_SECONDS.matcher(letters.substring(date.end())).find());
    }

    /**
     * Whether a month right after an hour stands where the minutes do. It is the date's own when the pattern writes no other
     * month, and the rest of the date follows it ({@code HH MM/dd/yyyy}) or a text announces it ({@code HH 'in month' MM}).
     */
    private static boolean monthForMinutes(String letters) {
        return MONTH_AFTER_HOUR.matcher(letters).results().anyMatch(m -> {
            boolean only = !has(letters.substring(0, m.start()) + letters.substring(m.end()), "ML")
                && !dateWithItsMonthInMinutes(letters.substring(0, m.start()) + "s" + letters.substring(m.end()));
            boolean dateFollows = m.group(2) != null && has(m.group(2), "dyu");
            boolean announced = m.group(1).contains(TEXT) && has(letters, "dyu");
            return !only || m.group(1).contains(":") || !(dateFollows || announced);
        });
    }

    /** Whether {@code letters} holds one of {@code any}. */
    private static boolean has(String letters, String any) {
        return letters.chars().anyMatch(c -> any.indexOf(c) >= 0);
    }

    private static TemporalAccessor read(String raw) {
        String value = raw.strip();
        String iso = value.length() > 10 && value.charAt(10) == ' '
            ? value.substring(0, 10) + 'T' + value.substring(11) : value;
        TemporalAccessor parsed;
        try {
            parsed = READ.parse(iso);
        } catch (DateTimeParseException e) {
            throw new ColumnFormatException(
                "not a date or a timestamp (expected yyyy-MM-dd, optionally followed by a time and an offset)");
        }
        // Parse once and ask what was read — not parseBest(), which finds out by catching a
        // DateTimeException per query: two to four per plain date, on every cell of the column.
        if (parsed.isSupported(ChronoField.OFFSET_SECONDS)) return OffsetDateTime.from(parsed);
        if (parsed.isSupported(ChronoField.HOUR_OF_DAY)) return LocalDateTime.from(parsed);
        return LocalDate.from(parsed);
    }

    private static String write(TemporalAccessor read, DateTimeFormatter write, ZoneId zone) {
        TemporalAccessor out = read instanceof OffsetDateTime odt ? odt.atZoneSameInstant(zone) : read;
        try {
            return write.format(out);
        } catch (DateTimeException e) {
            // Not e.getMessage(): java.time quotes the value in it ("… from temporal 2019-12-31").
            throw new ColumnFormatException("the pattern needs a field the value does not carry "
                + "(a time of day, an offset or a zone)");
        }
    }
}
