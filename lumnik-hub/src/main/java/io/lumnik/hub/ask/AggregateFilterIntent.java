package io.lumnik.hub.ask;

import io.lumnik.common.text.Text;
import java.util.regex.Pattern;

/**
 * Does the question filter on a total (#2116)? Only then does the SQL prompt carry the {@code HAVING} rule: the 7B
 * follows a rule it was not asked to apply (#1060), so every other question keeps the prompt it always had.
 *
 * <p>The signal is explicit wording, French or English, accents and case ignored:
 * <ul>
 *   <li>a negated balance — "ne sont pas équilibrées", "déséquilibrées", "do not balance", "unbalanced";</li>
 *   <li>or a total, a sum, beside a comparison — "un total des débits différent du total des crédits",
 *       "a total amount greater than 1000".</li>
 * </ul>
 * A comparison alone ("un débit différent du crédit") filters rows, and a total alone is not filtered: neither is it.
 *
 * <p>{@link #comparesRows} is that comparison alone, read wider (#2186): {@link TotalForRowsGuard} refuses a metric's
 * sum read for it. {@link #in} chooses a prompt rule, so widening {@code COMPARISON} or {@code AGGREGATE} moves both and
 * runs {@code ./scripts/real-model-its.sh}; the patterns {@code comparesRows} adds move the guard only.
 */
final class AggregateFilterIntent {

    private static final Pattern UNBALANCED = Pattern.compile(
        "\\b(?:desequilibree?s?|(?:pas|non)\\s+equilibree?s?|unbalanced|out\\s+of\\s+balance"
        + "|not\\s+balanced|(?:do|does|did)(?:n't|\\s+not)\\s+balance)\\b");

    private static final Pattern AGGREGATE = Pattern.compile("\\b(?:totale?s?|totaux|sommes?|sums?)\\b");

    /** "différent", never "différence": a difference asked for is not a filter. */
    private static final Pattern COMPARISON = Pattern.compile(
        "\\b(?:differ(?:s|e|es|ente?s?)?|superieure?s?|inferieure?s?|depass\\w*|exceed\\w*"
        + "|greater|less\\s+than|more\\s+than|plus\\s+(?:de|que)|moins\\s+(?:de|que)|non\\s+nulle?s?"
        + "|non-?zero|(?:pas|not)\\s+(?:egale?s?|equal))\\b");

    private AggregateFilterIntent() {}

    static boolean in(String question) {
        if (Text.blank(question)) return false;
        String folded = QuestionWords.fold(question);
        return UNBALANCED.matcher(folded).find()
            || AGGREGATE.matcher(folded).find() && COMPARISON.matcher(folded).find();
    }

    /**
     * Does the question compare rows (#2186)? A comparison with no total, no sum and no balance beside it: "les
     * commandes de plus de 1500 EUR" compares each order, never a total of them. Not {@code !in()}: a question with no
     * comparison at all compares no rows either.
     */
    static boolean comparesRows(String question) {
        if (Text.blank(question)) return false;
        String folded = QuestionWords.fold(question);
        return (COMPARISON.matcher(folded).find() || ROW_COMPARISON.matcher(folded).find())
            && !AGGREGATE.matcher(folded).find() && !TOTAL.matcher(folded).find() && !UNBALANCED.matcher(folded).find();
    }

    /**
     * #2186: the comparisons {@link #in} never needed to read, kept apart so that the HAVING rule's prompt does not
     * move: "au moins", "au-dessus", "above", "at least", "over", "under", a symbol before a figure.
     */
    private static final Pattern ROW_COMPARISON = Pattern.compile(
        "\\b(?:au\\s+moins|au\\s+plus|au-?\\s?dessus|au-?\\s?dessous|en\\s+dessous|above|below|at\\s+least|at\\s+most"
        + "|over|under)\\b|[<>]=?\\s*\\d");

    /** #2186: the other words of a total: what is cumulated, "en tout", "combined", "overall". */
    private static final Pattern TOTAL = Pattern.compile(
        "\\b(?:cumule\\w*|en\\s+tout|combined|overall|altogether|in\\s+all)\\b");
}
