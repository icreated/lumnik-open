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

    @Test
    void englishIsAskedInEnglish() {
        assertThat(DecisionExplainer.messages("m", ExplanationCheckTest.STOCK, null, "en").get(0).content())
            .contains(AnswerLanguage.instruction("en", "evidence"));
    }
}
