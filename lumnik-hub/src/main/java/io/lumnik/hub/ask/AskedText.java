package io.lumnik.hub.ask;

import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.sql.SqlIdentifiers.escapeLike;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.extraction.spi.ask.SqlLexer.Kind;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * #2899: a text of the question is a text in the SQL, whatever its characters mean there. The 7B copies it as it reads it:
 * the apostrophe of {@code Garage O'Brien} then ends the literal, and the {@code _} of {@code 50_mm} stands for any
 * character. Only what the question holds as written is touched; anything else the model wrote is its own.
 */
final class AskedText {

    /** A word with an apostrophe inside: {@code O'Brien}, {@code L'Étoile}. */
    private static final Pattern APOSTROPHE_INSIDE = Pattern.compile("[\\p{L}\\p{N}]+(?:'[\\p{L}\\p{N}]+)+");

    /** « commence par », "starting with"; « finit par », "ends in": what the other end of the text may be, folded. */
    private static final Pattern STARTS = Pattern.compile("\\b(?:commenc|debut|start|begin)");
    private static final Pattern ENDS = Pattern.compile("\\b(?:fini|termin|end(?:s|ing)?\\b)");

    /** The verbs that say it of the text right after them; « commencé par Paul », "started by Paul" say who, not what. */
    private static final String STARTS_WITH = "\\b(?:commence(?:nt|r)?|commen[çc]ant|d[ée]but(?:e|ent|er|ant)|start(?:s|ing)?|begin(?:s|ning)?)\\b";
    private static final String ENDS_WITH = "\\b(?:fini(?:t|ssent|ssant|r)|termin(?:e|ent|er|ant)|end(?:s|ing)?)\\b";

    /** Up to the text: « (pas) par », « 50% ou » before « 60% », « les lettres ». "Starting in", "ending in the zone" are of a place. */
    private static final String UP_TO = "(?:\\s+[«\"“‘']?\\s*\\S+?\\s*[»\"”’']?\\s+(?:ou|or)\\b)*"
        + "(?:\\s+(?:les?|la|une?|the|an?)\\s+(?:textes?|mots?|lettres?|chiffres?|caract[èe]res?|texts?|words?|letters?|digits?|characters?))?[^\\p{L}\\p{N}]*$";
    /** Group 1, a verb joined to the one that says it: « commence ou finit par 50% », "contains or ends with 50%". It speaks of the text too. */
    private static final String JOINED = "((?:" + STARTS_WITH + "|" + ENDS_WITH + "|\\b(?:contien|contain|inclu|compren)\\p{L}*)(?:\\s+pas)?(?:\\s+(?:par|with|en|in))?"
        + "\\s*,?\\s*(?:/|(?:ou|or|et|and|ni|nor)\\b)(?:/(?:ou|or)\\b)?\\s*(?:(?:se|qui|ne|bien|that|which|do|does|not|it)\\s+)*)?";
    private static final Pattern SAID_START = said(JOINED + STARTS_WITH + "(?:\\s+pas)?\\s+(?:par|with)\\b" + UP_TO);
    private static final Pattern SAID_END = said(JOINED + ENDS_WITH + "(?:\\s+pas)?\\s+(?:par|with|en|in)\\b" + UP_TO);

    /** What closes the text: « finit par 50% de remise » does not end with {@code 50%}. */
    private static final Pattern CLOSED = said("^\\s*(?:$|[»\"”’',.;:…?!()]|(?:et|ou|and|or)\\b)");

    /** With the accents and the no-break spaces a question is typed with. */
    private static Pattern said(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    }

    /** How far before the text its verb is looked for, in characters: a question has no length of its own. */
    private static final int BEFORE = 200;

    private AskedText() {}

    /** Each apostrophe inside a word of the question, doubled in the literals of {@code sql} that hold that word. */
    static String apostrophesDoubled(String sql, String question) {
        if (sql == null || question == null) return sql;
        List<String> words = APOSTROPHE_INSIDE.matcher(question.replace('’', '\'')).results().map(m -> m.group()).distinct().toList();
        if (words.isEmpty()) return sql;
        StringBuilder out = new StringBuilder();
        boolean literal = false;
        boolean identifier = false;   // "Nombre d'articles": its apostrophe is one already
        for (int i = 0; i < sql.length(); i++) {
            int comment = literal || identifier ? i : SqlLexer.pastComment(sql, i);
            if (comment > i) {
                out.append(sql, i, comment);
                i = comment - 1;
                continue;
            }
            char c = sql.charAt(i);
            out.append(c);
            if (c == '"' && !literal) identifier = !identifier;
            if (c != '\'' || identifier) continue;
            if (!literal) {
                literal = true;
            } else if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                out.append(sql.charAt(++i));
            } else if (isInside(sql, i, words)) {
                out.append('\'');
            } else {
                literal = false;
            }
        }
        return out.toString();
    }

    /** Whether the apostrophe at {@code at} is the one of a word of {@code words}, whole, whatever its case. */
    private static boolean isInside(String sql, int at, List<String> words) {
        for (String word : words) {
            String[] parts = word.split("'");
            for (int k = 1; k < parts.length; k++) {
                String before = parts[k - 1];
                String after = parts[k];
                if (sql.regionMatches(true, at - before.length(), before, 0, before.length())
                    && sql.regionMatches(true, at + 1, after, 0, after.length())
                    && !isWordAt(sql, at - before.length() - 1) && !isWordAt(sql, at + 1 + after.length())) return true;
            }
        }
        return false;
    }

    private static boolean isWordAt(String sql, int i) {
        return i >= 0 && i < sql.length() && Character.isLetterOrDigit(sql.charAt(i));
    }

    /** {@code LIKE '%50_mm%'} for a question that holds « 50_mm »: {@code '%50\\_mm%'}. A pattern with its own {@code ESCAPE} is left. */
    static String wildcardsEscaped(String sql, String question) {
        if (sql == null || Text.blank(question)) return sql;
        String folded = QuestionWords.fold(question);
        String typed = QuestionWords.typed(question, folded);
        List<Token> tokens = SqlLexer.tokenize(sql);
        StringBuilder out = new StringBuilder(sql);
        for (int i = tokens.size() - 2; i >= 0; i--) {   // right to left: the offsets still to write stay valid
            Token literal = tokens.get(i + 1);
            if (!(isKeyword(tokens.get(i), "like") || isKeyword(tokens.get(i), "ilike")) || literal.kind() != Kind.STRING) continue;
            if (i + 2 < tokens.size() && isKeyword(tokens.get(i + 2), "escape")) continue;
            String escaped = escaped(literal.text(), typed, folded);
            if (!escaped.equals(literal.text())) out.replace(literal.start(), literal.end(), quoteLiteral(escaped));
        }
        return out.toString();
    }

    /**
     * {@code pattern} with the text the question holds in it escaped, the longest first: a {@code %} at an end may be the
     * text's own, « 50% », where the model wrote one for both. The question says where the text is, « commence par 50% »;
     * when it does not, the pattern searches what it searched: the text anywhere when the other end has a wildcard, or as the
     * question speaks of a start or an end; otherwise the text and nothing else.
     */
    private static String escaped(String pattern, String typed, String folded) {
        boolean lead = pattern.startsWith("%");
        boolean trail = pattern.length() > 1 && pattern.endsWith("%");
        int end = pattern.length() - (trail ? 1 : 0);
        String within = pattern.substring(lead ? 1 : 0, end);
        int times = held(folded, within).size();
        for (boolean first : List.of(true, false)) {
            for (boolean last : List.of(true, false)) {   // whether the % of each end is the text's
                if (!first && !last || first && !lead || last && !trail) continue;
                String text = pattern.substring(first || !lead ? 0 : 1, last ? pattern.length() : end);
                List<Integer> held = held(folded, text);
                if (held.isEmpty() || held.size() < times) continue;
                boolean anywhere = lead && trail;
                return searched(text, held, typed, true, anywhere || first && ENDS.matcher(folded).find(),
                    anywhere || last && STARTS.matcher(folded).find());
            }
        }
        // a text with nothing to escape is not this rule's: where the model searches it is its own
        return escapeLike(within).equals(within) || times == 0 ? pattern : searched(within, held(folded, within), typed, false, lead, trail);
    }

    /**
     * {@code text} escaped, at the one end of the value the question says wherever it holds it: « commence par 50% ». Where it
     * is not that clear, with a wildcard {@code before} and {@code after}, and, when the text took a {@code %} of the pattern
     * ({@code took}), one more where it may be said: rather a row too many.
     */
    private static String searched(String text, List<Integer> held, String typed, boolean took, boolean before, boolean after) {
        int length = QuestionWords.fold(text).length();
        List<Matcher> starts = said(SAID_START, held, typed);
        List<Matcher> ends = said(SAID_END, held, typed);
        boolean closed = held.stream().allMatch(at -> CLOSED.matcher(typed.substring(at + length)).find());
        boolean alone = Stream.concat(starts.stream(), ends.stream()).allMatch(m -> m.group(1) == null);
        if (alone && starts.size() == held.size()) return escapeLike(text) + "%";
        if (alone && ends.size() == held.size() && closed) return "%" + escapeLike(text);
        return (before || took && !ends.isEmpty() ? "%" : "") + escapeLike(text) + (after || took && (!starts.isEmpty() || !ends.isEmpty() && !closed) ? "%" : "");
    }

    /** What {@code said} reads right before each place the question holds the text at, where it reads something. */
    private static List<Matcher> said(Pattern said, List<Integer> held, String typed) {
        return held.stream().map(at -> said.matcher(typed.substring(Math.max(0, at - BEFORE), at))).filter(Matcher::find).toList();
    }

    /** Where the question holds {@code text} whole: « 150_mm » does not hold {@code 50_mm}. */
    private static List<Integer> held(String folded, String text) {
        String sought = QuestionWords.fold(text);
        List<Integer> held = new ArrayList<>();
        for (int at = folded.indexOf(sought); at >= 0 && !sought.isEmpty(); at = folded.indexOf(sought, at + 1))
            if (!isWordAt(folded, at - 1) && !isWordAt(folded, at + sought.length())) held.add(at);
        return held;
    }
}
