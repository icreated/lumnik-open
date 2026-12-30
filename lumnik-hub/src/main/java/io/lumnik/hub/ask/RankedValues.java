package io.lumnik.hub.ask;

import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SqlLexer;
import io.lumnik.extraction.spi.ask.SqlLexer.Token;

import java.util.List;
import java.util.regex.Pattern;

import static io.lumnik.hub.ask.SqlFilters.isKeyword;
import static io.lumnik.hub.ask.SqlFilters.isPunct;

/**
 * « La commande la plus chère » is never the one without an amount (#2841). PostgreSQL ranks an empty value above every
 * other in {@code ORDER BY … DESC}, so the first row was the order whose amount is missing. Every {@code DESC} gets
 * {@code NULLS LAST}, and a {@code NULLS FIRST} the model wrote, ascending or not, becomes it: before any guard reads the
 * SQL, so the one shown is the one that ran. An ascending order alone already puts them last. A question that asks for the
 * empty values first (« d'abord celles sans montant ») keeps a {@code NULLS FIRST} its query writes.
 */
final class RankedValues {

    private static final String EMPTY = word("sans|vides?|manquant(?:e?s|e)?|absent(?:e?s|e)?|nul(?:le)?s?|non renseigne(?:e?s|e)?|"
        + "n'(?:a|ont) (?:pas|aucune?)|without|with no|empty|missing|blank|nulls?");
    private static final String FIRST = word("d'abord|en premier|en tete|au debut(?! d)|commencant par|starting with|at the top|"
        + "on top|first(?! (?:quarter|half|week|month|day|year|\\d))");
    /** The question asks for the empty values first. */
    private static final Pattern EMPTY_FIRST =
        Pattern.compile(FIRST + "[^.?!]{0,80}" + EMPTY + "|" + EMPTY + "[^.?!]{0,80}" + FIRST);

    private static String word(String any) {
        return "(?<![\\p{L}\\p{N}])(?:" + any + ")(?![\\p{L}\\p{N}])";
    }

    private RankedValues() {}

    static String emptyLast(String sql, String question) {
        if (sql == null) return null;
        boolean asked = Text.present(question) && EMPTY_FIRST.matcher(QuestionWords.fold(question)).find();
        List<Token> tokens = SqlLexer.tokenize(sql);
        StringBuilder out = new StringBuilder(sql);
        // right to left, so the offsets still to use stay valid
        for (int i = tokens.size() - 1; i > 0; i--) {
            if (isKeyword(tokens.get(i), "first") && isKeyword(tokens.get(i - 1), "nulls")) {
                if (!asked) out.replace(tokens.get(i).start(), tokens.get(i).end(), "LAST");
                continue;
            }
            if (!isKeyword(tokens.get(i), "desc")) continue;
            if (i + 1 < tokens.size() && isKeyword(tokens.get(i + 1), "nulls")) continue;
            // DESC is reserved: a name only after AS or a dot
            if (isKeyword(tokens.get(i - 1), "as") || isPunct(tokens.get(i - 1), ".")) continue;
            out.insert(tokens.get(i).end(), " NULLS LAST");
        }
        return out.toString();
    }
}
