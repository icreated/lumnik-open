package io.lumnik.hub.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.llm.spi.AnswerLanguage;
import io.lumnik.llm.spi.ChatMessage;
import io.lumnik.llm.spi.Role;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #2223, spec §5: what the model receives — the rules, then the decision's message, evidence and reading, nothing else. */
class DecisionExplainerTest {

    @Test
    void theMessagesCarryTheRulesAndTheDecision() {
        List<ChatMessage> messages = DecisionExplainer.messages(ExplanationCheckTest.STOCK_MESSAGE, ExplanationCheckTest.STOCK,
            DecisionReading.of(ExplanationCheckTest.STOCK), "fr");

        assertThat(messages).extracting(ChatMessage::role).containsExactly(Role.SYSTEM, Role.USER);
        String rules = messages.get(0).content();
        assertThat(rules).contains(AnswerLanguage.instruction("fr", "evidence"), "one or two sentences",
            "no dates or times", "no cause", "no advice", "rows behind the result are disputed");
        assertThat(rules).doesNotContain("group's rows");
        String decision = messages.get(1).content();
        assertThat(decision).contains(ExplanationCheckTest.STOCK_MESSAGE, ExplanationCheckTest.STOCK, "\"endOperator\":\">=\"");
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
        String forModel = DecisionExplainer.conditionOnly(evidence);
        assertThat(forModel).contains("\"abc_class\"", "\"subject\"").doesNotContain("5090", "\"column\":\"order_value\"");
        assertThat(DecisionReading.of(forModel).has("cited")).isFalse();
        assertThat(DecisionReading.of(evidence).has("cited")).as("the stored evidence keeps it").isTrue();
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
        List<ChatMessage> messages = DecisionExplainer.forModel("P-1003 passe en classe A — 5090 €", evidence, "fr");
        assertThat(messages.get(0).content()).contains("\"conditions\" hold only what opened the decision",
            "\"cited\" holds other figures");
        String decision = messages.get(1).content();
        assertThat(decision).contains("\"cited\":[{\"column\":\"order_value\",\"value\":5090.00");
        assertThat(decision.substring(0, decision.indexOf("\"reading\""))).doesNotContain("\"column\":\"order_value\"");
    }

    @Test
    void aConditionsDigitsAndAnUnreadableEvidenceReachTheModelAsStored() {
        String evidence = """
            {"condition":["order_value > 4500"],"values":[{"column":"order_value","value":5090.00,"unit":"EUR"}]}""";
        assertThat(DecisionExplainer.conditionOnly(evidence)).contains("5090.00");
        assertThat(DecisionExplainer.conditionOnly("{\"no\":\"condition\"}")).isEqualTo("{\"no\":\"condition\"}");
    }

    @Test
    void englishIsAskedInEnglish() {
        assertThat(DecisionExplainer.messages("m", ExplanationCheckTest.STOCK, null, "en").get(0).content())
            .contains(AnswerLanguage.instruction("en", "evidence"));
    }
}
