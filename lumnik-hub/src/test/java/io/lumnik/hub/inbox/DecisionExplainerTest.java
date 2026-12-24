package io.lumnik.hub.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.lumnik.hub.inbox.DecisionExplainer.Explained;
import io.lumnik.hub.inbox.DecisionExplainer.Refused;
import io.lumnik.hub.inbox.ExplanationCheck.Reason;
import io.lumnik.hub.inbox.InboxResource.InboxEntry;
import io.lumnik.llm.spi.AnswerLanguage;
import io.lumnik.llm.spi.ChatMessage;
import io.lumnik.llm.spi.ChatPort;
import io.lumnik.llm.spi.Role;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/** #2223, spec §5: what the model receives — the rules, then the decision's message, evidence and reading, nothing else. */
class DecisionExplainerTest {

    /** What the model is sent: the rules, then the message, the evidence and the reading, none stating a threshold. */
    @Test
    void theMessagesCarryTheRulesAndTheDecision() {
        List<ChatMessage> messages = DecisionExplainer.forModel(ExplanationCheckTest.STOCK_MESSAGE,
            ExplanationCheckTest.STOCK, null, "fr");

        assertThat(messages).extracting(ChatMessage::role).containsExactly(Role.SYSTEM, Role.USER);
        String rules = messages.get(0).content();
        assertThat(rules).contains(AnswerLanguage.instruction("fr", "evidence"), "one or two sentences",
            "no dates or times", "no cause", "no advice", "rows behind the result are disputed",
            "State no threshold, no comparison", "nothing about what would end the decision", "its message");
        assertThat(rules).doesNotContain("group's rows");
        String decision = messages.get(1).content();
        assertThat(decision).startsWith("{\"message\": " + TextNode.valueOf(ExplanationCheckTest.STOCK_MESSAGE) + ", ")
            .contains("\"reading\": {\"conditions\":[{\"column\":\"couverture\",\"value\":8.0")
            .doesNotContain("\"endOperator\"", "\"condition\"", "\"margin\"", "\"operator\"", "\"threshold\"");
    }

    /**
     * Code review of #2326: a withheld message is not spoken of. The rules name no message and the decision carries
     * none: a rule about « the message » would send the model looking for one.
     */
    @Test
    void aWithheldMessageIsNotSpokenOf() throws Exception {
        JsonNode docs = fixture("product-over-4500.json");
        List<ChatMessage> messages = DecisionExplainer.forModel(docs.get("message").asText(),
            docs.get("evidence").toString(), null, "en");
        assertThat(messages.get(0).content()).doesNotContainIgnoringCase("message");
        assertThat(messages.get(1).content()).startsWith("{\"evidence\": ").doesNotContain("\"message\"");
    }

    /** Code review of #2326: a condition the hub cannot read leaves no reading: refused as evidence, the model never asked. */
    @Test
    void anUnreadableConditionIsRefusedWithoutAskingTheModel() {
        ChatPort model = mock(ChatPort.class);
        for (String condition : List.of("stock_min < 15", "couverture")) {
            InboxEntry entry = new InboxEntry(9, "2026-12-09T10:00:00Z", "decision.x", "x", ExplanationCheckTest.STOCK_MESSAGE,
                "connector.metric_x", "K-1", false, ExplanationCheckTest.STOCK.replace("couverture < 15", condition), null);
            assertThat(explainerOver(model).explain(1, entry, "en")).isEqualTo(new Refused("evidence"));
        }
        verifyNoInteractions(model);
    }

    /**
     * #2305: the model explains why the decision was opened, so it reads the condition's values only. Given the values
     * the message shows too, a 7B read one of them as a condition the group did not meet (seen live, in French). The
     * check still holds the whole evidence.
     */
    @Test
    void theModelReadsTheConditionsValuesOnly() {
        String evidence = """
            {"condition":["abc_class=A"],"values":[
              {"column":"abc_class","value":"A","unit":null,"definition":"pareto(order_value)"},
              {"column":"order_value","value":5090.00,"unit":"EUR","definition":"sum(amount), by code"}],
             "subject":{"code":"P-1003"},"disputed":0}""";
        String forModel = evidenceGiven(evidence);
        assertThat(forModel).contains("\"abc_class\"", "\"subject\"").doesNotContain("5090", "\"column\":\"order_value\"");
        assertThat(DecisionReading.of(evidence).has("cited")).as("the stored evidence keeps it").isTrue();
    }

    /** #2400: the ids of the source holding the result's date say nothing to the model: it never reads them. */
    @Test
    void theModelNeverReadsTheIdsOfTheSourceHoldingTheDate() {
        String evidence = """
            {"condition":["abc_class=A"],"values":[
              {"column":"abc_class","value":"A","unit":null,"definition":"pareto(order_value)"}],
             "metric":{"name":"m","generation":4,"as_of":"2026-02-27T07:00:00Z",
               "as_of_held_by":{"connector":"24000000-0000-0000-0000-0000000000c1"}},
             "subject":{"code":"P-1003"},"disputed":0}""";
        assertThat(evidenceGiven(evidence)).contains("\"metric\"").doesNotContain("as_of_held_by", "24000000");
    }

    /**
     * Codex's review: the figures the message shows still reach the model, typed — in the reading's {@code cited}, read
     * from the whole evidence, which the rules say are no condition — never in the flat {@code values} list.
     */
    @Test
    void theModelSeesWhatTheMessageShowsAsCitedNotAsACondition() {
        String evidence = """
            {"condition":["abc_class=A"],"values":[
              {"column":"abc_class","value":"A","unit":null,"definition":"pareto(order_value)"},
              {"column":"order_value","value":5090.00,"unit":"EUR","definition":"sum(amount), by code"}],
             "subject":{"code":"P-1003"},"disputed":0}""";
        List<ChatMessage> messages = DecisionExplainer.forModel("P-1003 passe en classe A — 5090 €", evidence, null, "fr");
        assertThat(messages.get(0).content()).contains("\"conditions\" hold only the values that opened the decision",
            "\"cited\" holds other figures");
        String decision = messages.get(1).content();
        assertThat(decision).contains("\"cited\":[{\"column\":\"order_value\",\"value\":5090.00");
        assertThat(decision.substring(0, decision.indexOf("\"reading\""))).doesNotContain("\"column\":\"order_value\"");
    }

    /**
     * #2304: a periodic value reaches the model by its rule alone — neither its {@code window} object nor the window
     * its definition states after the rule — in the evidence and in the reading alike (replayed on the 7B, the window
     * raised the French refusals: {@link DecisionExplainer#forModel}). Its digits, a value without a window, and a
     * subject's own key named like it stay as stored.
     */
    @Test
    void theModelReadsAPeriodicValueByItsRuleAlone() {
        String window = "{\"entry\":\"trimestre\",\"current_start\":\"2026-10-01\",\"current_end\":\"2026-11-10\","
            + "\"previous_start\":\"2026-07-01\",\"previous_end\":\"2026-08-10\",\"days\":40,"
            + "\"coverage_as_of\":\"2026-11-10T17:00:00Z\"}";
        String said = "; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), 40 complete days, "
            + "coverage 2026-11-10T17:00:00Z";
        String evidence = """
            {"condition":["trimestre_ca_current < {trimestre_ca_previous}", "ca > 0"],"values":[
              {"column":"trimestre_ca_current","value":41200.00,"unit":"EUR","definition":"sum(ca); current%1$s",
               "window":%2$s},
              {"column":"trimestre_ca_previous","value":52900.00,"unit":"EUR","definition":"sum(ca); previous%1$s",
               "window":%2$s},
              {"column":"ca","value":93400.00,"unit":"EUR","definition":"sum(ca); current [kept]"},
              {"column":"trimestre_croissance_ca","value":-22.1,"unit":"%%","definition":"formula(x)%1$s",
               "window":%2$s}],
             "subject":{"window":"W-1"},"disputed":0}""".formatted(said, window);
        String decision = DecisionExplainer.forModel("W-1 : -22.1 %", evidence, null, "fr").get(1).content();
        assertThat(decision).doesNotContain("\"window\":{", "current_start", "complete days", "2026-")
            .contains("\"definition\":\"sum(ca); current\"", "\"definition\":\"sum(ca); previous\"",
                "\"definition\":\"formula(x)\"", "41200.00", "\"subject\":{\"window\":\"W-1\"}",
                "\"cited\":[{\"column\":\"trimestre_croissance_ca\"")
            .as("a value without a window keeps its definition whole").contains("sum(ca); current [kept]");
        // nothing cited beyond the condition, so no narrowing: the window is taken out all the same
        String conditionsOnly = evidence.replaceFirst(",\\s*\\{\"column\":\"trimestre_croissance_ca\"[^}]*}[^}]*}", "");
        assertThat(DecisionReading.of(conditionsOnly).has("cited")).isFalse();
        assertThat(DecisionExplainer.forModel("m", conditionsOnly, null, "en").get(1).content())
            .doesNotContain("current_start", "complete days")
            .contains("\"definition\":\"sum(ca); current\"", "52900.00");
    }

    /**
     * #2304: a window an Entity joins is cited in {@code metrics[].values[]} and {@code formulas[]} as a metric's is in
     * {@code values[]}, and reaches the model by its rule alone there too. A value of a metric without a window, and the
     * rest of the evidence, stay as stored.
     */
    @Test
    void theModelReadsAJoinedWindowByItsRuleAlone() {
        String window = "{\"entry\":\"trimestre\",\"current_start\":\"2026-10-01\",\"current_end\":\"2026-11-10\","
            + "\"previous_start\":\"2026-07-01\",\"previous_end\":\"2026-08-10\",\"days\":40,"
            + "\"coverage_as_of\":\"2026-11-10T17:00:00Z\"}";
        String said = "; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), 40 complete days, "
            + "coverage 2026-11-10T17:00:00Z";
        String evidence = """
            {"condition":["t_now < {t_before}"],"metrics":[{"name":"croissance","values":[
              {"column":"t_now","measure":"trimestre_ca_current","value":41200.00,"unit":"EUR",
               "definition":"sum(ca); current%1$s","window":%2$s},
              {"column":"ca_plain","measure":"ca","value":93400.00,"unit":"EUR","definition":"sum(ca); current [kept]"}]}],
             "formulas":[{"column":"decline","value":-11700.00,"unit":"EUR",
               "definition":"formula(t_now - t_before); t_now ← croissance: sum(ca)%1$s","window":%2$s}],
             "subject":{"window":"W-1"}}""".formatted(said, window);
        String decision = DecisionExplainer.forModel("W-1", evidence, null, "fr").get(1).content();
        assertThat(decision).doesNotContain("\"window\":{", "current_start", "complete days", "2026-")
            .contains("\"definition\":\"sum(ca); current\"",
                "\"definition\":\"formula(t_now - t_before); t_now ← croissance: sum(ca)\"", "41200.00", "-11700.00",
                "\"subject\":{\"window\":\"W-1\"}", "sum(ca); current [kept]");
    }

    /**
     * The real-model lane's growth decision (#2304), as this hub writes it, reaches the model as the same decision
     * written by the code before #2304's evidence (1522499b2, growth-main.json) — its windows withheld — but for two
     * things: since when it entered (the period started, then a generation), and the entry formula's definition
     * (unfolded down to its measure, then its rule and meaning), and the days' unit, which the old capture did not know.
     */
    @Test
    void aWindowedDecisionReachesTheModelAsBeforeItsWindows() throws Exception {
        JsonNode window = fixture("growth-window.json"), main = fixture("growth-main.json");
        String unfolded = definition(window, "trimestre_croissance_ca");
        String rule = definition(main, "trimestre_croissance_ca");
        assertThat(unfolded).startsWith("formula(round(")
            .contains("; ca = sum(greatest(montant_ht, 0)); over: by famille");
        assertThat(rule).startsWith("formula(round(").endsWith(": the entry's formula round((ca_current - ca_previous) "
            + "/ ca_previous * 100, 1)");
        for (String lang : List.of("fr", "en")) {
            String windowed = DecisionExplainer.forModel(window.get("message").asText(),
                window.get("evidence").toString(), null, lang).get(1).content();
            String before = DecisionExplainer.forModel(main.get("message").asText(), main.get("evidence").toString(),
                null, lang).get(1).content();
            assertThat(windowed.replace(
                "{\"period_started\":[{\"entry\":\"trimestre\",\"start\":\"2026-10-01\"}]}",
                "{\"last_outside_generation\":417}").replace(TextNode.valueOf(unfolded).toString(),
                TextNode.valueOf(rule).toString()).replace("\"unit\":\"days\"", "\"unit\":null")).isEqualTo(before);
        }
    }

    /** A value's definition in a fixture, its window — when it states one — left out, as the model reads it. */
    private static String definition(JsonNode fixture, String column) {
        for (JsonNode v : fixture.path("evidence").path("values")) {
            if (!v.path("column").asText().equals(column)) continue;
            String definition = v.path("definition").asText();
            int window = definition.lastIndexOf("; current [");
            return v.has("window") && window >= 0 ? definition.substring(0, window) : definition;
        }
        throw new AssertionError("no value of " + column);
    }

    /**
     * #2320, #2326: the 7B's French sentence on the real-model lane's decline (2026-12-09), as it wrote it. The figure's
     * decline is backed by its negative figure. The threshold's, « une baisse de 10% » for {@code < -10}, is the
     * condition's, which the hub states: refused as one. Its end, « atteindra 10% » for an end at {@code >= -10}, is a
     * figure the evidence does not hold.
     */
    @Test
    void aDeclinesMagnitudeIsBackedAndAThresholdOrAWrongEndIsNot() throws Exception {
        JsonNode decline = fixture("quarter-decline.json");
        String evidence = decline.get("evidence").toString(), message = decline.get("message").asText();
        String figure = "La décision concerne les roulements. Elle a été ouverte en raison d'une baisse de 27% du "
            + "chiffre d'affaires par rapport au trimestre précédent";
        String threshold = ", contre une baisse de 10%.";
        String end = ". La décision se terminera lorsque le chiffre d'affaires par trimestre atteindra 10%.";
        assertThat(ExplanationCheckTest.verdict(figure + ".", evidence, message)).isEmpty();
        assertThat(ExplanationCheckTest.verdict(figure + threshold, evidence, message)).contains(Reason.CONDITION);
        assertThat(ExplanationCheckTest.verdict(figure + end, evidence, message)).contains(Reason.FIGURE);
    }

    /**
     * #2326: the model reads no threshold, no comparison and no end — the hub states them beside its sentence. Of each
     * condition it reads the column and the value that met it; a column operand is a value too, and stays.
     */
    @Test
    void theModelReadsNoThreshold() throws Exception {
        JsonNode twoLines = fixture("two-line-when.json");
        String decision = DecisionExplainer.forModel(twoLines.get("message").asText(),
            twoLines.get("evidence").toString(), null, "fr").get(1).content();
        assertThat(decision).doesNotContain("\"condition\"", "\"operand\"", "\"operator\"", "\"endOperator\"",
                "\"endsWhen\"", "\"match\"", ">=", "1000", "30")
            .contains("\"conditions\":[{\"column\":\"ca\",\"value\":2480", "\"column\":\"taux_marge\"",
                "34.0000000000000000", "CLT-1042");
        String stock = DecisionExplainer.forModel(ExplanationCheckTest.STOCK_MESSAGE, ExplanationCheckTest.STOCK, null, "en")
            .get(1).content();
        assertThat(stock).as("a margin states the threshold").doesNotContain("\"margin\"", "\"threshold\"", "< 15")
            .contains("\"column\":\"couverture\",\"value\":8.0");
        JsonNode growth = fixture("growth-main.json");
        assertThat(DecisionExplainer.forModel(growth.get("message").asText(), growth.get("evidence").toString(), null, "en")
            .get(1).content()).contains("\"operand\":{\"kind\":\"column\",\"column\":\"trimestre_ca_previous\"",
                "52900").doesNotContain("\"operator\"", "\"condition\"", "\"endOperator\"");
    }

    /**
     * #2326: a message that states a threshold — the docs' decision 11, « dépasse 4 500 € » — is not given to the model:
     * on the real-model lane, the 7B copied it from the message in both languages, a sentence the check refuses. A
     * message of values only is given as before.
     */
    @Test
    void aMessageStatingAThresholdIsNotGiven() throws Exception {
        JsonNode docs = fixture("product-over-4500.json");
        String message = docs.get("message").asText();
        assertThat(message).contains("4 500");
        String decision = DecisionExplainer.forModel(message, docs.get("evidence").toString(), null, "en").get(1).content();
        assertThat(decision).doesNotContain("\"message\"", "4 500", "4500").contains("5090");
        JsonNode values = fixture("two-line-when.json");
        assertThat(DecisionExplainer.forModel(values.get("message").asText(), values.get("evidence").toString(), null, "fr")
            .get(1).content()).startsWith("{\"message\": \"CLT-1042 : CA 2480 EUR, marge 34 %\", ");
    }

    /**
     * #2362: a definition's parts say it again, cut up for the app: the model reads none. What it reads of a decision
     * with parts is, byte for byte, what it read of the same decision before them — a periodic formula's window part
     * included, which the window rule keeps from it ({@link #theModelReadsAPeriodicValueByItsRuleAlone}).
     */
    @ParameterizedTest
    @ValueSource(strings = {"growth-window.json", "growth-threshold.json"})   // the formula cited, then a condition's
    void theModelReadsNoParts(String name) throws Exception {
        JsonNode docs = fixture(name);
        String evidence = docs.get("evidence").toString();
        assertThat(evidence).as("the fixture is what the hub writes: its formula's parts").contains("\"parts\"");
        ObjectNode before = (ObjectNode) docs.get("evidence").deepCopy();
        before.path("values").forEach(v -> ((ObjectNode) v).remove("parts"));
        String message = docs.get("message").asText();
        for (String lang : List.of("fr", "en"))
            assertThat(DecisionExplainer.forModel(message, evidence, null, lang))
                .isEqualTo(DecisionExplainer.forModel(message, before.toString(), null, lang));
    }

    private static JsonNode fixture(String name) throws Exception {
        try (InputStream in = DecisionExplainerTest.class.getResourceAsStream("/inbox/explanation/" + name)) {
            return DecisionReading.tree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aConditionsDigitsAndAnUnreadableEvidenceReachTheModelAsStored() {
        String evidence = """
            {"condition":["order_value > 4500"],"values":[{"column":"order_value","value":5090.00,"unit":"EUR"}]}""";
        assertThat(evidenceGiven(evidence)).contains("5090.00");
        assertThat(evidenceGiven("{\"no\":\"condition\"}")).isEqualTo("{\"no\":\"condition\"}");
    }

    /** The evidence the model is given for {@code evidence}: what {@link DecisionExplainer#forModel} writes of it. */
    private static String evidenceGiven(String evidence) {
        String decision = DecisionExplainer.forModel("m", evidence, null, "fr").get(1).content();
        String opens = ", \"evidence\": ";
        return decision.substring(decision.indexOf(opens) + opens.length(), decision.lastIndexOf(", \"reading\": "));
    }

    /** #2301: a band descent has no condition; its explanation is refused as evidence, the model never asked. */
    @Test
    void aDescentIsRefusedWithoutAskingTheModel() {
        String descent = ExplanationCheckTest.STOCK.replace(",\"condition\":[\"couverture < 15\"]", "")
            .replace(",\"entered_since\":{\"last_outside_generation\":11}", "");
        ChatPort model = mock(ChatPort.class);
        DecisionExplainer explainer = explainerOver(model);
        InboxEntry entry = new InboxEntry(7, "2026-12-09T10:00:00Z", "decision.bands", "bands",
            ExplanationCheckTest.STOCK_MESSAGE, "connector.metric_x", "K-1", false, descent, null);

        assertThat(explainer.explain(1, entry, "en")).isEqualTo(new Refused("evidence"));
        verifyNoInteractions(model);
    }

    /** #2301: a rise carries the reached band's lines as its condition: the model reads it as a {@code when} decision. */
    @Test
    void aRiseIsExplainedAsAWhen() {
        String rise = ExplanationCheckTest.STOCK;
        ChatPort model = mock(ChatPort.class);
        when(model.chat(anyList())).thenReturn("Roulement 6204 at Lyon has 8 days of stock.");
        InboxEntry entry = new InboxEntry(8, "2026-12-09T10:00:00Z", "decision.bands", "bands",
            ExplanationCheckTest.STOCK_MESSAGE, "connector.metric_x", "K-1", false, rise, "{\"to\":\"low\"}");

        assertThat(explainerOver(model).explain(1, entry, "en")).isInstanceOf(Explained.class);
        ArgumentCaptor<List<ChatMessage>> sent = ArgumentCaptor.captor();
        verify(model).chat(sent.capture());
        assertThat(sent.getValue()).isEqualTo(DecisionExplainer.forModel(ExplanationCheckTest.STOCK_MESSAGE, rise, null, "en"));
        assertThat(sent.getValue().get(1).content()).contains("\"column\":\"couverture\",\"value\":8.0")
            .doesNotContain("\"condition\"", "< 15");
    }

    /**
     * #2330: {@code metric.coverage_as_of}, the instant a duration's open lines were counted to, is handled as
     * {@code metric.as_of} is: handed to the model as stored, backing no figure of its phrase (an instant in UTC, which
     * the reader sees in their own time), and never the reason a legitimate phrase is refused.
     */
    @Test
    void coverageInstantIsNoFigureForTheModel() {
        String evidence = ExplanationCheckTest.STOCK.replace("\"computed_at\"",
            "\"coverage_as_of\":\"2026-11-27T22:30:00Z\",\"computed_at\"");
        assertThat(evidence).contains("coverage_as_of");
        ChatPort model = mock(ChatPort.class);
        when(model.chat(anyList())).thenReturn("A-1002 at Lyon has 8 days of stock.");
        InboxEntry entry = new InboxEntry(9, "2026-12-09T10:00:00Z", "decision.low", "low",
            ExplanationCheckTest.STOCK_MESSAGE, "connector.metric_x", "K-1", false, evidence, "{\"to\":\"low\"}");

        assertThat(explainerOver(model).explain(1, entry, "en")).isInstanceOf(Explained.class);
        // as the stored evidence is read for the model, its instant included, as as_of is
        ArgumentCaptor<List<ChatMessage>> sent = ArgumentCaptor.captor();
        verify(model).chat(sent.capture());
        assertThat(sent.getValue().get(1).content()).contains("2026-11-27T22:30:00Z");
        // its instant backs nothing, as as_of's does not: a phrase quoting it is refused as it is without it
        assertThat(ExplanationCheckTest.verdict("A-1002 has 8 days of stock, counted to 2026-11-27T22:30:00Z", evidence,
            ExplanationCheckTest.STOCK_MESSAGE)).isEqualTo(ExplanationCheckTest.verdict(
            "A-1002 has 8 days of stock, counted to 2026-11-27T22:30:00Z", ExplanationCheckTest.STOCK,
            ExplanationCheckTest.STOCK_MESSAGE)).isPresent();
    }

    @SuppressWarnings("unchecked")
    private static DecisionExplainer explainerOver(ChatPort model) {
        Instance<ChatPort> models = mock(Instance.class);
        when(models.get()).thenReturn(model);
        when(models.isResolvable()).thenReturn(true);
        DecisionExplainer explainer = new DecisionExplainer();
        explainer.models = models;
        return explainer;
    }

    @Test
    void englishIsAskedInEnglish() {
        assertThat(DecisionExplainer.forModel("m", ExplanationCheckTest.STOCK, null, "en").get(0).content())
            .contains(AnswerLanguage.instruction("en", "evidence"));
    }
}
