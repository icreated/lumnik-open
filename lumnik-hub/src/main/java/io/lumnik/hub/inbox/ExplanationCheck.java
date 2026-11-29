package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.text.Text;
import io.lumnik.hub.ask.QuestionWords;
import io.lumnik.hub.ask.UnsupportedNumbers;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The check on a model's phrase about a decision (#2223, spec §6): a pure function of the phrase, the decision's stored
 * evidence and its stored message — the only corpus. The prompt asks the model to keep to it; this decides. The first
 * rule that fails names the reason, and a refused phrase is never shown.
 */
final class ExplanationCheck {

    /** Why a phrase is refused, as the door names it. */
    enum Reason {
        EMPTY, LENGTH, FIGURE, IDENTIFIER, CODE, CLASS, DISPUTE, EVIDENCE;

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** "A sentence or two", with room. */
    static final int MAX_LENGTH = 600;

    /**
     * Digit groups joined by - / : (a date, a time, a range, a ratio), compared as one unit. Spaces may surround a slash
     * only ({@code 34 / 817}): spaced, a colon or a dash is French typography between two figures ({@code en 2017 : 34
     * lots}, {@code 15 - 7}), each then read on its own.
     */
    private static final Pattern JOINED = Pattern.compile(
        "(?<![\\p{L}\\p{N}/:\\-])\\d+(?:(?:[-:]|\\s*/\\s*)\\d+)+(?![\\p{L}\\p{N}/:\\-])");
    private static final Pattern AROUND_SEPARATOR = Pattern.compile("\\s*([-/:])\\s*");
    /** A name written like an identifier: an underscore, or a dotted name. */
    private static final Pattern IDENTIFIER = Pattern.compile(
        "(?<![\\p{L}\\p{N}_.])(?:[\\p{L}\\p{N}]*_[\\p{L}\\p{N}_]*|[\\p{L}_][\\p{L}\\p{N}_]+(?:\\.[\\p{L}_][\\p{L}\\p{N}_]*)+)(?![\\p{L}\\p{N}_])");
    private static final Pattern BACKTICKED = Pattern.compile("`([^`]+)`");
    /** A word of a text: letters and digits, joined by - or _ ({@code A-1002}, {@code lots_nc}, {@code NTE-MS-01}). */
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+(?:[-_][\\p{L}\\p{N}]+)*");
    private static final Pattern NUMBER_AND_UNIT = Pattern.compile("(\\d+(?:[.,]\\d+)?)(\\p{L}+)");
    /** An ordinal's suffix ({@code 4e}, {@code 1er}, {@code 2nd}, {@code 3rd}): its number is a figure, not a code. */
    private static final Set<String> ORDINALS = Set.of("er", "re", "e", "eme", "ème", "nd", "nde", "st", "rd", "th");
    private static final Pattern LABELS = Pattern.compile("labels \\[([^\\]]*)\\]");
    private static final Pattern CLAUSE = Pattern.compile("[.;:,!?()\\n]");
    private static final Pattern FOLDED_WORD = Pattern.compile("[\\p{L}]+");
    /** French "n'" and English "n't", in a folded text (its apostrophes already straight). */
    private static final Pattern ELIDED_NEGATION = Pattern.compile("(?<![\\p{L}])n'|n't(?![\\p{L}])");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private static final List<String> DISPUTE_STEMS = List.of(
        "contest", "litig", "desaccord", "incertain", "doute", "conflit", "disput", "disagree", "uncertain", "doubt", "conflict");
    private static final Set<String> NEGATIONS = Set.of(
        "ne", "pas", "sans", "aucun", "aucune", "ni", "jamais", "nul", "nulle", "non", "rien",
        "no", "not", "without", "none", "never", "nor", "neither", "nothing");

    private ExplanationCheck() {}

    /**
     * A metric decision's evidence the check can read: an object with a {@code metric} section and a {@code disputed}
     * count that is a non-negative integer — without it, the check could not tell whether a dispute is left out.
     */
    static boolean explainable(String evidenceJson) {
        return disputed(DecisionReading.tree(evidenceJson)) != null;
    }

    /** The first rule {@code phrase} fails, against this evidence and message; empty when it says nothing more than they do. */
    static Optional<Reason> refusal(String phrase, String evidenceJson, String message) {
        if (Text.blank(phrase)) return Optional.of(Reason.EMPTY);
        if (phrase.length() > MAX_LENGTH) return Optional.of(Reason.LENGTH);
        JsonNode evidence = DecisionReading.tree(evidenceJson);
        BigDecimal disputed = disputed(evidence);
        if (disputed == null) return Optional.of(Reason.EVIDENCE);
        Corpus corpus = Corpus.of((ObjectNode) evidence, message == null ? "" : message);
        if (unbackedJoined(phrase, corpus) || !UnsupportedNumbers.in(unjoined(phrase), corpus.backed, corpus.quotable).isEmpty())
            return Optional.of(Reason.FIGURE);
        if (unknownIdentifier(phrase, corpus)) return Optional.of(Reason.IDENTIFIER);
        if (unknownCode(phrase, corpus)) return Optional.of(Reason.CODE);
        if (classNotHeld(phrase, corpus)) return Optional.of(Reason.CLASS);
        if (silentOnDispute(phrase, disputed)) return Optional.of(Reason.DISPUTE);
        return Optional.empty();
    }

    /** The disputed count of a metric decision's evidence; null for any other node, or a count that is not one. */
    private static BigDecimal disputed(JsonNode evidence) {
        if (evidence == null || !evidence.isObject() || !evidence.path("metric").isObject()) return null;
        JsonNode d = evidence.path("disputed");
        return d.isIntegralNumber() && d.bigIntegerValue().signum() >= 0 ? new BigDecimal(d.bigIntegerValue()) : null;
    }

    /** A joined token is backed only by the same token — groups, order and separators — in the message or the evidence. */
    private static boolean unbackedJoined(String phrase, Corpus corpus) {
        return joinedIn(phrase).stream().anyMatch(t -> !corpus.joined.contains(t));
    }

    /**
     * {@code text} with its joined tokens blanked: a joined token is judged whole, so Ask's number reading never sees its
     * groups as standalone figures ("34 / 817" is not 34 and 817) — on the phrase's side and on the corpus's alike.
     */
    private static String unjoined(String text) {
        return JOINED.matcher(text).replaceAll(" ");
    }

    /** The standalone figures of a text, as Ask reads an answer's: never a group of a joined token. */
    private static List<BigDecimal> figures(String text) {
        return UnsupportedNumbers.numbersIn(unjoined(text));
    }

    private static List<String> joinedIn(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = JOINED.matcher(text);
        while (m.find()) out.add(AROUND_SEPARATOR.matcher(m.group()).replaceAll("$1"));
        return out;
    }

    private static boolean unknownIdentifier(String phrase, Corpus corpus) {
        Matcher m = IDENTIFIER.matcher(phrase);
        while (m.find()) {
            if (!corpus.words.contains(m.group().toLowerCase(Locale.ROOT))) return true;
        }
        Matcher quoted = BACKTICKED.matcher(phrase);
        while (quoted.find()) {
            String folded = spaced(quoted.group(1));
            if (!corpus.words.contains(folded) && corpus.folded.stream().noneMatch(t -> t.contains(folded))) return true;
        }
        return false;
    }

    /**
     * A word mixing letters and digits the corpus does not hold; a number glued to a unit of the evidence, or to an
     * ordinal's suffix, is a figure.
     */
    private static boolean unknownCode(String phrase, Corpus corpus) {
        Matcher m = WORD.matcher(phrase);
        while (m.find()) {
            String word = m.group();
            if (!mixes(word) || corpus.words.contains(word.toLowerCase(Locale.ROOT))) continue;
            Matcher glued = NUMBER_AND_UNIT.matcher(word);
            if (glued.matches() && (corpus.units.contains(glued.group(2).toLowerCase(Locale.ROOT))
                    || ORDINALS.contains(glued.group(2).toLowerCase(Locale.ROOT)))
                && UnsupportedNumbers.in(glued.group(1), corpus.backed, corpus.quotable).isEmpty()) continue;
            return true;
        }
        return false;
    }

    private static boolean mixes(String word) {
        return word.codePoints().anyMatch(Character::isLetter) && word.codePoints().anyMatch(Character::isDigit);
    }

    /** A class label cited that is not the one the evidence holds for its column — though its definition lists it. */
    private static boolean classNotHeld(String phrase, Corpus corpus) {
        return corpus.otherLabels.stream().anyMatch(label -> label.matcher(phrase).find());
    }

    /**
     * With rows disputed, the phrase says so positively: no dispute term in a clause that also holds a negation, and the
     * count as a figure in a clause that holds a dispute term. "2 lignes sans litige" holds both the count and the term —
     * and says the opposite; "8 lignes sont contestées ; la marge est de 2 jours" holds the count — about the margin.
     */
    private static boolean silentOnDispute(String phrase, BigDecimal disputed) {
        if (disputed.signum() == 0) return false;
        boolean counted = false;
        for (String clause : CLAUSE.split(QuestionWords.fold(phrase))) {
            List<String> words = FOLDED_WORD.matcher(clause).results().map(r -> r.group()).toList();
            boolean term = words.stream().anyMatch(w -> DISPUTE_STEMS.stream().anyMatch(w::startsWith));
            if (!term) continue;
            boolean negated = ELIDED_NEGATION.matcher(clause).find() || words.stream().anyMatch(NEGATIONS::contains);
            if (negated) return true;
            if (figures(clause).stream().anyMatch(n -> n.compareTo(disputed) == 0)) counted = true;
        }
        return !counted;
    }

    private static String spaced(String s) {
        return SPACES.matcher(s.strip()).replaceAll(" ").toLowerCase(Locale.ROOT);
    }

    /**
     * What the phrase may draw on: the evidence and the message, nothing else. {@code metric.as_of} and
     * {@code metric.computed_at} are none of it — they are UTC, the sheet shows them in the reader's time. The reading's
     * end expressions ({@code couverture >= 15}) are texts of it: derived from the evidence's condition, they add no fact.
     * {@code otherLabels}: for each class column, its definition's labels but the one it holds, each as a whole token.
     * {@code quotable}: the texts as the quote rule reads them, their joined tokens blanked — folded, "34/817" would read
     * "34 817" and back a quote of two figures the corpus never states.
     */
    private record Corpus(List<BigDecimal> backed, List<String> quotable, Set<String> joined, Set<String> words,
                          List<String> folded, Set<String> units, List<Pattern> otherLabels) {

        /** {@code evidence} is the check's own tree of the evidence: its UTC instants are taken out of it. */
        static Corpus of(ObjectNode evidence, String message) {
            ObjectNode reading = DecisionReading.of(evidence);
            ((ObjectNode) evidence.get("metric")).remove(List.of("as_of", "computed_at"));
            List<BigDecimal> backed = new ArrayList<>(figures(message));
            List<String> texts = new ArrayList<>(List.of(message));
            Set<String> words = new HashSet<>();
            walk(evidence, backed, texts, words);
            if (reading != null) {
                for (JsonNode c : reading.path("conditions")) {
                    JsonNode operand = c.path("operand");
                    boolean column = operand.path("kind").asText().equals("column");
                    // every number operand, an ordering's as an = or a ~'s ("libelle~6204"): written as the condition wrote it
                    if (!column) backed.addAll(UnsupportedNumbers.numberIn(operand.path("value").asText()));
                    String end = column ? operand.path("column").asText() : operand.path("value").asText();
                    texts.add(c.path("column").asText() + " " + c.path("endOperator").asText() + " " + end);
                }
            }
            Set<String> joined = new HashSet<>();
            List<String> folded = new ArrayList<>();
            for (String t : texts) {
                joined.addAll(joinedIn(t));
                folded.add(spaced(t));
                WORD.matcher(t).results().forEach(r -> words.add(r.group().toLowerCase(Locale.ROOT)));
                IDENTIFIER.matcher(t).results().forEach(r -> words.add(r.group().toLowerCase(Locale.ROOT)));
            }
            Set<String> units = new HashSet<>();
            List<Pattern> otherLabels = new ArrayList<>();
            for (JsonNode v : evidence.path("values")) {
                if (v.path("unit").isTextual()) units.add(v.get("unit").asText().toLowerCase(Locale.ROOT));
                Matcher m = LABELS.matcher(v.path("definition").asText(""));
                if (!m.find()) continue;
                String held = v.path("value").isTextual() ? v.get("value").asText() : null;   // null: unclassified
                for (String label : m.group(1).split("\\s*,\\s*")) {
                    if (!label.equals(held)) otherLabels.add(Pattern.compile(
                        "(?<![\\p{L}\\p{N}_\\-])" + Pattern.quote(label) + "(?![\\p{L}\\p{N}_\\-])"));
                }
            }
            return new Corpus(backed, texts.stream().map(ExplanationCheck::unjoined).toList(), joined, words, folded, units,
                otherLabels);
        }

        /** Every key a word; every number a backed figure; every text a quotable one — backed too when, as Ask reads a cell, it is a number alone. */
        private static void walk(JsonNode node, List<BigDecimal> backed, List<String> texts, Set<String> words) {
            if (node.isObject()) {
                node.properties().forEach(e -> {
                    words.add(e.getKey().toLowerCase(Locale.ROOT));
                    walk(e.getValue(), backed, texts, words);
                });
            } else if (node.isArray()) {
                node.forEach(n -> walk(n, backed, texts, words));
            } else if (node.isNumber()) {
                backed.add(node.decimalValue());
            } else if (node.isTextual()) {
                String text = node.asText();
                texts.add(text);
                backed.addAll(UnsupportedNumbers.numberIn(text));
            }
        }
    }
}
