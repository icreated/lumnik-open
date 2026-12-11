package io.lumnik.hub.period;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.period.PeriodRequest.TierRequest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2302: what closing a period asks — its name, its tiers in priority order, its default, the close it corrects. */
class PeriodRequestTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode body(String json) throws Exception {
        return JSON.readTree(json.replace('\'', '"'));
    }

    @Test
    void aWellFormedRequestParses() throws Exception {
        PeriodRequest r = PeriodRequest.parse(body("{'name':'bonus-q3','tiers':[{'name':'gold','process':'bonus-gold'},"
            + "{'name':'silver','process':'bonus-silver'}],'default':'standard','replaces':'bonus-q3-draft'}"));
        assertThat(r.name()).isEqualTo("bonus-q3");
        assertThat(r.tiers()).containsExactly(new TierRequest("gold", "bonus-gold"), new TierRequest("silver", "bonus-silver"));
        assertThat(r.defaultTier()).isEqualTo("standard");
        assertThat(r.replaces()).isEqualTo("bonus-q3-draft");
        assertThat(PeriodRequest.parse(body("{'name':'q3','tiers':[{'name':'gold','process':'g'}],'default':'std'}"))
            .replaces()).isNull();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{'tiers':[{'name':'gold','process':'g'}],'default':'std'}|name",
        "{'name':' q3 ','tiers':[{'name':'gold','process':'g'}],'default':'std'}|name",
        "{'name':'Q3','tiers':[{'name':'gold','process':'g'}],'default':'std'}|name",
        "{'name':'q3','tiers':[],'default':'std'}|tiers",
        "{'name':'q3','tiers':'gold','default':'std'}|tiers",
        "{'name':'q3','tiers':[{'name':'gold'}],'default':'std'}|tiers[0].process",
        "{'name':'q3','tiers':[{'name':'gold','process':'  '}],'default':'std'}|tiers[0].process",
        "{'name':'q3','tiers':[{'name':'gold','process':'g'},{'name':'gold','process':'h'}],'default':'std'}|tiers[1].name",
        "{'name':'q3','tiers':[{'name':'gold','process':'g'},{'name':'silver','process':'g'}],'default':'std'}|tiers[1].process",
        "{'name':'q3','tiers':[{'name':'gold','process':'g'}],'default':'gold'}|default",
        "{'name':'q3','tiers':[{'name':'gold','process':'g'}]}|default",
        "{'name':'q3','tiers':[{'name':'gold','process':'g'}],'default':'std','extra':1}|extra",
        "{'name':'q3','tiers':[{'name':'gold','process':'g','x':1}],'default':'std'}|tiers[0].x",
        "{'name':'q3','tiers':[{'name':'gold','process':'g'}],'default':'std','replaces':' q2'}|replaces",
        "{'name':5,'tiers':[{'name':'gold','process':'g'}],'default':'std'}|name"})
    void aMalformedRequestNamesItsField(String json, String field) {
        assertThatThrownBy(() -> PeriodRequest.parse(body(json))).isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(field);
    }

    @Test
    void aBodyThatIsNoObjectIsRefused() throws Exception {
        assertThatThrownBy(() -> PeriodRequest.parse(body("[1]"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PeriodRequest.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }

    /** #2301: a band table's Process in place of the tiers and the default — its bands are the tiers. */
    @Test
    void processInPlaceOfTiers() throws Exception {
        PeriodRequest r = PeriodRequest.parse(body("{'name':'q3','process':'bonus-commercial-a'}"));
        assertThat(r.name()).isEqualTo("q3");
        assertThat(r.process()).isEqualTo("bonus-commercial-a");
        assertThat(r.tiers()).isEmpty();
        assertThat(r.defaultTier()).isNull();
        assertThat(r.replaces()).isNull();
        assertThat(PeriodRequest.parse(body("{'name':'q3','process':'p','replaces':'q2'}")).replaces()).isEqualTo("q2");
        assertThat(PeriodRequest.parse(body("{'name':'q3','tiers':[{'name':'gold','process':'g'}],'default':'std'}"))
            .process()).isNull();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{'name':'q3','process':'p','tiers':[{'name':'gold','process':'g'}]}",
        "{'name':'q3','process':'p','default':'std'}",
        "{'name':'q3','process':'p','tiers':[{'name':'gold','process':'g'}],'default':'std'}"})
    void processWithTiersOrDefault(String json) {
        assertThatThrownBy(() -> PeriodRequest.parse(body(json))).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("process: the tiers and the default come from its bands; leave tiers and default out");
    }

    @Test
    void neitherTiersNorProcess() {
        assertThatThrownBy(() -> PeriodRequest.parse(body("{'name':'q3','default':'std'}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("tiers: a list of at least one {name, process} is expected");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"{'name':'q3','process':''}", "{'name':'q3','process':'   '}",
        "{'name':'q3','process':null}"})
    void processBlankIsRequired(String json) {
        assertThatThrownBy(() -> PeriodRequest.parse(body(json))).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("process is required");
    }

    @Test
    void processNotAString() {
        assertThatThrownBy(() -> PeriodRequest.parse(body("{'name':'q3','process':5}")))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("process must be a string");
    }

    /** A padded name is read as written, as a tier's process is: never trimmed into another Process's name. */
    @Test
    void processPaddedIsKeptAsWritten() throws Exception {
        assertThat(PeriodRequest.parse(body("{'name':'q3','process':' x '}")).process()).isEqualTo(" x ");
    }

    @Test
    void tiersKeepTheirPriorityOrder() throws Exception {
        PeriodRequest r = PeriodRequest.parse(body("{'name':'q3','tiers':[{'name':'silver','process':'s'},"
            + "{'name':'gold','process':'g'}],'default':'std'}"));
        assertThat(r.tiers()).extracting(TierRequest::name).isEqualTo(List.of("silver", "gold"));
    }
}
