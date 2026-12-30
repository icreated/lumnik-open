package io.lumnik.hub.ask;

import io.lumnik.common.text.Text;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Does the question write a date (#1330)? Only then does the SQL prompt carry the date rule. The prompt's "never guess
 * literal values to filter on" made the 7B abstain on every question that names a day — "les commandes expédiées le
 * 2026-07-02" — whatever the column's type: a date the asker wrote read as a value the model would invent. Like
 * {@link ContainmentIntent}, the rule is read only where it is needed, and every other question keeps its prompt.
 *
 * <p>The signal is closed: an ISO date ({@code 2026-07-02}, a time after it allowed), or a month named with its year
 * ("juillet 2026", "1er juillet 2026", "July 2026", "July 2, 2026", "4th of July 2026"), accents and case ignored, and
 * a date the calendar has: {@code 2026-02-31} would make the model write a literal PostgreSQL refuses. A number
 * alone, a year alone, a code built from a date ({@code SO-2026-07-02}), an abbreviated month ("juil. 2026") or
 * {@code 01/07/2026} (first of July or seventh of January?) is not it: the model then chooses as it did before.
 */
final class DateIntent {

    /**
     * What may stand around a written date: the start or a space, an opening bracket or quote, before it; the end, a
     * space, punctuation or a time ({@code T08:00}, folded to lower case) after it. Anything else makes it part of a
     * code — {@code SO-2026-07-02}, {@code SO/2026-07-02}, {@code SO_2026-07-02}, {@code 2026-07-02.3} — a document
     * number an ERP built from a date, which the question asks for by equality.
     */
    private static final String BEFORE = "(?<![^\\s(\\[«\"'])";
    private static final String AFTER = "(?=$|[\\s?!,;:)\\]»\"']|\\.(?!\\d)|t\\d)";

    private static final Pattern ISO_DATE = Pattern.compile(BEFORE + "(\\d{4})-(\\d{2})-(\\d{2})" + AFTER);

    /** French then English, in calendar order: a name's index is its month. */
    private static final List<String> MONTHS = List.of(
        "janvier", "fevrier", "mars", "avril", "mai", "juin", "juillet", "aout", "septembre", "octobre", "novembre",
        "decembre", "january", "february", "march", "april", "may", "june", "july", "august", "september", "october",
        "november", "december");

    /** The month names that are no other word: "may be late" names no month. */
    static final String UNAMBIGUOUS_MONTHS = MONTHS.stream().filter(m -> !m.equals("may")).collect(Collectors.joining("|", "(?:", ")"));

    /**
     * "juillet 2026", "1er juillet 2026", "4 juillet 2026", "July 2026", "July 2, 2026", "July 2nd 2026", "2nd July
     * 2026", "4th of July 2026".
     */
    private static final Pattern NAMED_MONTH = Pattern.compile("\\b(?:(\\d{1,2})(?:er|st|nd|rd|th)?\\s+(?:of\\s+)?)?("
        + String.join("|", MONTHS) + ")\\s+(?:(\\d{1,2})(?:st|nd|rd|th)?,?\\s+)?(\\d{4})\\b");

    /** A space between a quarter's words: the no-break spaces French typography puts there count (#2193 review). */
    private static final String SPACE = "[\\s\\u00a0\\u202f]+";

    /** #2193: "Q3 2026", "T3 2026" (trimestre): a letter, the quarter, a space, the year, nothing joined before it. */
    private static final Pattern Q_QUARTER = Pattern.compile(BEFORE + "[qt]([1-4])" + SPACE + "(\\d{4})" + AFTER);

    /** "3e trimestre 2026", "troisième trimestre de 2026" (accents folded), "1er" or "premier" for the first. */
    private static final Pattern TRIMESTRE = Pattern.compile(
        "\\b(1er|premier|2e|deuxieme|3e|troisieme|4e|quatrieme)" + SPACE + "trimestre" + SPACE + "(?:de" + SPACE + ")?"
            + "(\\d{4})\\b");

    /** "third quarter of 2026", "4th quarter 2026". */
    private static final Pattern QUARTER = Pattern.compile(
        "\\b(first|second|third|fourth|1st|2nd|3rd|4th)" + SPACE + "quarter" + SPACE + "(?:of" + SPACE + ")?"
            + "(\\d{4})\\b");

    /** The ordinals of TRIMESTRE and QUARTER, in quarter order: a word's index / 2 + 1 is its quarter. */
    static final List<String> ORDINALS = List.of("1er", "premier", "2e", "deuxieme", "3e", "troisieme",
        "4e", "quatrieme", "first", "1st", "second", "2nd", "third", "3rd", "fourth", "4th");

    private DateIntent() {}

    /** True when the question writes a date the calendar has: {@code 2026-02-31} is not one, and gets no rule. */
    static boolean in(String question) {
        if (Text.blank(question)) return false;
        String folded = QuestionWords.fold(question);
        Matcher iso = ISO_DATE.matcher(folded);
        while (iso.find()) {
            if (exists(iso.group(1), iso.group(2), iso.group(3))) return true;
        }
        Matcher named = NAMED_MONTH.matcher(folded);
        while (named.find()) {
            String day = named.group(1) != null ? named.group(1) : named.group(3);
            String month = String.valueOf(monthOf(named));
            if (day == null ? exists(named.group(4), month, "1") : exists(named.group(4), month, day)) return true;
        }
        return !quartersByPosition(folded, folded).isEmpty();
    }

    /** A date the question writes, where it stands in the folded text: from its {@code first} day to its {@code next}, excluded. */
    record Mention(int start, int end, LocalDate first, LocalDate next) {}

    /** Every date {@code folded} writes whose bounds are PostgreSQL dates, in the order it writes them (#2841). */
    static List<Mention> mentions(String folded) {
        Map<Integer, Mention> byPosition = new TreeMap<>();
        ISO_DATE.matcher(folded).results().filter(iso -> exists(iso.group(1), iso.group(2), iso.group(3)))
            .forEach(iso -> day(byPosition, iso, iso.group(1), iso.group(2), iso.group(3)));
        NAMED_MONTH.matcher(folded).results().forEach(named -> {
            String day = named.group(1) != null ? named.group(1) : named.group(3);
            String month = String.valueOf(monthOf(named));
            if (day != null && exists(named.group(4), month, day)) day(byPosition, named, named.group(4), month, day);
            else if (day == null) wholeMonth(named).ifPresent(m -> byPosition.put(named.start(),
                new Mention(named.start(), named.end(), m.atDay(1), m.plusMonths(1).atDay(1))));
        });
        quartersByPosition(folded, folded).forEach((start, q) -> byPosition.put(start,
            new Mention(start, start + q.written().length(), q.quarter().start(), q.quarter().endExclusive())));
        return List.copyOf(byPosition.values());
    }

    private static void day(Map<Integer, Mention> byPosition, MatchResult m, String year, String month, String day) {
        LocalDate first = LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day));
        if (first.getYear() >= 1 && first.plusDays(1).getYear() <= 9999)
            byPosition.put(m.start(), new Mention(m.start(), m.end(), first, first.plusDays(1)));
    }

    /** #2193: a calendar quarter the question names, and the words it wrote it in, as written. */
    record Quarter(String written, CalendarQuarter quarter) {}

    /**
     * The calendar quarters the question names with their year (#2193) and does not open ({@link OpenDates}), in the
     * order it writes them, each once: the closed list of {@link #Q_QUARTER}, {@link #TRIMESTRE} and {@link #QUARTER}.
     * A quarter whose bounds are no PostgreSQL date ({@code Q3 0000}, {@code Q4 9999}) is none. The words are cut from
     * the question as typed (folding keeps its length); from the folded text in the rare question whose folding does not.
     */
    static List<Quarter> quarters(String question) {
        if (Text.blank(question)) return List.of();
        String folded = QuestionWords.fold(question);
        String words = QuestionWords.typed(question, folded);
        OpenDates.Reading read = OpenDates.read(question);
        Map<CalendarQuarter, Quarter> once = new LinkedHashMap<>();
        quartersByPosition(folded, words).forEach((start, q) -> {
            if (read.whole(start)) once.putIfAbsent(q.quarter(), q);
        });
        return List.copyOf(once.values());
    }

    private static Map<Integer, Quarter> quartersByPosition(String folded, String words) {
        Map<Integer, Quarter> byPosition = new TreeMap<>();
        Q_QUARTER.matcher(folded).results().forEach(m ->
            named(byPosition, words, m, m.group(2), Integer.parseInt(m.group(1))));
        for (Pattern ordinal : List.of(TRIMESTRE, QUARTER))
            ordinal.matcher(folded).results().forEach(m ->
                named(byPosition, words, m, m.group(2), ORDINALS.indexOf(m.group(1)) % 8 / 2 + 1));
        return byPosition;
    }

    private static void named(Map<Integer, Quarter> byPosition, String words, MatchResult m, String year, int quarter) {
        int y = Integer.parseInt(year);
        if (CalendarQuarter.representable(y, quarter))
            byPosition.put(m.start(), new Quarter(words.substring(m.start(), m.end()), new CalendarQuarter(y, quarter)));
    }

    /**
     * The months the question names whole, with their year and no day (#1976): "juillet 2026", never "4 juillet
     * 2026", nor « depuis juillet 2026 » ({@link OpenDates}). Their bounds are computed here, not by the model: given
     * only "the first day of the next month", the 7B ran "en juillet 2026 après le 4" to 5 August, and could not turn
     * December into January of the next year.
     */
    static List<YearMonth> wholeMonths(String question) {
        if (Text.blank(question)) return List.of();
        OpenDates.Reading read = OpenDates.read(question);
        return NAMED_MONTH.matcher(QuestionWords.fold(question)).results()
            .filter(named -> named.group(1) == null && named.group(3) == null && read.whole(named.start()))
            .flatMap(named -> wholeMonth(named).stream())
            .distinct().toList();
    }

    /** Both bounds a PostgreSQL date literal: not year 0, not December 9999 (an ERP's open end) -> '+10000-01-01'. */
    private static Optional<YearMonth> wholeMonth(MatchResult named) {
        return Optional.of(YearMonth.of(Integer.parseInt(named.group(4)), monthOf(named)))
            .filter(month -> month.getYear() >= 1 && month.plusMonths(1).getYear() <= 9999);
    }

    private static int monthOf(MatchResult named) {
        return MONTHS.indexOf(named.group(2)) % 12 + 1;
    }

    private static boolean exists(String year, String month, String day) {
        try {
            LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day));
            return true;
        } catch (DateTimeException e) {
            return false;
        }
    }
}
