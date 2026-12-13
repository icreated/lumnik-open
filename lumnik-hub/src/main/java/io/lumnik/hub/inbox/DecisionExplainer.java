package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.lumnik.hub.inbox.ExplanationCheck.Corpus;
import io.lumnik.hub.inbox.ExplanationCheck.Reason;
import io.lumnik.hub.inbox.InboxResource.InboxEntry;
import io.lumnik.hub.process.MetricDecisionEvidence;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.AnswerLanguage;
import io.lumnik.llm.spi.ChatMessage;
import io.lumnik.llm.spi.ChatPort;
import io.lumnik.llm.spi.Role;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * A decision put into a sentence or two by the analytic model, on request (#2223, spec §5): it reads the decision's
 * message, its evidence as stored and the reading of its condition — never a row, never another decision — and
 * {@link ExplanationCheck} decides whether the reader sees what it wrote. Nothing is kept. A refused phrase is logged by
 * its reason alone, never its text.
 */
@ApplicationScoped
public class DecisionExplainer {

    private static final Logger LOG = Logger.getLogger(DecisionExplainer.class);

    /** The rules every decision's prompt carries, once: a wording fix reaches the entry's and the descent's alike. */
    private static final String SHARED_HEAD = """
        - Use only the figures, codes, names and classes that appear in the data, written as they appear there. \
        Compute no new figure.
        - Write no dates or times: the reader sees them beside your sentences.
        - Give no cause, no advice and no action: say what the evidence shows, not why it happened or what to do.
        - Name what the decision is about, from the subject's values.
        """;

    private static final String SHARED_VALUES = """
        - Say what the evidence shows: its values, each with what it measures, in plain words: never as code, never \
        with symbols such as =, < or >=.
        """;

    private static final String SHARED_TAIL = """
        - If "disputed" is above 0, say that this many rows behind the result are disputed.
        - Answer with the sentences only: no title, no list, no quotes.
        """;

    /**
     * A prompt's rules ({@code text}, with one {@code %s} for what the data holds), the key under which the decision's
     * own reading sits in the user message, and the words ending "what the data holds".
     */
    private record Rules(String text, String key, String holds) {}

    /**
     * The prompt's rules mirror the check's, so a good model passes it; the check, not the prompt, decides. The model
     * states no threshold and no end (#2326): {@code lm inbox get} and the app's « Pourquoi » state them from the
     * reading, beside its sentence. Every figure the check backs is one the rules allow: the values, the evidence's
     * other figures, and the message's when it is given. {@code %s} names what the data holds: the message only when
     * it is there, so no rule sends the model looking for a withheld one.
     */
    private static final Rules RULES = new Rules("""
        You explain one decision to a business reader, in one or two sentences.
        The decision was opened by a rule over a metric's result. The data below is what was recorded with it: %s.
        Rules:
        """ + SHARED_HEAD + SHARED_VALUES + """
        - State no threshold, no comparison with a limit, and nothing about what would end the decision: lumnik states \
        the rule and its end beside your sentences.
        - The reading's "conditions" hold only the values that opened the decision. The reading's "cited" holds other \
        figures of the decision; they are no condition: never say one meets or fails a condition.
        """ + SHARED_TAIL, "reading", " and the values its rule read");

    /**
     * A band descent's rules (#2327): the subject, the two band names and the values — never a line of a band, a
     * threshold or which line failed, which lumnik states beside the sentence — and the direction, which a 7B reads
     * both ways when it is only implied. The move is given as a fact in the answer's language ({@link BandDescent}).
     */
    private static final Rules DESCENT_RULES = new Rules("""
        You explain one decision to a business reader, in one or two sentences.
        The decision records that a subject moved down from one band to another, in a table of bands over a metric's \
        result. The data below is what was recorded with it: %s.
        Rules:
        """ + SHARED_HEAD + """
        - Say that the subject moved down, as "descent" states it: name the band or bands it names, and no other. \
        Never the other way round.
        """ + SHARED_VALUES + """
        - State no threshold, no line of a band, no comparison with a limit and nothing about which line failed: \
        lumnik states the lines beside your sentences.
        """ + SHARED_TAIL, "descent", " and the bands it moved between");

    /** Where a periodic value's definition starts saying its window, after its rule (#2304): {@code ; current […}. */
    private static final String WINDOW_SAID = "; current [";

    @Inject @Analytic Instance<ChatPort> models;

    /** One of two outcomes: the sentence, or the reason it is not shown. */
    public sealed interface Outcome permits Explained, Refused {}

    public record Explained(String text) implements Outcome {}

    public record Refused(String reason) implements Outcome {}

    /** Whether a model is there to ask: false in the Open edition and with {@code lumnik.ai.enabled=false}. */
    public boolean available() {
        return models.isResolvable();
    }

    /**
     * The model's sentence about {@code decision} in {@code lang} ({@code en} or {@code fr}, the door checked it), or the
     * reason it is refused. A decision whose evidence the check cannot read is refused without asking the model.
     * The model being unreachable ({@code ModelUnavailableException}) passes through.
     */
    public Outcome explain(long tenant, InboxEntry decision, String lang) {
        JsonNode evidence = DecisionReading.tree(decision.evidence());
        Prompt prompt = prompt(decision.message(), decision.evidence(), evidence, BandDescent.of(decision.band(), lang), lang);
        if (prompt.corpus() == null) return refused(tenant, decision, Reason.EVIDENCE);
        String answer = models.get().chat(prompt.messages());
        String text = answer == null ? "" : answer.strip();
        Optional<Reason> refusal = ExplanationCheck.refusal(text, prompt.corpus().with(prompt.message()));
        return refusal.isPresent() ? refused(tenant, decision, refusal.get()) : new Explained(text);
    }

    /**
     * What the model is asked, and what the check then holds the answer to: one path, the door's and the tests' alike.
     * {@code corpus} is null when the evidence is not one the check can read; {@code message} is the one given to the
     * model, null when withheld.
     */
    private record Prompt(Corpus corpus, String message, List<ChatMessage> messages) {}

    /**
     * The message the model is given: none when it states a threshold (#2326) — on the real-model lane, the 7B copied
     * « dépasse 4 500 € » from the docs' decision 11, in fr and en. The check then reads the sentence without it. On a
     * descent (#2327) the payload holds only the left band's lines, so a message may state another band's threshold,
     * which no check could tell: it is given only when each figure it states is one the evidence cites, itself backing
     * none.
     */
    private static String given(String message, Corpus corpus, boolean descent) {
        return (descent ? corpus.statesAFigureNotCited(message) : corpus.statesAThreshold(message)) ? null : message;
    }

    /**
     * The prompt for {@code message} and {@code evidenceJson}, whose tree is {@code evidence} (null when it is not
     * JSON), which the model's reading narrows in place.
     */
    private static Prompt prompt(String message, String evidenceJson, JsonNode evidence, BandDescent descent, String lang) {
        Corpus corpus = ExplanationCheck.corpus(evidence, descent);
        String given = corpus == null ? message : given(message, corpus, descent != null);
        // the corpus took its own copy of the tree: the model's narrows this one in place
        return new Prompt(corpus, given, forModel(given, evidenceJson, evidence, descent, lang));
    }

    private static Refused refused(long tenant, InboxEntry decision, Reason reason) {
        LOG.infof("decision %d of tenant %d: explanation refused (%s)", decision.id(), tenant, reason.wire());
        return new Refused(reason.wire());
    }

    /**
     * What the model reads (#2305): the evidence, its {@code values} narrowed to the condition's ({@link #narrowed}),
     * and the reading of the whole evidence, whose {@code cited} holds the other figures the message shows, typed as no
     * condition. In one flat {@code values} list, a 7B read such a figure as a condition the group did not meet. A
     * periodic value (#2304) reaches it by its rule alone: neither its {@code window} object nor the window its
     * definition states after the rule. Replayed on qwen2.5-coder:7b over six declining quarters, the window's dates,
     * days and coverage in each definition took the French refusals from 1 in 6 to 4 in 6 (a decline's sign dropped)
     * and once made it invent a year in English. The sentence writes no date anyway: the reader sees the window beside
     * it. #2326: no threshold, no comparison and no end reach it — neither the evidence's {@code condition} and
     * {@code margin} nor the reading's operators and literal operands ({@link #valuesOnly}). Given them, the 7B wrote an
     * observed value as the threshold, « et » for the end's « ou », and the condition inverted. Nor does a message that
     * states a threshold ({@link #given}).
     */
    static List<ChatMessage> forModel(String message, String evidenceJson, String bandJson, String lang) {
        return prompt(message, evidenceJson, DecisionReading.tree(evidenceJson), BandDescent.of(bandJson, lang), lang)
            .messages();
    }

    /**
     * What the model reads of {@code evidence}, the tree of {@code evidenceJson}, which this narrows in place. A
     * {@code descent} (#2327) is read in place of a reading: the move as one fact, never a line of either band.
     */
    private static List<ChatMessage> forModel(String message, String evidenceJson, JsonNode evidence, BandDescent descent,
                                              String lang) {
        // the reading is its own copy (DecisionReading copies what it cites), the tree then narrowed in place
        ObjectNode reading = evidence == null || descent != null ? null : DecisionReading.of(evidence);
        if (reading != null) {
            for (JsonNode c : reading.path("conditions")) {
                asTheModelReads(c);
                asTheModelReads(c.path("operand"));
            }
            reading.path("cited").forEach(DecisionExplainer::asTheModelReads);
        }
        String forTheModel = forTheModel(evidenceJson, evidence, reading, descent);
        return descent != null
            ? messages(DESCENT_RULES, message, forTheModel, descent.forModel(), lang)
            : messages(RULES, message, forTheModel, reading == null ? null : valuesOnly(reading), lang);
    }

    /**
     * The evidence as the model reads it: its {@code values} narrowed to the condition's ({@link #narrowed}), each
     * without its {@code window} nor its {@code parts}, as are the values of its joined {@code metrics} and its
     * {@code formulas}; with a reading, without its {@code condition} and its {@code margin}, which state the
     * threshold; without the ids of the source holding its date (#2400); as stored, its text and digits, when none of
     * this changes it.
     */
    private static String forTheModel(String evidenceJson, JsonNode evidence, ObjectNode reading, BandDescent descent) {
        if (evidence == null) return evidenceJson;
        boolean changed = narrowed(evidence, reading);
        // #2400: the ids of the source holding the date say nothing to the model, and no reader sees them
        if (evidence.path("metric") instanceof ObjectNode metric)
            changed |= metric.remove(MetricDecisionEvidence.HELD_BY) != null;
        for (JsonNode v : DecisionReading.citedValues(evidence)) changed |= asTheModelReads(v);
        if ((reading != null || descent != null) && evidence instanceof ObjectNode o) {
            // both removed, whichever is there: the non-short-circuit | is deliberate
            changed |= o.remove("condition") != null | o.remove("margin") != null;
        }
        return changed ? evidence.toString() : evidenceJson;
    }

    /**
     * The reading as the model reads it, in place (#2326): each condition's column and the value that met it — its
     * unit and definition too — and a column operand, which is a value; no operator, no literal operand, no end.
     */
    private static ObjectNode valuesOnly(ObjectNode reading) {
        reading.remove(List.of("match", "endsWhen"));
        for (JsonNode c : reading.path("conditions")) {
            ObjectNode condition = (ObjectNode) c;
            condition.remove(List.of("operator", "endOperator"));
            if (!condition.path("operand").path("kind").asText().equals("column")) condition.remove("operand");
        }
        return reading;
    }

    /**
     * A cited value as the model reads it, in place: without its parts ({@link DecisionReading#withoutParts}) nor its
     * window ({@link #withoutWindow}); whether it held either. Both run: the non-short-circuit | is deliberate.
     */
    private static boolean asTheModelReads(JsonNode value) {
        return DecisionReading.withoutParts(value) | withoutWindow(value);
    }

    /**
     * Takes a periodic value's window out — its {@code window} object, and its definition's window, which the evidence
     * writes last, from {@link #WINDOW_SAID} on — leaving the rule; whether it held one.
     */
    private static boolean withoutWindow(JsonNode value) {
        if (!(value instanceof ObjectNode o) || o.remove(DecisionReading.WINDOW) == null) return false;
        String definition = o.path("definition").isTextual() ? o.get("definition").asText() : "";
        int said = definition.lastIndexOf(WINDOW_SAID);
        if (said >= 0) o.put("definition", definition.substring(0, said));
        return true;
    }

    /**
     * The evidence's {@code values} narrowed to the columns its condition names, on {@code evidence}'s tree, in place,
     * by its {@code reading}; every other field as stored, its digits too. Whether it narrowed it: an evidence with no
     * reading, or none citing a figure beyond its condition, is left as it is. The check reads the whole evidence.
     */
    private static boolean narrowed(JsonNode evidence, ObjectNode reading) {
        if (reading == null || !reading.has("cited") || !evidence.isObject()) return false;
        Set<String> named = new HashSet<>();
        for (JsonNode c : reading.path("conditions")) {
            named.add(c.path("column").asText());
            if (c.path("operand").has("column")) named.add(c.path("operand").path("column").asText());
        }
        ArrayNode kept = JsonNodeFactory.instance.arrayNode();
        for (JsonNode v : evidence.path("values")) if (named.contains(v.path("column").asText())) kept.add(v);
        ((ObjectNode) evidence).set("values", kept);
        return true;
    }

    /**
     * The rules, then the decision: its message — none, in the rules as in the decision, when it is withheld — its
     * evidence verbatim (its digits as stored), then {@code what} it records — its reading, or a descent's bands.
     */
    private static List<ChatMessage> messages(Rules rules, String message, String evidenceJson, JsonNode what,
                                              String lang) {
        String holds = (message == null ? "its evidence" : "its message, its evidence") + rules.holds();
        // a node writes itself as JSON; null as null
        String decision = (message == null ? "{" : "{\"message\": " + TextNode.valueOf(message) + ", ")
            + "\"evidence\": " + evidenceJson + ", \"" + rules.key() + "\": " + what + "}";
        String system = rules.text().formatted(holds) + AnswerLanguage.instruction(lang, "evidence");
        return List.of(new ChatMessage(Role.SYSTEM, system), new ChatMessage(Role.USER, decision));
    }
}
