package io.lumnik.hub.ask;

import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SchemaCard;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which class distributions of the card does the question ask for (#2161), and how? Only those make the SQL prompt
 * carry a distribution rule. The prompt's global {@code "how many" -> COUNT(*)} is right for every other question, and
 * the 7B follows a rule it was not asked to apply (#1060): the mere presence of a distribution on the card never
 * changes it.
 *
 * <p>A distribution is asked for when the question names a class: a class word ("classe", "class"), or one of its
 * labels, or its labels written together ("ABC"), as a token of the question as written. The token keeps its case, no
 * letter, digit, {@code _} or apostrophe touches it, and it never opens the question or a sentence: "A combien
 * s'élève…" opens on an unaccented à, "C'est combien ?" on an elided ce, "Combien de commandes ? A Paris." on a
 * preposition, and "a draft" is a word. Nor does it stand before a capitalised word: "livrées A Paris" is an
 * unaccented à before a name. A question written in capitals has no case to tell a label from a word, so it reads no
 * label, only a class word. A distribution's labels are its label column's {@code allowedValues}.
 *
 * <p>Then the degree. With a quantity word, French or English, accents and case ignored ("combien", "how many",
 * "part", "share", "répartition", "breakdown"…), the question asks for the {@link Degree#DISTRIBUTION}: how many are
 * in a class, what share it carries. Without one, it asks which groups a class holds: a {@link Degree#CLASS_FILTER}.
 */
final class DistributionIntent {

    /** A distribution the question asks for, the card table that carries it, and how it asks. */
    record Asked(SchemaCard.Table table, SchemaCard.Distribution distribution, Degree degree) {}

    /** The class sizes and shares, or the groups of a class. One question has one degree. */
    enum Degree { DISTRIBUTION, CLASS_FILTER }

    /** "part" and never "parts": in an ERP, "parts" are products, and English says "shares". */
    private static final Pattern QUANTITY = Pattern.compile(
        "\\b(?:combien|how\\s+many|nombre|number|count|part|shares?|proportions?|pourcentages?|percentages?"
        + "|repartitions?|distributions?|ventilations?|breakdowns?)\\b");

    private static final Pattern CLASS_WORD = Pattern.compile("\\bclass(?:es?)?\\b");

    /** What a label must not touch to be a token: a letter, a digit, an underscore, an apostrophe. */
    private static final String JOINED = "[\\p{L}\\p{N}_'’]";

    /** What a label must not stand before: a capitalised word, as an unaccented à before a name ("A Paris"). */
    private static final String BEFORE_A_NAME = "\\s+\\p{Lu}\\p{Ll}";

    /** What ends a sentence: a capital after it, and a space, opens the next one. */
    private static final String SENTENCE_END = ".?!…";

    /** A quartile's conventional label, and what makes it a calendar quarter after it: a space, then a year. */
    private static final Pattern QUARTILE_LABEL = Pattern.compile("Q[1-4]");
    private static final Pattern YEAR_AFTER = Pattern.compile("[\\s\\u00a0\\u202f]+\\d{4}(?!\\d)");

    private DistributionIntent() {}

    /** In card order; empty for a null or blank question, or one that names no class of the card. */
    static List<Asked> in(String question, SchemaCard card) {
        if (Text.blank(question) || card.tables().stream().allMatch(t -> t.distributions().isEmpty())) return List.of();
        String folded = QuestionWords.fold(question);
        Degree degree = QUANTITY.matcher(folded).find() ? Degree.DISTRIBUTION : Degree.CLASS_FILTER;
        boolean classWord = CLASS_WORD.matcher(folded).find();
        // all in capitals, no case tells a label from a word: only a class word asks
        boolean cased = question.chars().anyMatch(Character::isLowerCase);
        List<Asked> asked = new ArrayList<>();
        for (SchemaCard.Table t : card.tables())
            for (SchemaCard.Distribution d : t.distributions())
                if (classWord || cased && namesALabel(question, labels(t, d))) asked.add(new Asked(t, d, degree));
        return asked;
    }

    private static List<String> labels(SchemaCard.Table t, SchemaCard.Distribution d) {
        return t.columns().stream().filter(c -> c.name().equals(d.label())).findFirst()
            .map(SchemaCard.Column::allowedValues).orElse(List.of());
    }

    private static boolean namesALabel(String question, List<String> labels) {
        if (labels.isEmpty()) return false;
        List<String> tokens = new ArrayList<>(labels);
        tokens.add(String.join("", labels));
        for (String label : tokens) {
            if (Text.blank(label)) continue;
            Matcher m = Pattern.compile("(?<!" + JOINED + ")" + Pattern.quote(label) + "(?!" + JOINED + "|"
                + BEFORE_A_NAME + ")").matcher(question);
            while (m.find()) if (!opensASentence(question, m.start()) && !aCalendarQuarter(question, label, m.end()))
                return true;
        }
        return false;
    }

    /**
     * #2193: Q1…Q4 before a four-digit year is a calendar quarter, never a quartile: "au Q3 2026". Read on the words
     * alone, a year the calendar lacks included, so "Q3 0000" abstains rather than turning into a class question.
     */
    private static boolean aCalendarQuarter(String question, String label, int end) {
        return QUARTILE_LABEL.matcher(label).matches() && YEAR_AFTER.matcher(question).region(end, question.length())
            .lookingAt();
    }

    /** The question's first word (its first letter or digit), or a word after a sentence's end and a space. */
    private static boolean opensASentence(String question, int at) {
        int before = at - 1;
        while (before >= 0 && Character.isWhitespace(question.charAt(before))) before--;
        return at == firstWord(question)
            || before >= 0 && before < at - 1 && SENTENCE_END.indexOf(question.charAt(before)) >= 0;
    }

    private static int firstWord(String question) {
        for (int i = 0; i < question.length(); i++) if (Character.isLetterOrDigit(question.charAt(i))) return i;
        return -1;
    }
}
