package io.lumnik.hub.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.lumnik.hub.inbox.ExplanationCheck.Reason;
import io.lumnik.hub.inbox.InboxResource.InboxEntry;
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

    /** The prompt's rules mirror the check's, so a good model passes it; the check, not the prompt, decides. */
    private static final String RULES = """
        You explain one decision to a business reader, in one or two sentences.
        The decision was opened by a rule over a metric's result. The data below is everything recorded with it: its \
        message, its evidence and the reading of its condition.
        Rules:
        - Use only the figures, codes, names and classes that appear in the data, written as they appear there. \
        Compute no new figure.
        - Write no dates or times: the reader sees them beside your sentences.
        - Give no cause, no advice and no action: say what the evidence shows, not why it happened or what to do.
        - Name what the decision is about, from the subject's values.
        - Say why the decision was opened (the condition and the value) and what would end it (the reading's \
        endOperator and operand), in plain words: never as code, never with symbols such as =, !=, < or >=.
        - The reading's "conditions" hold only what opened the decision. The reading's "cited" holds other figures \
        the message shows; they are no condition: never say one meets or fails a condition.
        - If "disputed" is above 0, say that this many rows behind the result are disputed.
        - Answer with the sentences only: no title, no list, no quotes.
        """;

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
        if (!ExplanationCheck.explainable(decision.evidence())) return refused(tenant, decision, Reason.EVIDENCE);
        String answer = models.get().chat(forModel(decision.message(), decision.evidence(), lang));
        String text = answer == null ? "" : answer.strip();
        Optional<Reason> refusal = ExplanationCheck.refusal(text, decision.evidence(), decision.message());
        return refusal.isPresent() ? refused(tenant, decision, refusal.get()) : new Explained(text);
    }

    private static Refused refused(long tenant, InboxEntry decision, Reason reason) {
        LOG.infof("decision %d of tenant %d: explanation refused (%s)", decision.id(), tenant, reason.wire());
        return new Refused(reason.wire());
    }

    /**
     * What the model reads (#2305): the evidence, its {@code values} narrowed to the condition's ({@link #conditionOnly}),
     * and the reading of the whole evidence, whose {@code cited} holds the other figures the message shows, typed as no
     * condition. In one flat {@code values} list, a 7B read such a figure as a condition the group did not meet.
     */
    static List<ChatMessage> forModel(String message, String evidenceJson, String lang) {
        return messages(message, conditionOnly(evidenceJson), DecisionReading.of(evidenceJson), lang);
    }

    /**
     * The evidence's {@code values} narrowed to the columns its condition names; every other field as stored, its
     * digits too; an evidence with no reading, as stored. The check reads the whole evidence.
     */
    static String conditionOnly(String evidenceJson) {
        JsonNode evidence = DecisionReading.tree(evidenceJson);
        ObjectNode reading = evidence == null ? null : DecisionReading.of(evidence);
        if (reading == null || !reading.has("cited") || !evidence.isObject()) return evidenceJson;
        Set<String> named = new HashSet<>();
        for (JsonNode c : reading.path("conditions")) {
            named.add(c.path("column").asText());
            if (c.path("operand").has("column")) named.add(c.path("operand").path("column").asText());
        }
        ArrayNode kept = JsonNodeFactory.instance.arrayNode();
        for (JsonNode v : evidence.path("values")) if (named.contains(v.path("column").asText())) kept.add(v);
        ((ObjectNode) evidence).set("values", kept);
        return evidence.toString();
    }

    /** The rules, then the decision: its message, its evidence verbatim (its digits as stored), its reading. */
    static List<ChatMessage> messages(String message, String evidenceJson, JsonNode reading, String lang) {
        String decision = "{\"message\": " + TextNode.valueOf(message) + ", \"evidence\": " + evidenceJson
            + ", \"reading\": " + reading + "}";   // a node writes itself as JSON; null as null
        return List.of(new ChatMessage(Role.SYSTEM, RULES + AnswerLanguage.instruction(lang, "evidence")),
            new ChatMessage(Role.USER, decision));
    }
}
