package io.lumnik.hub.ask;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** How the ask pipeline reads the words of a question: accents and case folded, typographic apostrophes straightened. */
public final class QuestionWords {

    private static final Pattern MARKS = Pattern.compile("\\p{M}+");

    private QuestionWords() {}

    /** Accents and case folded, apostrophes straightened: how the Ask, and a decision's explanation (#2223), read words. */
    public static String fold(String question) {
        return MARKS.matcher(Normalizer.normalize(question, Normalizer.Form.NFD)).replaceAll("")
            .toLowerCase(Locale.ROOT).replace('’', '\'');
    }

    /**
     * The question as typed, to cut the words of a match found in {@code folded} from it: folding keeps the length, but
     * for a rare character whose folded text is the only one the positions fit.
     */
    static String typed(String question, String folded) {
        return folded.length() == question.length() ? question : folded;
    }

    /** {@code phrase} occurs in {@code folded} starting a word (never in the middle of one). */
    static boolean startsAWord(String folded, String phrase) {
        for (int at = folded.indexOf(phrase); at >= 0; at = folded.indexOf(phrase, at + 1)) {
            if (at == 0 || !Character.isLetterOrDigit(folded.charAt(at - 1))) return true;
        }
        return false;
    }
}
