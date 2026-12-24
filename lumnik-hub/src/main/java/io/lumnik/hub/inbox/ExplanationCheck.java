package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.text.Text;
import io.lumnik.hub.ask.QuestionWords;
import io.lumnik.hub.ask.UnsupportedNumbers;
import io.lumnik.hub.metric.PeriodWindow;
import io.lumnik.hub.process.MetricDecisionEvidence;
import io.lumnik.hub.view.ViewFilter;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.MatchResult;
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
        EMPTY, LENGTH, FIGURE, CONDITION, IDENTIFIER, CODE, CLASS, DISPUTE, EVIDENCE;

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
    /**
     * A number glued or hyphenated to a word ({@code 20-day}, {@code -450EUR}, {@code 1,020.0-day}, {@code 4e}): its
     * sign, grouping and decimals whole, after nothing a number of the figure rule may follow — a letter, a digit, a
     * hyphen of a word ({@code A-20-day}), a separator ({@code .5-day}): those stay glued, a code.
     */
    private static final Pattern GLUED = Pattern.compile(
        "(?<![\\p{L}\\p{N}_\\-/:.,])(-?\\d+(?:[.,]\\d+)*)-?(\\p{L}+)(?![\\p{L}\\p{N}_\\-])");
    /** An ordinal's suffix ({@code 4e}, {@code 1er}, {@code 2nd}, {@code 3rd}): its number is a figure, not a code. */
    private static final Set<String> ORDINALS = Set.of("er", "re", "e", "eme", "ème", "nd", "nde", "st", "rd", "th");
    private static final Pattern LABELS = Pattern.compile("labels \\[([^\\]]*)\\]");
    /** What ends a clause: a point or a comma between two digits is a decimal ({@code 22,1 %}), never an end. */
    private static final Pattern CLAUSE = Pattern.compile("[;:!?()\\n]|(?<!\\d)[.,]|[.,](?!\\d)");
    private static final String SPACE = "[\\s\\u00A0\\u202F]";
    /**
     * A folded text ending with a word that governs the number after it (#2320): the word, then « de », « d' », « by »
     * or « of », or nothing — « que » first for the restrictive « ne … que ».
     */
    private static final Pattern GOVERNS = Pattern.compile(
        "(?<![\\p{L}'])(\\p{L}+)" + SPACE + "+(que" + SPACE + "+)?(?:(?:de|by|of)" + SPACE + "+|d')?$");
    /** A folded text, after a number, saying it is a decline's: « 27 % de moins », « 27% lower ». */
    private static final Pattern DECLINE_AFTER = Pattern.compile(
        "^" + SPACE + "*%?" + SPACE + "*(?:de moins|en moins|lower|less)(?![\\p{L}])");
    /** A word of a folded text, an elision's apostrophe kept ({@code n'}, {@code didn'}). */
    private static final Pattern ELIDED_WORD = Pattern.compile("\\p{L}+'?");
    private static final Pattern FOLDED_WORD = Pattern.compile("[\\p{L}]+");
    /** French "n'" and English "n't", in a folded text (its apostrophes already straight). */
    private static final Pattern ELIDED_NEGATION = Pattern.compile("(?<![\\p{L}])n'|n't(?![\\p{L}])");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    /** A periodic value's coverage (#2304): its window's key, and how its definition says it, last. */
    private static final String COVERAGE = "coverage_as_of";
    private static final String COVERAGE_SAID = ", " + PeriodWindow.COVERAGE;

    private static final List<String> DISPUTE_STEMS = List.of(
        "contest", "litig", "desaccord", "incertain", "doute", "conflit", "disput", "disagree", "uncertain", "doubt", "conflict");
    /** A decline (#2320), in a folded word: a stem it starts with, or the word itself. */
    private static final List<String> DECLINE_STEMS = List.of(
        "baiss", "recul", "chut", "diminu", "regress", "repli", "pert", "perd", "decreas", "declin", "drop", "slip");
    private static final Set<String> DECLINE_WORDS = Set.of(
        "fell", "fall", "falls", "fallen", "falling", "down", "shrank", "shrunk", "shrink", "shrinks",
        "lost", "loss", "lose", "loses", "lower");
    /** How many words before a decline word a negation binds to it: « n'est pas en baisse », "is not down". */
    private static final int NEGATION_REACH = 3;
    private static final Set<String> NEGATIONS = Set.of(
        "ne", "pas", "sans", "aucun", "aucune", "ni", "jamais", "nul", "nulle", "non", "rien",
        "no", "not", "without", "none", "never", "nor", "neither", "nothing");

    private ExplanationCheck() {}

    /**
     * A metric decision's evidence the check can read: an object with a {@code metric} section and a {@code disputed}
     * count that is a non-negative integer — without it, the check could not tell whether a dispute is left out — and a
     * {@code condition} array the hub reads whole (#2326: a condition naming a column the evidence holds no value of,
     * or one that does not parse, has no reading; its threshold would reach the model unchecked). A band descent
     * (#2301, #2327) has no condition: its band's lines stand for one, so it is explained when each of them has a
     * reading over a value the evidence holds. The same {@link #corpus} the explain door builds, so the flag and the
     * door never disagree; its language is the door's alone, which no verdict depends on.
     */
    static boolean explainable(String evidenceJson, String bandJson) {
        return explainable(DecisionReading.tree(evidenceJson), bandJson);
    }

    /** {@link #explainable(String, String)} over an evidence already read with {@link DecisionReading#tree}, left as it is. */
    static boolean explainable(JsonNode evidence, String bandJson) {
        return corpus(evidence, BandDescent.of(bandJson, null)) != null;
    }

    /**
     * What a phrase about this decision may draw on, read once from its {@code evidence} tree, which it leaves as it is:
     * the evidence alone, {@link Corpus#with} adding the message given to the model. Null when the evidence is not one
     * the check can read ({@link #explainable}).
     */
    static Corpus corpus(JsonNode evidence, BandDescent descent) {
        BigDecimal disputed = disputed(evidence);
        if (disputed == null) return null;
        ObjectNode tree = (ObjectNode) evidence.deepCopy();
        if (descent != null) {
            // a descent has no condition: its lines stand for it, and DecisionReading.of reads the key "condition"
            tree.set("condition", descent.conditions());
            tree.set("descent", descent.forModel());       // the fact the model is given is part of the corpus
        }
        ObjectNode reading = DecisionReading.of(tree);
        return reading == null ? null : Corpus.of(tree, reading, disputed);
    }

    /** The first rule {@code phrase} fails against {@code corpus}, null when the evidence is not explainable. */
    static Optional<Reason> refusal(String phrase, Corpus corpus) {
        if (Text.blank(phrase)) return Optional.of(Reason.EMPTY);
        if (phrase.length() > MAX_LENGTH) return Optional.of(Reason.LENGTH);
        if (corpus == null) return Optional.of(Reason.EVIDENCE);
        Phrase read = Phrase.of(phrase, corpus);
        if (unbackedJoined(read.figured(), corpus) || UnsupportedNumbers.unbackedAt(read.loose(), corpus.backed,
            corpus.quotable).stream().anyMatch(n -> !declineMagnitude(read.loose(), n, corpus.backed)))
            return Optional.of(Reason.FIGURE);
        if (statesAThreshold(read, corpus.otherwise, corpus.otherQuotable)) return Optional.of(Reason.CONDITION);
        if (unknownIdentifier(phrase, corpus)) return Optional.of(Reason.IDENTIFIER);
        if (unknownCode(read.figured(), corpus)) return Optional.of(Reason.CODE);
        if (classNotHeld(phrase, corpus)) return Optional.of(Reason.CLASS);
        if (silentOnDispute(phrase, corpus.disputed)) return Optional.of(Reason.DISPUTE);
        return Optional.empty();
    }

    /**
     * A phrase as the figure and code rules read it, against its corpus: {@code figured}, a number parted from its unit
     * ({@link #parted}); {@code loose}, that with its joined tokens blanked ({@link #unjoined}).
     */
    private record Phrase(Corpus corpus, String figured, String loose) {
        static Phrase of(String text, Corpus corpus) {
            String figured = parted(text, corpus);
            return new Phrase(corpus, figured, unjoined(figured));
        }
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

    /**
     * An unbacked number that is a decline's magnitude (#2320): a decline word governs it in its clause — « baisse de 27
     * % », "down 27%", « 27 % de moins » — no negation binds to that word, and its negative, the number whole, is
     * backed. A level is no magnitude (« baisse jusqu'à 10 % », "fell to 27%"), nor another number of the clause.
     */
    private static boolean declineMagnitude(String text, MatchResult number, List<BigDecimal> backed) {
        if (number.group().startsWith("-") || !UnsupportedNumbers.backedWhole("-" + number.group(), backed))
            return false;
        int start = 0, end = text.length();
        Matcher cut = CLAUSE.matcher(text);
        while (cut.find()) {
            if (cut.end() <= number.start()) start = cut.end();
            else if (cut.start() >= number.end()) { end = cut.start(); break; }
        }
        String before = QuestionWords.fold(text.substring(start, number.start()));
        Matcher governs = GOVERNS.matcher(before);
        if (governs.find() && isWord(governs.group(1), DECLINE_STEMS, DECLINE_WORDS))
            return !negates(before.substring(0, governs.start()), governs.group(2) != null);
        return DECLINE_AFTER.matcher(QuestionWords.fold(text.substring(number.end(), end))).find()
            && !negates(before, false);
    }

    /**
     * A threshold stated (#2326, #2321): the hub states the condition and what ends it, the model never does. A number
     * equal to a condition's numeric operand, as written or as a decline's size, and to nothing else {@code otherwise}
     * backs — a value, the disputed count, a window's days, a figure of the message given — each compared exactly, at
     * the token's own precision: 14.6 never makes « 15 » a value, 2.5 never makes « 3 » a threshold. Or the day of a
     * date operand no value falls on. A text operand is none: an {@code =}'s is the value, a {@code ~}'s is in it.
     */
    private static boolean statesAThreshold(Phrase read, List<BigDecimal> otherwise, List<String> otherQuotable) {
        Held held = read.corpus().held;
        if (joinedIn(read.figured()).stream().anyMatch(held.thresholdDays::contains)) return true;
        if (held.thresholds.isEmpty()) return false;
        for (MatchResult n : UnsupportedNumbers.unbackedAt(read.loose(), List.of(), otherQuotable)) {
            if (exactly(n.group(), otherwise)) continue;
            if (exactly(n.group(), held.thresholds)) return true;
            String negative = "-" + n.group();
            if (!n.group().startsWith("-") && exactly(negative, held.thresholds) && !exactly(negative, otherwise)
                && declineMagnitude(read.loose(), n, held.thresholds)) return true;
        }
        return false;
    }

    /** A token one of whose readings ({@code 1,250}: 1.25 or 1250) is one of {@code figures}, exactly: no rounding. */
    private static boolean exactly(String token, List<BigDecimal> figures) {
        return UnsupportedNumbers.numbersIn(token).stream()
            .anyMatch(r -> figures.stream().anyMatch(f -> f.compareTo(r) == 0));
    }

    /**
     * A negation among the last words of {@code folded}, which a decline word or its number follows. Under « que »
     * (« ne baisse que de 27 % »), « ne » and « n' » restrict: they do not negate.
     */
    private static boolean negates(String folded, boolean restrictive) {
        List<String> words = ELIDED_WORD.matcher(folded).results().map(MatchResult::group).toList();
        return words.subList(Math.max(0, words.size() - NEGATION_REACH), words.size()).stream().anyMatch(w ->
            w.endsWith("n'") ? !restrictive : NEGATIONS.contains(w) && !(restrictive && w.equals("ne")));
    }

    private static List<String> foldedWords(String folded) {
        return FOLDED_WORD.matcher(folded).results().map(MatchResult::group).toList();
    }

    /** A folded word that is one of {@code words}, or starts with one of {@code stems}. */
    private static boolean isWord(String word, List<String> stems, Set<String> words) {
        return words.contains(word) || stems.stream().anyMatch(word::startsWith);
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
     * The phrase as the figure and code rules read it: a minus sign (U+2212) as the figure rule's "-", and a number
     * glued or hyphenated to a unit of the evidence or to an ordinal's suffix parted from it ({@code 20-day} is
     * {@code 20 day}), so that the figure rule, which never reads a number glued to a letter, reads it whole: its sign,
     * its grouping and its decimals as any figure's. Glued to any other word, a number stays a code; and a token the
     * corpus holds as a word stays that word ({@code 20kg}, a key's value quoted verbatim), whatever its suffix.
     */
    private static String parted(String phrase, Corpus corpus) {
        return GLUED.matcher(phrase.replace('\u2212', '-')).replaceAll(m -> {
            String suffix = m.group(2).toLowerCase(Locale.ROOT);
            boolean figure = !corpus.words.contains(m.group().toLowerCase(Locale.ROOT))
                && (corpus.held.units.contains(suffix) || ORDINALS.contains(suffix));
            return Matcher.quoteReplacement(figure ? m.group(1) + " " + m.group(2) : m.group());
        });
    }

    /** A word mixing letters and digits the corpus does not hold: a number parted from its unit is none. */
    private static boolean unknownCode(String phrase, Corpus corpus) {
        Matcher m = WORD.matcher(phrase);
        while (m.find()) {
            String word = m.group();
            if (mixes(word) && !corpus.words.contains(word.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static boolean mixes(String word) {
        return word.codePoints().anyMatch(Character::isLetter) && word.codePoints().anyMatch(Character::isDigit);
    }

    /** A class label cited that is not the one the evidence holds for its column — though its definition lists it. */
    private static boolean classNotHeld(String phrase, Corpus corpus) {
        return corpus.held.otherLabels.stream().anyMatch(label -> label.matcher(phrase).find());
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
            List<String> words = foldedWords(clause);
            if (words.stream().noneMatch(w -> isWord(w, DISPUTE_STEMS, Set.of()))) continue;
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
     * What the phrase may draw on: the evidence and the message given to the model, nothing else. {@code backed} and
     * {@code quotable} hold every figure and text of both, as the figure rule reads them; {@code otherwise} and
     * {@code otherQuotable} the same but the condition's thresholds (#2326), as the threshold rule reads them. The
     * quotable texts are read with their joined tokens blanked — folded, "34/817" would read "34 817" and back a quote
     * of two figures the corpus never states.
     */
    record Corpus(BigDecimal disputed, Held held, List<BigDecimal> backed, List<String> quotable,
                  List<BigDecimal> otherwise, List<String> otherQuotable, Set<String> joined, Set<String> words,
                  List<String> folded) {

        /** {@code evidence} is the check's own tree of the evidence, with its {@code reading}: it is changed here. */
        static Corpus of(ObjectNode evidence, ObjectNode reading, BigDecimal disputed) {
            return of(disputed, Held.of(evidence, reading), "");
        }

        /** The same evidence with {@code message} the model is given ({@code null}: none), nothing else read again. */
        Corpus with(String message) {
            return of(disputed, held, message == null ? "" : message);
        }

        private static Corpus of(BigDecimal disputed, Held held, String said) {
            List<BigDecimal> otherwise = new ArrayList<>(held.figures);
            otherwise.addAll(figures(said));
            List<BigDecimal> backed = new ArrayList<>(otherwise);
            backed.addAll(held.limits);
            List<String> others = new ArrayList<>(held.texts);
            others.add(said);
            List<String> texts = new ArrayList<>(others);
            texts.addAll(held.limitTexts);
            Set<String> joined = new HashSet<>();
            Set<String> words = new HashSet<>(held.keys);
            List<String> folded = new ArrayList<>();
            for (String t : texts) {
                joined.addAll(joinedIn(t));
                folded.add(spaced(t));
                WORD.matcher(t).results().forEach(r -> words.add(r.group().toLowerCase(Locale.ROOT)));
                IDENTIFIER.matcher(t).results().forEach(r -> words.add(r.group().toLowerCase(Locale.ROOT)));
            }
            return new Corpus(disputed, held, backed, texts.stream().map(ExplanationCheck::unjoined).toList(),
                otherwise, others.stream().map(ExplanationCheck::unjoined).toList(), joined, words, folded);
        }

        /**
         * Whether {@code text} states a threshold, read as a phrase is but against the evidence alone: a message that
         * does is not given to the model, which copies it (#2326).
         */
        boolean statesAThreshold(String text) {
            return Text.present(text) && ExplanationCheck.statesAThreshold(Phrase.of(text, this), held.figures,
                held.texts.stream().map(ExplanationCheck::unjoined).toList());
        }

        /**
         * Whether {@code text} states a number or a joined token the evidence does not cite — a value, the disputed
         * count, a window's days, as the figure rule backs them, and the text itself backing nothing (#2327). Read on
         * the corpus without a message. A descent's message states the entered band's threshold, which the payload
         * does not carry: it is given to the model only when this is false.
         */
        boolean statesAFigureNotCited(String text) {
            if (Text.blank(text)) return false;
            Phrase read = Phrase.of(text, this);
            return unbackedJoined(read.figured(), this) || !UnsupportedNumbers.unbackedAt(read.loose(), held.figures,
                held.texts.stream().map(ExplanationCheck::unjoined).toList()).isEmpty();
        }
    }

    /**
     * The evidence's part of a corpus, read once. {@code figures} and {@code texts}: every number and text of it but its
     * thresholds — the {@code condition} it recorded and its margin's {@code threshold} — which are {@code limits} and
     * {@code limitTexts}, with the reading's end expressions ({@code couverture >= 15}): derived from the condition, they
     * add no fact. {@code metric.as_of}, {@code metric.computed_at}, {@code metric.coverage_as_of} (#2330) and a
     * periodic value's coverage (#2304) are none of it — they are UTC, the sheet shows them in the reader's time; a
     * window's days and bounds, which the reader sees as written, stay. Nor the ids of the source holding the date
     * ({@code metric.as_of_held_by}, #2400), which no reader sees. Nor are a definition's {@code parts} (#2362),
     * its own words again. {@code thresholds}: each numeric operand of an
     * ordering condition; {@code thresholdDays}: the day of each date operand no value falls on (#2326).
     * {@code otherLabels}: for each class column, its definition's labels but the one it holds, each as a whole token.
     * {@code keys}: every key, a word.
     */
    private record Held(List<BigDecimal> figures, List<String> texts, List<BigDecimal> limits, List<String> limitTexts,
                        List<BigDecimal> thresholds, Set<String> thresholdDays, Set<String> units,
                        List<Pattern> otherLabels, Set<String> keys) {

        static Held of(ObjectNode evidence, ObjectNode reading) {
            ((ObjectNode) evidence.get("metric")).remove(List.of("as_of", "computed_at", COVERAGE,
                MetricDecisionEvidence.HELD_BY));
            Set<String> units = new HashSet<>();
            List<Pattern> otherLabels = new ArrayList<>();
            Set<String> valueDays = new HashSet<>();
            for (JsonNode v : DecisionReading.citedValues(evidence)) {
                DecisionReading.withoutParts(v);   // a periodic formula's last part holds the coverage cut below
                withoutCoverage(v);
                if (v.path("unit").isTextual()) units.add(v.get("unit").asText().toLowerCase(Locale.ROOT));
                JsonNode value = v.path("value");
                // a value on a day, a date-time's too: what the phrase may write of it
                if (value.isTextual() && ViewFilter.isTemporal(value.asText()))
                    valueDays.add(value.asText().strip().substring(0, ViewFilter.DAY_LENGTH));
                Matcher m = LABELS.matcher(v.path("definition").asText(""));
                if (!m.find()) continue;
                String held = value.isTextual() ? value.asText() : null;   // null: unclassified
                for (String label : m.group(1).split("\\s*,\\s*")) {
                    if (!label.equals(held)) otherLabels.add(Pattern.compile(
                        "(?<![\\p{L}\\p{N}_\\-])" + Pattern.quote(label) + "(?![\\p{L}\\p{N}_\\-])"));
                }
            }
            // the one unit the hub coins (a periods entry's days, #2304), singular as "the 20-day threshold" writes it
            if (units.contains("days")) units.add("day");
            Set<String> keys = new HashSet<>();
            List<BigDecimal> limits = new ArrayList<>();
            List<String> limitTexts = new ArrayList<>();
            walk(evidence.remove("condition"), limits, limitTexts, keys);
            if (evidence.path("margin") instanceof ObjectNode margin && margin.has("threshold")) {
                keys.add("threshold");
                walk(margin.remove("threshold"), limits, limitTexts, keys);
            }
            keys.add("condition");
            List<BigDecimal> figures = new ArrayList<>();
            List<String> texts = new ArrayList<>();
            walk(evidence, figures, texts, keys);
            List<BigDecimal> thresholds = new ArrayList<>();
            Set<String> thresholdDays = new HashSet<>();
            for (JsonNode c : reading.path("conditions")) {
                JsonNode operand = c.path("operand");
                String kind = operand.path("kind").asText();
                boolean column = kind.equals("column");
                String value = operand.path("value").asText();
                // every number operand, an ordering's as an = or a ~'s ("libelle~6204"): written as the condition wrote it
                if (!column) limits.addAll(UnsupportedNumbers.numberIn(value));
                limitTexts.add(c.path("column").asText() + " " + c.path("endOperator").asText() + " "
                    + (column ? operand.path("column").asText() : value));
                // the operand ViewFilter read as a number (1e3 too) or a date; its day, as the phrase writes it
                if (kind.equals("numeric")) thresholds.add(new BigDecimal(value.strip()));
                if (kind.equals("temporal")) {
                    String day = value.strip().substring(0, ViewFilter.DAY_LENGTH);
                    if (!valueDays.contains(day)) thresholdDays.add(day);
                }
            }
            return new Held(figures, texts, limits, limitTexts, thresholds, thresholdDays, units, otherLabels, keys);
        }

        /**
         * A periodic value without its coverage instant: its window's {@code coverage_as_of}, and the
         * {@code , coverage <instant>} its definition ends with (the evidence writes it last).
         */
        private static void withoutCoverage(JsonNode value) {
            if (!(value.path(DecisionReading.WINDOW) instanceof ObjectNode window)) return;
            JsonNode coverage = window.remove(COVERAGE);
            if (coverage == null || !value.path("definition").isTextual()) return;
            String definition = value.get("definition").asText();
            String said = COVERAGE_SAID + coverage.asText();
            if (definition.endsWith(said))
                ((ObjectNode) value).put("definition", definition.substring(0, definition.length() - said.length()));
        }

        /** Every key a word; every number a backed figure; every text a quotable one — backed too when, as Ask reads a cell, it is a number alone. */
        private static void walk(JsonNode node, List<BigDecimal> backed, List<String> texts, Set<String> words) {
            if (node == null) return;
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
