package io.lumnik.hub.ask;

import io.lumnik.common.text.Text;
import io.lumnik.hub.ask.DateIntent.Mention;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The dates a question opens on one side (#2841): « depuis mars 2026 » has a first day and no last one. The date rule
 * gives a month both its bounds, and the 7B wrote both: it counted March alone. So the one bound wanted is computed
 * here and stated, and {@link OpenDateGuard} refuses a query that carries another.
 *
 * <p>The words are a closed list, French and English, accents and case ignored, right before the date
 * ({@link DateIntent#mentions}): since ({@code depuis}, {@code à partir de}, {@code dès}, {@code since},
 * {@code starting}), after, before, until. {@code from} and {@code du} say nothing of an end by themselves — "orders
 * from March 2026" are March's — so they open a range only with {@code onwards}, or close one with a second date.
 * « Les 10 jours après le 4 juillet » is a window, not an open range: a unit of time right before the word leaves the
 * question as it was. So do a date written with a time, both sides of one date (« avant et après mars 2026 »), and a
 * second date the hub does not read (« depuis le 4 mars jusqu'au 10 juin 2026 »).
 */
final class OpenDates {

    /** Which side of its bound a range holds: from it on, or everything before it. */
    enum Side { FROM, BEFORE }

    /** One bound the question gives, and the words it gave it in, as written. */
    record Open(String written, Side side, LocalDate bound) {}

    /** What the question opens, and the dates it writes otherwise. */
    record Reading(List<Open> opens, List<Mention> others) {
        /** Whether the date at {@code start} is written and not opened: it keeps both its bounds. */
        boolean whole(int start) {
            return others.stream().anyMatch(date -> date.start() == start);
        }
    }

    /** How far from a date its words are looked for: a question is as long as its asker likes, and each date is read once. */
    private static final int REACH = 80;

    private static final String LINK = "(?:\\s{0,5}(?:le|la|l'|the|de|du|d'|of|en|in|mois|month|debut|beginning|start|fin|end)"
        + "(?![\\p{L}\\p{N}])){0,6}\\s{0,5}$";

    private static final Pattern DIRECTION = Pattern.compile("(?<![\\p{L}\\p{N}])(?:"
        + "(?<since>depuis|a partir d(?:e|u|')|des|since|starting(?: from| in| on)?)"
        + "|(?<from>from|du|de)|(?<after>apres|after)|(?<before>avant|before)"
        + "|(?<until>jusqu'(?:a|au|en)|until|till|up to|through))(?:(?<=')|(?![\\p{L}\\p{N}]))" + LINK);

    /** Between the two dates of a closed range. */
    private static final Pattern TO = Pattern.compile("^\\s{0,5},?\\s{0,5}(?:to|until|till|through|up to|a|au|jusqu'(?:a|au|en))"
        + "(?![\\p{L}\\p{N}])" + LINK);

    private static final Pattern ONWARDS = Pattern.compile(
        "^\\s{0,5}(?:onwards?(?![\\p{L}\\p{N}])|(?:and )?on\\s{0,5}(?:$|[?.!,;:)]|(?:is|are|was|were|has|have|had|"
        + "did|that|which|who|with|by|for|and)(?![\\p{L}\\p{N}])))");

    /** Both sides of one date: « avant et après mars ». */
    private static final Pattern BOTH_SIDES = Pattern.compile("(?<![\\p{L}\\p{N}])(?:avant|apres|depuis|before|after|since|until)"
        + "\\s{1,5}(?:et|ou|and|or)\\s{1,5}(?:avant|apres|depuis|before|after|since|until)(?![\\p{L}\\p{N}])");

    /** The words that make a date of a year alone, or of « may »: « plus de 2000 euros » writes no year. */
    private static final String DATE_WORD = "(?:en|in|depuis|since|from|jusqu'(?:a|en)|until|till|to|through|avant|before|"
        + "apres|after|fin|debut|end of|start of|and|et)\\s{1,5}";

    /** A date the hub does not read: a day with slashes, a month or a quarter with no year after it, a year alone. */
    private static final Pattern UNREAD = Pattern.compile("(?<![\\p{L}\\p{N}/-])(?:\\d{1,2}/\\d{1,2}(?:/\\d{2,4})?|[qt][1-4]|"
        + "(?:" + String.join("|", DateIntent.ORDINALS) + ")\\s{1,5}(?:trimestre|quarter)|"
        + DATE_WORD + "(?:(?:19|20)\\d{2}|may)|" + DateIntent.UNAMBIGUOUS_MONTHS + ")(?![\\p{L}\\p{N}/-])");

    /** « Les 10 jours après »: a length of time, never a grouping (« par mois avant octobre 2026 »). */
    private static final Pattern WINDOW = Pattern.compile("(?<![\\p{L}\\p{N}])(?<!(?:par|per|by|chaque|each)\\s)"
        + "(?:heures?|jours?|semaines?|mois|trimestres?|ans?|annees?|"
        + "hours?|days?|weeks?|months?|quarters?|years?)\\s{0,5}$");

    private static final Pattern TIME = Pattern.compile("^(?:t|\\s{1,5}(?:a |at )?)\\d{1,2}(?::|h)");

    private static final Pattern START_EDGE = Pattern.compile("\\b(?:debut|beginning|start)\\b");
    private static final Pattern END_EDGE = Pattern.compile("\\b(?:fin|end)\\b");

    private OpenDates() {}

    static Reading read(String question) {
        if (Text.blank(question)) return new Reading(List.of(), List.of());
        String folded = QuestionWords.fold(question);
        String words = QuestionWords.typed(question, folded);
        List<Mention> dates = DateIntent.mentions(folded);
        // a bound the hub cannot read would pass for one the question does not give: the model then reads it alone, as before
        if (dates.stream().anyMatch(date -> after(TIME, folded, date.end()).find()) || BOTH_SIDES.matcher(folded).find()
                || UNREAD.matcher(folded).results().anyMatch(m -> dates.stream()
                    .noneMatch(date -> m.start() < date.end() && m.end() > date.start())))
            return new Reading(List.of(), dates);
        List<Open> opens = new ArrayList<>();
        List<Mention> others = new ArrayList<>();
        for (int i = 0; i < dates.size(); i++) {
            Mention date = dates.get(i);
            Matcher said = before(DIRECTION, folded, date.start());
            if (!said.find() || !sinceWithItsAccent(said, words) || window(said, folded)) {
                others.add(date);
                continue;
            }
            Mention to = i + 1 < dates.size() ? dates.get(i + 1) : null;
            Matcher until = to == null ? null : TO.matcher(folded).region(date.end(), to.start());
            boolean closed = (said.group("since") != null || said.group("from") != null) && until != null && until.find();
            if (said.group("from") != null && !closed && !after(ONWARDS, folded, date.end()).find()) {
                others.add(date);
                continue;
            }
            Side side = said.group("before") != null || said.group("until") != null ? Side.BEFORE : Side.FROM;
            boolean past = said.group("after") != null || said.group("until") != null;
            opens.add(new Open(words.substring(said.start(), date.end()), side, bound(date, said.group(), past)));
            if (closed) {
                opens.add(new Open(words.substring(date.end(), to.end()).strip(), Side.BEFORE, bound(to, until.group(), true)));
                i++;
            }
        }
        return new Reading(List.copyOf(opens), List.copyOf(others));
    }

    /** {@code words} over the {@link #REACH} characters that end at {@code end}; a look-behind still sees what is before them. */
    private static Matcher before(Pattern words, String folded, int end) {
        return words.matcher(folded).region(Math.max(0, end - REACH), end).useTransparentBounds(true);
    }

    private static Matcher after(Pattern words, String folded, int start) {
        return words.matcher(folded).region(start, Math.min(folded.length(), start + REACH)).useTransparentBounds(true);
    }

    /** The day a side starts or stops at: the date's own, past it when the word says so; « début » and « fin » name it. */
    private static LocalDate bound(Mention date, String said, boolean past) {
        if (START_EDGE.matcher(said).find()) return date.first();
        if (END_EDGE.matcher(said).find()) return date.next();
        return past ? date.next() : date.first();
    }

    /** Whether a length of time stands right before « avant » or « après »: « depuis » and « jusqu'à » take none. */
    private static boolean window(Matcher said, String folded) {
        return (said.group("after") != null || said.group("before") != null) && before(WINDOW, folded, said.start()).find();
    }

    /** « dès », never the article « des », which folds to the same letters. */
    private static boolean sinceWithItsAccent(Matcher said, String words) {
        return !"des".equals(said.group("since")) || Character.toLowerCase(words.charAt(said.start() + 1)) == 'è';
    }
}
