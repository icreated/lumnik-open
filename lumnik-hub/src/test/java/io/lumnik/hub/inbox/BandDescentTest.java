package io.lumnik.hub.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.inbox.DecisionExplainer.Explained;
import io.lumnik.hub.inbox.DecisionExplainer.Refused;
import io.lumnik.hub.inbox.ExplanationCheck.Reason;
import io.lumnik.hub.inbox.InboxResource.InboxEntry;
import io.lumnik.llm.spi.ChatMessage;
import io.lumnik.llm.spi.ChatPort;
import jakarta.enterprise.inject.Instance;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * #2327: a band descent, explained. Its three fixtures are the payloads a real Process with {@code bands:} and
 * {@code descent: decide} wrote over a real metric (MetricBandProcessIT's hub): one line left into no band, two lines
 * left into no band, two lines left into a band. The hub states the band left, the lines that failed and the band
 * reached; the model reads the subject, the band names and the values only.
 */
class BandDescentTest {

    /** A decision as the fixtures hold it: its message, its evidence and its band, each as text. */
    private record Decision(String message, String evidence, String band) {}

    private static Decision decision(String name) throws IOException {
        try (InputStream in = BandDescentTest.class.getResourceAsStream("/inbox/explanation/" + name)) {
            JsonNode d = DecisionReading.tree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            return new Decision(d.get("message").asText(), d.get("evidence").toString(), d.get("band").toString());
        }
    }

    /** What the hub states of the descent: the band left, the lines it was held by, the band reached (null: none). */
    @Test
    void leftWithOneLineIntoNoBand() throws IOException {
        BandDescent d = BandDescent.of(decision("descent-one-line.json").band(), "en");
        assertThat(d.left()).isEqualTo("palier-1");
        assertThat(d.reached()).as("no band").isNull();
        assertThat(d.lines()).containsExactly("ca>=500");
    }

    @Test
    void leftWithTwoLinesIntoNoBand() throws IOException {
        BandDescent d = BandDescent.of(decision("descent-two-lines.json").band(), "en");
        assertThat(d.left()).isEqualTo("palier-2");
        assertThat(d.reached()).isNull();
        assertThat(d.lines()).containsExactly("ca>=1000", "taux_marge>=30");
    }

    @Test
    void leftWithTwoLinesIntoABand() throws IOException {
        BandDescent d = BandDescent.of(decision("descent-into-band.json").band(), "en");
        assertThat(d.left()).isEqualTo("palier-2");
        assertThat(d.reached()).isEqualTo("palier-1");
        assertThat(d.lines()).as("the lines of both bands, thresholds the model never reads")
            .containsExactly("ca>=1000", "taux_marge>=30", "ca>=500");
    }

    /** A band that is no descent, or does not say what a descent says, states no descent. */
    @Test
    void aBandThatIsNoWholeDescentIsNone() throws IOException {
        String descent = decision("descent-two-lines.json").band();
        assertThat(BandDescent.of(null, "en")).isNull();
        assertThat(BandDescent.of("not json", "en")).isNull();
        assertThat(BandDescent.of(descent.replace("\"descent\"", "\"rise\""), "en")).isNull();
        assertThat(BandDescent.of(descent.replace("\"from\":\"palier-2\",", ""), "en")).isNull();
        assertThat(BandDescent.of(descent.replace("\"left\":[", "\"gone\":["), "en")).isNull();
        assertThat(BandDescent.of(descent.replace("\"line\":\"ca>=1000\"", "\"line\":7"), "en")).isNull();
        assertThat(BandDescent.of(descent.replace("\"name\":\"hors-palier\"", "\"name\":\"\""), "en")).isNull();
    }

    /** The flag: an entry, a descent, and a decision without a reading. */
    @Test
    void explainableForAnEntryADescentAndADecisionWithoutAReading() throws IOException {
        Decision two = decision("descent-two-lines.json");
        assertThat(ExplanationCheck.explainable(ExplanationCheckTest.STOCK, null)).as("an entry").isTrue();
        assertThat(ExplanationCheck.explainable(ExplanationCheckTest.STOCK, "{\"to\":\"low\"}")).as("a rise").isTrue();
        assertThat(ExplanationCheck.explainable(two.evidence(), two.band())).as("a descent").isTrue();
        assertThat(ExplanationCheck.explainable(decision("descent-one-line.json").evidence(),
            decision("descent-one-line.json").band())).isTrue();
        assertThat(ExplanationCheck.explainable(decision("descent-into-band.json").evidence(),
            decision("descent-into-band.json").band())).isTrue();
        // no reading: no condition and no band, a band that is no descent, a line whose column no value holds
        assertThat(ExplanationCheck.explainable(two.evidence(), null)).as("a descent without its band").isFalse();
        assertThat(ExplanationCheck.explainable(two.evidence(), "{\"name\":\"a\",\"from\":\"b\",\"move\":\"rise\",\"lines\":[]}"))
            .isFalse();
        assertThat(ExplanationCheck.explainable(two.evidence(), two.band().replace("taux_marge>=30", "stock_min>=30")))
            .as("a line over a column the evidence holds no value of").isFalse();
        assertThat(ExplanationCheck.explainable(two.evidence().replace("\"disputed\":0", "\"disputed\":\"2\""), two.band()))
            .isFalse();
        assertThat(ExplanationCheck.explainable((String) null, two.band())).isFalse();
    }

    /** The model reads the subject, the band names and the values: no line, no operator, no threshold. */
    @Test
    void theModelReadsNoThresholdOfADescent() throws IOException {
        Decision into = decision("descent-into-band.json");
        String given = DecisionExplainer.forModel(into.message(), into.evidence(), into.band(), "fr").get(1).content();
        assertThat(given).contains("\"descent\": \"est descendu de palier-2 à palier-1\"", "\"subject\"", "\"code\":\"A\"",
                "\"column\":\"ca\"", "1200")
            .doesNotContain(">=", "1000", "500", "\"line\"", "\"lines\"", "\"holds\"", "\"membership\"", "\"operator\"",
                "\"condition\"", "\"reading\"", "\"margin\"", "\"move\"");

        Decision none = decision("descent-two-lines.json");
        given = DecisionExplainer.forModel(none.message(), none.evidence(), none.band(), "en").get(1).content();
        assertThat(given).contains("\"descent\": \"moved down from palier-2 out of every band\"")
            .doesNotContain(">=", "1000", "\"line\"", "\"holds\"", "\"membership\"", "palier-1");
    }

    /** The move is a short fact in the answer's language, band names verbatim; an unknown language is English. */
    @Test
    void theMoveIsAFactInTheAnswersLanguage() throws IOException {
        String into = decision("descent-into-band.json").band();
        String none = decision("descent-two-lines.json").band();
        assertThat(BandDescent.of(into, "en").fact()).isEqualTo("moved down from palier-2 to palier-1");
        assertThat(BandDescent.of(into, "fr").fact()).isEqualTo("est descendu de palier-2 à palier-1");
        assertThat(BandDescent.of(none, "en").fact()).isEqualTo("moved down from palier-2 out of every band");
        assertThat(BandDescent.of(none, "fr").fact()).isEqualTo("est descendu de palier-2 hors de toute bande");
        assertThat(BandDescent.of(none, null).fact()).isEqualTo("moved down from palier-2 out of every band");
    }

    /** The rules ask for the subject, the band names and the values — and for no line, no threshold, no cause. */
    @Test
    void theRulesOfADescentAskForNamesAndValuesOnly() throws IOException {
        Decision d = decision("descent-two-lines.json");
        String rules = DecisionExplainer.forModel(d.message(), d.evidence(), d.band(), "en").get(0).content();
        assertThat(rules).contains("moved down", "\"descent\"", "State no threshold", "no line", "no cause");
        assertThat(rules).doesNotContain("no band");
        assertThat(rules).doesNotContain("reading", "conditions");
    }

    /** A message that states a threshold is withheld from a descent's model, as from any. */
    @Test
    void aMessageStatingAThresholdIsWithheld() throws IOException {
        Decision d = decision("descent-two-lines.json");
        String stated = "A sort de palier-2 : le CA passe sous 1000 EUR";
        assertThat(DecisionExplainer.forModel(stated, d.evidence(), d.band(), "fr").get(1).content())
            .doesNotContain("\"message\"", "1000");
        assertThat(DecisionExplainer.forModel(d.message(), d.evidence(), d.band(), "fr").get(1).content())
            .startsWith("{\"message\": \"A sort des paliers\"");
    }

    /**
     * #2327 R3: the fact the model is given trips no check class, with rows disputed or not: a descent into no band,
     * answered with the fact and the disputed count, is accepted in both languages.
     */
    @Test
    void aDescentIntoNoBandRepeatingItsFactAndTheDisputedCountIsAccepted() throws IOException {
        Decision d = decision("descent-two-lines.json");
        String disputed = d.evidence().replace("\"disputed\":0", "\"disputed\":3");
        assertThat(disputed).isNotEqualTo(d.evidence());
        for (String lang : new String[]{"fr", "en"}) {
            String fact = BandDescent.of(d.band(), lang).fact();
            String count = lang.equals("fr") ? "3 lignes sont contestées" : "3 rows are disputed";
            for (String answer : new String[]{
                "Le sujet A " + fact + " et " + count + ".",   // one clause: the fact and the dispute together
                "Le sujet A " + fact + " ; " + count + ".",
                "Subject A " + fact + ", " + count + ".",
                "A " + fact + " with a revenue of 100 EUR. " + count + "."}) {
                assertThat(ExplanationCheckTest.verdict(answer, disputed, d.band(), lang, d.message()))
                    .as(lang + ": " + answer).isEmpty();
            }
            assertThat(ExplanationCheckTest.verdict("Subject A " + fact + ".", disputed, d.band(), lang, d.message()))
                .as("silent on the dispute").contains(Reason.DISPUTE);
            assertThat(ExplanationCheckTest.verdict("Subject A " + fact + ".", d.evidence(), d.band(), lang, d.message()))
                .as("nothing disputed").isEmpty();
        }
    }

    /**
     * #2327 R4: on a descent, a message is given only when every figure it states is one the evidence cites — it may
     * state the entered band's threshold, which the payload does not carry — and it backs nothing itself.
     */
    @Test
    void aDescentsMessageStatingAFigureTheEvidenceLacksIsWithheld() throws IOException {
        Decision d = decision("descent-two-lines.json");
        for (String stated : new String[]{"A sort de palier-2 : sous 500 EUR", "A sort de palier-2 : sous 500 €",
            "A sort de palier-2 : ca 1200, seuil 40"}) {
            assertThat(DecisionExplainer.forModel(stated, d.evidence(), d.band(), "fr").get(1).content())
                .as(stated).doesNotContain("\"message\"", "500", "40");
        }
        // figures the evidence cites are given: a value, the disputed count
        assertThat(DecisionExplainer.forModel("A sort de palier-2 avec un CA de 100 EUR", d.evidence(), d.band(), "fr")
            .get(1).content()).startsWith("{\"message\": \"A sort de palier-2 avec un CA de 100 EUR\"");
    }

    /** #2327 R4's case: a table of three bands, the subject falling from palier-2 to the default, whose threshold the message states. */
    @Test
    void aThreeBandDescentWhoseMessageStatesTheDefaultsThresholdIsWithheld() throws IOException {
        Decision d = decision("descent-into-band.json");
        // the payload names the reached band's own line, ca>=500; a message citing a third band's 300 is not backed
        String message = "A passe de palier-2 à palier-1, sous 300 EUR";
        ChatPort model = mock(ChatPort.class);
        when(model.chat(anyList())).thenReturn("A est passé de palier-2 à palier-1.");
        InboxEntry entry = new InboxEntry(4, "2026-12-10T10:00:00Z", "decision.bands", "bands", message,
            "connector.metric_x", "A", false, d.evidence(), d.band());
        assertThat(explainerOver(model).explain(1, entry, "fr")).isInstanceOf(Explained.class);
        ArgumentCaptor<List<ChatMessage>> sent = ArgumentCaptor.captor();
        verify(model).chat(sent.capture());
        assertThat(sent.getValue().get(1).content()).doesNotContain("\"message\"", "300");
        assertThat(sent.getValue().get(0).content()).doesNotContain("its message");
    }

    /** The message backs nothing of its own on a descent: the sentence that repeats its figure is refused. */
    @Test
    void aWithheldMessageBacksNoFigureOfTheSentence() throws IOException {
        Decision d = decision("descent-two-lines.json");
        ChatPort model = mock(ChatPort.class);
        when(model.chat(anyList())).thenReturn("A a quitté palier-2 : CA de 100 EUR, sous 500 EUR.");
        InboxEntry entry = new InboxEntry(4, "2026-12-10T10:00:00Z", "decision.bands", "bands", "A sous 500 EUR",
            "connector.metric_x", "A", false, d.evidence(), d.band());
        assertThat(explainerOver(model).explain(1, entry, "fr")).isEqualTo(new Refused("figure"));
    }

    /** The check's {@code condition} refusal covers a descent's thresholds: left and reached lines alike. */
    @Test
    void aDescentsThresholdsAreRefused() throws IOException {
        Decision d = decision("descent-two-lines.json");
        assertThat(refusal("A a quitté palier-2 avec un CA de 100 EUR et une marge de 10 %.", d)).isEmpty();
        assertThat(refusal("A a quitté palier-2 : son CA de 100 EUR est sous 1000 EUR.", d)).contains(Reason.CONDITION);
        assertThat(refusal("A a quitté palier-2 : la marge de 10 % est sous 30 %.", d)).contains(Reason.CONDITION);
        assertThat(refusal("A a quitté palier-2 : la marge de 10 % est sous 40 %.", d)).contains(Reason.FIGURE);

        Decision into = decision("descent-into-band.json");
        assertThat(refusal("A est passé de palier-2 à palier-1 avec un CA de 1200 EUR.", into)).isEmpty();
        assertThat(refusal("A est passé à palier-1, au-dessus de 500 EUR.", into)).contains(Reason.CONDITION);

        Decision one = decision("descent-one-line.json");
        assertThat(refusal("A a quitté palier-1 : le CA de 300 EUR est sous 500 EUR.", one)).contains(Reason.CONDITION);
        assertThat(refusal("A a quitté palier-1 avec un CA de 300 EUR.", one)).isEmpty();
    }

    private static Optional<Reason> refusal(String phrase, Decision d) {
        return ExplanationCheckTest.verdict(phrase, d.evidence(), d.band(), "fr", d.message());
    }

    private static InboxEntry entry(Decision d) {
        return new InboxEntry(4, "2026-12-10T10:00:00Z", "decision.bands", "bands", d.message(), "connector.metric_x", "A",
            false, d.evidence(), d.band());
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

    /** Explained through the model's double: what it is sent is what {@code forModel} writes, the check lets it pass. */
    @Test
    void aDescentIsExplainedAndAskedAsForModelWritesIt() throws IOException {
        Decision d = decision("descent-two-lines.json");
        ChatPort model = mock(ChatPort.class);
        when(model.chat(anyList())).thenReturn("A a quitté palier-2 : CA de 100 EUR, marge de 10 %.");

        assertThat(explainerOver(model).explain(1, entry(d), "fr")).isInstanceOf(Explained.class);
        ArgumentCaptor<List<ChatMessage>> sent = ArgumentCaptor.captor();
        verify(model).chat(sent.capture());
        assertThat(sent.getValue()).isEqualTo(DecisionExplainer.forModel(d.message(), d.evidence(), d.band(), "fr"));
    }

    @Test
    void aDescentSentenceStatingAThresholdIsRefusedAsCondition() throws IOException {
        Decision d = decision("descent-two-lines.json");
        ChatPort model = mock(ChatPort.class);
        when(model.chat(anyList())).thenReturn("A a quitté palier-2 : son CA de 100 EUR est sous 1000 EUR.");
        assertThat(explainerOver(model).explain(1, entry(d), "fr")).isEqualTo(new Refused("condition"));
    }

    @Test
    void aDescentWhoseBandIsLostIsRefusedWithoutAskingTheModel() throws IOException {
        Decision d = decision("descent-two-lines.json");
        ChatPort model = mock(ChatPort.class);
        InboxEntry bandless = new InboxEntry(4, "2026-12-10T10:00:00Z", "decision.bands", "bands", d.message(),
            "connector.metric_x", "A", false, d.evidence(), null);
        assertThat(explainerOver(model).explain(1, bandless, "fr")).isEqualTo(new Refused("evidence"));
        verifyNoInteractions(model);
    }
}
