package io.lumnik.hub.ask;

import io.lumnik.common.text.Text;
import java.util.regex.Pattern;

/**
 * Does the question ask for a reference to a row that does not exist (#2124)? Only then does the SQL prompt carry the
 * anti-join rule: the 7B follows a rule it was not asked to apply (#1060), so every other question keeps its prompt.
 *
 * <p>The signal is explicit wording, French or English, accents and case ignored: "n'existe pas", "inexistant",
 * "introuvable", "absent de la liste", "pas dans la liste", an "identifiant inconnu", "does not exist",
 * an "unknown" id or reference, "orphan". "Which X has no Y" is not one: the hub already writes it.
 */
final class OrphanReferenceIntent {

    /** "inconnu", "unknown" alone describe any value ("statut inconnu", "code postal inconnu"): only an id is one. */
    private static final Pattern ORPHAN = Pattern.compile(
        "\\b(?:n'\\s*existe(?:nt)?\\s+(?:pas|plus)|inexistante?s?\\b|introuvables?\\b|absente?s?\\s+de\\s+la\\s+liste"
        + "|(?:pas|plus)\\s+dans\\s+la\\s+liste|(?:identifiant|reference)\\b[^?.]{0,30}\\binconnue?s?\\b"
        + "|(?:do|does|did)(?:n't|\\s+not)\\s+exist|non-?existent|unknown\\s+(?:\\w+\\s+)?(?:id|reference)\\b"
        + "|referenc\\w*\\s+(?:an?\\s+)?unknown|orphan(?:ed|s)?\\b|orpheline?s?\\b)");

    private OrphanReferenceIntent() {}

    static boolean in(String question) {
        return !Text.blank(question) && ORPHAN.matcher(QuestionWords.fold(question)).find();
    }
}
